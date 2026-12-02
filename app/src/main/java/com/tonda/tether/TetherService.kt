package com.tonda.tether

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.net.ssl.HttpsURLConnection
import kotlin.concurrent.thread

/**
 * Foreground service — the heart of v2.
 *
 * It owns three things:
 *  1. The [ProxyServer] (the PC's internet goes through this).
 *  2. The Wi-Fi Direct group (the network the PC joins) — Wi-Fi mode only.
 *  3. The watchdog — every [WATCHDOG_INTERVAL_MS] it checks that the
 *     group is still up and the proxy is still answering; if either died,
 *     it rebuilds it and writes the event to the log. This is the fix for
 *     the NetShare complaint: NetShare just dies when the connection
 *     drops; Tether notices and restarts.
 *
 * v2 — HONEST STATUS. v1 broadcast "running = proxy != null", so the app
 * claimed SHARING the moment the proxy socket existed, even when the
 * Wi-Fi Direct group had never formed. v2 has a real state machine and
 * only reports SHARING when ALL of these are true:
 *   - the group is formed (WifiP2pInfo.groupFormed + group info received
 *     with a real SSID, passphrase and group-owner IP), and
 *   - the proxy is bound and alive, and
 *   - the self-test passes: the phone fetches https://example.com THROUGH
 *     its own proxy at 127.0.0.1:<port>.
 * Until then the state is STARTING ("Starting…") or NOT_READY with the
 * specific reason ("Proxy FAILED — timed out", "Wi-Fi Direct group
 * dropped — rebuilding…"). The status never says SHARING while the
 * self-test is failing.
 *
 * Two modes:
 *  - Wi-Fi mode: group + proxy, the PC joins the group Wi-Fi and sets
 *    the proxy once. Same as NetShare.
 *  - USB mode (Tethernet-style fallback): no group at all — same proxy,
 *    reached over `adb reverse` on the PC. The PC sets its proxy to
 *    127.0.0.1:<port>.
 *
 * It runs as a sticky foreground service with a persistent notification,
 * which is the strongest "please don't kill me" signal Android offers
 * a normal app. It is still not a guarantee — ColorOS can kill anything —
 * which is why the first-launch ColorOS checklist (battery Unrestricted,
 * auto-launch, lock in Recents) matters as much as the code.
 *
 * State is broadcast with [ACTION_STATUS] intents so MainActivity can
 * show live status without binding to the service.
 */
class TetherService : Service(), WifiDirectManager.Listener {

    companion object {
        const val ACTION_START = "com.tonda.tether.START"
        const val ACTION_STOP = "com.tonda.tether.STOP"
        const val ACTION_STATUS = "com.tonda.tether.STATUS"
        const val EXTRA_MODE = "mode"

        /** True only when the state is SHARING (v1 lied: proxy != null). */
        const val EXTRA_RUNNING = "running"
        /** One of STATE_IDLE / STATE_STARTING / STATE_NOT_READY /
         *  STATE_SHARING / STATE_FAILED. */
        const val EXTRA_STATE = "state"
        const val STATE_IDLE = "idle"
        const val STATE_STARTING = "starting"
        const val STATE_NOT_READY = "not_ready"
        const val STATE_SHARING = "sharing"
        const val STATE_FAILED = "failed"

        /** Human-readable detail for the current state. */
        const val EXTRA_REASON = "reason"
        const val EXTRA_SSID = "ssid"
        const val EXTRA_PASSPHRASE = "passphrase"
        /** Real group-owner IP from WifiP2pInfo (never assumed). Empty until
         *  known. In USB mode this is "127.0.0.1". */
        const val EXTRA_GO_IP = "go_ip"
        const val EXTRA_PROXY_ADDRESS = "proxy_address"
        /** Self-test result: "pending" | "ok" | "failed". */
        const val EXTRA_SELF_TEST = "self_test"
        const val EXTRA_SELF_TEST_DETAIL = "self_test_detail"
        const val EXTRA_CLIENTS = "clients"
        const val EXTRA_BYTES = "bytes"
        /** Parallel lists describing the device list rows. */
        const val EXTRA_DEVICE_NAMES = "device_names"
        const val EXTRA_DEVICE_DETAILS = "device_details"
        const val EXTRA_DEVICE_BYTES = "device_bytes"
        const val EXTRA_MODE_CURRENT = "mode_current"
        const val EXTRA_LOG = "log"

        const val CHANNEL_ID = "tether_running"
        const val NOTIFICATION_ID = 1

        /** Watchdog tick: 15s is frequent enough to catch a drop fast,
         *  rare enough not to chew battery. */
        private const val WATCHDOG_INTERVAL_MS = 15_000L
        /** After this many failed rebuilds in a row, stop trying and
         *  surface the failure instead of looping forever. */
        private const val MAX_REBUILD_ATTEMPTS = 5
        /** Status broadcasts are throttled to at most one per 500ms — the
         *  proxy reports bytes per chunk, and every chunk used to fire a
         *  broadcast in v1. State changes always broadcast immediately. */
        private const val BROADCAST_MIN_INTERVAL_MS = 500L
        /** The self-test fetches this through the phone's own proxy. */
        private const val SELF_TEST_URL = "https://example.com"
        private const val SELF_TEST_TIMEOUT_MS = 5_000
        /** Delay before re-testing after a proxy restart. */
        private const val RETEST_DELAY_MS = 2_000L
    }

