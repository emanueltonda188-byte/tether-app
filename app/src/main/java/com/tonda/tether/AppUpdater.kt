package com.tonda.tether

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import kotlin.concurrent.thread

/**
 * In-app updates — no more downloading APKs from links.
 *
 * How it works:
 *  1. The app fetches a small JSON file from the repo:
 *     https://raw.githubusercontent.com/emanueltonda188-byte/tether-app/main/version.json
 *     Fields: versionCode (int), versionName (string), apkUrl (string),
 *     notes (string). The apkUrl is a stable raw URL that always points
 *     at the newest APK (releases/tether-latest.apk, overwritten on
 *     each release), so it never changes.
 *  2. If the remote versionCode is higher than the installed one, the
 *     update card offers "Download & install".
 *  3. The APK downloads to the app's private Downloads folder, then
 *     FileProvider + ACTION_VIEW hands it to Android's installer.
 *     Android still shows its own install confirmation — that is the
 *     system, not a bug.
 *  4. The first time, Android requires the user to allow installs from
 *     Tether once (Settings → Install unknown apps → Tether). The app
 *     opens that exact page and explains why in one line.
 *
 * No new dependencies: HttpURLConnection + org.json (both built into
 * Android). All network work runs off the main thread; every callback
 * is posted back to the main thread.
 */
object AppUpdater {

    /** Small JSON file in the repo that says what the newest build is. */
    private const val VERSION_URL =
        "https://raw.githubusercontent.com/emanueltonda188-byte/tether-app/main/version.json"

    private const val APK_FILE_NAME = "tether-update.apk"

    private const val CHECK_CONNECT_TIMEOUT_MS = 5_000
    private const val CHECK_READ_TIMEOUT_MS = 5_000
    private const val DOWNLOAD_CONNECT_TIMEOUT_MS = 10_000
    private const val DOWNLOAD_READ_TIMEOUT_MS = 30_000

    private val mainHandler = Handler(Looper.getMainLooper())

    sealed class CheckResult {
        /** Installed version is current (carries the installed name). */
        data class UpToDate(val versionName: String) : CheckResult()

        /** A newer build exists. */
        data class Available(
            val versionCode: Long,
            val versionName: String,
            val notes: String,
            val apkUrl: String,
        ) : CheckResult()

        /** The check itself failed — carries a plain-language reason. */
        data class Failed(val reason: String) : CheckResult()
    }

    sealed class DownloadResult {
        data class Done(val file: File) : DownloadResult()
        data class Failed(val reason: String) : DownloadResult()
    }

    /** The installed version as (versionCode, versionName). */
    fun installedVersion(context: Context): Pair<Long, String> {
        @Suppress("DEPRECATION")
        val info = context.packageManager
            .getPackageInfo(context.packageName, 0)
        // longVersionCode is API 28+; versionCode is deprecated there but
        // is the only option below 28. Both are public API.
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
        return code to (info.versionName ?: "")
    }

    /**
     * Checks version.json on a background thread. [onResult] always runs
     * on the main thread.
     */
    fun checkForUpdate(context: Context, onResult: (CheckResult) -> Unit) {
        val appContext = context.applicationContext
        thread(name = "update-check", isDaemon = true) {
            val result: CheckResult = try {
                val (installedCode, installedName) = installedVersion(appContext)
                val json = fetchVersionJson()
                val remoteCode = json.getLong("versionCode")
                val remoteName = json.getString("versionName")
                val apkUrl = json.getString("apkUrl")
                val notes = json.optString("notes", "")
                if (remoteCode > installedCode) {
                    CheckResult.Available(remoteCode, remoteName, notes, apkUrl)
                } else {
                    CheckResult.UpToDate(installedName)
                }
            } catch (e: Exception) {
                CheckResult.Failed(friendlyReason(e))
            }
            mainHandler.post { onResult(result) }
        }
    }

