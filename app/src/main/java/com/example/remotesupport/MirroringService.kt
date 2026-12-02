package com.example.remotesupport

import android.accessibilityservice.AccessibilityService
import android.app.Activity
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
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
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
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

data class MirrorState(
    val isRunning: Boolean = false,
    val isPaused: Boolean = false,
    val pin: String = "",
    val viewerCount: Int = 0,
    val remoteTouchEnabled: Boolean = true,
    val remoteFilesEnabled: Boolean = true,
    val keepScreenAwake: Boolean = true,
    val addresses: List<String> = emptyList(),
    val relayStatus: String? = null,
    val webhookStatus: String? = null,
    val lastError: String? = null
)

class MirroringService : Service() {

    companion object {
        const val ACTION_START = "com.example.remotesupport.ACTION_START"
        const val ACTION_STOP = "com.example.remotesupport.ACTION_STOP"
        const val ACTION_REFRESH_LOCKS = "com.example.remotesupport.ACTION_REFRESH_LOCKS"
        const val ACTION_REFRESH_RELAY = "com.example.remotesupport.ACTION_REFRESH_RELAY"
        const val ACTION_REFRESH_TOUCH = "com.example.remotesupport.ACTION_REFRESH_TOUCH"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_RESUME_PROMPT = "extra_resume_prompt"
        const val SERVER_PORT = 8080
        const val FILE_SERVER_PORT = 8081

        private const val CHANNEL_ID = "remote_support_channel"
        private const val NOTIFICATION_ID = 1001
        private const val TARGET_FRAME_INTERVAL_MS = 83L // ~12 FPS
        private const val JPEG_QUALITY = 50

        private val _state = MutableStateFlow(MirrorState())
        val state: StateFlow<MirrorState> = _state.asStateFlow()

        fun setRemoteTouchEnabled(enabled: Boolean) {
            _state.value = _state.value.copy(remoteTouchEnabled = enabled)
        }

        fun setRemoteFilesEnabled(enabled: Boolean) {
            _state.value = _state.value.copy(remoteFilesEnabled = enabled)
        }

        fun setKeepScreenAwake(enabled: Boolean) {
            _state.value = _state.value.copy(keepScreenAwake = enabled)
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val authenticatedSessions = CopyOnWriteArraySet<DefaultWebSocketServerSession>()
    private val frameChannel = Channel<ByteArray>(Channel.CONFLATED)

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var ktorServer: ApplicationEngine? = null
    private var fileServer: ApplicationEngine? = null
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallbackRegistered: Boolean = false
    private var unlockReceiverRegistered: Boolean = false
    private var ipNotifyJob: Job? = null
    private var relayReconnectJob: Job? = null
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
    private var sessionPin: String = ""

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

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            // Android 14 QPR2 / 15+ terminates MediaProjection when the keyguard locks.
            // Keep Ktor, WebSockets, and PIN alive in paused state so the viewer can resume without reconnecting.
            if (!isStopping) {
                pauseCaptureOnSystemStop()
            }
        }
    }

    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_USER_PRESENT) {
                val current = _state.value
                if (current.isRunning && current.isPaused && !isStopping) {
                    val manager = getSystemService(NotificationManager::class.java)
                    manager.notify(NOTIFICATION_ID, buildPausedNotification(sessionPin, unlocked = true))
                }
            }
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            scheduleIpCheck("Network changed")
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
                for (session in authenticatedSessions) {
                    try {
                        session.send(Frame.Binary(true, jpegBytes))
                    } catch (_: Exception) {
                        authenticatedSessions.remove(session)
                        updateViewerCount()
                    }
                }
                val activeRelay = relaySocket
                if (activeRelay != null && relayConnected && activeRelay.queueSize() < 1_500_000L) {
                    activeRelay.send(ByteString.of(*jpegBytes))
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopMirroring()
                return START_NOT_STICKY
            }
            ACTION_REFRESH_LOCKS -> {
                val current = _state.value
                if (current.isRunning) {
                    acquireKeepAliveLocks(screenAwake = !current.isPaused && current.keepScreenAwake)
                }
                return START_NOT_STICKY
            }
            ACTION_REFRESH_RELAY -> {
                if (_state.value.isRunning && !isStopping) {
                    disconnectRelay()
                    connectRelayIfConfigured()
                }
                return START_NOT_STICKY
            }
            ACTION_REFRESH_TOUCH -> {
                val current = _state.value
                if (current.isRunning && !current.isPaused) {
                    val touchActive = current.remoteTouchEnabled && UiAutomationService.isServiceEnabled()
                    broadcastStatusText(if (touchActive) "TOUCH_ON" else "TOUCH_OFF")
                }
                return START_NOT_STICKY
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
                    if (!_state.value.isRunning) stopSelf()
                    return START_NOT_STICKY
                }
                if (_state.value.isRunning && _state.value.isPaused) {
                    resumeCapture(resultCode, resultData)
                } else {
                    startMirroring(resultCode, resultData)
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val projection = mediaProjection ?: return
        val (newWidth, newHeight, _) = getDisplayMetrics()
        if (newWidth != screenWidth || newHeight != screenHeight) {
            recreateVirtualDisplay(projection)
        }
    }

    private fun startMirroring(resultCode: Int, resultData: Intent) {
        if (_state.value.isRunning) return
        isStopping = false
        latestJpegBytes = null

        sessionPin = generatePin()
        createNotificationChannel()
        startProjectionForeground(sessionPin)

        val projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = projectionManager.getMediaProjection(resultCode, resultData)
        if (projection == null) {
            _state.value = _state.value.copy(lastError = "Failed to acquire MediaProjection.")
            stopMirroring()
            return
        }

        mediaProjection = projection
        projection.registerCallback(projectionCallback, null)

        acquireKeepAliveLocks(screenAwake = _state.value.keepScreenAwake)
        registerUnlockReceiver()

        val htmlContent = assets.open("index.html").bufferedReader().use { it.readText() }
        val filesHtmlContent = assets.open("files.html").bufferedReader().use { it.readText() }
        startKtorServerAsync(htmlContent)
        startFileServerAsync(filesHtmlContent)
        startScreenCapture(projection)

        val initialIps = NetworkHelper.getLocalIpv4Addresses()
        lastReportedIps = emptySet()
        _state.value = _state.value.copy(
            isRunning = true,
            isPaused = false,
            pin = sessionPin,
            viewerCount = 0,
            addresses = initialIps,
            relayStatus = null,
            webhookStatus = null,
            lastError = null
        )
        registerNetworkMonitor()
        connectRelayIfConfigured()
        scheduleIpCheck("Session started", delayMs = 0L)
    }

    private fun resumeCapture(resultCode: Int, resultData: Intent) {
        startProjectionForeground(sessionPin)

        val projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = projectionManager.getMediaProjection(resultCode, resultData)
        if (projection == null) {
            _state.value = _state.value.copy(lastError = "Failed to resume MediaProjection.")
            return
        }

        teardownCaptureOnly()
        mediaProjection = projection
        projection.registerCallback(projectionCallback, null)

        acquireKeepAliveLocks(screenAwake = _state.value.keepScreenAwake)
        startScreenCapture(projection)

        _state.value = _state.value.copy(isPaused = false, lastError = null)
        broadcastStatusText("CAPTURE_RESUMED")
        val touchActive = _state.value.remoteTouchEnabled && UiAutomationService.isServiceEnabled()
        broadcastStatusText(if (touchActive) "TOUCH_ON" else "TOUCH_OFF")
    }

    private fun pauseCaptureOnSystemStop() {
        val current = _state.value
        if (!current.isRunning || current.isPaused) return

        teardownCaptureOnly()
        acquireKeepAliveLocks(screenAwake = false)

        val dataSyncType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildPausedNotification(sessionPin, unlocked = false),
            dataSyncType
        )

        _state.value = current.copy(isPaused = true)
        broadcastStatusText("CAPTURE_PAUSED")
    }

    private fun startProjectionForeground(pin: String) {
        val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(pin),
            fgType
        )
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

        val oldProjection = mediaProjection
        mediaProjection = null
        try {
            oldProjection?.unregisterCallback(projectionCallback)
            oldProjection?.stop()
        } catch (_: Exception) {
            // Already stopped by system
        }
    }

    private fun startScreenCapture(projection: MediaProjection) {
        val thread = HandlerThread("ScreenCaptureThread").apply { start() }
        captureThread = thread
        captureHandler = Handler(thread.looper)
        recreateVirtualDisplay(projection)
    }

    @Synchronized
    private fun recreateVirtualDisplay(projection: MediaProjection) {
        virtualDisplay?.release()
        virtualDisplay = null

        imageReader?.setOnImageAvailableListener(null, null)
        imageReader?.close()
        imageReader = null

        val handler = captureHandler ?: return
        val (fullWidth, fullHeight, densityDpi) = getDisplayMetrics()
        screenWidth = fullWidth
        screenHeight = fullHeight

        val width = max(2, (fullWidth / 2) and -2)
        val height = max(2, (fullHeight / 2) and -2)

        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader = reader

        reader.setOnImageAvailableListener({ r ->
            val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val now = System.currentTimeMillis()
                val needInitialFrame = latestJpegBytes == null
                if (!needInitialFrame) {
                    if (now - lastFrameTimestampMs < TARGET_FRAME_INTERVAL_MS) {
                        return@setOnImageAvailableListener
                    }
                    if (authenticatedSessions.isEmpty()) {
                        return@setOnImageAvailableListener
                    }
                }
                lastFrameTimestampMs = now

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
                if (authenticatedSessions.isNotEmpty()) {
                    frameChannel.trySend(jpegBytes)
                }
            } finally {
                image.close()
            }
        }, handler)

        virtualDisplay = projection.createVirtualDisplay(
            "RemoteSupportMirror",
            width,
            height,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )
    }

    private fun startKtorServerAsync(htmlContent: String) {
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

                        webSocket("/stream") {
                            var isAuthenticated = false
                            try {
                                for (frame in incoming) {
                                    if (frame !is Frame.Text) continue
                                    val text = frame.readText().trim()

                                    if (!isAuthenticated) {
                                        if (text == sessionPin) {
                                            isAuthenticated = true
                                            authenticatedSessions.add(this)
                                            updateViewerCount()
                                            send(Frame.Text("AUTH_OK"))
                                            if (_state.value.isPaused) {
                                                send(Frame.Text("CAPTURE_PAUSED"))
                                            } else {
                                                sendTouchStatus(this)
                                            }
                                            latestJpegBytes?.let { send(Frame.Binary(true, it)) }
                                        } else {
                                            send(Frame.Text("AUTH_FAIL"))
                                            close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Invalid PIN"))
                                            break
                                        }
                                    } else if (text == "PING") {
                                        send(Frame.Text("PONG"))
                                    } else {
                                        handleControlMessage(text)
                                    }
                                }
                            } finally {
                                if (isAuthenticated) {
                                    authenticatedSessions.remove(this)
                                    updateViewerCount()
                                }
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
                        get("/") {
                            call.respondText(filesHtmlContent, ContentType.Text.Html)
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

    private suspend fun authorizeFileCall(call: ApplicationCall): Boolean {
        val entered = call.request.headers["X-Session-Pin"]?.trim().orEmpty()
        val expected = sessionPin
        val pinValid = expected.isNotEmpty() &&
            entered.isNotEmpty() &&
            MessageDigest.isEqual(
                expected.toByteArray(Charsets.UTF_8),
                entered.toByteArray(Charsets.UTF_8)
            )
        if (!pinValid) {
            call.respondText(
                "{\"ok\":false,\"error\":\"Invalid or missing Session PIN\"}",
                ContentType.Application.Json,
                HttpStatusCode.Unauthorized
            )
            return false
        }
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
        if (current.isPaused || !current.remoteTouchEnabled || !UiAutomationService.isServiceEnabled()) {
            return
        }
        try {
            val obj = JSONObject(rawJson)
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

        unregisterUnlockReceiver()
        unregisterNetworkMonitor()
        disconnectRelay()
        releaseKeepAliveLocks()
        lastReportedIps = emptySet()

        _state.value = _state.value.copy(
            isRunning = false,
            isPaused = false,
            pin = "",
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

    private fun registerUnlockReceiver() {
        if (unlockReceiverRegistered) return
        try {
            ContextCompat.registerReceiver(
                this,
                unlockReceiver,
                IntentFilter(Intent.ACTION_USER_PRESENT),
                ContextCompat.RECEIVER_EXPORTED
            )
            unlockReceiverRegistered = true
        } catch (_: Exception) {
            unlockReceiverRegistered = false
        }
    }

    private fun unregisterUnlockReceiver() {
        if (!unlockReceiverRegistered) return
        try {
            unregisterReceiver(unlockReceiver)
        } catch (_: Exception) {
            // Already unregistered
        } finally {
            unlockReceiverRegistered = false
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
            if (isStopping || !_state.value.isRunning) return@launch

            val currentIps = NetworkHelper.getLocalIpv4Addresses()
            _state.value = _state.value.copy(addresses = currentIps)
            if (currentIps.isEmpty()) return@launch

            if (!relayConnected && NetworkHelper.getSavedRelayUrl(this@MirroringService).isNotEmpty()) {
                connectRelayIfConfigured()
            }

            val currentSet = currentIps.toSet()
            if (currentSet == lastReportedIps) return@launch
            lastReportedIps = currentSet

            val webhookUrl = NetworkHelper.getSavedWebhookUrl(this@MirroringService)
            if (webhookUrl.isEmpty()) return@launch

            val relayUrl = NetworkHelper.getSavedRelayUrl(this@MirroringService).trimEnd('/')
            val message = buildString {
                append("**Remote Support** (").append(reason).append(")\n")
                if (relayUrl.isNotEmpty()) {
                    append("Relay Screen: ").append(relayUrl).append('\n')
                    append("Relay Files: ").append(relayUrl).append("/files (")
                        .append(if (relayConnected) "Connected" else "Connecting").append(")\n")
                }
                append("Screen Port: `").append(SERVER_PORT).append("` | Files Port: `").append(FILE_SERVER_PORT).append("`\n")
                append(NetworkHelper.formatAddressUrls(currentIps, SERVER_PORT)).append('\n')
                append("Files: ").append(NetworkHelper.formatAddressUrls(currentIps, FILE_SERVER_PORT))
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
        if (isStopping || !_state.value.isRunning) return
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
                if (isStopping || !_state.value.isRunning) {
                    webSocket.close(1000, "Session stopped")
                    return
                }
                relayConnected = true
                val current = _state.value
                val touchActive = current.remoteTouchEnabled && UiAutomationService.isServiceEnabled()
                val hello = JSONObject()
                    .put("type", "hello")
                    .put("pin", sessionPin)
                    .put("paused", current.isPaused)
                    .put("touch", touchActive)
                    .toString()
                webSocket.send(hello)
                latestJpegBytes?.let { webSocket.send(ByteString.of(*it)) }
                _state.value = _state.value.copy(relayStatus = "Relay connected")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text == "VIEWER_JOINED") {
                    val current = _state.value
                    if (current.isPaused) {
                        webSocket.send("CAPTURE_PAUSED")
                    } else {
                        val touchActive = current.remoteTouchEnabled && UiAutomationService.isServiceEnabled()
                        webSocket.send(if (touchActive) "TOUCH_ON" else "TOUCH_OFF")
                    }
                    latestJpegBytes?.let { webSocket.send(ByteString.of(*it)) }
                } else {
                    try {
                        val obj = JSONObject(text)
                        if (obj.optString("type") == "fs_req") {
                            serviceScope.launch {
                                val reply = FileManagerHelper.handleRelayRpc(obj, _state.value.remoteFilesEnabled)
                                webSocket.send(reply)
                            }
                            return
                        }
                    } catch (_: Exception) {
                        // Fall through to control handler
                    }
                    handleControlMessage(text)
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (relaySocket === webSocket) {
                    relaySocket = null
                    relayConnected = false
                    if (!isStopping && _state.value.isRunning) {
                        _state.value = _state.value.copy(relayStatus = "Relay closed — retrying...")
                        scheduleRelayReconnect()
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (relaySocket === webSocket) {
                    relaySocket = null
                    relayConnected = false
                    if (!isStopping && _state.value.isRunning) {
                        _state.value = _state.value.copy(relayStatus = "Relay retrying (${t.message ?: "offline"})...")
                        scheduleRelayReconnect()
                    }
                }
            }
        })
    }

    @Synchronized
    private fun scheduleRelayReconnect() {
        if (isStopping || !_state.value.isRunning) return
        relayReconnectJob?.cancel()
        relayReconnectJob = serviceScope.launch {
            delay(2500L)
            connectRelayIfConfigured()
        }
    }

    @Synchronized
    private fun disconnectRelay() {
        relayReconnectJob?.cancel()
        relayReconnectJob = null
        relayConnected = false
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

    private fun generatePin(): String =
        String.format("%06d", SecureRandom().nextInt(1_000_000))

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

    private fun buildNotification(pin: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, MirroringService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Remote Support Active")
            .setContentText("Port $SERVER_PORT • Session PIN: $pin")
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(
                android.R.drawable.ic_media_pause,
                "Stop Mirroring",
                stopIntent
            )
            .build()
    }

    private fun buildPausedNotification(pin: String, unlocked: Boolean): Notification {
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
            Intent(this, MirroringService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val title = if (unlocked) {
            "Phone Unlocked — Tap to Resume Share"
        } else {
            "Remote Support Paused (Phone Locked)"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText("Server & PIN ($pin) kept alive • Tap Resume to share screen")
            .setSmallIcon(android.R.drawable.ic_menu_share)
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