    private lateinit var prefs: TetherPrefs
    private var wifiDirect: WifiDirectManager? = null
    private var proxy: ProxyServer? = null
    private val handler = Handler(Looper.getMainLooper())
    private var rebuildAttempts = 0
    private var mode: String = TetherPrefs.MODE_WIFI
    private var state: String = STATE_IDLE
    private var reason: String = ""
    private var groupOwnerIp: String = ""
    private var ssid: String = ""
    private var passphrase: String = ""
    private var groupFormed: Boolean = false
    private var selfTest: String = "pending"
    private var selfTestDetail: String = ""
    private var selfTestRunning = false
    private val log = StringBuilder()
    private var lastBroadcastMs = 0L
    private var lastArpReadMs = 0L
    private var arpCache: Map<String, String> = emptyMap()

    private val watchdog = object : Runnable {
        override fun run() {
            checkHealth()
            handler.postDelayed(this, WATCHDOG_INTERVAL_MS)
        }
    }

    // ---- service lifecycle -------------------------------------------------

    override fun onCreate() {
        super.onCreate()
        prefs = TetherPrefs(this)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val requestedMode = intent.getStringExtra(EXTRA_MODE) ?: prefs.shareMode
                startTethering(requestedMode)
            }
            ACTION_STOP -> stopTethering()
        }
        // START_STICKY: if the system kills us, restart us — the watchdog
        // then rebuilds the group/proxy on the next tick.
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        stopTetheringInternal()
        super.onDestroy()
    }

    // ---- start / stop ------------------------------------------------------

    private fun startTethering(requestedMode: String) {
        if (proxy != null) return // already running
        mode = if (requestedMode == TetherPrefs.MODE_USB) {
            TetherPrefs.MODE_USB
        } else {
            TetherPrefs.MODE_WIFI
        }
        // Fresh run: clear any state from a previous session.
        ssid = ""
        passphrase = ""
        groupOwnerIp = ""
        groupFormed = false
        selfTest = "pending"
        selfTestDetail = ""
        rebuildAttempts = 0
        selfTestRunning = false

        startForeground(NOTIFICATION_ID, buildNotification("Starting…"))
        logEvent("Starting tether (${if (mode == TetherPrefs.MODE_USB) "USB" else "Wi-Fi"} mode)")
        setState(STATE_STARTING, "Starting the proxy…")

        if (!startProxy()) {
            setState(
                STATE_FAILED,
                "Could not start the proxy on port ${prefs.proxyPort} — " +
                    "the port may already be in use."
            )
            return
        }

        if (mode == TetherPrefs.MODE_WIFI) {
            wifiDirect = WifiDirectManager(this, this).also { it.startListening() }
            wifiDirect?.createGroup { ok ->
                if (!ok) {
                    val r = wifiDirect?.lastFailureReason ?: -1
                    setState(
                        STATE_FAILED,
                        "Couldn't create the Wi-Fi Direct group — " +
                            "${groupFailureText(r)}. " +
                            "Check Wi-Fi and Location are on, then try again."
                    )
                } else {
                    logEvent("Wi-Fi Direct group requested")
                    setState(STATE_STARTING, "Group requested — waiting for the network…")
                    wifiDirect?.discoverPeers()
                }
            }
        } else {
            // USB mode: no Wi-Fi Direct group — the PC reaches the proxy
            // over `adb reverse` on the loopback address.
            groupOwnerIp = "127.0.0.1"
            setState(STATE_STARTING, "Proxy up — running the self-test…")
            runSelfTestAsync()
        }
        handler.postDelayed(watchdog, WATCHDOG_INTERVAL_MS)
        broadcastStatus(force = true)
    }

    private fun startProxy(): Boolean {
        return try {
            val port = prefs.proxyPort
            proxy = ProxyServer(
                port = port,
                onBytesTransferred = { broadcastStatus() },
                onClientConnected = { broadcastStatus() },
                onClientDisconnected = { broadcastStatus() },
            ).also { it.start() }
            logEvent("Proxy started on port $port")
            true
        } catch (e: Exception) {
            proxy = null
            logEvent("Proxy failed to start: ${e.message}")
            false
        }
    }

    private fun stopTethering() {
        stopTetheringInternal()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun stopTetheringInternal() {
        handler.removeCallbacksAndMessages(null)
        try { proxy?.stop() } catch (_: Exception) { }
        proxy = null
        wifiDirect?.removeGroup()
        wifiDirect?.stopListening()
        wifiDirect = null
        state = STATE_IDLE
        reason = ""
        ssid = ""
        passphrase = ""
        groupOwnerIp = ""
        groupFormed = false
        selfTest = "pending"
        selfTestDetail = ""
        selfTestRunning = false
        logEvent("Tether stopped")
        broadcastStatus(force = true)
    }

    // ---- state machine -----------------------------------------------------

    private fun setState(newState: String, newReason: String) {
        state = newState
        reason = newReason
        updateNotification(stateText())
        broadcastStatus(force = true)
    }

    private fun stateText(): String = when (state) {
        STATE_SHARING -> if (mode == TetherPrefs.MODE_USB) {
            "Sharing over USB"
        } else {
            "Sharing — $ssid"
        }
        STATE_STARTING -> "Starting…"
        STATE_NOT_READY -> "Not ready — $reason"
        STATE_FAILED -> "Failed — $reason"
        else -> "Stopped"
    }

    /** Called when the group exists and the proxy is up: prove the proxy
     *  actually carries internet before claiming SHARING. */
    private fun maybeReady() {
        if (state == STATE_IDLE || state == STATE_FAILED) return
        if (proxy?.isAlive != true) return
        if (mode == TetherPrefs.MODE_USB) {
            runSelfTestAsync()
            return
        }
        if (groupFormed && ssid.isNotEmpty() && groupOwnerIp.isNotEmpty()) {
            setState(STATE_STARTING, "Network up — running the proxy self-test…")
            runSelfTestAsync()
        }
    }

    // ---- self-test: the key v2 fix -----------------------------------------

    private fun runSelfTestAsync() {
        if (selfTestRunning) return
        if (state == STATE_IDLE || state == STATE_FAILED) return
        selfTestRunning = true
        thread(name = "self-test", isDaemon = true) {
            val (ok, detail) = runSelfTest()
            selfTestRunning = false
            handler.post { onSelfTestResult(ok, detail) }
        }
    }

    /**
     * Fetches a tiny page through the phone's own proxy at 127.0.0.1:port.
     * This exercises the exact path the PC's traffic takes: proxy accept,
     * CONNECT tunnelling, upstream over mobile data. Returns (ok, detail).
     */
    private fun runSelfTest(): Pair<Boolean, String> {
        val port = prefs.proxyPort
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port))
        val start = SystemClock.elapsedRealtime()
        return try {
            val conn = URL(SELF_TEST_URL).openConnection(proxy) as HttpsURLConnection
            conn.connectTimeout = SELF_TEST_TIMEOUT_MS
            conn.readTimeout = SELF_TEST_TIMEOUT_MS
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", "Tether/2.0 self-test")
            conn.connect()
            val code = conn.responseCode
            conn.inputStream.use { it.read(ByteArray(512)) }
            conn.disconnect()
            val ms = SystemClock.elapsedRealtime() - start
            if (code == 200) true to "OK in ${ms}ms"
            else false to "example.com returned HTTP $code"
        } catch (e: Exception) {
            false to (e.message?.take(100) ?: e.javaClass.simpleName)
        }
    }

    private fun onSelfTestResult(ok: Boolean, detail: String) {
        if (state == STATE_IDLE) return // stopped while the test was running
        selfTest = if (ok) "ok" else "failed"
        selfTestDetail = detail
        if (ok) {
            // Only claim SHARING if the group is still really there (it
            // could have dropped while the test was running).
            val groupOk = mode == TetherPrefs.MODE_USB ||
                (groupFormed && ssid.isNotEmpty() && groupOwnerIp.isNotEmpty())
            if (!groupOk) {
                setState(STATE_NOT_READY, "Waiting for the Wi-Fi Direct group…")
                return
            }
            if (state == STATE_STARTING || state == STATE_NOT_READY) {
                rebuildAttempts = 0
                setState(STATE_SHARING, "")
            }
        } else {
            logEvent("Self-test FAILED — $detail")
            setState(STATE_NOT_READY, "Proxy FAILED — $detail")
            if (rebuildAttempts < MAX_REBUILD_ATTEMPTS) {
                rebuildAttempts++
                logEvent("Self-test failed — restarting proxy (attempt $rebuildAttempts)")
                try { proxy?.stop() } catch (_: Exception) { }
                proxy = null
                if (startProxy()) {
                    handler.postDelayed({ runSelfTestAsync() }, RETEST_DELAY_MS)
                } else {
                    setState(
                        STATE_FAILED,
                        "Proxy won't start — port ${prefs.proxyPort} may be in use."
                    )
                }
            } else {
                setState(
                    STATE_FAILED,
                    "Proxy keeps failing the self-test ($detail) — tap Stop, then Start."
                )
            }
        }
        broadcastStatus(force = true)
    }

    // ---- watchdog: the NetShare fix ----------------------------------------

    private fun checkHealth() {
        if (state == STATE_IDLE || state == STATE_FAILED) return
        if (mode == TetherPrefs.MODE_WIFI) {
            if (wifiDirect?.isGroupActive != true) {
                if (!rebuildGroup()) return // cap hit — state is now FAILED
            } else {
                // Keep the group advertising (see WifiDirectManager).
                wifiDirect?.discoverPeers()
            }
        }
        if (proxy?.isAlive != true) {
            if (!rebuildProxy()) return
        }
        // Fully healthy tick: the rebuild counter resets.
        val groupOk = mode == TetherPrefs.MODE_USB || wifiDirect?.isGroupActive == true
        if (proxy?.isAlive == true && groupOk && selfTest == "ok") rebuildAttempts = 0
        // Re-run the self-test whenever there is something to test — this
        // is what catches a proxy that is bound but no longer carries
        // traffic (e.g. mobile data dropped when the group started).
        if (proxy?.isAlive == true &&
            (mode == TetherPrefs.MODE_USB ||
                (groupFormed && ssid.isNotEmpty() && groupOwnerIp.isNotEmpty()))
        ) {
            runSelfTestAsync()
        }
        broadcastStatus()
    }

    private fun rebuildProxy(): Boolean {
        if (rebuildAttempts >= MAX_REBUILD_ATTEMPTS) {
            setState(
                STATE_FAILED,
                "Gave up after $MAX_REBUILD_ATTEMPTS rebuilds — tap Stop, then Start."
            )
            handler.removeCallbacks(watchdog)
            return false
        }
        rebuildAttempts++
        logEvent("Watchdog: proxy died — restarting (attempt $rebuildAttempts)")
        try { proxy?.stop() } catch (_: Exception) { }
        proxy = null
        if (!startProxy()) {
            setState(
                STATE_FAILED,
                "Proxy won't start — port ${prefs.proxyPort} may be in use."
            )
            return false
        }
        return true
    }

    private fun rebuildGroup(): Boolean {
        if (rebuildAttempts >= MAX_REBUILD_ATTEMPTS) {
            setState(
                STATE_FAILED,
                "Gave up after $MAX_REBUILD_ATTEMPTS rebuilds — tap Stop, then Start."
            )
            handler.removeCallbacks(watchdog)
            return false
        }
        rebuildAttempts++
        logEvent("Watchdog: Wi-Fi Direct group dropped — recreating (attempt $rebuildAttempts)")
        wifiDirect?.createGroup { ok ->
            if (ok) {
                logEvent("Watchdog: group recreated")
                wifiDirect?.discoverPeers()
            } else {
                logEvent("Watchdog: group recreate failed")
            }
            broadcastStatus(force = true)
        }
        return true
    }

    private fun groupFailureText(reason: Int): String = when (reason) {
        WifiP2pManager.BUSY -> "Wi-Fi Direct is busy — wait a few seconds and try again"
        WifiP2pManager.P2P_UNSUPPORTED -> "this phone doesn't support Wi-Fi Direct"
        else -> "internal error (code $reason)"
    }

    // ---- WifiDirectManager.Listener ----------------------------------------

    override fun onGroupAvailable(group: WifiP2pGroup) {
        ssid = group.networkName ?: ""
        passphrase = group.passphrase ?: ""
        groupFormed = true
        rebuildAttempts = 0
        logEvent("Group up: $ssid")
        maybeReady()
        broadcastStatus(force = true)
    }

    override fun onGroupLost() {
        groupFormed = false
        logEvent("Group lost (phone or PC dropped it)")
        if (state == STATE_SHARING || state == STATE_STARTING) {
            setState(STATE_NOT_READY, "Wi-Fi Direct group dropped — rebuilding…")
        }
        broadcastStatus(force = true)
    }

    override fun onGroupInfo(info: WifiP2pInfo) {
        info.groupOwnerAddress?.hostAddress?.let { groupOwnerIp = it }
        if (info.groupFormed) {
            groupFormed = true
            maybeReady()
        }
        broadcastStatus()
    }

    override fun onP2pDisabled() {
        logEvent("Wi-Fi Direct turned off")
        if (state == STATE_SHARING || state == STATE_STARTING || state == STATE_NOT_READY) {
            setState(STATE_NOT_READY, "Wi-Fi Direct is off — turn Wi-Fi on and try again.")
        }
        broadcastStatus(force = true)
    }

    // ---- real device list --------------------------------------------------

    private data class DeviceRow(val name: String, val detail: String, val bytes: Long)

    /**
     * The real device list: Wi-Fi Direct clients (by name, from the group)
     * merged with proxy traffic (by IP, with bytes) using the ARP table to
     * match an IP to a device's MAC address. A device with no traffic yet
     * still shows as "on Wi-Fi". Falls back gracefully when /proc/net/arp
     * cannot be read — then proxy IPs and group clients are listed
     * separately instead of merged.
     */
    private fun buildDeviceList(): List<DeviceRow> {
        val rows = mutableListOf<DeviceRow>()
        val bytesByIp = proxy?.bytesByIpSnapshot() ?: emptyMap()
        val liveByIp = proxy?.liveByIpSnapshot() ?: emptyMap()
        val arp = readArpTable() // ip -> mac (lowercase)
        val macToName = mutableMapOf<String, String>()
        wifiDirect?.lastGroup?.clientList?.forEach { device ->
            macToName[device.deviceAddress.lowercase(Locale.US)] =
                device.deviceName ?: "Unknown device"
        }
        val shownIps = mutableSetOf<String>()
        // Proxy IPs first (they have traffic), merged with device names.
        for ((ip, bytes) in bytesByIp.entries.sortedByDescending { it.value }) {
            val mac = arp[ip]
            val name = mac?.let { macToName[it] } ?: "Device $ip"
            val live = liveByIp[ip] ?: 0
            val detail = if (live > 0) {
                "$ip • $live connection${if (live == 1) "" else "s"}"
            } else {
                "$ip • not connected now"
            }
            rows += DeviceRow(name, detail, bytes)
            shownIps += ip
        }
        // Group clients with no proxy traffic yet.
        wifiDirect?.lastGroup?.clientList?.forEach { device ->
            val mac = device.deviceAddress.lowercase(Locale.US)
            val ip = arp.entries.firstOrNull { it.value == mac }?.key
            if (ip == null || ip !in shownIps) {
                val detail = if (ip != null) {
                    "on Wi-Fi • $ip • no traffic yet"
                } else {
                    "on Wi-Fi • ${device.deviceAddress} • no traffic yet"
                }
                rows += DeviceRow(device.deviceName ?: "Unknown device", detail, 0L)
            }
        }
        return rows
    }

    /** Reads /proc/net/arp (ip -> mac). Cached for 2s; empty on failure. */
    private fun readArpTable(): Map<String, String> {
        val now = SystemClock.elapsedRealtime()
        if (now - lastArpReadMs < 2000) return arpCache
        lastArpReadMs = now
        val map = mutableMapOf<String, String>()
        try {
            File("/proc/net/arp").forEachLine { line ->
                val parts = line.trim().split(Regex("\\s+"))
                if (parts.size >= 6 && parts[0].count { it == '.' } == 3) {
                    val mac = parts[3].lowercase(Locale.US)
                    if (mac != "00:00:00:00:00:00") map[parts[0]] = mac
                }
            }
        } catch (_: Exception) {
            // ARP table unreadable on this build — the device list falls
            // back to separate proxy-IP and group-client rows.
        }
        arpCache = map
        return map
    }

    // ---- status broadcast + notification -----------------------------------

    private fun proxyAddress(): String =
        if (groupOwnerIp.isEmpty()) "" else "$groupOwnerIp:${prefs.proxyPort}"

    private fun broadcastStatus(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastBroadcastMs < BROADCAST_MIN_INTERVAL_MS) return
        lastBroadcastMs = now
        val showDevices = state == STATE_SHARING ||
            state == STATE_NOT_READY || state == STATE_STARTING
        val devices = if (showDevices) buildDeviceList() else emptyList()
        val intent = Intent(ACTION_STATUS).apply {
            putExtra(EXTRA_RUNNING, state == STATE_SHARING)
            putExtra(EXTRA_STATE, state)
            putExtra(EXTRA_REASON, reason)
            putExtra(EXTRA_SSID, ssid)
            putExtra(EXTRA_PASSPHRASE, passphrase)
            putExtra(EXTRA_GO_IP, groupOwnerIp)
            putExtra(EXTRA_PROXY_ADDRESS, proxyAddress())
            putExtra(EXTRA_SELF_TEST, selfTest)
            putExtra(EXTRA_SELF_TEST_DETAIL, selfTestDetail)
            putExtra(EXTRA_CLIENTS, devices.size)
            putExtra(EXTRA_BYTES, proxy?.bytesTransferred?.get() ?: 0L)
            putStringArrayListExtra(EXTRA_DEVICE_NAMES, ArrayList(devices.map { it.name }))
            putStringArrayListExtra(EXTRA_DEVICE_DETAILS, ArrayList(devices.map { it.detail }))
            putExtra(EXTRA_DEVICE_BYTES, devices.map { it.bytes }.toLongArray())
            putExtra(EXTRA_MODE_CURRENT, mode)
            putExtra(EXTRA_LOG, log.toString())
            setPackage(packageName)
        }
        sendBroadcast(intent)
    }

    private fun logEvent(message: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        log.append("[$time] $message\n")
        // Keep the log bounded.
        if (log.length > 8000) log.delete(0, log.length - 8000)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID, "Tether running",
            NotificationManager.IMPORTANCE_LOW
        ).apply { description = "Shows while Tether is sharing your internet" }
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pending = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Tether")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentIntent(pending)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(text))
    }
}