    /**
     * Downloads [apkUrl] to the app's private Downloads folder. Progress
     * and completion callbacks always run on the main thread. A partial
     * download is deleted, never kept.
     */
    fun downloadApk(
        context: Context,
        apkUrl: String,
        onProgress: (downloaded: Long, total: Long) -> Unit,
        onDone: (DownloadResult) -> Unit,
    ) {
        val appContext = context.applicationContext
        thread(name = "update-download", isDaemon = true) {
            val result: DownloadResult = try {
                val file = downloadApkBlocking(appContext, apkUrl) { downloaded, total ->
                    mainHandler.post { onProgress(downloaded, total) }
                }
                DownloadResult.Done(file)
            } catch (e: Exception) {
                DownloadResult.Failed(friendlyReason(e))
            }
            mainHandler.post { onDone(result) }
        }
    }

    /** True when Android will let Tether install packages (the user has
     *  allowed "Install unknown apps" for Tether). Public API, API 26+. */
    fun canInstall(context: Context): Boolean =
        context.packageManager.canRequestPackageInstalls()

    /** Opens the system page where the user allows installs from Tether. */
    fun openUnknownSourcesSettings(activity: Activity) {
        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
            data = Uri.parse("package:${activity.packageName}")
        }
        activity.startActivity(intent)
    }

    /**
     * Starts the system installer for [file]. Returns false when Android
     * won't allow installs from Tether yet — the caller should explain
     * (one line) and offer [openUnknownSourcesSettings] instead.
     * Android still shows its own install confirmation after this —
     * that is the system, not a bug.
     */
    fun installApk(activity: Activity, file: File): Boolean {
        if (!canInstall(activity)) return false
        val uri = FileProvider.getUriForFile(
            activity,
            "${activity.packageName}.fileprovider",
            file,
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        activity.startActivity(intent)
        return true
    }

    // ---- internals ---------------------------------------------------------

    private fun fetchVersionJson(): JSONObject {
        val connection = (URL(VERSION_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = CHECK_CONNECT_TIMEOUT_MS
            readTimeout = CHECK_READ_TIMEOUT_MS
            requestMethod = "GET"
            setRequestProperty("Accept", "application/json")
        }
        try {
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                throw IOException("Server replied HTTP $code")
            }
            val body = connection.inputStream.bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
            return JSONObject(body)
        } finally {
            connection.disconnect()
        }
    }

    private fun downloadApkBlocking(
        context: Context,
        apkUrl: String,
        onProgress: (Long, Long) -> Unit,
    ): File {
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: context.cacheDir
        val outFile = File(dir, APK_FILE_NAME)
        val connection = (URL(apkUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = DOWNLOAD_CONNECT_TIMEOUT_MS
            readTimeout = DOWNLOAD_READ_TIMEOUT_MS
            requestMethod = "GET"
            instanceFollowRedirects = true
        }
        try {
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                throw IOException("Server replied HTTP $code")
            }
            val total = connection.contentLengthLong // -1 when unknown
            var downloaded = 0L
            connection.inputStream.use { input ->
                FileOutputStream(outFile).use { output ->
                    val buffer = ByteArray(32 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n <= 0) break
                        output.write(buffer, 0, n)
                        downloaded += n
                        onProgress(downloaded, total)
                    }
                }
            }
            if (total > 0 && downloaded != total) {
                throw IOException("Download stopped early ($downloaded of $total bytes)")
            }
            if (downloaded <= 0) {
                throw IOException("Downloaded file is empty")
            }
            return outFile
        } catch (e: Exception) {
            // Never keep a partial or empty file — the next attempt
            // re-downloads from scratch.
            outFile.delete()
            throw e
        } finally {
            connection.disconnect()
        }
    }

    /** Turns a technical failure into one plain line for the user. */
    private fun friendlyReason(e: Exception): String = when (e) {
        is UnknownHostException -> "No internet connection"
        is SocketTimeoutException -> "Check timed out — is mobile data on?"
        is org.json.JSONException -> "Update file is broken (missing fields)"
        is IOException -> e.message ?: "Couldn't reach the update server"
        else -> e.message ?: "Check failed"
    }
}
