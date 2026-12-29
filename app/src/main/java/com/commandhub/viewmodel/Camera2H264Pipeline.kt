package com.commandhub.viewmodel

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager as Camera2Manager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.view.Surface
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean

class Camera2H264Pipeline(
    private val context: Context,
    private val cameraId: String,
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private val bitrate: Int,
    private val grayscale: Boolean = false,
    private val aeFpsRange: Range<Int>,
    private val onOutputNal: (ByteArray, Boolean) -> Unit,
    private val onBytesEncoded: ((Int) -> Unit)? = null,
    private val onError: (String) -> Unit,
) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as? Camera2Manager
    private val handlerThread = HandlerThread("camera2-h264").apply { start() }
    private val cameraHandler = Handler(handlerThread.looper)
    private val lock = Any()
    private val running = AtomicBoolean(false)

    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var requestBuilder: CaptureRequest.Builder? = null
    @Volatile private var spsPpsData: ByteArray? = null

    private fun surfaceCapableEncoders(): List<String> {
        return try {
            MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
                .filter { it.isEncoder }
                .filter { info ->
                    info.supportedTypes?.any {
                        it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true)
                    } == true
                }
                .filter { info ->
                    try {
                        info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                            .colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    } catch (_: Exception) {
                        false
                    }
                }
                .map { it.name }
                .sortedByDescending { it.contains("qcom", ignoreCase = true) || it.contains("vendor", ignoreCase = true) }
        } catch (e: Exception) {
            Log.w("Camera2H264Pipeline", "Failed to enumerate surface-capable encoders", e)
            emptyList()
        }
    }

    fun getSpsPps(): ByteArray? = spsPpsData

    fun start(): Boolean {
        val manager = cameraManager ?: run {
            onError("Camera2 service unavailable")
            return false
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            onError("CAMERA permission not granted")
            return false
        }
        val parts = cameraId.split(":")
        val logicalId = parts[0]
        val physicalId = parts.getOrNull(1)

        val candidates = surfaceCapableEncoders()
        if (candidates.isEmpty()) {
            onError("No surface-capable H.264 encoder")
            return false
        }
        var encoder: MediaCodec? = null
        var surface: Surface? = null
        for (name in candidates) {
            try {
                val codec = MediaCodec.createByCodecName(name)
                val inputSurface = codec.createInputSurface()
                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                }
                codec.setCallback(object : MediaCodec.Callback() {
                    override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit

                    override fun onOutputBufferAvailable(
                        codec: MediaCodec,
                        index: Int,
                        info: MediaCodec.BufferInfo,
                    ) {
                        try {
                            val buffer = codec.getOutputBuffer(index)
                            if (buffer != null && info.size > 0) {
                                buffer.position(info.offset)
                                buffer.limit(info.offset + info.size)
                                val data = ByteArray(info.size)
                                buffer.get(data)
                                val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                                val isKeyFrame = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                if (isConfig) {
                                    spsPpsData = data
                                    onOutputNal(data, true)
                                } else {
                                    onBytesEncoded?.invoke(data.size)
                                    onOutputNal(data, isKeyFrame)
                                }
                            }
                        } catch (e: Exception) {
                            Log.w("Camera2H264Pipeline", "Output buffer error", e)
                        } finally {
                            try {
                                codec.releaseOutputBuffer(index, false)
                            } catch (e: Exception) {
                                Log.w("Camera2H264Pipeline", "Release output buffer error", e)
                            }
                        }
                    }

                    override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                        Log.d("Camera2H264Pipeline", "Encoder output format: $format")
                    }

                    override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                        if (running.get()) reportError("Encoder error: ${e.message}")
                    }
                })
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
                encoder = codec
                surface = inputSurface
                Log.d("Camera2H264Pipeline", "Using surface-capable H.264 encoder $name")
                break
            } catch (e: Exception) {
                Log.w("Camera2H264Pipeline", "Encoder $name rejected surface input: ${e.message}")
            }
        }
        val activeCodec = encoder
        val activeSurface = surface
        if (activeCodec == null || activeSurface == null) {
            onError("All surface-capable H.264 encoders failed to start")
            return false
        }

        return try {
            codec = activeCodec
            inputSurface = activeSurface
            running.set(true)

            manager.openCamera(logicalId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (!running.get()) {
                        device.close()
                        return
                    }
                    cameraDevice = device
                    createCaptureSession(device, activeSurface, logicalId, physicalId)
                }

                override fun onDisconnected(device: CameraDevice) {
                    if (running.get()) reportError("Camera disconnected: $logicalId")
                }

                override fun onError(device: CameraDevice, error: Int) {
                    if (running.get()) reportError("Camera open error $error on $logicalId")
                }
            }, cameraHandler)
            true
        } catch (e: Exception) {
            Log.e("Camera2H264Pipeline", "Failed to start Camera2 H.264 pipeline", e)
            reportError("Start failed: ${e.message}")
            false
        }
    }

    private fun createCaptureSession(
        device: CameraDevice,
        surface: Surface,
        logicalId: String,
        physicalId: String?,
    ) {
        try {
            val output = OutputConfiguration(surface)
            if (physicalId != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                output.setPhysicalCameraId(physicalId)
            }
            device.createCaptureSessionByOutputConfigurations(
                listOf(output),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (!running.get()) {
                            session.close()
                            return
                        }
                        captureSession = session
                        startRepeating(device, session)
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        reportError("Capture session configuration failed for $logicalId")
                    }

                    override fun onClosed(session: CameraCaptureSession) {
                        if (captureSession === session) captureSession = null
                    }
                },
                cameraHandler,
            )
        } catch (e: Exception) {
            reportError("Capture session creation failed: ${e.message}")
        }
    }

    private fun startRepeating(
        device: CameraDevice,
        session: CameraCaptureSession,
    ) {
        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(inputSurface!!)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, aeFpsRange)
                if (grayscale) {
                    set(CaptureRequest.CONTROL_EFFECT_MODE, CaptureRequest.CONTROL_EFFECT_MODE_MONO)
                }
            }
            synchronized(lock) {
                requestBuilder = builder
                session.setRepeatingRequest(builder.build(), null, cameraHandler)
            }
            Log.d("Camera2H264Pipeline", "Camera2 input-surface repeating request started at ${width}x${height} @ ${fps}FPS")
        } catch (e: Exception) {
            reportError("Repeating request failed: ${e.message}")
        }
    }

    private fun updateRequest(change: CaptureRequest.Builder.() -> Unit): Boolean {
        if (!running.get()) return false
        return try {
            synchronized(lock) {
                val builder = requestBuilder ?: return false
                val session = captureSession ?: return false
                builder.change()
                session.setRepeatingRequest(builder.build(), null, cameraHandler)
                true
            }
        } catch (e: Exception) {
            Log.w("Camera2H264Pipeline", "Failed to update capture request", e)
            false
        }
    }

    fun setFlashlight(enabled: Boolean): Boolean {
        return updateRequest {
            set(CaptureRequest.FLASH_MODE, if (enabled) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
        }
    }

    fun setZoomRatio(ratio: Float): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val characteristics = cameraManager?.getCameraCharacteristics(cameraId.split(":")[0]) ?: return false
        val ranges = characteristics[CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE]
            ?: return false
        val clamped = ratio.coerceIn(ranges.lower, ranges.upper)
        return updateRequest { set(CaptureRequest.CONTROL_ZOOM_RATIO, clamped) }
    }

    fun setExposureCompensation(index: Int): Boolean {
        val characteristics = cameraManager?.getCameraCharacteristics(cameraId.split(":")[0]) ?: return false
        val range = characteristics[CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE] ?: return false
        val clamped = index.coerceIn(range.lower, range.upper)
        return updateRequest { set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, clamped) }
    }

    fun requestKeyframe() {
        try {
            codec?.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            })
        } catch (e: Exception) {
            Log.w("Camera2H264Pipeline", "Could not request keyframe", e)
        }
    }

    private fun reportError(reason: String) {
        Log.e("Camera2H264Pipeline", reason)
        onError(reason)
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        synchronized(lock) {
            try {
                captureSession?.close()
            } catch (e: Exception) {
                Log.w("Camera2H264Pipeline", "Error closing capture session", e)
            }
            captureSession = null
            try {
                cameraDevice?.close()
            } catch (e: Exception) {
                Log.w("Camera2H264Pipeline", "Error closing camera device", e)
            }
            cameraDevice = null
            requestBuilder = null
            try {
                codec?.signalEndOfInputStream()
            } catch (e: Exception) {
                Log.w("Camera2H264Pipeline", "Error signaling end of input stream", e)
            }
            try {
                codec?.stop()
                codec?.release()
            } catch (e: Exception) {
                Log.w("Camera2H264Pipeline", "Error releasing encoder", e)
            }
            codec = null
            inputSurface?.release()
            inputSurface = null
        }
        handlerThread.quitSafely()
    }
}
