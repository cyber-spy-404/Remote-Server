package com.example.remotesupport

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.Image
import android.media.ImageReader
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.WindowManager
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import kotlin.concurrent.thread
import kotlin.math.abs

class MediaStreamHelper(
    private val context: Context,
    private val hasViewers: () -> Boolean,
    private val sendBinaryPacket: (ByteArray) -> Unit,
    private val sendStatus: (String) -> Unit
) {

    companion object {
        const val TAG_CAMERA_JPEG: Byte = 0x02
        const val TAG_AUDIO_FROM_PHONE: Byte = 0x03
        const val TAG_AUDIO_TO_PHONE: Byte = 0x04

        private const val SAMPLE_RATE = 16000
        private const val CHUNK_BYTES = 1280 // 40ms @ 16kHz 16-bit mono
        private const val CAMERA_FRAME_INTERVAL_MS = 115L // ~8-9 FPS
        private const val CAMERA_JPEG_QUALITY = 60
        private const val TAG = "RemoteSupportMedia"

        fun hasCameraPermission(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED

        fun hasAudioPermission(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
    }

    @Volatile
    var activeAudioInMode: String = "off"
        private set

    @Volatile
    var activeCameraMode: String = "off"
        private set

    private var audioCaptureRunning = false
    private var audioCaptureThread: Thread? = null
    private var audioRecord: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null

    private val speakerLock = Any()
    private var audioTrack: AudioTrack? = null

    private val cameraLock = Any()
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var cameraReader: ImageReader? = null
    private var lastCameraFrameMs: Long = 0L

    @SuppressLint("MissingPermission")
    fun startAudioCapture(mode: String, projection: MediaProjection?, allowed: Boolean) {
        val cleanMode = mode.lowercase().trim()
        if (cleanMode == "off" || !allowed) {
            stopAudioCapture()
            if (!allowed && cleanMode != "off") {
                sendStatus("AUDIO_ERR:Phone sound capture is disabled on device")
            }
            return
        }
        if (!hasAudioPermission(context)) {
            stopAudioCapture()
            sendStatus("AUDIO_ERR:Grant Microphone permission on phone first")
            return
        }
        if (cleanMode == "playback") {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                sendStatus("AUDIO_ERR:Device audio capture requires Android 10+")
                return
            }
            if (projection == null) {
                sendStatus("AUDIO_ERR:Device audio requires High-FPS MediaProjection active")
                return
            }
        }

        stopAudioCapture(notify = false)

        try {
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(CHUNK_BYTES * 2)

            val recorder = if (cleanMode == "playback" && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && projection != null) {
                createPlaybackAudioRecord(projection, minBuf * 2)
            } else {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )
            }

            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                sendStatus("AUDIO_ERR:Failed to initialize audio recorder")
                return
            }

            if (cleanMode != "playback") {
                try {
                    if (AcousticEchoCanceler.isAvailable()) {
                        echoCanceler = AcousticEchoCanceler.create(recorder.audioSessionId)?.apply {
                            enabled = true
                        }
                    }
                    if (NoiseSuppressor.isAvailable()) {
                        noiseSuppressor = NoiseSuppressor.create(recorder.audioSessionId)?.apply {
                            enabled = true
                        }
                    }
                } catch (_: Exception) {
                    // Best-effort DSP
                }
            }

            recorder.startRecording()
            audioRecord = recorder
            audioCaptureRunning = true
            activeAudioInMode = if (cleanMode == "playback") "playback" else "mic"
            sendStatus(if (activeAudioInMode == "playback") "AUDIO_IN:PLAYBACK" else "AUDIO_IN:MIC")

            audioCaptureThread = thread(name = "RemoteAudioCapture") {
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                } catch (_: Exception) {
                    // Ignore
                }
                val pcmBuf = ByteArray(CHUNK_BYTES)
                while (audioCaptureRunning) {
                    val read = try {
                        recorder.read(pcmBuf, 0, pcmBuf.size)
                    } catch (_: Exception) {
                        break
                    }
                    if (read > 0 && hasViewers()) {
                        val packet = ByteArray(2 + read)
                        packet[0] = TAG_AUDIO_FROM_PHONE
                        packet[1] = if (activeAudioInMode == "playback") 1 else 0
                        System.arraycopy(pcmBuf, 0, packet, 2, read)
                        sendBinaryPacket(packet)
                    } else if (read < 0) {
                        break
                    }
                }
            }
        } catch (e: Exception) {
            stopAudioCapture(notify = false)
            sendStatus("AUDIO_ERR:${e.message ?: "Unable to capture audio"}")
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    @SuppressLint("MissingPermission")
    private fun createPlaybackAudioRecord(projection: MediaProjection, bufferSize: Int): AudioRecord {
        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()
        return AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferSize)
            .setAudioPlaybackCaptureConfig(config)
            .build()
    }

    fun stopAudioCapture(notify: Boolean = true) {
        audioCaptureRunning = false
        activeAudioInMode = "off"
        try {
            audioRecord?.stop()
        } catch (_: Exception) {
            // Ignore
        }
        try {
            echoCanceler?.release()
        } catch (_: Exception) {
            // Ignore
        }
        echoCanceler = null
        try {
            noiseSuppressor?.release()
        } catch (_: Exception) {
            // Ignore
        }
        noiseSuppressor = null
        try {
            audioRecord?.release()
        } catch (_: Exception) {
            // Ignore
        }
        audioRecord = null
        audioCaptureThread = null
        if (notify) {
            sendStatus("AUDIO_IN:OFF")
        }
    }

    fun playIncomingSpeakerPcm(packet: ByteArray, allowed: Boolean) {
        if (!allowed || packet.size <= 2) return
        val pcmLength = packet.size - 2
        val alignedLen = pcmLength and -2
        if (alignedLen <= 0) return

        synchronized(speakerLock) {
            try {
                var track = audioTrack
                if (track == null || track.state != AudioTrack.STATE_INITIALIZED) {
                    val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                    @Suppress("DEPRECATION")
                    if (am != null && !am.isSpeakerphoneOn) {
                        am.isSpeakerphoneOn = true
                    }

                    val minBuf = AudioTrack.getMinBufferSize(
                        SAMPLE_RATE,
                        AudioFormat.CHANNEL_OUT_MONO,
                        AudioFormat.ENCODING_PCM_16BIT
                    ).coerceAtLeast(CHUNK_BYTES * 4)

                    track = AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(SAMPLE_RATE)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .build()
                        )
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .setBufferSizeInBytes(minBuf)
                        .build()
                    track.play()
                    audioTrack = track
                }
                track.write(packet, 2, alignedLen, AudioTrack.WRITE_NON_BLOCKING)
            } catch (_: Exception) {
                // Recover cleanly on next frame
            }
        }
    }

    fun stopSpeakerPlayback() {
        synchronized(speakerLock) {
            try {
                audioTrack?.pause()
                audioTrack?.flush()
                audioTrack?.stop()
            } catch (_: Exception) {
                // Ignore
            }
            try {
                audioTrack?.release()
            } catch (_: Exception) {
                // Ignore
            }
            audioTrack = null
        }
    }

    @SuppressLint("MissingPermission")
    fun startCamera(mode: String, allowed: Boolean) {
        val cleanMode = mode.lowercase().trim()
        if (cleanMode == "off" || !allowed) {
            stopCamera()
            if (!allowed && cleanMode != "off") {
                sendStatus("CAMERA_ERR:Remote camera access is disabled on phone")
            }
            return
        }
        if (!hasCameraPermission(context)) {
            stopCamera()
            sendStatus("CAMERA_ERR:Grant Camera permission on phone first")
            return
        }

        stopCamera(notify = false)

        synchronized(cameraLock) {
            try {
                val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
                val targetFacing = if (cleanMode == "front") {
                    CameraCharacteristics.LENS_FACING_FRONT
                } else {
                    CameraCharacteristics.LENS_FACING_BACK
                }

                var selectedId: String? = null
                var selectedChars: CameraCharacteristics? = null
                for (id in manager.cameraIdList) {
                    val chars = manager.getCameraCharacteristics(id)
                    if (chars.get(CameraCharacteristics.LENS_FACING) == targetFacing) {
                        selectedId = id
                        selectedChars = chars
                        break
                    }
                }
                if (selectedId == null && manager.cameraIdList.isNotEmpty()) {
                    selectedId = manager.cameraIdList.first()
                    selectedChars = manager.getCameraCharacteristics(selectedId)
                }
                if (selectedId == null || selectedChars == null) {
                    sendStatus("CAMERA_ERR:No camera hardware found")
                    return
                }

                val streamMap = selectedChars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val outputSizes = streamMap?.getOutputSizes(ImageFormat.YUV_420_888)?.toList().orEmpty()
                val chosenSize = chooseCameraSize(outputSizes)

                val sensorOrientation = selectedChars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
                val isFront = selectedChars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
                val displayRotDegrees = getDisplayRotationDegrees()
                val totalRotation = if (isFront) {
                    (sensorOrientation + displayRotDegrees) % 360
                } else {
                    (sensorOrientation - displayRotDegrees + 360) % 360
                }
                val metaByte = ((totalRotation / 90) and 0x03).toByte()

                val thread = HandlerThread("RemoteCameraThread").apply { start() }
                cameraThread = thread
                val handler = Handler(thread.looper)
                cameraHandler = handler

                val reader = ImageReader.newInstance(
                    chosenSize.width,
                    chosenSize.height,
                    ImageFormat.YUV_420_888,
                    2
                )
                cameraReader = reader

                reader.setOnImageAvailableListener({ r ->
                    val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                    try {
                        val now = System.currentTimeMillis()
                        if (!hasViewers() || now - lastCameraFrameMs < CAMERA_FRAME_INTERVAL_MS) {
                            return@setOnImageAvailableListener
                        }
                        lastCameraFrameMs = now
                        val jpeg = yuvToJpeg(image) ?: return@setOnImageAvailableListener
                        val packet = ByteArray(2 + jpeg.size)
                        packet[0] = TAG_CAMERA_JPEG
                        packet[1] = metaByte
                        System.arraycopy(jpeg, 0, packet, 2, jpeg.size)
                        sendBinaryPacket(packet)
                    } catch (_: Exception) {
                        // Drop bad frame cleanly
                    } finally {
                        image.close()
                    }
                }, handler)

                activeCameraMode = if (isFront) "front" else "back"
                manager.openCamera(
                    selectedId,
                    object : CameraDevice.StateCallback() {
                        override fun onOpened(camera: CameraDevice) {
                            cameraDevice = camera
                            try {
                                val requestBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                    addTarget(reader.surface)
                                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                                }
                                @Suppress("DEPRECATION")
                                camera.createCaptureSession(
                                    listOf(reader.surface),
                                    object : CameraCaptureSession.StateCallback() {
                                        override fun onConfigured(session: CameraCaptureSession) {
                                            captureSession = session
                                            try {
                                                session.setRepeatingRequest(requestBuilder.build(), null, handler)
                                                Log.i(TAG, "Camera started: $activeCameraMode (${chosenSize.width}x${chosenSize.height})")
                                                sendStatus("CAMERA_ON:$activeCameraMode")
                                            } catch (e: Exception) {
                                                Log.e(TAG, "Camera repeating request failed", e)
                                                stopCamera(notify = false)
                                                sendStatus("CAMERA_ERR:${e.message ?: "Camera stream failed"}")
                                            }
                                        }

                                        override fun onConfigureFailed(session: CameraCaptureSession) {
                                            Log.e(TAG, "Camera session configure failed")
                                            stopCamera(notify = false)
                                            sendStatus("CAMERA_ERR:Camera session configuration failed")
                                        }
                                    },
                                    handler
                                )
                            } catch (e: Exception) {
                                Log.e(TAG, "Camera capture session creation failed", e)
                                stopCamera(notify = false)
                                sendStatus("CAMERA_ERR:${e.message ?: "Failed to start camera"}")
                            }
                        }

                        override fun onDisconnected(camera: CameraDevice) {
                            Log.w(TAG, "Camera disconnected")
                            stopCamera(notify = true)
                        }

                        override fun onError(camera: CameraDevice, error: Int) {
                            Log.e(TAG, "Camera device error code=$error")
                            stopCamera(notify = false)
                            sendStatus("CAMERA_ERR:Camera error ($error)")
                        }
                    },
                    handler
                )
            } catch (e: Exception) {
                Log.e(TAG, "Unable to open camera", e)
                stopCamera(notify = false)
                sendStatus("CAMERA_ERR:${e.message ?: "Unable to open camera"}")
            }
        }
    }

    fun stopCamera(notify: Boolean = true) {
        synchronized(cameraLock) {
            val wasActive = activeCameraMode != "off"
            activeCameraMode = "off"
            try {
                captureSession?.close()
            } catch (_: Exception) {
                // Ignore
            }
            captureSession = null
            try {
                cameraDevice?.close()
            } catch (_: Exception) {
                // Ignore
            }
            cameraDevice = null
            try {
                cameraReader?.setOnImageAvailableListener(null, null)
                cameraReader?.close()
            } catch (_: Exception) {
                // Ignore
            }
            cameraReader = null
            cameraThread?.quitSafely()
            cameraThread = null
            cameraHandler = null
            if (notify && wasActive) {
                sendStatus("CAMERA_OFF")
            }
        }
    }

    fun stopAll() {
        stopCamera(notify = true)
        stopAudioCapture(notify = true)
        stopSpeakerPlayback()
    }

    private fun getDisplayRotationDegrees(): Int {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return 0
        @Suppress("DEPRECATION")
        val rot = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                context.display?.rotation ?: wm.defaultDisplay.rotation
            } catch (_: Exception) {
                wm.defaultDisplay.rotation
            }
        } else {
            wm.defaultDisplay.rotation
        }
        return when (rot) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    private fun chooseCameraSize(sizes: List<Size>): Size {
        if (sizes.isEmpty()) return Size(640, 480)
        val targetW = 640
        val targetH = 480
        val nonSquare = sizes.filter { it.width != it.height && it.width <= 800 && it.height <= 600 && it.width >= 320 }
        val underLimit = sizes.filter { it.width <= 800 && it.height <= 600 && it.width >= 240 }
        val pool = when {
            nonSquare.isNotEmpty() -> nonSquare
            underLimit.isNotEmpty() -> underLimit
            else -> sizes
        }
        return pool.minByOrNull { abs(it.width - targetW) + abs(it.height - targetH) } ?: Size(640, 480)
    }

    private fun yuvToJpeg(image: Image): ByteArray? {
        val width = image.width
        val height = image.height
        val ySize = width * height
        val uvSize = ySize / 4
        val nv21 = ByteArray(ySize + uvSize * 2)

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer

        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride
        var pos = 0

        if (yPixelStride == 1 && yRowStride == width) {
            yBuf.position(0)
            yBuf.get(nv21, 0, ySize)
            pos = ySize
        } else {
            val rowScratch = ByteArray(yRowStride)
            for (row in 0 until height) {
                yBuf.position(row * yRowStride)
                val toRead = minOf(yRowStride, yBuf.remaining())
                yBuf.get(rowScratch, 0, toRead)
                for (col in 0 until width) {
                    nv21[pos++] = rowScratch[col * yPixelStride]
                }
            }
        }

        val chromaHeight = height / 2
        val chromaWidth = width / 2
        val uRowStride = uPlane.rowStride
        val vRowStride = vPlane.rowStride
        val uPixelStride = uPlane.pixelStride
        val vPixelStride = vPlane.pixelStride

        val uRowData = ByteArray(uRowStride)
        val vRowData = ByteArray(vRowStride)
        for (row in 0 until chromaHeight) {
            uBuf.position(row * uRowStride)
            val uRead = minOf(uRowStride, uBuf.remaining())
            uBuf.get(uRowData, 0, uRead)

            vBuf.position(row * vRowStride)
            val vRead = minOf(vRowStride, vBuf.remaining())
            vBuf.get(vRowData, 0, vRead)

            for (col in 0 until chromaWidth) {
                nv21[pos++] = vRowData[col * vPixelStride]
                nv21[pos++] = uRowData[col * uPixelStride]
            }
        }

        val yuvImage = YuvImage(nv21, ImageFormat.NV21, width, height, null)
        val out = ByteArrayOutputStream()
        yuvImage.compressToJpeg(Rect(0, 0, width, height), CAMERA_JPEG_QUALITY, out)
        return out.toByteArray()
    }
}
