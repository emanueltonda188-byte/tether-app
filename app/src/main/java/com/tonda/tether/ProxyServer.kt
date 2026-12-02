package com.tonda.tether

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * Minimal embedded HTTP proxy, plain java.net sockets, zero dependencies.
 *
 * What it does:
 *  - Plain HTTP: reads the request line + headers, forwards the request to
 *    the target host over the phone's mobile-data connection, relays the
 *    response back to the PC.
 *  - HTTPS (and anything else): handles CONNECT by answering "200
 *    Connection established", then blindly pipes bytes both ways until
 *    either side closes. The proxy never sees the encrypted content.
 *
 * v2 fixes (found while re-reading v1 against the failed 25 Nov test):
 *  - v1's readLine() kept the trailing '\r' on every line, so the blank
 *    line ending the headers came back as "\r" instead of "" — the header
 *    loop never saw the end of the headers, and EVERY request (plain HTTP
 *    and CONNECT alike) hung until the 60s socket timeout, then died
 *    without a response. The proxy could never have served a page. Fixed:
 *    '\r' bytes are dropped while reading a line.
 *  - 32KB copy buffers (was 8KB) for better throughput.
 *  - Per-client byte accounting by remote IP, so the UI can show a real
 *    device list with data used per device.
 *  - Connect/disconnect accounting is now paired inside handleClient:
 *    v1 incremented the counter in the accept loop and decremented it in
 *    handleClient's finally, so a disconnect could fire after the counter
 *    had been reset to 0 on Stop — the count could go negative. Now the
 *    increment and decrement live in the same try/finally, and live
 *    connections are tracked per IP in a map that can only go to zero.
 *
 * What it does NOT do (on purpose):
 *  - No caching, no filtering, no authentication. Anyone on the Wi-Fi
 *    Direct group can use it — that is the same trust model as the
 *    hotspot itself.
 *  - No HTTP/2 or WebSocket special-casing; CONNECT tunnelling covers
 *    those well enough for a browser.
 */
