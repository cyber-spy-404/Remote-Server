package com.example.remotesupport

import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondFile
import io.ktor.server.response.respondText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min

data class MirrorState(
    val isServiceAlive: Boolean = false,
    val isRunning: Boolean = false,
    val isPaused: Boolean = false,
    val captureMode: String = "Idle",
    val deviceName: String = "",
    val alwaysOnFiles: Boolean = true,
    val hardwareMediaArmed: Boolean = false,
    val viewerCount: Int = 0,
    val remoteTouchEnabled: Boolean = true,
    val remoteFilesEnabled: Boolean = true,
    val remoteAudioInEnabled: Boolean = true,
    val remoteAudioOutEnabled: Boolean = true,
    val remoteCameraEnabled: Boolean = true,
    val keepScreenAwake: Boolean = true,
    val addresses: List<String> = emptyList(),
    val relayStatus: String? = null,
    val webhookStatus: String? = null,
    val lastError: String? = null
)

class MirroringService : Service() {

    companion object {
        const val ACTION_START_BACKGROUND = "com.example.remotesupport.ACTION_START_BACKGROUND"
        const val ACTION_START = "com.example.remotesupport.ACTION_START"
        const val ACTION_STOP_MIRRORING = "com.example.remotesupport.ACTION_STOP_MIRRORING"
        const val ACTION_STOP = "com.example.remotesupport.ACTION_STOP"
        const val ACTION_REFRESH_LOCKS = "com.example.remotesupport.ACTION_REFRESH_LOCKS"
        const val ACTION_REFRESH_RELAY = "com.example.remotesupport.ACTION_REFRESH_RELAY"
        const val ACTION_REFRESH_TOUCH = "com.example.remotesupport.ACTION_REFRESH_TOUCH"
        const val ACTION_REFRESH_MEDIA = "com.example.remotesupport.ACTION_REFRESH_MEDIA"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_RESUME_PROMPT = "extra_resume_prompt"
        const val EXTRA_FROM_UI = "extra_from_ui"
        const val SERVER_PORT = 8080
        const val FILE_SERVER_PORT = 8081

        private const val CHANNEL_ID = "remote_support_channel"
        private const val NOTIFICATION_ID = 1001
        private const val TARGET_FRAME_INTERVAL_MS = 83L // ~12 FPS
        private const val ACCESSIBILITY_FRAME_INTERVAL_MS = 380L // Safe above 333ms Android throttle
        private const val JPEG_QUALITY = 50

        private val _state = MutableStateFlow(MirrorState())
        val state: StateFlow<MirrorState> = _state.asStateFlow()

        fun setRemoteTouchEnabled(enabled: Boolean) {
            _state.value = _state.value.copy(remoteTouchEnabled = enabled)
        }

        fun setRemoteFilesEnabled(enabled: Boolean) {
            _state.value = _state.value.copy(remoteFilesEnabled = enabled)
        }

        fun setRemoteAudioInEnabled(enabled: Boolean) {
            _state.value = _state.value.copy(remoteAudioInEnabled = enabled)
        }

        fun setRemoteAudioOutEnabled(enabled: Boolean) {
            _state.value = _state.value.copy(remoteAudioOutEnabled = enabled)
        }

        fun setRemoteCameraEnabled(enabled: Boolean) {
            _state.value = _state.value.copy(remoteCameraEnabled = enabled)
        }

        fun setKeepScreenAwake(enabled: Boolean) {
            _state.value = _state.value.copy(keepScreenAwake = enabled)
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val authenticatedSessions = CopyOnWriteArraySet<DefaultWebSocketServerSession>()
    private val frameChannel = Channel<ByteArray>(Channel.CONFLATED)
    private val mediaChannel = Channel<ByteArray>(32)

    private val mediaHelper: MediaStreamHelper by lazy {
        MediaStreamHelper(
            context = applicationContext,
            hasViewers = { hasActiveViewers() },
            sendBinaryPacket = { packet -> mediaChannel.trySend(packet) },
            sendStatus = { msg -> broadcastStatusText(msg) }
        )
    }

    private var mediaProjection: MediaProjection? = null
    private var activeProjectionCallback: MediaProjection.Callback? = null
    private var activeCallbackProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var ktorServer: ApplicationEngine? = null
    private var fileServer: ApplicationEngine? = null
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallbackRegistered: Boolean = false
    private var screenReceiverRegistered: Boolean = false
    private var ipNotifyJob: Job? = null
    private var relayReconnectJob: Job? = null
    private var accessibilityCaptureJob: Job? = null
    private var screenWatchdogJob: Job? = null
    private var pendingUnlockCheckRunnable: Runnable? = null
    private var lastReportedIps: Set<String> = emptySet()
    private var wakeLock: PowerManager.WakeLock? = null
    private var screenWakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val relayClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .pingInterval(15, TimeUnit.SECONDS)
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .build()
    }

    @Volatile
    private var relaySocket: WebSocket? = null

    @Volatile
    private var relayConnected: Boolean = false

    @Volatile
    private var relayHasViewers: Boolean = false

    @Volatile
    private var forceNextFrame: Boolean = false

    @Volatile
    private var lastCapturedFrameTimeMs: Long = 0L

    @Volatile
    private var relayReconnectAttempt: Int = 0

    @Volatile
    private var holdsCameraFgs: Boolean = false

    @Volatile
    private var holdsMicFgs: Boolean = false

    @Volatile
    private var hasAutoPromptedForUnlock: Boolean = false

    @Volatile
    private var pendingPlaybackAudioOnProjection: Boolean = false

    @Volatile
    private var screenWidth: Int = 1080

    @Volatile
    private var screenHeight: Int = 1920

    @Volatile
    private var lastFrameTimestampMs: Long = 0L

    @Volatile
    private var latestJpegBytes: ByteArray? = null

    @Volatile
    private var isStopping: Boolean = false

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (isStopping || !_state.value.isRunning) return
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    pendingUnlockCheckRunnable?.let { mainHandler.removeCallbacks(it) }
                    pendingUnlockCheckRunnable = null
                    hasAutoPromptedForUnlock = false
                    stopAccessibilityCapture()
                    screenWatchdogJob?.cancel()
                    pauseCapture(teardownProjection = false)
                }
                Intent.ACTION_USER_PRESENT -> {
                    pendingUnlockCheckRunnable?.let { mainHandler.removeCallbacks(it) }
                    pendingUnlockCheckRunnable = null
                    handleScreenUnlocked()
                }
                Intent.ACTION_SCREEN_ON -> {
                    pendingUnlockCheckRunnable?.let { mainHandler.removeCallbacks(it) }
                    val checkRunnable = Runnable {
                        pendingUnlockCheckRunnable = null
                        if (!isDeviceLocked()) {
                            handleScreenUnlocked()
                        }
                    }
                    pendingUnlockCheckRunnable = checkRunnable
                    mainHandler.postDelayed(checkRunnable, 350L)
                }
            }
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            relayReconnectAttempt = 0
            scheduleIpCheck("Network connected")
            if (!relayConnected && isServiceOrSessionActive()) {
                scheduleRelayReconnect(delayMs = 500L)
            }
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            scheduleIpCheck("IP updated")
        }

        override fun onLost(network: Network) {
            scheduleIpCheck("Network switched")
        }
    }

    override fun onCreate() {
        super.onCreate()
        serviceScope.launch {
            for (jpegBytes in frameChannel) {
                dispatchBinaryPacket(jpegBytes)
            }
        }
        serviceScope.launch {
            for (packet in mediaChannel) {
                dispatchBinaryPacket(packet)
            }
        }
    }

    private suspend fun dispatchBinaryPacket(packet: ByteArray) {
        for (session in authenticatedSessions) {
            try {
                session.send(Frame.Binary(true, packet))
            } catch (_: Exception) {
                authenticatedSessions.remove(session)
                updateViewerCount()
            }
        }
        val activeRelay = relaySocket
        if (activeRelay != null && relayConnected && activeRelay.queueSize() < 1_500_000L) {
            activeRelay.send(ByteString.of(*packet))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun isServiceOrSessionActive(): Boolean =
        _state.value.isServiceAlive || _state.value.isRunning

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val alwaysOn = NetworkHelper.isAlwaysOnFilesEnabled(this)
        val stickyMode = if (alwaysOn) START_STICKY else START_NOT_STICKY

        when (intent?.action) {
            null -> {
                // System restarted sticky service after memory trim or process restart
                if (alwaysOn) {
                    startBackgroundService(fromUi = false)
                } else {
                    stopSelf()
                }
                return stickyMode
            }
            ACTION_START_BACKGROUND -> {
                val fromUi = intent.getBooleanExtra(EXTRA_FROM_UI, false)
                startBackgroundService(fromUi = fromUi)
                return stickyMode
            }
            ACTION_STOP_MIRRORING -> {
                stopScreenShareOnly()
                return if (NetworkHelper.isAlwaysOnFilesEnabled(this)) START_STICKY else START_NOT_STICKY
            }
            ACTION_STOP -> {
                stopMirroring()
                return START_NOT_STICKY
            }
            ACTION_REFRESH_LOCKS -> {
                val current = _state.value
                if (current.isRunning || current.isServiceAlive) {
                    acquireKeepAliveLocks(screenAwake = current.isRunning && !current.isPaused && current.keepScreenAwake)
                }
                return stickyMode
            }
            ACTION_REFRESH_RELAY -> {
                if (!isStopping && isServiceOrSessionActive()) {
                    disconnectRelay()
                    connectRelayIfConfigured()
                }
                return stickyMode
            }
            ACTION_REFRESH_TOUCH -> {
                val current = _state.value
                if (current.isRunning && current.isPaused && !isDeviceLocked() && mediaProjection == null && UiAutomationService.canTakeScreenshot()) {
                    startAccessibilityCapture()
                } else if (current.isRunning && !current.isPaused) {
                    val touchActive = current.remoteTouchEnabled && UiAutomationService.isServiceEnabled()
                    broadcastStatusText(if (touchActive) "TOUCH_ON" else "TOUCH_OFF")
                }
                return stickyMode
            }
            ACTION_REFRESH_MEDIA -> {
                val fromUi = intent.getBooleanExtra(EXTRA_FROM_UI, false)
                val current = _state.value
                if (!current.remoteAudioInEnabled) {
                    mediaHelper.stopAudioCapture()
                }
                if (!current.remoteAudioOutEnabled) {
                    mediaHelper.stopSpeakerPlayback()
                }
                if (!current.remoteCameraEnabled) {
                    mediaHelper.stopCamera()
                }
                if (isServiceOrSessionActive()) {
                    val notif = when {
                        current.isRunning && current.isPaused -> buildPausedNotification(unlocked = !isDeviceLocked())
                        current.isRunning -> buildNotification(autoResumed = current.captureMode == "Auto-Resume")
                        else -> buildBackgroundNotification()
                    }
                    applyForegroundWithSafeTypes(
                        notification = notif,
                        includeProjection = mediaProjection != null,
                        canAcquireNewMediaTypes = fromUi
                    )
                }
                return stickyMode
            }
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    if (!isServiceOrSessionActive()) stopSelf()
                    return stickyMode
                }
                if (_state.value.isRunning) {
                    resumeCapture(resultCode, resultData)
                } else {
                    startMirroring(resultCode, resultData)
                }
                return stickyMode
            }
        }
        return stickyMode
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (NetworkHelper.isAlwaysOnFilesEnabled(this) && !isStopping) {
            try {
                ContextCompat.startForegroundService(
                    applicationContext,
                    Intent(applicationContext, MirroringService::class.java).apply {
                        action = ACTION_START_BACKGROUND
                    }
                )
            } catch (_: Exception) {
                // Keep existing foreground state alive via START_STICKY
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val projection = mediaProjection ?: return
        val (newWidth, newHeight, _) = getDisplayMetrics()
        if (newWidth != screenWidth || newHeight != screenHeight) {
            updateOrRecreateVirtualDisplay(projection)
        }
    }

    private fun isDeviceLocked(): Boolean {
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        return km?.isKeyguardLocked == true
    }

    private fun hasActiveViewers(): Boolean =
        authenticatedSessions.isNotEmpty() || (relayConnected && relayHasViewers)

    private fun attachProjectionCallback(projection: MediaProjection) {
        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                if (!isStopping && mediaProjection === projection) {
                    pauseCaptureOnSystemStop()
                }
            }
        }
        activeProjectionCallback = callback
        activeCallbackProjection = projection
        projection.registerCallback(callback, mainHandler)
    }

    private fun startBackgroundService(fromUi: Boolean = false) {
        isStopping = false
        createNotificationChannel()
        applyForegroundWithSafeTypes(
            notification = buildBackgroundNotification(),
            includeProjection = mediaProjection != null,
            canAcquireNewMediaTypes = fromUi
        )
        ensureCoreInfrastructure()
        val cur = _state.value
        if (!cur.isRunning) {
            _state.value = cur.copy(
                isServiceAlive = true,
                alwaysOnFiles = NetworkHelper.isAlwaysOnFilesEnabled(this),
                captureMode = "Files, Camera & Mic Ready",
                lastError = null
            )
            broadcastStatusText("SCREEN_IDLE")
        }
        scheduleIpCheck("Background Service Active", delayMs = 0L)
    }

    @Synchronized
    private fun ensureCoreInfrastructure() {
        acquireKeepAliveLocks(
            screenAwake = _state.value.isRunning && !_state.value.isPaused && _state.value.keepScreenAwake
        )
        registerScreenStateReceiver()
        registerNetworkMonitor()

        if (ktorServer == null || fileServer == null) {
            val htmlContent = assets.open("index.html").bufferedReader().use { it.readText() }
            val filesHtmlContent = assets.open("files.html").bufferedReader().use { it.readText() }
            if (ktorServer == null) {
                startKtorServerAsync(htmlContent, filesHtmlContent)
            }
            if (fileServer == null) {
                startFileServerAsync(filesHtmlContent)
            }
        }

        val ips = NetworkHelper.getLocalIpv4Addresses()
        _state.value = _state.value.copy(
            isServiceAlive = true,
            alwaysOnFiles = NetworkHelper.isAlwaysOnFilesEnabled(this),
            addresses = ips
        )

        if (!relayConnected && relayReconnectJob?.isActive != true) {
            connectRelayIfConfigured()
        }
    }

    private fun startMirroring(resultCode: Int, resultData: Intent) {
        if (_state.value.isRunning) return
        isStopping = false
        latestJpegBytes = null
        hasAutoPromptedForUnlock = false
        stopAccessibilityCapture()
        screenWatchdogJob?.cancel()

        createNotificationChannel()
        startProjectionForeground(includeHardwareMedia = true)

        val projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = projectionManager.getMediaProjection(resultCode, resultData)
        if (projection == null) {
            _state.value = _state.value.copy(lastError = "Failed to acquire MediaProjection.")
            if (!NetworkHelper.isAlwaysOnFilesEnabled(this)) {
                stopMirroring()
            } else {
                startBackgroundService(fromUi = true)
            }
            return
        }

        mediaProjection = projection
        attachProjectionCallback(projection)

        val wasRelayAlreadyConnected = relayConnected
        _state.value = _state.value.copy(
            isServiceAlive = true,
            isRunning = true,
            isPaused = false,
            captureMode = "MediaProjection",
            alwaysOnFiles = NetworkHelper.isAlwaysOnFilesEnabled(this),
            lastError = null
        )
        ensureCoreInfrastructure()
        lastReportedIps = emptySet()

        if (!startScreenCapture(projection)) {
            if (UiAutomationService.canTakeScreenshot()) {
                startAccessibilityCapture()
            } else {
                pauseCaptureOnSystemStop()
            }
        } else {
            if (wasRelayAlreadyConnected) {
                broadcastStatusText("CAPTURE_RESUMED")
                val touchActive = _state.value.remoteTouchEnabled && UiAutomationService.isServiceEnabled()
                broadcastStatusText(if (touchActive) "TOUCH_ON" else "TOUCH_OFF")
            }
            if (pendingPlaybackAudioOnProjection) {
                pendingPlaybackAudioOnProjection = false
                serviceScope.launch {
                    mediaHelper.startAudioCapture("playback", projection, _state.value.remoteAudioInEnabled)
                }
            }
        }

        scheduleIpCheck("Screen Session Started", delayMs = 0L)
    }

    private fun stopScreenShareOnly() {
        if (!NetworkHelper.isAlwaysOnFilesEnabled(this)) {
            stopMirroring()
            return
        }
        pendingUnlockCheckRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingUnlockCheckRunnable = null
        stopAccessibilityCapture()
        screenWatchdogJob?.cancel()
        screenWatchdogJob = null
        if (mediaHelper.activeAudioInMode == "playback") {
            mediaHelper.stopAudioCapture()
        }
        teardownCaptureOnly()
        latestJpegBytes = null
        hasAutoPromptedForUnlock = false
        acquireKeepAliveLocks(screenAwake = false)

        applyForegroundWithSafeTypes(
            notification = buildBackgroundNotification(),
            includeProjection = false,
            canAcquireNewMediaTypes = false
        )

        _state.value = _state.value.copy(
            isServiceAlive = true,
            isRunning = false,
            isPaused = false,
            captureMode = "Files, Camera & Mic Ready",
            alwaysOnFiles = true,
            lastError = null
        )
        broadcastStatusText("SCREEN_IDLE")
    }

    private fun resumeCapture(resultCode: Int, resultData: Intent) {
        stopAccessibilityCapture()
        screenWatchdogJob?.cancel()
        teardownCaptureOnly()
        startProjectionForeground()

        val projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = projectionManager.getMediaProjection(resultCode, resultData)
        if (projection == null) {
            _state.value = _state.value.copy(lastError = "Failed to resume MediaProjection.")
            if (!isDeviceLocked() && UiAutomationService.canTakeScreenshot()) {
                startAccessibilityCapture()
            }
            return
        }

        hasAutoPromptedForUnlock = false
        mediaProjection = projection
        attachProjectionCallback(projection)

        acquireKeepAliveLocks(screenAwake = _state.value.keepScreenAwake)
        forceNextFrame = true
        _state.value = _state.value.copy(
            isPaused = false,
            captureMode = "MediaProjection",
            lastError = null
        )

        if (!startScreenCapture(projection)) {
            if (!isDeviceLocked() && UiAutomationService.canTakeScreenshot()) {
                startAccessibilityCapture()
            } else {
                pauseCaptureOnSystemStop()
            }
            return
        }

        broadcastStatusText("CAPTURE_RESUMED")
        val touchActive = _state.value.remoteTouchEnabled && UiAutomationService.isServiceEnabled()
        broadcastStatusText(if (touchActive) "TOUCH_ON" else "TOUCH_OFF")
        if (pendingPlaybackAudioOnProjection) {
            pendingPlaybackAudioOnProjection = false
            serviceScope.launch {
                mediaHelper.startAudioCapture("playback", projection, _state.value.remoteAudioInEnabled)
            }
        }
    }

    private fun pauseCaptureOnSystemStop() {
        val current = _state.value
        if (!current.isRunning || isStopping) return
        stopAccessibilityCapture()
        screenWatchdogJob?.cancel()
        teardownCaptureOnly()
        pauseCapture(teardownProjection = false)
    }

    private fun pauseCapture(teardownProjection: Boolean) {
        val current = _state.value
        if (!current.isRunning || isStopping) return
        val wasPaused = current.isPaused
        if (teardownProjection) {
            teardownCaptureOnly()
        }
        if (mediaProjection == null && mediaHelper.activeAudioInMode == "playback") {
            mediaHelper.stopAudioCapture()
        }
        acquireKeepAliveLocks(screenAwake = false)

        applyForegroundWithSafeTypes(
            notification = buildPausedNotification(unlocked = !isDeviceLocked()),
            includeProjection = mediaProjection != null,
            canAcquireNewMediaTypes = false
        )

        _state.value = _state.value.copy(isPaused = true, captureMode = "Paused")
        if (!wasPaused) {
            broadcastStatusText("CAPTURE_PAUSED")
        }
    }

    private fun handleScreenUnlocked() {
        val current = _state.value
        if (isStopping || !current.isRunning || isDeviceLocked()) return

        val projection = mediaProjection
        if (projection != null) {
            hasAutoPromptedForUnlock = false
            resumeActiveProjectionAfterUnlock(projection)
            return
        }

        if (UiAutomationService.canTakeScreenshot()) {
            hasAutoPromptedForUnlock = false
            startAccessibilityCapture()
            return
        }

        if (current.isPaused) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.notify(NOTIFICATION_ID, buildPausedNotification(unlocked = true))
            if (UiAutomationService.isServiceEnabled() && !hasAutoPromptedForUnlock) {
                hasAutoPromptedForUnlock = true
                UiAutomationService.launchActivityFromAccessibility(
                    Intent(this, MainActivity::class.java).apply {
                        putExtra(EXTRA_RESUME_PROMPT, true)
                        addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    }
                )
            }
        }
    }

    private fun resumeActiveProjectionAfterUnlock(projection: MediaProjection) {
        val unlockedAt = System.currentTimeMillis()
        acquireKeepAliveLocks(screenAwake = _state.value.keepScreenAwake)
        forceNextFrame = true

        if (!updateOrRecreateVirtualDisplay(projection)) {
            teardownCaptureOnly()
            if (UiAutomationService.canTakeScreenshot()) {
                startAccessibilityCapture()
            } else {
                pauseCaptureOnSystemStop()
            }
            return
        }

        startProjectionForeground(includeHardwareMedia = false)
        _state.value = _state.value.copy(
            isPaused = false,
            captureMode = "MediaProjection",
            lastError = null
        )
        broadcastStatusText("CAPTURE_RESUMED")
        val touchActive = _state.value.remoteTouchEnabled && UiAutomationService.isServiceEnabled()
        broadcastStatusText(if (touchActive) "TOUCH_ON" else "TOUCH_OFF")

        screenWatchdogJob?.cancel()
        screenWatchdogJob = serviceScope.launch {
            delay(1500L)
            if (!isStopping && _state.value.isRunning && !_state.value.isPaused && mediaProjection === projection) {
                if (lastCapturedFrameTimeMs < unlockedAt && !isDeviceLocked()) {
                    mainHandler.post {
                        if (!isStopping && _state.value.isRunning && mediaProjection === projection) {
                            teardownCaptureOnly()
                            if (UiAutomationService.canTakeScreenshot()) {
                                startAccessibilityCapture()
                            } else {
                                pauseCaptureOnSystemStop()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun startAccessibilityCapture() {
        val current = _state.value
        if (isStopping || !current.isRunning || isDeviceLocked()) return
        if (accessibilityCaptureJob?.isActive == true) return
        if (!UiAutomationService.canTakeScreenshot()) return

        teardownCaptureOnly()
        acquireKeepAliveLocks(screenAwake = current.keepScreenAwake)

        applyForegroundWithSafeTypes(
            notification = buildNotification(autoResumed = true),
            includeProjection = false,
            canAcquireNewMediaTypes = false
        )

        _state.value = _state.value.copy(
            isPaused = false,
            captureMode = "Auto-Resume",
            lastError = null
        )
        broadcastStatusText("CAPTURE_RESUMED")
        val touchActive = _state.value.remoteTouchEnabled && UiAutomationService.isServiceEnabled()
        broadcastStatusText(if (touchActive) "TOUCH_ON" else "TOUCH_OFF")

        forceNextFrame = true
        accessibilityCaptureJob = serviceScope.launch {
            var needInitialFrame = true
            while (!isStopping && _state.value.isRunning && !_state.value.isPaused && mediaProjection == null) {
                if (isDeviceLocked()) {
                    mainHandler.post { pauseCapture(teardownProjection = false) }
                    break
                }
                if (!UiAutomationService.canTakeScreenshot()) {
                    mainHandler.post { pauseCapture(teardownProjection = false) }
                    break
                }
                if (!needInitialFrame && !forceNextFrame && !hasActiveViewers()) {
                    delay(400L)
                    continue
                }

                val (fullW, fullH, _) = getDisplayMetrics()
                screenWidth = fullW
                screenHeight = fullH
                val targetW = max(2, (fullW / 2) and -2)
                val targetH = max(2, (fullH / 2) and -2)

                val outcome = CompletableDeferred<Int>()
                val finished = AtomicBoolean(false)
                UiAutomationService.captureScreenBitmap(
                    targetWidth = targetW,
                    targetHeight = targetH,
                    onSuccess = { bitmap ->
                        try {
                            val baos = ByteArrayOutputStream()
                            bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, baos)
                            val jpegBytes = baos.toByteArray()
                            latestJpegBytes = jpegBytes
                            val now = System.currentTimeMillis()
                            lastFrameTimestampMs = now
                            lastCapturedFrameTimeMs = now
                            forceNextFrame = false
                            needInitialFrame = false
                            if (hasActiveViewers()) {
                                frameChannel.trySend(jpegBytes)
                            }
                        } finally {
                            bitmap.recycle()
                            if (finished.compareAndSet(false, true)) outcome.complete(0)
                        }
                    },
                    onFailure = { code ->
                        if (finished.compareAndSet(false, true)) outcome.complete(code)
                    }
                )

                val code = withTimeoutOrNull(2000L) { outcome.await() } ?: -2
                if (code == 2 /* ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS */) {
                    mainHandler.post { pauseCapture(teardownProjection = false) }
                    break
                }
                val pauseMs = when (code) {
                    0 -> ACCESSIBILITY_FRAME_INTERVAL_MS
                    3 /* ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT */ -> 500L
                    6 /* ERROR_TAKE_SCREENSHOT_SECURE_WINDOW */ -> 600L
                    else -> 500L
                }
                delay(pauseMs)
            }
        }
    }

    private fun stopAccessibilityCapture() {
        accessibilityCaptureJob?.cancel()
        accessibilityCaptureJob = null
    }

    private fun startProjectionForeground(includeHardwareMedia: Boolean = true) {
        applyForegroundWithSafeTypes(
            notification = buildNotification(autoResumed = false),
            includeProjection = true,
            canAcquireNewMediaTypes = includeHardwareMedia
        )
    }

    private fun applyForegroundWithSafeTypes(
        notification: Notification,
        includeProjection: Boolean,
        canAcquireNewMediaTypes: Boolean
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, 0)
            return
        }
        val cur = _state.value
        val wantCam = cur.remoteCameraEnabled && MediaStreamHelper.hasCameraPermission(this)
        val wantMic = cur.remoteAudioInEnabled && MediaStreamHelper.hasAudioPermission(this)
        val allowCam = wantCam && (canAcquireNewMediaTypes || holdsCameraFgs)
        val allowMic = wantMic && (canAcquireNewMediaTypes || holdsMicFgs)

        // Use SPECIAL_USE on API 34+ (Android 14-16+) so the always-on relay/file carrier is not
        // constrained by Android 15/16's 6-hour per 24h dataSync FGS cap.
        val baseType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        }

        var mask = baseType
        if (includeProjection) {
            mask = mask or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        }
        if (allowCam) {
            mask = mask or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        }
        if (allowMic) {
            mask = mask or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }

        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, mask)
            holdsCameraFgs = allowCam
            holdsMicFgs = allowMic
        } catch (_: Exception) {
            var fallbackMask = baseType
            if (includeProjection) {
                fallbackMask = fallbackMask or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
            try {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fallbackMask)
                holdsCameraFgs = false
                holdsMicFgs = false
            } catch (_: Exception) {
                holdsCameraFgs = false
                holdsMicFgs = false
                if (!isServiceOrSessionActive()) {
                    stopSelf()
                }
                return
            }
        }
        _state.value = _state.value.copy(hardwareMediaArmed = holdsCameraFgs || holdsMicFgs)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        super.onTimeout(startId, fgsType)
        stopSelf(startId)
    }

    private fun teardownCaptureOnly() {
        virtualDisplay?.release()
        virtualDisplay = null

        imageReader?.setOnImageAvailableListener(null, null)
        imageReader?.close()
        imageReader = null

        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null

        val cb = activeProjectionCallback
        val cbProj = activeCallbackProjection
        activeProjectionCallback = null
        activeCallbackProjection = null
        try {
            if (cb != null && cbProj != null) {
                cbProj.unregisterCallback(cb)
            }
        } catch (_: Exception) {
            // Already unregistered
        }

        val oldProjection = mediaProjection
        mediaProjection = null
        try {
            oldProjection?.stop()
        } catch (_: Exception) {
            // Already stopped by system
        }
    }

    private fun startScreenCapture(projection: MediaProjection): Boolean {
        if (captureThread == null || captureHandler == null) {
            val thread = HandlerThread("ScreenCaptureThread").apply { start() }
            captureThread = thread
            captureHandler = Handler(thread.looper)
        }
        return updateOrRecreateVirtualDisplay(projection)
    }

    @Synchronized
    private fun updateOrRecreateVirtualDisplay(projection: MediaProjection): Boolean {
        if (captureThread == null || captureHandler == null) {
            val thread = HandlerThread("ScreenCaptureThread").apply { start() }
            captureThread = thread
            captureHandler = Handler(thread.looper)
        }
        val handler = captureHandler ?: return false
        val (fullWidth, fullHeight, densityDpi) = getDisplayMetrics()
        screenWidth = fullWidth
        screenHeight = fullHeight

        val width = max(2, (fullWidth / 2) and -2)
        val height = max(2, (fullHeight / 2) and -2)

        val previousReader = imageReader
        val newReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        newReader.setOnImageAvailableListener({ r ->
            val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val now = System.currentTimeMillis()
                val mustCapture = forceNextFrame || latestJpegBytes == null
                if (!mustCapture) {
                    if (now - lastFrameTimestampMs < TARGET_FRAME_INTERVAL_MS) {
                        return@setOnImageAvailableListener
                    }
                    if (!hasActiveViewers()) {
                        return@setOnImageAvailableListener
                    }
                }
                forceNextFrame = false
                lastFrameTimestampMs = now
                lastCapturedFrameTimeMs = now

                val plane = image.planes[0]
                val buffer = plane.buffer.apply { rewind() }
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowBytes = width * pixelStride

                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                if (rowStride == rowBytes) {
                    bitmap.copyPixelsFromBuffer(buffer)
                } else {
                    val tightBytes = ByteArray(rowBytes * height)
                    val rowScratch = ByteArray(rowStride)
                    for (row in 0 until height) {
                        val available = buffer.remaining()
                        if (available <= 0) break
                        val toRead = if (row == height - 1) min(rowBytes, available) else min(rowStride, available)
                        buffer.get(rowScratch, 0, toRead)
                        val copyLen = min(rowBytes, toRead)
                        System.arraycopy(rowScratch, 0, tightBytes, row * rowBytes, copyLen)
                    }
                    bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(tightBytes))
                }

                val baos = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, baos)
                bitmap.recycle()

                val jpegBytes = baos.toByteArray()
                latestJpegBytes = jpegBytes
                if (hasActiveViewers()) {
                    frameChannel.trySend(jpegBytes)
                }
            } finally {
                image.close()
            }
        }, handler)

        return try {
            val existingVd = virtualDisplay
            if (existingVd != null) {
                existingVd.resize(width, height, densityDpi)
                existingVd.setSurface(newReader.surface)
            } else {
                virtualDisplay = projection.createVirtualDisplay(
                    "RemoteSupportMirror",
                    width,
                    height,
                    densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    newReader.surface,
                    null,
                    handler
                )
            }
            imageReader = newReader
            previousReader?.setOnImageAvailableListener(null, null)
            previousReader?.close()
            true
        } catch (_: Exception) {
            newReader.setOnImageAvailableListener(null, null)
            newReader.close()
            false
        }
    }

    private fun startKtorServerAsync(htmlContent: String, filesHtmlContent: String) {
        serviceScope.launch {
            try {
                val server = embeddedServer(CIO, port = SERVER_PORT, host = "0.0.0.0") {
                    install(WebSockets) {
                        pingPeriod = Duration.ofSeconds(15)
                        timeout = Duration.ofSeconds(45)
                        maxFrameSize = Long.MAX_VALUE
                        masking = false
                    }
                    routing {
                        get("/") {
                            call.respondText(htmlContent, ContentType.Text.Html)
                        }

                        registerFileRoutes(filesHtmlContent, exposeAtRoot = false)

                        webSocket("/stream") {
                            authenticatedSessions.add(this)
                            updateViewerCount()
                            forceNextFrame = true
                            try {
                                send(Frame.Text("AUTH_OK"))
                                val cur = _state.value
                                when {
                                    !cur.isRunning -> send(Frame.Text("SCREEN_IDLE"))
                                    cur.isPaused -> send(Frame.Text("CAPTURE_PAUSED"))
                                    else -> sendTouchStatus(this)
                                }
                                send(Frame.Text("AUDIO_IN:${mediaHelper.activeAudioInMode.uppercase()}"))
                                send(
                                    Frame.Text(
                                        if (mediaHelper.activeCameraMode == "off") {
                                            "CAMERA_OFF"
                                        } else {
                                            "CAMERA_ON:${mediaHelper.activeCameraMode}"
                                        }
                                    )
                                )
                                latestJpegBytes?.let { send(Frame.Binary(true, it)) }

                                for (frame in incoming) {
                                    when (frame) {
                                        is Frame.Binary -> {
                                            val data = frame.data
                                            if (data.size > 2 && data[0] == MediaStreamHelper.TAG_AUDIO_TO_PHONE) {
                                                mediaHelper.playIncomingSpeakerPcm(
                                                    data,
                                                    _state.value.remoteAudioOutEnabled
                                                )
                                            }
                                        }
                                        is Frame.Text -> {
                                            val text = frame.readText().trim()
                                            when {
                                                text == "HELLO" -> Unit
                                                text == "PING" -> send(Frame.Text("PONG"))
                                                text.startsWith("{") -> handleControlMessage(text)
                                            }
                                        }
                                        else -> Unit
                                    }
                                }
                            } finally {
                                authenticatedSessions.remove(this)
                                updateViewerCount()
                            }
                        }
                    }
                }
                ktorServer = server
                server.start(wait = false)
            } catch (e: Exception) {
                _state.value = _state.value.copy(lastError = "Server failed on port $SERVER_PORT: ${e.message}")
                stopMirroring()
            }
        }
    }

    private fun startFileServerAsync(filesHtmlContent: String) {
        serviceScope.launch {
            try {
                val server = embeddedServer(CIO, port = FILE_SERVER_PORT, host = "0.0.0.0") {
                    routing {
                        registerFileRoutes(filesHtmlContent, exposeAtRoot = true)
                    }
                }
                fileServer = server
                server.start(wait = false)
            } catch (e: Exception) {
                _state.value = _state.value.copy(
                    lastError = "File server failed on port $FILE_SERVER_PORT: ${e.message}"
                )
            }
        }
    }

    private fun Routing.registerFileRoutes(filesHtmlContent: String, exposeAtRoot: Boolean) {
        if (exposeAtRoot) {
            get("/") {
                call.respondText(filesHtmlContent, ContentType.Text.Html)
            }
        }

        get("/files") {
            call.respondText(filesHtmlContent, ContentType.Text.Html)
        }

        get("/api/devices") {
            val deviceId = NetworkHelper.getOrCreateDeviceId(this@MirroringService)
            val deviceName = _state.value.deviceName.ifEmpty {
                NetworkHelper.getSavedDeviceName(this@MirroringService)
            }
            val current = _state.value
            val touchActive = current.remoteTouchEnabled && UiAutomationService.isServiceEnabled()
            val entry = JSONObject()
                .put("id", deviceId)
                .put("name", deviceName)
                .put("paused", current.isPaused)
                .put("touch", touchActive)
            val arr = org.json.JSONArray().put(entry)
            val body = JSONObject()
                .put("ok", true)
                .put("singleDevice", true)
                .put("devices", arr)
                .toString()
            call.respondText(body, ContentType.Application.Json, HttpStatusCode.OK)
        }

        post("/api/auth") {
            if (authorizeFileCall(call)) {
                call.respondText("{\"ok\":true}", ContentType.Application.Json, HttpStatusCode.OK)
            }
        }

        get("/api/list") {
            if (!authorizeFileCall(call)) return@get
            val res = FileManagerHelper.list(call.request.queryParameters["path"])
            respondFileOp(call, res)
        }

        get("/api/search") {
            if (!authorizeFileCall(call)) return@get
            val res = FileManagerHelper.search(
                call.request.queryParameters["path"],
                call.request.queryParameters["q"]
            )
            respondFileOp(call, res)
        }

        get("/api/read") {
            if (!authorizeFileCall(call)) return@get
            val res = FileManagerHelper.read(call.request.queryParameters["path"], forRelay = false)
            if (res.file != null && res.statusCode == 200) {
                val safeName = (res.fileName ?: "file").replace("\"", "_")
                call.response.header(
                    HttpHeaders.ContentDisposition,
                    ContentDisposition.Attachment.withParameter(
                        ContentDisposition.Parameters.FileName,
                        safeName
                    ).toString()
                )
                call.respondFile(res.file)
            } else {
                respondFileOp(call, res)
            }
        }

        post("/api/write") {
            if (!authorizeFileCall(call)) return@post
            val bytes = call.receive<ByteArray>()
            val res = FileManagerHelper.write(call.request.queryParameters["path"], bytes)
            respondFileOp(call, res)
        }

        post("/api/mkdir") {
            if (!authorizeFileCall(call)) return@post
            val res = FileManagerHelper.mkdir(call.request.queryParameters["path"])
            respondFileOp(call, res)
        }

        post("/api/rename") {
            if (!authorizeFileCall(call)) return@post
            val body = call.receiveText()
            val obj = try {
                JSONObject(body)
            } catch (_: Exception) {
                call.respondText(
                    "{\"ok\":false,\"error\":\"Invalid JSON\"}",
                    ContentType.Application.Json,
                    HttpStatusCode.BadRequest
                )
                return@post
            }
            val res = FileManagerHelper.rename(obj.optString("from"), obj.optString("to"))
            respondFileOp(call, res)
        }

        delete("/api/delete") {
            if (!authorizeFileCall(call)) return@delete
            val res = FileManagerHelper.delete(call.request.queryParameters["path"])
            respondFileOp(call, res)
        }

        post("/api/install") {
            if (!authorizeFileCall(call)) return@post
            val res = FileManagerHelper.installApk(
                this@MirroringService.applicationContext,
                call.request.queryParameters["path"]
            )
            respondFileOp(call, res)
        }
    }

    private suspend fun authorizeFileCall(call: ApplicationCall): Boolean {
        if (!_state.value.remoteFilesEnabled) {
            call.respondText(
                "{\"ok\":false,\"error\":\"Remote file access is disabled on phone\"}",
                ContentType.Application.Json,
                HttpStatusCode.Forbidden
            )
            return false
        }
        return true
    }

    private suspend fun respondFileOp(call: ApplicationCall, res: FileOpResult) {
        val status = HttpStatusCode.fromValue(res.statusCode)
        call.respondText(
            res.jsonBody ?: "{\"ok\":false,\"error\":\"Unexpected empty response\"}",
            ContentType.Application.Json,
            status
        )
    }

    private suspend fun sendTouchStatus(session: DefaultWebSocketServerSession) {
        val touchActive = _state.value.remoteTouchEnabled && UiAutomationService.isServiceEnabled()
        session.send(Frame.Text(if (touchActive) "TOUCH_ON" else "TOUCH_OFF"))
    }

    private fun broadcastStatusText(message: String) {
        serviceScope.launch {
            for (session in authenticatedSessions) {
                try {
                    session.send(Frame.Text(message))
                } catch (_: Exception) {
                    authenticatedSessions.remove(session)
                    updateViewerCount()
                }
            }
            val activeRelay = relaySocket
            if (activeRelay != null && relayConnected) {
                activeRelay.send(message)
            }
        }
    }

    private fun handleControlMessage(rawJson: String) {
        val current = _state.value
        try {
            val obj = JSONObject(rawJson)
            when (obj.optString("type")) {
                "camera" -> {
                    val mode = obj.optString("mode", "off")
                    serviceScope.launch {
                        mediaHelper.startCamera(mode, current.remoteCameraEnabled)
                    }
                    return
                }
                "audio_in" -> {
                    val mode = obj.optString("mode", "off").lowercase().trim()
                    if (mode != "playback") {
                        pendingPlaybackAudioOnProjection = false
                        serviceScope.launch {
                            mediaHelper.startAudioCapture(mode, mediaProjection, current.remoteAudioInEnabled)
                        }
                        return
                    }
                    val activeProj = mediaProjection
                    if (activeProj != null) {
                        pendingPlaybackAudioOnProjection = false
                        serviceScope.launch {
                            mediaHelper.startAudioCapture("playback", activeProj, current.remoteAudioInEnabled)
                        }
                        return
                    }
                    if (!current.remoteAudioInEnabled ||
                        !MediaStreamHelper.hasAudioPermission(this) ||
                        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                    ) {
                        serviceScope.launch {
                            mediaHelper.startAudioCapture("playback", null, current.remoteAudioInEnabled)
                        }
                        return
                    }
                    pendingPlaybackAudioOnProjection = true
                    val launched = UiAutomationService.launchActivityFromAccessibility(
                        Intent(this, MainActivity::class.java).apply {
                            putExtra(EXTRA_RESUME_PROMPT, true)
                            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        }
                    )
                    broadcastStatusText(
                        if (launched) {
                            "AUDIO_ERR:Accept 'Start Screen Share' on phone to enable Device Audio (or select Phone Mic)"
                        } else {
                            "AUDIO_ERR:Tap 'Start Screen Share' in phone app for Device Audio (or select Phone Mic)"
                        }
                    )
                    return
                }
            }

            if (current.isPaused || !current.remoteTouchEnabled || !UiAutomationService.isServiceEnabled()) {
                return
            }
            when (obj.optString("type")) {
                "tap" -> {
                    val nx = obj.optDouble("x", -1.0).toFloat()
                    val ny = obj.optDouble("y", -1.0).toFloat()
                    if (nx in 0f..1f && ny in 0f..1f) {
                        UiAutomationService.performTap(nx * screenWidth, ny * screenHeight)
                    }
                }
                "swipe" -> {
                    val nx1 = obj.optDouble("x1", 0.0).toFloat().coerceIn(0f, 1f)
                    val ny1 = obj.optDouble("y1", 0.0).toFloat().coerceIn(0f, 1f)
                    val nx2 = obj.optDouble("x2", 0.0).toFloat().coerceIn(0f, 1f)
                    val ny2 = obj.optDouble("y2", 0.0).toFloat().coerceIn(0f, 1f)
                    val duration = obj.optLong("durationMs", 300L).coerceIn(50L, 1500L)
                    UiAutomationService.performSwipe(
                        nx1 * screenWidth,
                        ny1 * screenHeight,
                        nx2 * screenWidth,
                        ny2 * screenHeight,
                        duration
                    )
                }
                "global" -> {
                    val actionId = when (obj.optString("action")) {
                        "back" -> AccessibilityService.GLOBAL_ACTION_BACK
                        "home" -> AccessibilityService.GLOBAL_ACTION_HOME
                        "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
                        else -> return
                    }
                    UiAutomationService.triggerGlobalAction(actionId)
                }
            }
        } catch (_: Exception) {
            // Ignore malformed control messages
        }
    }

    private fun updateViewerCount() {
        val current = _state.value
        if (current.isRunning) {
            _state.value = current.copy(viewerCount = authenticatedSessions.size)
        }
    }

    private fun stopMirroring() {
        if (isStopping) return
        isStopping = true

        pendingUnlockCheckRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingUnlockCheckRunnable = null
        mediaHelper.stopAll()
        stopAccessibilityCapture()
        screenWatchdogJob?.cancel()
        screenWatchdogJob = null
        unregisterScreenStateReceiver()
        unregisterNetworkMonitor()
        disconnectRelay()
        releaseKeepAliveLocks()
        lastReportedIps = emptySet()
        relayHasViewers = false
        holdsCameraFgs = false
        holdsMicFgs = false
        hasAutoPromptedForUnlock = false
        pendingPlaybackAudioOnProjection = false

        _state.value = _state.value.copy(
            isServiceAlive = false,
            isRunning = false,
            isPaused = false,
            captureMode = "Idle",
            deviceName = "",
            hardwareMediaArmed = false,
            viewerCount = 0,
            addresses = emptyList(),
            relayStatus = null
        )

        authenticatedSessions.clear()
        ktorServer?.stop(200, 500)
        ktorServer = null
        fileServer?.stop(200, 500)
        fileServer = null

        teardownCaptureOnly()

        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopMirroring()
        frameChannel.close()
        mediaChannel.close()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun acquireKeepAliveLocks(screenAwake: Boolean) {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "RemoteSupport::MirrorWakeLock"
                ).apply { setReferenceCounted(false) }
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire()
            }
        } catch (_: Exception) {
            // Keep running even if device restricts wake lock
        }

        try {
            if (screenAwake) {
                if (screenWakeLock == null) {
                    val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                    @Suppress("DEPRECATION")
                    screenWakeLock = pm.newWakeLock(
                        PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE,
                        "RemoteSupport::ScreenKeepAwake"
                    ).apply { setReferenceCounted(false) }
                }
                if (screenWakeLock?.isHeld == false) {
                    screenWakeLock?.acquire()
                }
            } else {
                if (screenWakeLock?.isHeld == true) {
                    screenWakeLock?.release()
                }
                screenWakeLock = null
            }
        } catch (_: Exception) {
            // Keep running if screen wake lock is restricted
        }

        try {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, "RemoteSupport::MirrorWifiLock").apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
            }
        } catch (_: Exception) {
            // Keep running even if Wi-Fi lock fails
        }
    }

    private fun releaseKeepAliveLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
            // Ignore
        }
        wakeLock = null

        try {
            if (screenWakeLock?.isHeld == true) screenWakeLock?.release()
        } catch (_: Exception) {
            // Ignore
        }
        screenWakeLock = null

        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {
            // Ignore
        }
        wifiLock = null
    }

    private fun registerScreenStateReceiver() {
        if (screenReceiverRegistered) return
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            }
            ContextCompat.registerReceiver(
                this,
                screenStateReceiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
            screenReceiverRegistered = true
        } catch (_: Exception) {
            screenReceiverRegistered = false
        }
    }

    private fun unregisterScreenStateReceiver() {
        if (!screenReceiverRegistered) return
        try {
            unregisterReceiver(screenStateReceiver)
        } catch (_: Exception) {
            // Already unregistered
        } finally {
            screenReceiverRegistered = false
        }
    }

    private fun registerNetworkMonitor() {
        if (networkCallbackRegistered) return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        connectivityManager = cm
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        try {
            cm.registerNetworkCallback(request, networkCallback)
            networkCallbackRegistered = true
        } catch (_: Exception) {
            networkCallbackRegistered = false
        }
    }

    private fun unregisterNetworkMonitor() {
        ipNotifyJob?.cancel()
        ipNotifyJob = null
        if (!networkCallbackRegistered) return
        try {
            connectivityManager?.unregisterNetworkCallback(networkCallback)
        } catch (_: Exception) {
            // Already unregistered
        } finally {
            networkCallbackRegistered = false
        }
    }

    @Synchronized
    private fun scheduleIpCheck(reason: String, delayMs: Long = 700L) {
        if (isStopping) return
        ipNotifyJob?.cancel()
        ipNotifyJob = serviceScope.launch {
            if (delayMs > 0L) delay(delayMs)
            if (isStopping || !isServiceOrSessionActive()) return@launch

            val currentIps = NetworkHelper.getLocalIpv4Addresses()
            _state.value = _state.value.copy(addresses = currentIps)
            if (!relayConnected && NetworkHelper.getSavedRelayUrl(this@MirroringService).isNotEmpty()) {
                connectRelayIfConfigured()
            }
            if (currentIps.isEmpty()) return@launch

            val currentSet = currentIps.toSet()
            if (currentSet == lastReportedIps) return@launch
            lastReportedIps = currentSet

            val webhookUrl = NetworkHelper.getSavedWebhookUrl(this@MirroringService)
            if (webhookUrl.isEmpty()) return@launch

            val relayUrl = NetworkHelper.getSavedRelayUrl(this@MirroringService).trimEnd('/')
            val deviceId = NetworkHelper.getOrCreateDeviceId(this@MirroringService)
            val deviceName = _state.value.deviceName.ifEmpty {
                NetworkHelper.getSavedDeviceName(this@MirroringService)
            }
            val message = buildString {
                append("**Remote Support** — `").append(deviceName).append("` (").append(reason).append(")\n")
                if (relayUrl.isNotEmpty()) {
                    append("Relay Screen: ").append(relayUrl).append("/?device=").append(deviceId).append('\n')
                    append("Relay Files: ").append(relayUrl).append("/files?device=").append(deviceId).append(" (")
                        .append(if (relayConnected) "Connected" else "Connecting").append(")\n")
                }
                append("LAN Screen (`").append(SERVER_PORT).append("`): ").append(NetworkHelper.formatAddressUrls(currentIps, SERVER_PORT)).append('\n')
                append("LAN Files (`").append(FILE_SERVER_PORT).append("`): ").append(NetworkHelper.formatAddressUrls(currentIps, FILE_SERVER_PORT))
            }

            val result = NetworkHelper.sendDiscordMessage(webhookUrl, message)
            _state.value = _state.value.copy(
                webhookStatus = result.fold(
                    onSuccess = { "Discord notified (${currentIps.first()}:$SERVER_PORT)" },
                    onFailure = { "Discord error: ${it.message}" }
                )
            )
        }
    }

    @Synchronized
    private fun connectRelayIfConfigured() {
        if (isStopping || !isServiceOrSessionActive()) return
        val rawUrl = NetworkHelper.getSavedRelayUrl(this)
        if (rawUrl.isEmpty()) {
            _state.value = _state.value.copy(relayStatus = null)
            return
        }
        val wsUrl = NetworkHelper.normalizeRelayWebSocketUrl(rawUrl)
        if (wsUrl == null) {
            _state.value = _state.value.copy(relayStatus = "Invalid Relay URL")
            return
        }

        relayReconnectJob?.cancel()
        relayReconnectJob = null
        relaySocket?.cancel()
        relaySocket = null
        relayConnected = false

        _state.value = _state.value.copy(relayStatus = "Relay connecting...")
        val request = Request.Builder().url(wsUrl).build()
        relaySocket = relayClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (isStopping || !isServiceOrSessionActive()) {
                    webSocket.close(1000, "Session stopped")
                    return
                }
                relayConnected = true
                relayReconnectAttempt = 0
                forceNextFrame = true
                val current = _state.value
                val touchActive = current.remoteTouchEnabled && UiAutomationService.isServiceEnabled()
                val deviceId = NetworkHelper.getOrCreateDeviceId(this@MirroringService)
                val localName = NetworkHelper.getSavedDeviceName(this@MirroringService)
                val hello = JSONObject()
                    .put("type", "hello")
                    .put("deviceId", deviceId)
                    .put("name", localName)
                    .put("screenSharing", current.isRunning)
                    .put("paused", current.isPaused)
                    .put("touch", touchActive)
                    .toString()
                webSocket.send(hello)
                if (current.isRunning) {
                    latestJpegBytes?.let { webSocket.send(ByteString.of(*it)) }
                }
                _state.value = _state.value.copy(
                    deviceName = localName,
                    relayStatus = "Relay connected ($localName)"
                )
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val arr = bytes.toByteArray()
                if (arr.size > 2 && arr[0] == MediaStreamHelper.TAG_AUDIO_TO_PHONE) {
                    mediaHelper.playIncomingSpeakerPcm(arr, _state.value.remoteAudioOutEnabled)
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                when (text) {
                    "VIEWER_JOINED" -> {
                        relayHasViewers = true
                        forceNextFrame = true
                        val current = _state.value
                        when {
                            !current.isRunning -> webSocket.send("SCREEN_IDLE")
                            current.isPaused -> webSocket.send("CAPTURE_PAUSED")
                            else -> {
                                val touchActive = current.remoteTouchEnabled && UiAutomationService.isServiceEnabled()
                                webSocket.send(if (touchActive) "TOUCH_ON" else "TOUCH_OFF")
                            }
                        }
                        webSocket.send("AUDIO_IN:${mediaHelper.activeAudioInMode.uppercase()}")
                        webSocket.send(
                            if (mediaHelper.activeCameraMode == "off") {
                                "CAMERA_OFF"
                            } else {
                                "CAMERA_ON:${mediaHelper.activeCameraMode}"
                            }
                        )
                        if (current.isRunning) {
                            latestJpegBytes?.let { webSocket.send(ByteString.of(*it)) }
                        }
                    }
                    "NO_VIEWERS" -> {
                        relayHasViewers = false
                    }
                    else -> {
                        try {
                            val obj = JSONObject(text)
                            when (obj.optString("type")) {
                                "registered" -> {
                                    val assignedName = obj.optString("name").trim()
                                    if (assignedName.isNotEmpty()) {
                                        _state.value = _state.value.copy(
                                            deviceName = assignedName,
                                            relayStatus = "Relay connected as \"$assignedName\""
                                        )
                                    }
                                    return
                                }
                                "fs_req" -> {
                                    serviceScope.launch {
                                        val reply = FileManagerHelper.handleRelayRpc(
                                            obj,
                                            _state.value.remoteFilesEnabled,
                                            applicationContext
                                        )
                                        webSocket.send(reply)
                                    }
                                    return
                                }
                            }
                        } catch (_: Exception) {
                            // Fall through to control handler
                        }
                        handleControlMessage(text)
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (relaySocket === webSocket) {
                    relaySocket = null
                    relayConnected = false
                    relayHasViewers = false
                    if (!isStopping && isServiceOrSessionActive()) {
                        _state.value = _state.value.copy(relayStatus = "Relay closed — retrying...")
                        scheduleRelayReconnect()
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (relaySocket === webSocket) {
                    relaySocket = null
                    relayConnected = false
                    relayHasViewers = false
                    if (!isStopping && isServiceOrSessionActive()) {
                        _state.value = _state.value.copy(relayStatus = "Relay retrying (${t.message ?: "offline"})...")
                        scheduleRelayReconnect()
                    }
                }
            }
        })
    }

    @Synchronized
    private fun scheduleRelayReconnect(delayMs: Long? = null) {
        if (isStopping || !isServiceOrSessionActive()) return
        relayReconnectJob?.cancel()
        val waitMs = delayMs ?: if (relayReconnectAttempt++ < 3) 2500L else 6000L
        relayReconnectJob = serviceScope.launch {
            delay(waitMs)
            connectRelayIfConfigured()
        }
    }

    @Synchronized
    private fun disconnectRelay() {
        relayReconnectJob?.cancel()
        relayReconnectJob = null
        relayConnected = false
        relayHasViewers = false
        val old = relaySocket
        relaySocket = null
        old?.close(1000, "Session stopped")
    }

    private fun getDisplayMetrics(): Triple<Int, Int, Int> {
        val windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            Triple(bounds.width(), bounds.height(), resources.configuration.densityDpi)
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            Triple(metrics.widthPixels, metrics.heightPixels, metrics.densityDpi)
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Remote Support Session",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Active screen mirroring and remote support session"
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildBackgroundNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopServiceIntent = PendingIntent.getService(
            this,
            4,
            Intent(this, MirroringService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Remote Support • Always-On Ready")
            .setContentText("Files (port $FILE_SERVER_PORT), Relay, Camera & Mic active")
            .setSmallIcon(R.drawable.ic_stat_remote)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(
                android.R.drawable.ic_media_pause,
                "Stop Service",
                stopServiceIntent
            )
            .build()
    }

    private fun buildNotification(autoResumed: Boolean): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, MirroringService::class.java).apply { action = ACTION_STOP_MIRRORING },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(
                if (autoResumed) "Remote Support Active (Auto-Resumed)" else "Remote Support Active"
            )
            .setContentText("Screen port $SERVER_PORT • Files port $FILE_SERVER_PORT")
            .setSmallIcon(R.drawable.ic_stat_remote)
            .setContentIntent(openIntent)
            .setOngoing(true)

        if (autoResumed) {
            val highFpsIntent = PendingIntent.getActivity(
                this,
                3,
                Intent(this, MainActivity::class.java).apply {
                    putExtra(EXTRA_RESUME_PROMPT, true)
                    addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(
                android.R.drawable.ic_media_play,
                "High-FPS Mode",
                highFpsIntent
            )
        }

        return builder
            .addAction(
                android.R.drawable.ic_media_pause,
                "Stop Mirroring",
                stopIntent
            )
            .build()
    }

    private fun buildPausedNotification(unlocked: Boolean): Notification {
        val resumeIntent = PendingIntent.getActivity(
            this,
            2,
            Intent(this, MainActivity::class.java).apply {
                putExtra(EXTRA_RESUME_PROMPT, true)
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, MirroringService::class.java).apply { action = ACTION_STOP_MIRRORING },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val title = if (unlocked) {
            "Phone Unlocked — Tap to Resume Share"
        } else {
            "Remote Support Paused (Phone Locked)"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText("Relay & file server kept alive • Tap Resume to share screen")
            .setSmallIcon(R.drawable.ic_stat_remote)
            .setContentIntent(resumeIntent)
            .setOngoing(true)
            .addAction(
                android.R.drawable.ic_media_play,
                "Resume Mirroring",
                resumeIntent
            )
            .addAction(
                android.R.drawable.ic_media_pause,
                "Stop Mirroring",
                stopIntent
            )
            .build()
    }
}
