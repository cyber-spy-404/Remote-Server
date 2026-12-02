package com.example.remotesupport

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var ipText: TextView
    private lateinit var statusText: TextView
    private lateinit var accessibilityStatusText: TextView
    private lateinit var accessibilityBtn: Button
    private lateinit var storageStatusText: TextView
    private lateinit var storageBtn: Button
    private lateinit var installPermissionStatusText: TextView
    private lateinit var installPermissionBtn: Button
    private lateinit var batteryStatusText: TextView
    private lateinit var batteryBtn: Button
    private lateinit var micStatusText: TextView
    private lateinit var micBtn: Button
    private lateinit var cameraStatusText: TextView
    private lateinit var cameraBtn: Button
    private lateinit var deviceNameInput: EditText
    private lateinit var relayInput: EditText
    private lateinit var relayStatusText: TextView
    private lateinit var webhookInput: EditText
    private lateinit var webhookStatusText: TextView
    private lateinit var touchSwitch: MaterialSwitch
    private lateinit var filesSwitch: MaterialSwitch
    private lateinit var alwaysOnFilesSwitch: MaterialSwitch
    private lateinit var audioInSwitch: MaterialSwitch
    private lateinit var audioOutSwitch: MaterialSwitch
    private lateinit var cameraSwitch: MaterialSwitch
    private lateinit var keepAwakeSwitch: MaterialSwitch
    private lateinit var startBtn: Button
    private lateinit var stopBtn: Button

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        Toast.makeText(
            this,
            if (granted) "Microphone access granted" else "Microphone permission denied",
            Toast.LENGTH_SHORT
        ).show()
        renderState(MirroringService.state.value)
    }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        Toast.makeText(
            this,
            if (granted) "Camera access granted" else "Camera permission denied",
            Toast.LENGTH_SHORT
        ).show()
        renderState(MirroringService.state.value)
    }

    private val storagePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        Toast.makeText(
            this,
            if (granted) "Storage access granted" else "Storage permission denied",
            Toast.LENGTH_SHORT
        ).show()
        renderState(MirroringService.state.value)
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            Toast.makeText(
                this,
                "Notification permission is recommended for the Stop Mirroring control.",
                Toast.LENGTH_SHORT
            ).show()
        }
        requestMediaProjection()
    }

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            val intent = Intent(this, MirroringService::class.java).apply {
                action = MirroringService.ACTION_START
                putExtra(MirroringService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(MirroringService.EXTRA_RESULT_DATA, result.data)
            }
            ContextCompat.startForegroundService(this, intent)
        } else {
            Toast.makeText(this, "Screen capture permission denied.", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val scroll = ScrollView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(48, 64, 48, 48)
        }

        ipText = TextView(this).apply {
            textSize = 15f
            setPadding(0, 0, 0, 16)
        }
        statusText = TextView(this).apply {
            textSize = 14f
            setPadding(0, 0, 0, 24)
        }
        accessibilityStatusText = TextView(this).apply {
            textSize = 14f
            setPadding(0, 0, 0, 12)
        }

        accessibilityBtn = Button(this).apply {
            text = "Open Accessibility Settings (Touch & Auto-Resume)"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }

        storageStatusText = TextView(this).apply {
            textSize = 14f
            setPadding(0, 16, 0, 8)
        }

        storageBtn = Button(this).apply {
            text = "Grant File Access Permission"
            setOnClickListener { requestStoragePermission() }
        }

        installPermissionStatusText = TextView(this).apply {
            textSize = 14f
            setPadding(0, 16, 0, 8)
        }

        installPermissionBtn = Button(this).apply {
            text = "Allow Install Unknown Apps (Remote APK)"
            setOnClickListener { requestInstallPermission() }
        }

        batteryStatusText = TextView(this).apply {
            textSize = 14f
            setPadding(0, 16, 0, 8)
        }

        batteryBtn = Button(this).apply {
            text = "Keep Alive in Background (Disable Battery Optimization)"
            setOnClickListener { requestBatteryExemption() }
        }

        micStatusText = TextView(this).apply {
            textSize = 14f
            setPadding(0, 16, 0, 8)
        }

        micBtn = Button(this).apply {
            text = "Grant Microphone Permission (Sound Capture)"
            setOnClickListener { micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) }
        }

        cameraStatusText = TextView(this).apply {
            textSize = 14f
            setPadding(0, 16, 0, 8)
        }

        cameraBtn = Button(this).apply {
            text = "Grant Camera Permission (Remote Camera)"
            setOnClickListener { cameraPermissionLauncher.launch(Manifest.permission.CAMERA) }
        }

        touchSwitch = MaterialSwitch(this).apply {
            text = "Allow Remote Touch Control"
            isChecked = MirroringService.state.value.remoteTouchEnabled
            setPadding(0, 16, 0, 8)
            setOnCheckedChangeListener { _, isChecked ->
                MirroringService.setRemoteTouchEnabled(isChecked)
                if (MirroringService.state.value.isRunning) {
                    startService(Intent(this@MainActivity, MirroringService::class.java).apply {
                        action = MirroringService.ACTION_REFRESH_TOUCH
                    })
                }
            }
        }

        filesSwitch = MaterialSwitch(this).apply {
            text = "Allow Remote File Access (Port 8081 / Relay)"
            isChecked = MirroringService.state.value.remoteFilesEnabled
            setPadding(0, 8, 0, 8)
            setOnCheckedChangeListener { _, isChecked ->
                MirroringService.setRemoteFilesEnabled(isChecked)
            }
        }

        alwaysOnFilesSwitch = MaterialSwitch(this).apply {
            text = "Keep File Access & Relay Alive Always (Auto-Start)"
            isChecked = NetworkHelper.isAlwaysOnFilesEnabled(this@MainActivity)
            setPadding(0, 8, 0, 8)
            setOnCheckedChangeListener { _, isChecked ->
                NetworkHelper.setAlwaysOnFilesEnabled(this@MainActivity, isChecked)
                if (isChecked) {
                    ensureBackgroundServiceRunning()
                } else if (!MirroringService.state.value.isRunning) {
                    startService(Intent(this@MainActivity, MirroringService::class.java).apply {
                        action = MirroringService.ACTION_STOP
                    })
                }
            }
        }

        audioInSwitch = MaterialSwitch(this).apply {
            text = "Allow Phone Sound Input (Mic / Audio -> Browser)"
            isChecked = MirroringService.state.value.remoteAudioInEnabled
            setPadding(0, 8, 0, 8)
            setOnCheckedChangeListener { _, isChecked ->
                MirroringService.setRemoteAudioInEnabled(isChecked)
                val cur = MirroringService.state.value
                if (cur.isRunning || cur.isServiceAlive) {
                    startService(Intent(this@MainActivity, MirroringService::class.java).apply {
                        action = MirroringService.ACTION_REFRESH_MEDIA
                    })
                }
            }
        }

        audioOutSwitch = MaterialSwitch(this).apply {
            text = "Allow Phone Speaker Output (Browser Mic -> Phone)"
            isChecked = MirroringService.state.value.remoteAudioOutEnabled
            setPadding(0, 8, 0, 8)
            setOnCheckedChangeListener { _, isChecked ->
                MirroringService.setRemoteAudioOutEnabled(isChecked)
                val cur = MirroringService.state.value
                if (cur.isRunning || cur.isServiceAlive) {
                    startService(Intent(this@MainActivity, MirroringService::class.java).apply {
                        action = MirroringService.ACTION_REFRESH_MEDIA
                    })
                }
            }
        }

        cameraSwitch = MaterialSwitch(this).apply {
            text = "Allow Remote Camera Access (Front / Back)"
            isChecked = MirroringService.state.value.remoteCameraEnabled
            setPadding(0, 8, 0, 8)
            setOnCheckedChangeListener { _, isChecked ->
                MirroringService.setRemoteCameraEnabled(isChecked)
                val cur = MirroringService.state.value
                if (cur.isRunning || cur.isServiceAlive) {
                    startService(Intent(this@MainActivity, MirroringService::class.java).apply {
                        action = MirroringService.ACTION_REFRESH_MEDIA
                    })
                }
            }
        }

        keepAwakeSwitch = MaterialSwitch(this).apply {
            text = "Prevent Auto-Lock (Keep Screen Awake)"
            isChecked = MirroringService.state.value.keepScreenAwake
            setPadding(0, 8, 0, 24)
            setOnCheckedChangeListener { _, isChecked ->
                MirroringService.setKeepScreenAwake(isChecked)
                val cur = MirroringService.state.value
                if (cur.isRunning || cur.isServiceAlive) {
                    startService(Intent(this@MainActivity, MirroringService::class.java).apply {
                        action = MirroringService.ACTION_REFRESH_LOCKS
                    })
                }
            }
        }

        deviceNameInput = EditText(this).apply {
            hint = "Unique Device Name (e.g. Pixel-7-a3f9)"
            inputType = InputType.TYPE_CLASS_TEXT
            setText(NetworkHelper.getSavedDeviceName(this@MainActivity))
            setSingleLine(true)
        }

        val saveDeviceNameBtn = Button(this).apply {
            text = "Save Device Name"
            setOnClickListener {
                saveDeviceNameFromInput(showToast = true)
                val cur = MirroringService.state.value
                if (cur.isRunning || cur.isServiceAlive) {
                    startService(Intent(this@MainActivity, MirroringService::class.java).apply {
                        action = MirroringService.ACTION_REFRESH_RELAY
                    })
                }
            }
        }

        relayInput = EditText(this).apply {
            hint = "Relay URL (default: https://remote-support-relay.onrender.com)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(NetworkHelper.getSavedRelayUrl(this@MainActivity))
            setSingleLine(true)
        }

        relayStatusText = TextView(this).apply {
            textSize = 13f
            setPadding(0, 8, 0, 8)
        }

        val saveRelayBtn = Button(this).apply {
            text = "Save Relay URL"
            setOnClickListener {
                val cur = MirroringService.state.value
                if (saveRelayFromInput(showToast = true) && (cur.isRunning || cur.isServiceAlive)) {
                    startService(Intent(this@MainActivity, MirroringService::class.java).apply {
                        action = MirroringService.ACTION_REFRESH_RELAY
                    })
                }
            }
        }

        webhookInput = EditText(this).apply {
            hint = "Discord Webhook URL (https://discord.com/api/webhooks/...)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(NetworkHelper.getSavedWebhookUrl(this@MainActivity))
            setSingleLine(true)
        }

        webhookStatusText = TextView(this).apply {
            textSize = 13f
            setPadding(0, 8, 0, 12)
        }

        val webhookRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 4, 0, 24)
        }

        val saveWebhookBtn = Button(this).apply {
            text = "Save Webhook"
            setOnClickListener { saveWebhookFromInput(showToast = true) }
        }

        val testWebhookBtn = Button(this).apply {
            text = "Test Discord"
            setOnClickListener { testDiscordWebhook() }
        }

        webhookRow.addView(saveWebhookBtn)
        webhookRow.addView(testWebhookBtn)

        startBtn = Button(this).apply {
            text = "Start Remote Session"
            setOnClickListener { onStartClicked() }
        }

        stopBtn = Button(this).apply {
            text = "Stop Screen Share"
            setOnClickListener {
                startService(Intent(this@MainActivity, MirroringService::class.java).apply {
                    action = MirroringService.ACTION_STOP_MIRRORING
                })
            }
        }

        root.addView(ipText)
        root.addView(statusText)
        root.addView(accessibilityStatusText)
        root.addView(accessibilityBtn)
        root.addView(storageStatusText)
        root.addView(storageBtn)
        root.addView(installPermissionStatusText)
        root.addView(installPermissionBtn)
        root.addView(batteryStatusText)
        root.addView(batteryBtn)
        root.addView(micStatusText)
        root.addView(micBtn)
        root.addView(cameraStatusText)
        root.addView(cameraBtn)
        root.addView(touchSwitch)
        root.addView(filesSwitch)
        root.addView(alwaysOnFilesSwitch)
        root.addView(audioInSwitch)
        root.addView(audioOutSwitch)
        root.addView(cameraSwitch)
        root.addView(keepAwakeSwitch)
        root.addView(deviceNameInput)
        root.addView(saveDeviceNameBtn)
        root.addView(relayInput)
        root.addView(relayStatusText)
        root.addView(saveRelayBtn)
        root.addView(webhookInput)
        root.addView(webhookStatusText)
        root.addView(webhookRow)
        root.addView(startBtn)
        root.addView(stopBtn)
        scroll.addView(root)
        setContentView(scroll)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                MirroringService.state.collect { state -> renderState(state) }
            }
        }

        lifecycleScope.launch {
            val savedRelay = NetworkHelper.getSavedRelayUrl(this@MainActivity)
            if (savedRelay.isNotEmpty()) {
                NetworkHelper.warmUpRelay(savedRelay)
            }
        }

        if (NetworkHelper.isAlwaysOnFilesEnabled(this)) {
            ensureBackgroundServiceRunning()
        }

        handleResumeIntent(intent)
    }

    private fun ensureBackgroundServiceRunning() {
        try {
            ContextCompat.startForegroundService(
                this,
                Intent(this, MirroringService::class.java).apply {
                    action = MirroringService.ACTION_START_BACKGROUND
                }
            )
        } catch (_: Exception) {
            // Safe fallback if OS defers foreground start
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleResumeIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        val state = MirroringService.state.value
        if (state.isRunning && state.isPaused && UiAutomationService.canTakeScreenshot()) {
            startService(Intent(this, MirroringService::class.java).apply {
                action = MirroringService.ACTION_REFRESH_TOUCH
            })
        }
        renderState(state)
    }

    private fun handleResumeIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(MirroringService.EXTRA_RESUME_PROMPT, false) == true) {
            intent.removeExtra(MirroringService.EXTRA_RESUME_PROMPT)
            val state = MirroringService.state.value
            if (state.isRunning && (state.isPaused || state.captureMode == "Auto-Resume")) {
                requestMediaProjection()
            }
        }
    }

    private fun renderState(state: MirrorState) {
        val addresses = state.addresses.ifEmpty { NetworkHelper.getLocalIpv4Addresses() }
        val screenUrls = NetworkHelper.formatAddressUrls(addresses, MirroringService.SERVER_PORT)
        val fileUrls = NetworkHelper.formatAddressUrls(addresses, MirroringService.FILE_SERVER_PORT)
        val savedRelay = NetworkHelper.getSavedRelayUrl(this)
        val deviceId = NetworkHelper.getOrCreateDeviceId(this)
        val activeName = state.deviceName.ifEmpty { NetworkHelper.getSavedDeviceName(this) }
        ipText.text = "Device: $activeName\nCloud Relay (Anywhere):\nScreen: $savedRelay/?device=$deviceId\nFiles: $savedRelay/files?device=$deviceId\n\nDirect Wi-Fi / LAN:\nScreen (Port ${MirroringService.SERVER_PORT}):\n$screenUrls\n\nFiles (Port ${MirroringService.FILE_SERVER_PORT}):\n$fileUrls"

        accessibilityStatusText.text = when {
            UiAutomationService.canTakeScreenshot() ->
                "Touch & Auto-Resume on Unlock: Enabled"
            UiAutomationService.isServiceEnabled() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
                "Touch Control: Enabled (re-toggle Accessibility once to enable Auto-Resume on Unlock)"
            UiAutomationService.isServiceEnabled() ->
                "Touch Control Service: Enabled"
            else ->
                "Touch Control Service: Disabled (view-only until enabled)"
        }
        accessibilityBtn.isEnabled = !UiAutomationService.canTakeScreenshot()

        val hasStorage = FileManagerHelper.hasStoragePermission(this)
        storageStatusText.text = if (hasStorage) {
            "File Access Permission: Granted"
        } else {
            "File Access Permission: Not Granted (required for Read/Write/Delete)"
        }
        storageBtn.isEnabled = !hasStorage

        val canInstallApks = packageManager.canRequestPackageInstalls()
        installPermissionStatusText.text = if (canInstallApks) {
            "App Install Permission: Granted"
        } else {
            "App Install Permission: Not Granted (needed to install APKs remotely)"
        }
        installPermissionBtn.isEnabled = !canInstallApks

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val ignoringBattery = pm.isIgnoringBatteryOptimizations(packageName)
        batteryStatusText.text = if (ignoringBattery) {
            "Background Keep-Alive: Unrestricted"
        } else {
            "Background Keep-Alive: Battery Optimized (may sleep on lock)"
        }
        batteryBtn.isEnabled = !ignoringBattery

        val hasMic = MediaStreamHelper.hasAudioPermission(this)
        micStatusText.text = if (hasMic) {
            "Microphone Permission: Granted"
        } else {
            "Microphone Permission: Not Granted (required for Sound Capture)"
        }
        micBtn.isEnabled = !hasMic

        val hasCamera = MediaStreamHelper.hasCameraPermission(this)
        cameraStatusText.text = if (hasCamera) {
            "Camera Permission: Granted"
        } else {
            "Camera Permission: Not Granted (required for Camera Access)"
        }
        cameraBtn.isEnabled = !hasCamera

        if (touchSwitch.isChecked != state.remoteTouchEnabled) {
            touchSwitch.isChecked = state.remoteTouchEnabled
        }
        if (filesSwitch.isChecked != state.remoteFilesEnabled) {
            filesSwitch.isChecked = state.remoteFilesEnabled
        }
        if (alwaysOnFilesSwitch.isChecked != state.alwaysOnFiles) {
            alwaysOnFilesSwitch.isChecked = state.alwaysOnFiles
        }
        if (audioInSwitch.isChecked != state.remoteAudioInEnabled) {
            audioInSwitch.isChecked = state.remoteAudioInEnabled
        }
        if (audioOutSwitch.isChecked != state.remoteAudioOutEnabled) {
            audioOutSwitch.isChecked = state.remoteAudioOutEnabled
        }
        if (cameraSwitch.isChecked != state.remoteCameraEnabled) {
            cameraSwitch.isChecked = state.remoteCameraEnabled
        }
        if (keepAwakeSwitch.isChecked != state.keepScreenAwake) {
            keepAwakeSwitch.isChecked = state.keepScreenAwake
        }

        if (state.isRunning && !state.isPaused && state.keepScreenAwake) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        relayStatusText.text = when {
            state.relayStatus != null -> state.relayStatus
            savedRelay.isNotEmpty() -> "Relay configured: $savedRelay"
            else -> "Relay not set (paste PC relay URL for 4G/5G / internet)"
        }

        if (state.webhookStatus != null) {
            webhookStatusText.text = state.webhookStatus
        } else if (NetworkHelper.getSavedWebhookUrl(this).isNotEmpty()) {
            webhookStatusText.text = "Discord webhook configured (notifies on IP change)"
        } else {
            webhookStatusText.text = "Discord webhook not set (optional)"
        }

        when {
            state.isRunning && state.isPaused -> {
                statusText.text = "Status: Screen Paused (Phone locked • Files Alive)"
                startBtn.text = "Resume Mirroring"
                startBtn.isEnabled = true
                stopBtn.isEnabled = true
            }
            state.isRunning && state.captureMode == "Auto-Resume" -> {
                statusText.text = "Status: Active (Auto-Resumed • ${state.viewerCount} local viewer(s))"
                startBtn.text = "Switch to High-FPS Mode"
                startBtn.isEnabled = true
                stopBtn.isEnabled = true
            }
            state.isRunning -> {
                statusText.text = "Status: Screen & Files Active (${state.viewerCount} local viewer(s))"
                startBtn.text = "Start Screen Share"
                startBtn.isEnabled = false
                stopBtn.isEnabled = true
            }
            state.isServiceAlive -> {
                statusText.text = "Status: File Access & Relay Online (Screen idle)"
                startBtn.text = "Start Screen Share"
                startBtn.isEnabled = true
                stopBtn.isEnabled = false
            }
            else -> {
                statusText.text = state.lastError?.let { "Error: $it" } ?: "Status: Idle"
                startBtn.text = "Start Screen Share"
                startBtn.isEnabled = true
                stopBtn.isEnabled = false
            }
        }
    }

    private fun saveDeviceNameFromInput(showToast: Boolean): String {
        val raw = deviceNameInput.text.toString()
        val saved = NetworkHelper.saveDeviceName(this, raw)
        deviceNameInput.setText(saved)
        if (showToast) {
            Toast.makeText(this, "Device name saved: $saved", Toast.LENGTH_SHORT).show()
        }
        return saved
    }

    private fun saveRelayFromInput(showToast: Boolean): Boolean {
        val raw = relayInput.text.toString().trim()
        if (raw.isEmpty()) {
            val defaultUrl = NetworkHelper.getDefaultRelayUrl()
            NetworkHelper.saveRelayUrl(this, defaultUrl)
            relayInput.setText(defaultUrl)
            relayStatusText.text = "Relay reset to default ($defaultUrl)"
            if (showToast) Toast.makeText(this, "Default Relay URL restored", Toast.LENGTH_SHORT).show()
            return true
        }
        val normalized = NetworkHelper.normalizeRelayWebSocketUrl(raw)
        if (normalized == null) {
            relayStatusText.text = "Invalid Relay URL"
            if (showToast) {
                Toast.makeText(
                    this,
                    "Enter a valid Relay URL (e.g. https://remote-support-relay.onrender.com)",
                    Toast.LENGTH_LONG
                ).show()
            }
            return false
        }
        val cleaned = raw.trimEnd('/')
        NetworkHelper.saveRelayUrl(this, cleaned)
        relayStatusText.text = "Relay saved ($normalized)"
        if (showToast) Toast.makeText(this, "Relay URL saved", Toast.LENGTH_SHORT).show()
        return true
    }

    private fun saveWebhookFromInput(showToast: Boolean): Boolean {
        val url = webhookInput.text.toString().trim()
        if (url.isEmpty()) {
            NetworkHelper.saveWebhookUrl(this, "")
            webhookStatusText.text = "Discord webhook cleared"
            if (showToast) Toast.makeText(this, "Webhook cleared", Toast.LENGTH_SHORT).show()
            return true
        }
        if (!NetworkHelper.isValidDiscordWebhook(url)) {
            webhookStatusText.text = "Invalid Discord webhook URL"
            if (showToast) {
                Toast.makeText(
                    this,
                    "Enter a valid https://discord.com/api/webhooks/... URL",
                    Toast.LENGTH_LONG
                ).show()
            }
            return false
        }
        NetworkHelper.saveWebhookUrl(this, url)
        webhookStatusText.text = "Discord webhook saved"
        if (showToast) Toast.makeText(this, "Discord webhook saved", Toast.LENGTH_SHORT).show()
        return true
    }

    private fun testDiscordWebhook() {
        if (!saveWebhookFromInput(showToast = false)) {
            Toast.makeText(
                this,
                "Enter a valid Discord webhook URL first",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val url = NetworkHelper.getSavedWebhookUrl(this)
        if (url.isEmpty()) {
            Toast.makeText(this, "Enter a Discord webhook URL first", Toast.LENGTH_SHORT).show()
            return
        }
        val addresses = NetworkHelper.getLocalIpv4Addresses()
        val message = buildString {
            append("Remote Support test notification\n")
            append("Screen Port: ").append(MirroringService.SERVER_PORT)
            append(" | Files Port: ").append(MirroringService.FILE_SERVER_PORT).append('\n')
            append(NetworkHelper.formatAddressUrls(addresses, MirroringService.SERVER_PORT))
        }
        webhookStatusText.text = "Sending test message..."
        lifecycleScope.launch {
            val result = NetworkHelper.sendDiscordMessage(url, message)
            webhookStatusText.text = result.fold(
                onSuccess = { "Discord test message sent" },
                onFailure = { "Discord error: ${it.message}" }
            )
        }
    }

    private fun onStartClicked() {
        val state = MirroringService.state.value
        if (state.isRunning && (state.isPaused || state.captureMode == "Auto-Resume")) {
            requestMediaProjection()
            return
        }
        saveDeviceNameFromInput(showToast = false)
        val typedRelay = relayInput.text.toString().trim()
        if (typedRelay.isNotEmpty() && !saveRelayFromInput(showToast = true)) {
            return
        }
        val typedWebhook = webhookInput.text.toString().trim()
        if (typedWebhook.isNotEmpty() && !saveWebhookFromInput(showToast = true)) {
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            requestMediaProjection()
        }
    }

    private fun requestMediaProjection() {
        val projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjectionLauncher.launch(projectionManager.createScreenCaptureIntent())
    }

    private fun requestStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }

    private fun requestBatteryExemption() {
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun requestInstallPermission() {
        try {
            val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS))
        }
    }
}
