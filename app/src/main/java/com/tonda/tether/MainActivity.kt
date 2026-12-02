package com.tonda.tether

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.switchmaterial.SwitchMaterial
import com.google.android.material.textfield.TextInputEditText
import java.io.File

/** Shared byte formatter (session data + per-device data). */
fun formatBytes(bytes: Long): String = when {
    bytes < 1_048_576 -> "${bytes / 1024} KB"
    bytes < 1_073_741_824 -> "%.1f MB".format(bytes / 1_048_576.0)
    else -> "%.2f GB".format(bytes / 1_073_741_824.0)
}

private data class DeviceRow(val name: String, val detail: String, val bytes: Long)

/**
 * The one screen that matters: Start/Stop, live status, the PC setup
 * steps, and the device list.
 *
 * Flow:
 *  - First launch → ColorOsSetupActivity (the three ColorOS switches).
 *  - Pre-flight checklist (Wi-Fi / Location / mobile data / permissions)
 *    must be all green before Start will do anything; each failing row
 *    opens the exact Settings page that fixes it.
 *  - Start → starts TetherService in the selected mode (Wi-Fi or USB).
 *  - Live status arrives as broadcasts from the service. The status card
 *    only says SHARING when the service's state machine says so — group
 *    formed + proxy alive + self-test passing.
 */
class MainActivity : AppCompatActivity() {

    private data class StatusData(
        val state: String,
        val reason: String,
        val ssid: String,
        val pass: String,
        val goIp: String,
        val proxyAddress: String,
        val selfTest: String,
        val selfTestDetail: String,
        val clients: Int,
        val bytes: Long,
        val deviceNames: List<String>,
        val deviceDetails: List<String>,
        val deviceBytes: LongArray,
        val mode: String,
        val log: String,
    )

    private lateinit var prefs: TetherPrefs
    private lateinit var statusDot: ImageView
    private lateinit var statusText: TextView
    private lateinit var reasonText: TextView
    private lateinit var selfTestText: TextView
    private lateinit var dataText: TextView
    private lateinit var toggleButton: MaterialButton
    private lateinit var modeToggle: MaterialButtonToggleGroup
    private lateinit var modeWifiButton: MaterialButton
    private lateinit var modeUsbButton: MaterialButton
    private lateinit var preflightRows: ViewGroup
    private lateinit var networkCard: View
    private lateinit var ssidValue: TextView
    private lateinit var passValue: TextView
    private lateinit var proxyValue: TextView
    private lateinit var pcSetupCard: View
    private lateinit var step1Text: TextView
    private lateinit var step2Text: TextView
    private lateinit var usbSetupCard: View
    private lateinit var usbStep3Text: TextView
    private lateinit var usbStep4Text: TextView
    private lateinit var devicesList: RecyclerView
    private lateinit var devicesEmpty: TextView
    private lateinit var portInput: TextInputEditText
    private lateinit var autostartSwitch: SwitchMaterial
    private lateinit var updateCard: View
    private lateinit var updateInfoText: TextView
    private lateinit var updateStatusText: TextView
    private lateinit var updateProgress: LinearProgressIndicator
    private lateinit var updateDownloadButton: MaterialButton
    private lateinit var versionText: TextView

    private lateinit var deviceAdapter: DeviceAdapter
    private var lastStatus: StatusData? = null
    private var lastLog: String = ""
    private var currentMode: String = TetherPrefs.MODE_WIFI

    /** The update on offer right now (null when up to date). */
    private var pendingUpdate: AppUpdater.CheckResult.Available? = null
    /** The APK file once downloaded — kept so Install can run without
     *  re-downloading (e.g. after the user comes back from the
     *  "allow installs" Settings page). */
    private var pendingApkFile: File? = null
    private var updateDownloading: Boolean = false