class ProxyServer(
    private val port: Int,
    private val onBytesTransferred: (Long) -> Unit,
    private val onClientConnected: () -> Unit,
    private val onClientDisconnected: () -> Unit,
) {
    private var serverSocket: ServerSocket? = null
    private val running = AtomicBoolean(false)
    private val pool = Executors.newCachedThreadPool()
    val bytesTransferred = AtomicLong(0)

    /** Bytes transferred per remote IP (the PC's address on the group). */
    private val bytesByIp = ConcurrentHashMap<String, AtomicLong>()
    /** Live connections per remote IP. */
    private val liveByIp = ConcurrentHashMap<String, AtomicInteger>()

    /** True once [start] has bound the socket. False after [stop]. */
    val isAlive: Boolean
        get() = running.get() && serverSocket?.isBound == true && serverSocket?.isClosed == false

    /** Snapshot of bytes transferred per remote IP. */
    fun bytesByIpSnapshot(): Map<String, Long> =
        bytesByIp.entries.associate { it.key to it.value.get() }

    /** Snapshot of live connections per remote IP. */
    fun liveByIpSnapshot(): Map<String, Int> =
        liveByIp.entries.associate { it.key to it.value.get() }

    fun start() {
        if (running.get()) return
        // Throws (e.g. BindException) if the port is already in use — the
        // caller (TetherService) catches that and reports it honestly.
        // reuseAddress must be set BEFORE bind, or it has no effect.
        serverSocket = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(port))
        }
        running.set(true)
        thread(name = "proxy-accept", isDaemon = true) {
            while (running.get()) {
                try {
                    val client = serverSocket?.accept() ?: break
                    try {
                        pool.execute { handleClient(client) }
                    } catch (_: RejectedExecutionException) {
                        // Pool shut down mid-accept; drop this socket cleanly.
                        try { client.close() } catch (_: Exception) { }
                    }
                } catch (_: Exception) {
                    // Socket closed by stop() — loop ends via running flag.
                    break
                }
            }
        }
    }

    fun stop() {
        running.set(false)
        try { serverSocket?.close() } catch (_: Exception) { }
        pool.shutdownNow()
    }

    private fun handleClient(client: Socket) {
        // Remote IP of the PC on the group, for the device list. Falls back
        // to the socket's string form if the address is ever null.
        val remoteIp = client.inetAddress?.hostAddress ?: client.remoteSocketAddress.toString()
        var counted = false
        try {
            liveByIp.computeIfAbsent(remoteIp) { AtomicInteger(0) }.incrementAndGet()
            counted = true
            onClientConnected()

            client.soTimeout = 60_000
            val input = BufferedInputStream(client.getInputStream())
            val output = BufferedOutputStream(client.getOutputStream())

            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val target = parts[1]

            // Read headers until the blank line.
            val headers = mutableListOf<String>()
            while (true) {
                val line = readLine(input) ?: return
                if (line.isEmpty()) break
                headers += line
            }

            if (method == "CONNECT") {
                handleConnect(client, output, target, remoteIp)
            } else {
                handleHttp(client, input, output, method, target, headers, remoteIp)
            }
        } catch (_: Exception) {
            // Client went away mid-request; nothing to do.
        } finally {
            if (counted) {
                liveByIp[remoteIp]?.decrementAndGet()
                onClientDisconnected()
            }
            try { client.close() } catch (_: Exception) { }
        }
    }

    private fun handleHttp(
        client: Socket,
        clientInput: BufferedInputStream,
        clientOutput: BufferedOutputStream,
        method: String,
        target: String,
        headers: List<String>,
        remoteIp: String,
    ) {
        // target is a full URL (http://host:port/path) for proxy requests.
        val url = try { java.net.URL(target) } catch (_: Exception) { return }
        val host = url.host
        val port = if (url.port != -1) url.port else 80
        val path = buildString {
            append(url.path.ifEmpty { "/" })
            if (url.query != null) append("?").append(url.query)
        }

        val upstream = Socket()
        upstream.connect(InetSocketAddress(host, port), 15_000)
        upstream.soTimeout = 60_000
        try {
            val upOut = BufferedOutputStream(upstream.getOutputStream())
            val upIn = BufferedInputStream(upstream.getInputStream())

            // Forward the request, rewriting the request line to origin form.
            upOut.write("$method $path HTTP/1.1\r\n".toByteArray())
            var hasConnectionClose = false
            for (h in headers) {
                val lower = h.lowercase()
                // Drop hop-by-hop headers that must not be forwarded.
                if (lower.startsWith("proxy-connection:") ||
                    lower.startsWith("proxy-authorization:")
                ) continue
                if (lower.startsWith("connection:")) {
                    hasConnectionClose = true
                    upOut.write("Connection: close\r\n".toByteArray())
                    continue
                }
                upOut.write("$h\r\n".toByteArray())
            }
            if (!hasConnectionClose) upOut.write("Connection: close\r\n".toByteArray())
            upOut.write("\r\n".toByteArray())

            // Forward a request body if Content-Length says there is one.
            val contentLength = headers.firstOrNull { it.lowercase().startsWith("content-length:") }
                ?.substringAfter(":")?.trim()?.toLongOrNull() ?: 0L
            if (contentLength > 0) {
                copyExact(clientInput, upOut, contentLength, remoteIp)
            }
            upOut.flush()

            // Relay the whole response back (headers + body). Content-Length
            // is unknown up front, so read until the server closes.
            copyAll(upIn, clientOutput, remoteIp)
            clientOutput.flush()
        } finally {
            try { upstream.close() } catch (_: Exception) { }
        }
    }

    private fun handleConnect(
        client: Socket,
        clientOutput: BufferedOutputStream,
        target: String,
        remoteIp: String,
    ) {
        val (host, port) = target.split(":").let {
            it[0] to (it.getOrNull(1)?.toIntOrNull() ?: 443)
        }
        val upstream = Socket()
        upstream.connect(InetSocketAddress(host, port), 15_000)
        try {
            clientOutput.write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray())
            clientOutput.flush()
            val clientIn = BufferedInputStream(client.getInputStream())
            val upIn = BufferedInputStream(upstream.getInputStream())
            val upOut = BufferedOutputStream(upstream.getOutputStream())
            val clientOut = BufferedOutputStream(client.getOutputStream())

            // Pipe both directions until either side closes.
            val t1 = thread(name = "proxy-up", isDaemon = true) {
                try { copyAll(clientIn, upOut, remoteIp); upOut.flush() } catch (_: Exception) { }
                try { upstream.shutdownOutput() } catch (_: Exception) { }
            }
            val t2 = thread(name = "proxy-down", isDaemon = true) {
                try { copyAll(upIn, clientOut, remoteIp); clientOut.flush() } catch (_: Exception) { }
                try { client.shutdownOutput() } catch (_: Exception) { }
            }
            t1.join()
            t2.join()
        } finally {
            try { upstream.close() } catch (_: Exception) { }
        }
    }

    // ---- small byte helpers ------------------------------------------------

    /**
     * Reads one CRLF-terminated line, without the line ending.
     * v1 kept the trailing '\r', so the blank line ending the headers came
     * back as "\r" and the header loop never terminated — every request
     * hung until the socket timeout. '\r' bytes are now dropped.
     */
    private fun readLine(input: BufferedInputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) return if (buf.size() == 0) null else buf.toString(Charsets.UTF_8)
            if (b == '\n'.code) break
            if (b != '\r'.code) buf.write(b)
        }
        return buf.toString(Charsets.UTF_8)
    }

    private fun addBytes(ip: String, n: Int) {
        val total = bytesTransferred.addAndGet(n.toLong())
        bytesByIp.computeIfAbsent(ip) { AtomicLong(0) }.addAndGet(n.toLong())
        onBytesTransferred(total)
    }

    private fun copyAll(input: BufferedInputStream, output: BufferedOutputStream, ip: String) {
        val buf = ByteArray(BUFFER_SIZE)
        while (true) {
            val n = try { input.read(buf) } catch (_: Exception) { break }
            if (n <= 0) break
            output.write(buf, 0, n)
            output.flush()
            addBytes(ip, n)
        }
    }

    private fun copyExact(
        input: BufferedInputStream,
        output: BufferedOutputStream,
        bytes: Long,
        ip: String,
    ) {
        val buf = ByteArray(BUFFER_SIZE)
        var remaining = bytes
        while (remaining > 0) {
            val want = minOf(buf.size.toLong(), remaining).toInt()
            val n = input.read(buf, 0, want)
            if (n <= 0) break
            output.write(buf, 0, n)
            addBytes(ip, n)
            remaining -= n
        }
    }

    companion object {
        /** 32KB copy buffers (v1 used 8KB). */
        private const val BUFFER_SIZE = 32 * 1024
    }
}
