package com.example.remotesupport

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private data class PermissionItem(
        val id: String,
        val label: String,
        val granted: Boolean,
        val isRuntime: Boolean
    )

    private lateinit var ipText: TextView
    private lateinit var statusText: TextView
    private lateinit var permissionsBadgeText: TextView
    private lateinit var permissionsListText: TextView
    private lateinit var restrictedHintText: TextView
    private lateinit var checkPermissionsBtn: Button
    private lateinit var appInfoBtn: Button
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

    private var awaitingSettingsReturn: Boolean = false
    private var activePermissionDialog: AlertDialog? = null

    private val launchRuntimePermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val micGranted = results[Manifest.permission.RECORD_AUDIO] == true
        val camGranted = results[Manifest.permission.CAMERA] == true
        if ((micGranted || camGranted) && NetworkHelper.isAlwaysOnFilesEnabled(this)) {
            ensureBackgroundServiceRunning()
        }
        renderState(MirroringService.state.value)
        showLaunchPermissionsDialogIfNeeded()
    }

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        Toast.makeText(
            this,
            if (granted) "Microphone access granted" else "Microphone permission denied",
            Toast.LENGTH_SHORT
        ).show()
        if (granted && NetworkHelper.isAlwaysOnFilesEnabled(this)) {
            ensureBackgroundServiceRunning()
        }
        renderState(MirroringService.state.value)
        if (awaitingSettingsReturn) {
            awaitingSettingsReturn = false
            showLaunchPermissionsDialogIfNeeded()
        }
    }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        Toast.makeText(
            this,
            if (granted) "Camera access granted" else "Camera permission denied",
            Toast.LENGTH_SHORT
        ).show()
        if (granted && NetworkHelper.isAlwaysOnFilesEnabled(this)) {
            ensureBackgroundServiceRunning()
        }
        renderState(MirroringService.state.value)
        if (awaitingSettingsReturn) {
            awaitingSettingsReturn = false
            showLaunchPermissionsDialogIfNeeded()
        }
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
        if (awaitingSettingsReturn) {
            awaitingSettingsReturn = false
            showLaunchPermissionsDialogIfNeeded()
        }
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
        if (awaitingSettingsReturn) {
            awaitingSettingsReturn = false
            renderState(MirroringService.state.value)
            showLaunchPermissionsDialogIfNeeded()
        } else {
            requestMediaProjection()
        }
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
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        val baseHorizontal = dp(16)
        val baseVertical = dp(16)

        val scroll = ScrollView(this).apply {
            clipToPadding = false
            setPadding(baseHorizontal, baseVertical, baseHorizontal, baseVertical)
        }
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars()
                    or WindowInsetsCompat.Type.displayCutout()
                    or WindowInsetsCompat.Type.ime()
            )
            view.setPadding(
                baseHorizontal + insets.left,
                baseVertical + insets.top,
                baseHorizontal + insets.right,
                baseVertical + insets.bottom
            )
            windowInsets
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val heroCard = buildHeroHeaderCard()
        val permissionsCard = buildPermissionsCard()

        ipText = TextView(this).apply {
            textSize = 14f
            setPadding(0, dp(12), 0, dp(16))
        }
        accessibilityStatusText = TextView(this).apply {
            textSize = 14f
            setPadding(0, 0, 0, dp(8))
        }

        accessibilityBtn = Button(this).apply {
            text = "Open Accessibility Settings (Touch & Auto-Resume)"
            setOnClickListener { openAccessibilitySettings() }
        }

        storageStatusText = TextView(this).apply {
            textSize = 14f
            setPadding(0, dp(12), 0, dp(6))
        }

        storageBtn = Button(this).apply {
            text = "Grant File Access Permission"
            setOnClickListener { requestStoragePermission() }
        }

        installPermissionStatusText = TextView(this).apply {
            textSize = 14f
            setPadding(0, dp(12), 0, dp(6))
        }

        installPermissionBtn = Button(this).apply {
            text = "Allow Install Unknown Apps (Remote APK)"
            setOnClickListener { requestInstallPermission() }
        }

        batteryStatusText = TextView(this).apply {
            textSize = 14f
            setPadding(0, dp(12), 0, dp(6))
        }

        batteryBtn = Button(this).apply {
            text = "Keep Alive in Background (Disable Battery Optimization)"
            setOnClickListener { requestBatteryExemption() }
        }

        micStatusText = TextView(this).apply {
            textSize = 14f
            setPadding(0, dp(12), 0, dp(6))
        }

        micBtn = Button(this).apply {
            text = "Grant Microphone Permission (Sound Capture)"
            setOnClickListener { micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) }
        }

        cameraStatusText = TextView(this).apply {
            textSize = 14f
            setPadding(0, dp(12), 0, dp(6))
        }

        cameraBtn = Button(this).apply {
            text = "Grant Camera Permission (Remote Camera)"
            setOnClickListener { cameraPermissionLauncher.launch(Manifest.permission.CAMERA) }
        }

        touchSwitch = MaterialSwitch(this).apply {
            text = "Allow Remote Touch Control"
            isChecked = MirroringService.state.value.remoteTouchEnabled
            setPadding(0, dp(12), 0, dp(6))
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
            setPadding(0, dp(6), 0, dp(6))
            setOnCheckedChangeListener { _, isChecked ->
                MirroringService.setRemoteFilesEnabled(isChecked)
            }
        }

        alwaysOnFilesSwitch = MaterialSwitch(this).apply {
            text = "Keep Files, Camera & Mic Alive Always (Auto-Start)"
            isChecked = NetworkHelper.isAlwaysOnFilesEnabled(this@MainActivity)
            setPadding(0, dp(6), 0, dp(6))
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
            setPadding(0, dp(6), 0, dp(6))
            setOnCheckedChangeListener { _, isChecked ->
                MirroringService.setRemoteAudioInEnabled(isChecked)
                val cur = MirroringService.state.value
                if (cur.isRunning || cur.isServiceAlive) {
                    startService(Intent(this@MainActivity, MirroringService::class.java).apply {
                        action = MirroringService.ACTION_REFRESH_MEDIA
                        putExtra(MirroringService.EXTRA_FROM_UI, true)
                    })
                }
            }
        }

        audioOutSwitch = MaterialSwitch(this).apply {
            text = "Allow Phone Speaker Output (Browser Mic -> Phone)"
            isChecked = MirroringService.state.value.remoteAudioOutEnabled
            setPadding(0, dp(6), 0, dp(6))
            setOnCheckedChangeListener { _, isChecked ->
                MirroringService.setRemoteAudioOutEnabled(isChecked)
                val cur = MirroringService.state.value
                if (cur.isRunning || cur.isServiceAlive) {
                    startService(Intent(this@MainActivity, MirroringService::class.java).apply {
                        action = MirroringService.ACTION_REFRESH_MEDIA
                        putExtra(MirroringService.EXTRA_FROM_UI, true)
                    })
                }
            }
        }

        cameraSwitch = MaterialSwitch(this).apply {
            text = "Allow Remote Camera Access (Front / Back)"
            isChecked = MirroringService.state.value.remoteCameraEnabled
            setPadding(0, dp(6), 0, dp(6))
            setOnCheckedChangeListener { _, isChecked ->
                MirroringService.setRemoteCameraEnabled(isChecked)
                val cur = MirroringService.state.value
                if (cur.isRunning || cur.isServiceAlive) {
                    startService(Intent(this@MainActivity, MirroringService::class.java).apply {
                        action = MirroringService.ACTION_REFRESH_MEDIA
                        putExtra(MirroringService.EXTRA_FROM_UI, true)
                    })
                }
            }
        }

        keepAwakeSwitch = MaterialSwitch(this).apply {
            text = "Prevent Auto-Lock (Keep Screen Awake)"
            isChecked = MirroringService.state.value.keepScreenAwake
            setPadding(0, dp(6), 0, dp(16))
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
            setPadding(0, dp(6), 0, dp(6))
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
            setPadding(0, dp(6), 0, dp(8))
        }

        val webhookRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(16))
        }

        val saveWebhookBtn = Button(this).apply {
            text = "Save Webhook"
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(8)
            }
            setOnClickListener { saveWebhookFromInput(showToast = true) }
        }

        val testWebhookBtn = Button(this).apply {
            text = "Test Discord"
            setOnClickListener { testDiscordWebhook() }
        }

        webhookRow.addView(saveWebhookBtn)
        webhookRow.addView(testWebhookBtn)

        startBtn = Button(this).apply {
            text = "Start Screen Share"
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

        root.addView(heroCard)
        root.addView(permissionsCard)
        root.addView(ipText)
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

        if (savedInstanceState == null) {
            runLaunchPermissionsCheck()
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun buildCardBackground(strokeColor: Int = Color.argb(38, 128, 152, 185)): GradientDrawable {
        val surfaceColor = MaterialColors.getColor(
            this,
            com.google.android.material.R.attr.colorSurfaceVariant,
            Color.argb(24, 59, 130, 246)
        )
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(16).toFloat()
            setColor(surfaceColor)
            setStroke(dp(1), strokeColor)
        }
    }

    private fun buildHeroHeaderCard(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = buildCardBackground()
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(12)
            }
        }

        val logoView = ImageView(this).apply {
            setImageResource(R.drawable.ic_app_logo)
            contentDescription = "Remote Support Logo"
            adjustViewBounds = true
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(56)).apply {
                marginEnd = dp(14)
            }
        }

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f
            )
        }

        val titleView = TextView(this).apply {
            text = "Remote Support"
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
        }

        val subtitleView = TextView(this).apply {
            text = "Screen, Camera, Two-Way Audio & Files • Android 8–16+"
            textSize = 12.5f
            alpha = 0.78f
            setPadding(0, dp(2), 0, dp(4))
        }

        statusText = TextView(this).apply {
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            text = "Status: Checking..."
        }

        textCol.addView(titleView)
        textCol.addView(subtitleView)
        textCol.addView(statusText)
        card.addView(logoView)
        card.addView(textCol)
        return card
    }

    private fun buildPermissionsCard(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = buildCardBackground()
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(8)
            }
        }

        permissionsBadgeText = TextView(this).apply {
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, dp(6))
        }

        permissionsListText = TextView(this).apply {
            textSize = 13f
            typeface = Typeface.MONOSPACE
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, 0, 0, dp(10))
        }

        checkPermissionsBtn = Button(this).apply {
            text = "Request Missing Permissions"
            setOnClickListener { runLaunchPermissionsCheck() }
        }

        appInfoBtn = Button(this).apply {
            text = "Open App Info (Permissions & Allow Restricted)"
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(4)
            }
            setOnClickListener { openAppDetailsSettings() }
        }

        restrictedHintText = TextView(this).apply {
            textSize = 12f
            alpha = 0.8f
            setPadding(0, dp(8), 0, 0)
            text = "Android 13–16+ sideloaded APKs: if Accessibility or settings appear locked/greyed out ('Restricted setting'), tap the locked toggle once -> tap Open App Info -> ⋮ menu -> Allow restricted settings."
        }

        card.addView(permissionsBadgeText)
        card.addView(permissionsListText)
        card.addView(checkPermissionsBtn)
        card.addView(appInfoBtn)
        card.addView(restrictedHintText)
        return card
    }

    private fun inspectPermissionItems(): List<PermissionItem> {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val notificationsGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        val micGranted = MediaStreamHelper.hasAudioPermission(this)
        val cameraGranted = MediaStreamHelper.hasCameraPermission(this)
        val filesGranted = FileManagerHelper.hasStoragePermission(this)
        val batteryUnrestricted = pm.isIgnoringBatteryOptimizations(packageName)
        val installGranted = packageManager.canRequestPackageInstalls()
        val accessibilityGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            UiAutomationService.canTakeScreenshot()
        } else {
            UiAutomationService.isServiceEnabled()
        }

        return listOf(
            PermissionItem("notifications", "Notifications", notificationsGranted, isRuntime = true),
            PermissionItem("mic", "Microphone", micGranted, isRuntime = true),
            PermissionItem("camera", "Camera", cameraGranted, isRuntime = true),
            PermissionItem("files", "All Files Access", filesGranted, isRuntime = Build.VERSION.SDK_INT < Build.VERSION_CODES.R),
            PermissionItem("battery", "Background Battery", batteryUnrestricted, isRuntime = false),
            PermissionItem("install", "Install Unknown Apps", installGranted, isRuntime = false),
            PermissionItem("accessibility", "Accessibility Control", accessibilityGranted, isRuntime = false)
        )
    }

    private fun missingRuntimePermissions(): List<String> {
        val missing = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            missing += Manifest.permission.POST_NOTIFICATIONS
        }
        if (!MediaStreamHelper.hasAudioPermission(this)) {
            missing += Manifest.permission.RECORD_AUDIO
        }
        if (!MediaStreamHelper.hasCameraPermission(this)) {
            missing += Manifest.permission.CAMERA
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R && !FileManagerHelper.hasStoragePermission(this)) {
            missing += Manifest.permission.READ_EXTERNAL_STORAGE
            missing += Manifest.permission.WRITE_EXTERNAL_STORAGE
        }
        return missing.distinct()
    }

    private fun runLaunchPermissionsCheck() {
        val missingRuntime = missingRuntimePermissions()
        refreshPermissionsCheckCard()
        if (missingRuntime.isNotEmpty()) {
            launchRuntimePermissionsLauncher.launch(missingRuntime.toTypedArray())
        } else {
            showLaunchPermissionsDialogIfNeeded()
        }
    }

    private fun refreshPermissionsCheckCard(): List<PermissionItem> {
        val items = inspectPermissionItems()
        val onCount = items.count { it.granted }
        val total = items.size
        val offCount = total - onCount

        permissionsBadgeText.text = if (offCount == 0) {
            "Permissions Check: $onCount / $total ON"
        } else {
            "Permissions Check: $onCount / $total ON • $offCount OFF"
        }
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val badgeColor = when {
            offCount == 0 && isNight -> Color.parseColor("#22C55E")
            offCount == 0 -> Color.parseColor("#15803D")
            isNight -> Color.parseColor("#F59E0B")
            else -> Color.parseColor("#B45309")
        }
        permissionsBadgeText.setTextColor(badgeColor)

        permissionsListText.text = items.joinToString("\n") { item ->
            val tag = if (item.granted) "[ON ]" else "[OFF]"
            "$tag ${item.label}"
        }

        checkPermissionsBtn.isEnabled = offCount > 0
        checkPermissionsBtn.text = if (offCount == 0) {
            "All Required Permissions ON"
        } else {
            "Grant $offCount OFF Permission(s)"
        }
        restrictedHintText.visibility = if (offCount > 0) View.VISIBLE else View.GONE
        return items
    }

    private fun showLaunchPermissionsDialogIfNeeded() {
        activePermissionDialog?.dismiss()
        activePermissionDialog = null

        val items = refreshPermissionsCheckCard()
        val nextMissing = items.firstOrNull { !it.granted } ?: return

        val summary = items.joinToString("\n") { item ->
            val stateLabel = if (item.granted) "ON" else "OFF"
            "• ${item.label}: $stateLabel"
        }

        val restrictedNote = if (!items.first { it.id == "accessibility" }.granted) {
            "\n\nTip: If Android 13–16+ locks Accessibility ('Restricted setting'), tap it once, then choose App Info -> ⋮ -> Allow restricted settings."
        } else {
            ""
        }

        activePermissionDialog = MaterialAlertDialogBuilder(this)
            .setTitle("Permissions Status Check")
            .setMessage(
                "$summary\n\nSome required permissions are OFF. Grant '${nextMissing.label}' to enable full remote access.$restrictedNote"
            )
            .setPositiveButton("Enable ${nextMissing.label}") { _, _ ->
                triggerPermissionRequest(nextMissing)
            }
            .setNeutralButton("Open App Info") { _, _ ->
                awaitingSettingsReturn = true
                openAppDetailsSettings()
            }
            .setNegativeButton("Later") { dialog, _ ->
                awaitingSettingsReturn = false
                dialog.dismiss()
            }
            .show()
    }

    private fun triggerPermissionRequest(item: PermissionItem) {
        when (item.id) {
            "notifications" -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    if (shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
                        awaitingSettingsReturn = true
                        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        awaitingSettingsReturn = true
                        openAppDetailsOrNotificationSettings()
                    }
                }
            }
            "mic" -> {
                awaitingSettingsReturn = true
                if (shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
                    micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                } else {
                    openAppDetailsSettings()
                }
            }
            "camera" -> {
                awaitingSettingsReturn = true
                if (shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
                    cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                } else {
                    openAppDetailsSettings()
                }
            }
            "files" -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    awaitingSettingsReturn = true
                    requestStoragePermission()
                } else {
                    awaitingSettingsReturn = true
                    storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                }
            }
            "battery" -> {
                awaitingSettingsReturn = true
                requestBatteryExemption()
            }
            "install" -> {
                awaitingSettingsReturn = true
                requestInstallPermission()
            }
            "accessibility" -> {
                awaitingSettingsReturn = true
                openAccessibilitySettings()
            }
        }
    }

    private fun appDetailsIntent(): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:$packageName")
        }

    private fun launchSettingsSafely(vararg intents: Intent, fallbackLabel: String): Boolean {
        for (intent in intents) {
            try {
                startActivity(intent)
                return true
            } catch (_: Exception) {
                // Try next fallback intent
            }
        }
        Toast.makeText(
            this,
            "Open Settings -> Apps -> Remote Support to enable $fallbackLabel",
            Toast.LENGTH_LONG
        ).show()
        return false
    }

    private fun openAccessibilitySettings() {
        launchSettingsSafely(
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
            appDetailsIntent(),
            Intent(Settings.ACTION_SETTINGS),
            fallbackLabel = "Accessibility"
        )
    }

    private fun openAppDetailsOrNotificationSettings() {
        val candidates = mutableListOf<Intent>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            candidates += Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            }
        }
        candidates += appDetailsIntent()
        candidates += Intent(Settings.ACTION_SETTINGS)
        launchSettingsSafely(*candidates.toTypedArray(), fallbackLabel = "Notifications")
    }

    private fun openAppDetailsSettings() {
        launchSettingsSafely(
            appDetailsIntent(),
            Intent(Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS),
            Intent(Settings.ACTION_SETTINGS),
            fallbackLabel = "Permissions"
        )
    }

    private fun ensureBackgroundServiceRunning() {
        try {
            ContextCompat.startForegroundService(
                this,
                Intent(this, MirroringService::class.java).apply {
                    action = MirroringService.ACTION_START_BACKGROUND
                    putExtra(MirroringService.EXTRA_FROM_UI, true)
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
        val launchedFromHome = intent.action == Intent.ACTION_MAIN &&
            intent.hasCategory(Intent.CATEGORY_LAUNCHER)
        if (launchedFromHome) {
            runLaunchPermissionsCheck()
        }
    }

    override fun onResume() {
        super.onResume()
        if (NetworkHelper.isAlwaysOnFilesEnabled(this)) {
            ensureBackgroundServiceRunning()
        }
        val state = MirroringService.state.value
        if (state.isRunning && state.isPaused && UiAutomationService.canTakeScreenshot()) {
            startService(Intent(this, MirroringService::class.java).apply {
                action = MirroringService.ACTION_REFRESH_TOUCH
            })
        }
        renderState(state)
        if (awaitingSettingsReturn) {
            awaitingSettingsReturn = false
            val items = refreshPermissionsCheckCard()
            if (items.all { it.granted }) {
                activePermissionDialog?.dismiss()
                Toast.makeText(this, "All required permissions are ON", Toast.LENGTH_SHORT).show()
            } else {
                showLaunchPermissionsDialogIfNeeded()
            }
        }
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
        refreshPermissionsCheckCard()

        val addresses = state.addresses.ifEmpty { NetworkHelper.getLocalIpv4Addresses() }
        val screenUrls = NetworkHelper.formatAddressUrls(addresses, MirroringService.SERVER_PORT)
        val fileUrls = NetworkHelper.formatAddressUrls(addresses, MirroringService.FILE_SERVER_PORT)
        val savedRelay = NetworkHelper.getSavedRelayUrl(this)
        val deviceId = NetworkHelper.getOrCreateDeviceId(this)
        val activeName = state.deviceName.ifEmpty { NetworkHelper.getSavedDeviceName(this) }
        ipText.text = "Device: $activeName\nCloud Relay (Anywhere):\nScreen: $savedRelay/?device=$deviceId\nFiles: $savedRelay/files?device=$deviceId\n\nDirect Wi-Fi / LAN:\nScreen (Port ${MirroringService.SERVER_PORT}):\n$screenUrls\n\nFiles (Port ${MirroringService.FILE_SERVER_PORT}):\n$fileUrls"

        accessibilityStatusText.text = when {
            UiAutomationService.canTakeScreenshot() ->
                "Touch & Auto-Resume on Unlock: ON"
            UiAutomationService.isServiceEnabled() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
                "Touch Control: ON (re-toggle Accessibility once for Auto-Resume)"
            UiAutomationService.isServiceEnabled() ->
                "Touch Control Service: ON"
            else ->
                "Touch Control Service: OFF (view-only until enabled)"
        }
        accessibilityBtn.isEnabled = !UiAutomationService.canTakeScreenshot()

        val hasStorage = FileManagerHelper.hasStoragePermission(this)
        storageStatusText.text = if (hasStorage) {
            "File Access Permission: ON"
        } else {
            "File Access Permission: OFF (required for Read/Write/Delete)"
        }
        storageBtn.isEnabled = !hasStorage

        val canInstallApks = packageManager.canRequestPackageInstalls()
        installPermissionStatusText.text = if (canInstallApks) {
            "App Install Permission: ON"
        } else {
            "App Install Permission: OFF (needed to install APKs remotely)"
        }
        installPermissionBtn.isEnabled = !canInstallApks

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val ignoringBattery = pm.isIgnoringBatteryOptimizations(packageName)
        batteryStatusText.text = if (ignoringBattery) {
            "Background Keep-Alive: ON (Unrestricted)"
        } else {
            "Background Keep-Alive: OFF (Battery Optimized)"
        }
        batteryBtn.isEnabled = !ignoringBattery

        val hasMic = MediaStreamHelper.hasAudioPermission(this)
        micStatusText.text = when {
            hasMic && state.hardwareMediaArmed -> "Microphone Permission: ON (Background Armed)"
            hasMic -> "Microphone Permission: ON (Open app / Start to arm)"
            else -> "Microphone Permission: OFF (required for Sound Capture)"
        }
        micBtn.isEnabled = !hasMic

        val hasCamera = MediaStreamHelper.hasCameraPermission(this)
        cameraStatusText.text = when {
            hasCamera && state.hardwareMediaArmed -> "Camera Permission: ON (Background Armed)"
            hasCamera -> "Camera Permission: ON (Open app / Start to arm)"
            else -> "Camera Permission: OFF (required for Camera Access)"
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
                statusText.text = if (state.hardwareMediaArmed) {
                    "Status: Files, Camera & Audio Online (Screen idle)"
                } else {
                    "Status: File Access & Relay Online (Camera/Mic idle)"
                }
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
            awaitingSettingsReturn = false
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
            launchSettingsSafely(
                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:$packageName")
                },
                Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
                appDetailsIntent(),
                Intent(Settings.ACTION_SETTINGS),
                fallbackLabel = "All Files Access"
            )
        } else {
            storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }

    private fun requestBatteryExemption() {
        launchSettingsSafely(
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            },
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            appDetailsIntent(),
            Intent(Settings.ACTION_SETTINGS),
            fallbackLabel = "Unrestricted Battery"
        )
    }

    private fun requestInstallPermission() {
        launchSettingsSafely(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                data = Uri.parse("package:$packageName")
            },
            Intent(Settings.ACTION_SECURITY_SETTINGS),
            appDetailsIntent(),
            Intent(Settings.ACTION_SETTINGS),
            fallbackLabel = "Install Unknown Apps"
        )
    }
}