    /** True while the service is active in any state (starting, sharing,
     *  not ready, failed) — the toggle button then means Stop. */
    private var serviceActive: Boolean = false

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != TetherService.ACTION_STATUS) return
            val names = intent.getStringArrayListExtra(TetherService.EXTRA_DEVICE_NAMES)
                ?: arrayListOf()
            val details = intent.getStringArrayListExtra(TetherService.EXTRA_DEVICE_DETAILS)
                ?: arrayListOf()
            val bytes = intent.getLongArrayExtra(TetherService.EXTRA_DEVICE_BYTES)
                ?: longArrayOf()
            val status = StatusData(
                state = intent.getStringExtra(TetherService.EXTRA_STATE)
                    ?: TetherService.STATE_IDLE,
                reason = intent.getStringExtra(TetherService.EXTRA_REASON).orEmpty(),
                ssid = intent.getStringExtra(TetherService.EXTRA_SSID).orEmpty(),
                pass = intent.getStringExtra(TetherService.EXTRA_PASSPHRASE).orEmpty(),
                goIp = intent.getStringExtra(TetherService.EXTRA_GO_IP).orEmpty(),
                proxyAddress = intent.getStringExtra(TetherService.EXTRA_PROXY_ADDRESS).orEmpty(),
                selfTest = intent.getStringExtra(TetherService.EXTRA_SELF_TEST) ?: "pending",
                selfTestDetail = intent.getStringExtra(TetherService.EXTRA_SELF_TEST_DETAIL)
                    .orEmpty(),
                clients = intent.getIntExtra(TetherService.EXTRA_CLIENTS, 0),
                bytes = intent.getLongExtra(TetherService.EXTRA_BYTES, 0L),
                deviceNames = names,
                deviceDetails = details,
                deviceBytes = bytes,
                mode = intent.getStringExtra(TetherService.EXTRA_MODE_CURRENT)
                    ?: TetherPrefs.MODE_WIFI,
                log = intent.getStringExtra(TetherService.EXTRA_LOG).orEmpty(),
            )
            lastStatus = status
            lastLog = status.log
            if (status.state != TetherService.STATE_IDLE) currentMode = status.mode
            render(status)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = TetherPrefs(this)
        currentMode = prefs.shareMode
        lastStatus = idleStatus()

        statusDot = findViewById(R.id.status_dot)
        statusText = findViewById(R.id.status_text)
        reasonText = findViewById(R.id.reason_text)
        selfTestText = findViewById(R.id.selftest_text)
        dataText = findViewById(R.id.data_text)
        toggleButton = findViewById(R.id.toggle_button)
        modeToggle = findViewById(R.id.mode_toggle)
        modeWifiButton = findViewById(R.id.mode_wifi_button)
        modeUsbButton = findViewById(R.id.mode_usb_button)
        preflightRows = findViewById(R.id.preflight_rows)
        networkCard = findViewById(R.id.network_card)
        ssidValue = findViewById(R.id.ssid_value)
        passValue = findViewById(R.id.pass_value)
        proxyValue = findViewById(R.id.proxy_value)
        pcSetupCard = findViewById(R.id.pc_setup_card)
        step1Text = findViewById(R.id.step1_text)
        step2Text = findViewById(R.id.step2_text)
        usbSetupCard = findViewById(R.id.usb_setup_card)
        usbStep3Text = findViewById(R.id.usb_step3_text)
        usbStep4Text = findViewById(R.id.usb_step4_text)
        devicesList = findViewById(R.id.devices_list)
        devicesEmpty = findViewById(R.id.devices_empty)
        portInput = findViewById(R.id.port_input)
        autostartSwitch = findViewById(R.id.autostart_switch)
        updateCard = findViewById(R.id.update_card)
        updateInfoText = findViewById(R.id.update_info_text)
        updateStatusText = findViewById(R.id.update_status_text)
        updateProgress = findViewById(R.id.update_progress)
        updateDownloadButton = findViewById(R.id.update_download_button)
        versionText = findViewById(R.id.version_text)

        deviceAdapter = DeviceAdapter()
        devicesList.layoutManager = LinearLayoutManager(this)
        devicesList.adapter = deviceAdapter

        buildPreflightRows()

        modeToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            currentMode = if (checkedId == R.id.mode_usb_button) {
                TetherPrefs.MODE_USB
            } else {
                TetherPrefs.MODE_WIFI
            }
            prefs.shareMode = currentMode
            lastStatus?.let { render(it) }
        }

        toggleButton.setOnClickListener {
            if (serviceActive) stopTether() else onStartPressed()
        }

        findViewById<MaterialButton>(R.id.copy_ssid_button).setOnClickListener {
            copyToClipboard("Wi-Fi network", lastStatus?.ssid.orEmpty())
        }
        findViewById<MaterialButton>(R.id.copy_pass_button).setOnClickListener {
            copyToClipboard("Wi-Fi password", lastStatus?.pass.orEmpty())
        }
        findViewById<MaterialButton>(R.id.copy_proxy_button).setOnClickListener {
            copyToClipboard("Proxy address", lastStatus?.proxyAddress.orEmpty())
        }
        findViewById<MaterialButton>(R.id.copy_pc_pass_button).setOnClickListener {
            copyToClipboard("Wi-Fi password", lastStatus?.pass.orEmpty())
        }
        findViewById<MaterialButton>(R.id.copy_pc_proxy_button).setOnClickListener {
            copyToClipboard("Proxy address", lastStatus?.proxyAddress.orEmpty())
        }
        findViewById<MaterialButton>(R.id.copy_adb_button).setOnClickListener {
            copyToClipboard("adb command", adbReverseCommand())
        }
        findViewById<MaterialButton>(R.id.copy_usb_proxy_button).setOnClickListener {
            copyToClipboard("Proxy address", "127.0.0.1:${prefs.proxyPort}")
        }

        findViewById<MaterialButton>(R.id.save_port_button).setOnClickListener {
            val port = portInput.text.toString().toIntOrNull()
            if (port == null || port !in 1024..65535) {
                Toast.makeText(this, "Port must be 1024–65535", Toast.LENGTH_SHORT).show()
            } else {
                prefs.proxyPort = port
                Toast.makeText(this, "Port saved: $port (restart tether to apply)", Toast.LENGTH_SHORT).show()
                lastStatus?.let { render(it) }
            }
        }

        portInput.setText(prefs.proxyPort.toString())
        autostartSwitch.isChecked = prefs.autoStartOnBoot
        autostartSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.autoStartOnBoot = checked
        }

        findViewById<MaterialButton>(R.id.setup_button).setOnClickListener {
            startActivity(Intent(this, ColorOsSetupActivity::class.java))
        }
        findViewById<MaterialButton>(R.id.log_button).setOnClickListener {
            showLogSheet()
        }

        // In-app updates: show the installed version, and check once
        // when the app opens (silently — nothing shows when up to date).
        // The manual button below always reports the result.
        val (_, installedName) = AppUpdater.installedVersion(this)
        versionText.text = "Version $installedName"
        findViewById<MaterialButton>(R.id.check_updates_button).setOnClickListener {
            checkForUpdates(silent = false)
        }
        updateDownloadButton.setOnClickListener { onUpdateButtonPressed() }
        checkForUpdates(silent = true)

        // Reflect the saved mode in the toggle (fires the listener, which
        // renders once everything above is wired).
        modeToggle.check(
            if (currentMode == TetherPrefs.MODE_USB) R.id.mode_usb_button
            else R.id.mode_wifi_button
        )
        render(lastStatus!!)

        // First launch: ColorOS setup before anything else. ColorOS kills
        // background apps unless the user frees this one first — starting
        // tether before that is a waste of a session.
        if (!prefs.colorOsSetupDone) {
            startActivity(Intent(this, ColorOsSetupActivity::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        // The status broadcast is app-internal (sent with setPackage), so
        // register as NOT_EXPORTED on Android 13+; older versions use the
        // two-arg call.
        val filter = IntentFilter(TetherService.ACTION_STATUS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(statusReceiver, filter)
        }
        // The user may have just come back from a Settings page — refresh
        // the checklist so a fixed row turns green immediately.
        buildPreflightRows()
    }

    override fun onPause() {
        super.onPause()
        try { unregisterReceiver(statusReceiver) } catch (_: Exception) { }
    }

    // ---- start / stop ------------------------------------------------------

    private fun onStartPressed() {
        if (!hasPermissions()) {
            requestPermissions()
            return
        }
        val failed = Preflight.check(this).filter { !it.ok }
        if (failed.isNotEmpty()) {
            Toast.makeText(
                this,
                "Fix ${failed.first().title} first — tap its row below",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        startTether()
    }

    private fun startTether() {
        val intent = Intent(this, TetherService::class.java)
            .setAction(TetherService.ACTION_START)
            .putExtra(TetherService.EXTRA_MODE, currentMode)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun stopTether() {
        val intent = Intent(this, TetherService::class.java)
            .setAction(TetherService.ACTION_STOP)
        startService(intent)
    }

    // ---- rendering ---------------------------------------------------------

    private fun idleStatus(): StatusData = StatusData(
        state = TetherService.STATE_IDLE,
        reason = "",
        ssid = "",
        pass = "",
        goIp = "",
        proxyAddress = "",
        selfTest = "pending",
        selfTestDetail = "",
        clients = 0,
        bytes = 0L,
        deviceNames = emptyList(),
        deviceDetails = emptyList(),
        deviceBytes = longArrayOf(),
        mode = prefs.shareMode,
        log = "",
    )

    private fun render(status: StatusData) {
        serviceActive = status.state != TetherService.STATE_IDLE

        val dotColor = when (status.state) {
            TetherService.STATE_SHARING -> R.color.ok_green
            TetherService.STATE_STARTING,
            TetherService.STATE_NOT_READY -> R.color.warn_amber
            TetherService.STATE_FAILED -> R.color.fail_red
            else -> R.color.idle_grey
        }
        statusDot.imageTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, dotColor)
        )
        statusText.text = when (status.state) {
            TetherService.STATE_SHARING -> "SHARING"
            TetherService.STATE_STARTING -> "Starting…"
            TetherService.STATE_NOT_READY -> "Not ready"
            TetherService.STATE_FAILED -> "Failed"
            else -> "Stopped"
        }
        reasonText.text = when {
            status.state == TetherService.STATE_IDLE ->
                "Tap START SHARING to begin."
            status.state == TetherService.STATE_SHARING && currentMode == TetherPrefs.MODE_USB ->
                "Proxy is live over USB — follow the steps below on the PC."
            status.state == TetherService.STATE_SHARING ->
                "Network: ${status.ssid} — the PC joins this Wi-Fi, then sets the proxy below."
            status.reason.isNotEmpty() -> status.reason
            else -> ""
        }
        if (status.state == TetherService.STATE_IDLE) {
            selfTestText.visibility = View.GONE
        } else {
            selfTestText.visibility = View.VISIBLE
            selfTestText.text = when (status.selfTest) {
                "ok" -> "Proxy self-test: ${status.selfTestDetail}"
                "failed" -> "Proxy self-test: FAILED — ${status.selfTestDetail}"
                else -> "Proxy self-test: waiting…"
            }
        }
        dataText.text = "Data shared this session: ${formatBytes(status.bytes)}"
        toggleButton.text = if (serviceActive) "STOP SHARING" else "START SHARING"

        // Mode can't change mid-session.
        modeWifiButton.isEnabled = !serviceActive
        modeUsbButton.isEnabled = !serviceActive
        if (serviceActive) {
            // Only touch the toggle when it disagrees — check() on the
            // already-checked button would re-fire the listener.
            val wantId = if (currentMode == TetherPrefs.MODE_USB) {
                R.id.mode_usb_button
            } else {
                R.id.mode_wifi_button
            }
            if (modeToggle.checkedButtonId != wantId) modeToggle.check(wantId)
        }

        // Network card: Wi-Fi mode, once the service is running.
        networkCard.visibility =
            if (currentMode == TetherPrefs.MODE_WIFI && serviceActive) View.VISIBLE else View.GONE
        ssidValue.text = status.ssid.ifEmpty { "—" }
        passValue.text = status.pass.ifEmpty { "—" }
        proxyValue.text = status.proxyAddress.ifEmpty { "—" }

        // Setup cards follow the selected mode.
        pcSetupCard.visibility =
            if (currentMode == TetherPrefs.MODE_WIFI) View.VISIBLE else View.GONE
        usbSetupCard.visibility =
            if (currentMode == TetherPrefs.MODE_USB) View.VISIBLE else View.GONE
        step1Text.text = "1. On the PC, join the Wi-Fi network " +
            "“${status.ssid.ifEmpty { "…" }}” with password “${status.pass.ifEmpty { "…" }}”."
        step2Text.text = "2. Windows: Settings → Network & internet → Proxy → " +
            "Manual proxy setup ON. Address: ${status.goIp.ifEmpty { "…" }}, " +
            "port ${prefs.proxyPort}."
        usbStep3Text.text = "3. On the PC (adb installed), run: ${adbReverseCommand()}"
        usbStep4Text.text = "4. Set the PC proxy to 127.0.0.1:${prefs.proxyPort}"

        // Device list.
        val items = status.deviceNames.indices.map { i ->
            DeviceRow(
                name = status.deviceNames[i],
                detail = status.deviceDetails.getOrNull(i).orEmpty(),
                bytes = status.deviceBytes.getOrNull(i) ?: 0L,
            )
        }
        deviceAdapter.items = items
        devicesEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun adbReverseCommand(): String =
        "adb reverse tcp:${prefs.proxyPort} tcp:${prefs.proxyPort}"

    // ---- pre-flight checklist ----------------------------------------------

    private fun buildPreflightRows() {
        preflightRows.removeAllViews()
        for (check in Preflight.check(this)) {
            val row = layoutInflater.inflate(R.layout.item_check, preflightRows, false)
                as MaterialCardView
            val dot = row.findViewById<ImageView>(R.id.check_dot)
            val title = row.findViewById<TextView>(R.id.check_title)
            val hint = row.findViewById<TextView>(R.id.check_hint)
            val state = row.findViewById<TextView>(R.id.check_state)
            title.text = check.title
            hint.text = check.hint
            val color = if (check.ok) R.color.ok_green else R.color.warn_amber
            dot.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(this, color))
            state.text = if (check.ok) "OK" else "FIX"
            state.setTextColor(ContextCompat.getColor(this, color))
            row.setOnClickListener {
                if (check.settingsAction != null) {
                    startActivity(Intent(check.settingsAction))
                } else {
                    requestPermissions()
                }
            }
            preflightRows.addView(row)
        }
    }

    // ---- log bottom sheet ----------------------------------------------------

    private fun showLogSheet() {
        val dialog = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.bottom_sheet_log, null)
        view.findViewById<TextView>(R.id.log_sheet_text).text =
            lastLog.ifEmpty { "No events yet." }
        view.findViewById<MaterialButton>(R.id.log_close_button).setOnClickListener {
            dialog.dismiss()
        }
        dialog.setContentView(view)
        dialog.show()
    }

    // ---- in-app updates ----------------------------------------------------

    /**
     * Checks version.json. Silent (app open): only shows the update card
     * when a newer version exists — nothing at all when up to date or
     * when the check fails. Manual (button): always reports the result.
     */
    private fun checkForUpdates(silent: Boolean) {
        AppUpdater.checkForUpdate(this) { result ->
            when (result) {
                is AppUpdater.CheckResult.Available -> {
                    pendingUpdate = result
                    pendingApkFile = null
                    updateDownloading = false
                    showUpdateCard(result)
                    if (!silent) {
                        Toast.makeText(
                            this, "Update available: ${result.versionName}",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                is AppUpdater.CheckResult.UpToDate -> {
                    pendingUpdate = null
                    updateCard.visibility = View.GONE
                    if (!silent) {
                        Toast.makeText(
                            this,
                            "You're on the latest version (${result.versionName})",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                is AppUpdater.CheckResult.Failed -> {
                    if (!silent) {
                        Toast.makeText(
                            this,
                            "Couldn't check — ${result.reason}, try again",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    private fun showUpdateCard(update: AppUpdater.CheckResult.Available) {
        updateInfoText.text =
            "Version ${update.versionName}\n${update.notes}".trim()
        updateStatusText.visibility = View.GONE
        updateProgress.visibility = View.GONE
        updateDownloadButton.isEnabled = true
        updateDownloadButton.text = "Download & install"
        updateCard.visibility = View.VISIBLE
    }

    private fun onUpdateButtonPressed() {
        // Already downloaded? Install it straight away — no re-download
        // (this is the path after the user comes back from the
        // "allow installs" Settings page).
        val apk = pendingApkFile
        if (apk != null && apk.exists()) {
            startInstall(apk)
            return
        }
        val update = pendingUpdate ?: return
        if (updateDownloading) return
        updateDownloading = true
        updateDownloadButton.isEnabled = false
        updateDownloadButton.text = "Downloading…"
        updateProgress.visibility = View.VISIBLE
        updateProgress.isIndeterminate = true
        updateStatusText.visibility = View.VISIBLE
        updateStatusText.text = "Downloading update…"
        AppUpdater.downloadApk(
            this, update.apkUrl,
            onProgress = { downloaded, total ->
                if (total > 0) {
                    updateProgress.isIndeterminate = false
                    updateProgress.max = 100
                    updateProgress.progress =
                        ((downloaded * 100) / total).toInt().coerceIn(0, 100)
                    updateStatusText.text =
                        "Downloading… ${formatBytes(downloaded)} of ${formatBytes(total)}"
                } else {
                    updateStatusText.text =
                        "Downloading… ${formatBytes(downloaded)}"
                }
            },
            onDone = { result ->
                updateDownloading = false
                updateProgress.visibility = View.GONE
                when (result) {
                    is AppUpdater.DownloadResult.Done -> {
                        pendingApkFile = result.file
                        updateDownloadButton.isEnabled = true
                        updateDownloadButton.text = "Install update"
                        updateStatusText.text = "Downloaded — tap Install update."
                        startInstall(result.file)
                    }
                    is AppUpdater.DownloadResult.Failed -> {
                        updateDownloadButton.isEnabled = true
                        updateDownloadButton.text = "Download & install"
                        updateStatusText.text =
                            "Download failed — ${result.reason}. Try again."
                    }
                }
            },
        )
    }

    /**
     * Starts the system installer for [apkFile]. The first time, Android
     * requires the user to allow installs from Tether once — then this
     * explains why in one line and opens that exact Settings page.
     * Android still shows its own install confirmation afterwards.
     */
    private fun startInstall(apkFile: File) {
        if (AppUpdater.installApk(this, apkFile)) {
            updateStatusText.text =
                "Install started — Android will ask you to confirm on its own screen."
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Allow installs from Tether")
            .setMessage(
                "Android requires you to allow installs from Tether once, " +
                    "so updates can install from inside the app. After that, " +
                    "tap Install update again — Android will still ask you " +
                    "to confirm the install itself."
            )
            .setPositiveButton("Open settings") { _, _ ->
                AppUpdater.openUnknownSourcesSettings(this)
            }
            .setNegativeButton("Not now", null)
            .show()
    }

    // ---- helpers -----------------------------------------------------------

    private fun copyToClipboard(label: String, text: String) {
        if (text.isEmpty()) {
            Toast.makeText(this, "Nothing to copy yet — start sharing first", Toast.LENGTH_SHORT).show()
            return
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, "$label copied", Toast.LENGTH_SHORT).show()
    }

    // ---- permissions -------------------------------------------------------

    private fun hasPermissions(): Boolean =
        Preflight.requiredPermissions().all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }

    private fun requestPermissions() {
        ActivityCompat.requestPermissions(
            this, Preflight.requiredPermissions(), PERMISSION_REQUEST
        )
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PERMISSION_REQUEST) {
            if (hasPermissions()) {
                buildPreflightRows()
                onStartPressed()
            } else {
                MaterialAlertDialogBuilder(this)
                    .setTitle("Permissions needed")
                    .setMessage(
                        "Tether needs location + nearby-devices permission to create " +
                            "the Wi-Fi Direct network. Android requires it for Wi-Fi Direct — " +
                            "the app does not track your location."
                    )
                    .setPositiveButton("OK", null)
                    .show()
            }
        }
    }

    companion object {
        private const val PERMISSION_REQUEST = 1001
    }

    // ---- device list adapter -----------------------------------------------

    private class DeviceAdapter : RecyclerView.Adapter<DeviceAdapter.ViewHolder>() {
        var items: List<DeviceRow> = emptyList()
            set(value) {
                field = value
                notifyDataSetChanged()
            }

        class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val name: TextView = view.findViewById(R.id.device_name)
            val detail: TextView = view.findViewById(R.id.device_detail)
            val bytes: TextView = view.findViewById(R.id.device_bytes)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_device, parent, false)
            return ViewHolder(view)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val row = items[position]
            holder.name.text = row.name
            holder.detail.text = row.detail
            holder.bytes.text = formatBytes(row.bytes)
        }

        override fun getItemCount(): Int = items.size
    }
}
