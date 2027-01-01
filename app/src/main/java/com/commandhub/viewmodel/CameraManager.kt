package com.commandhub.viewmodel

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager as Camera2Manager
import android.hardware.camera2.CaptureRequest
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.serialization.Serializable
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Arrays
import kotlin.math.abs
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@Serializable
data class CameraStats(
    val activeCameraId: String? = null,
    val resolution: String? = null,
    val analyzedResolution: String? = null,
    val h264Pipeline: String = "camerax",
    val grayscaleMode: String = "off",
    val monoEffectSupported: Boolean? = null,
    val locksApplied: Boolean = false,
    val targetFps: Int = 0,
    val selectedFpsRange: String? = null,
    val targetFpsApplied: Boolean = true,
    val currentFps: Float = 0f,
    val analyzerFps: Float = 0f,
    val encodedFps: Float = 0f,
    val avgCopyUs: Float = 0f,
    val totalFramesCaptured: Long = 0L,
    val totalFramesDropped: Long = 0L,
    val throttleDrops: Long = 0L,
    val encoderBusyDrops: Long = 0L,
    val queueDrops: Long = 0L,
    val totalBytesStreamed: Long = 0L,
    val bitrateBps: Long = 0L,
    val activeViewers: Int = 0,
    val zoomRatio: Float = 1.0f,
    val minZoomRatio: Float = 1.0f,
    val maxZoomRatio: Float = 1.0f,
    val exposureIndex: Int = 0,
    val minExposureIndex: Int = 0,
    val maxExposureIndex: Int = 0,
    val torchEnabled: Boolean = false,
    // Additive truthful-state fields (2026-12-30). Server answering
    // is not streaming: streaming requires a live pipeline AND a
    // frame within the last 3s.
    val streaming: Boolean = false,
    val lastFrameAgeMs: Long = -1L,
    val activityForeground: Boolean = false,
    val processUptimeMs: Long = 0L,
    val lastError: String? = null,
    val grayscaleModeRequested: String = "off",
    val torchRequested: Boolean = false,
    val torchApplied: Boolean? = null,
    // Frame-age clock identification (Camera2 pipeline; 0 = none yet).
    val lastPresentationTimeUs: Long = 0L,
    val lastElapsedRealtimeNs: Long = 0L,
    val lastUptimeMs: Long = 0L,
    // Manual exposure requested vs actually applied (CameraX
    // fallback ignores it; applied=false there, never silent).
    val manualExposureMsRequested: Double = 0.0,
    val manualIsoRequested: Int = 0,
    val manualExposureApplied: Boolean = false,
)

@Serializable
data class Resolution(val width: Int, val height: Int) {
    override fun toString(): String = "${width}x$height"
}

@Serializable
data class CameraInfo(
    val id: String,
    val facing: String,
    val type: String,
    val focalLength: Float,
    val isPhysical: Boolean = true,
    val supportedResolutions: List<Resolution> = emptyList(),
)

@Serializable
data class FpsRange(val lower: Int, val upper: Int)

@Serializable
data class YuvOutputSize(
    val width: Int,
    val height: Int,
    val minFrameDurationNs: Long,
)

@Serializable
data class SizeRateSupport(
    val width: Int,
    val height: Int,
    val fps: Int,
    val supported: Boolean,
)

@Serializable
data class FrameRateRangeForSize(
    val width: Int,
    val height: Int,
    val minFps: Double,
    val maxFps: Double,
)

@Serializable
data class H264EncoderCapabilities(
    val name: String,
    val sizeAndRateSupport: List<SizeRateSupport> = emptyList(),
    val supportedFrameRates: List<FrameRateRangeForSize> = emptyList(),
    val colorFormats: List<Int> = emptyList(),
)

@Serializable
data class CameraCapabilities(
    val deviceManufacturer: String,
    val deviceModel: String,
    val cameraId: String,
    val facing: String,
    val type: String,
    val yuvOutputSizes: List<YuvOutputSize> = emptyList(),
    val aeAvailableFpsRanges: List<FpsRange> = emptyList(),
    val h264Encoders: List<H264EncoderCapabilities> = emptyList(),
    val highSpeedVideoSizes: List<String> = emptyList(),
    val availableCapabilities: List<Int> = emptyList(),
    val sensorExposureRangeNs: String? = null,
    val sensorSensitivityRange: String? = null,
    val streamUseCases: List<Long> = emptyList(),
    val activePipeline: String = "idle",
    val analyzedResolution: String? = null,
)

internal fun selectAeFpsRange(available: Collection<FpsRange>, fps: Int): FpsRange? {
    if (available.isEmpty()) return null
    // Exact range first, then range capped at fps, then narrowest
    // containing range. A containing range like 7-30 does NOT cap
    // at 20 by itself: pipeline adds SENSOR_FRAME_DURATION then.
    return available.minWithOrNull(
        compareBy<FpsRange> { range ->
            when {
                range.lower == fps && range.upper == fps -> 0
                range.upper == fps && fps >= range.lower -> 1
                fps >= range.lower && fps <= range.upper -> 2
                else -> 3
            }
        }.thenBy { minOf(abs(it.lower - fps), abs(it.upper - fps)) }
            .thenBy { it.upper - it.lower }
    )
}

internal fun needsFrameDurationCap(range: FpsRange?, fps: Int): Boolean =
    range != null && range.upper > fps

internal fun supportsCamera2SurfacePath(
    capabilities: CameraCapabilities,
    width: Int,
    height: Int,
    fps: Int,
): Boolean {
    val isHighRes = width.toLong() * height >= 1920L * 1440
    val hasYuvSize = capabilities.yuvOutputSizes.any { it.width == width && it.height == height }
    val hasAeRange = capabilities.aeAvailableFpsRanges.any { fps >= it.lower && fps <= it.upper }
    val hasCodec = capabilities.h264Encoders.any { encoder ->
        encoder.sizeAndRateSupport.any {
            it.width == width && it.height == height && it.fps == fps && it.supported
        }
    }
    return isHighRes && hasYuvSize && hasAeRange && hasCodec
}

internal fun resolveAnalysisSize(supported: Collection<Resolution>, width: Int, height: Int): Resolution {
    supported.firstOrNull { it.width == width && it.height == height }?.let { return it }
    val targetAspect = width.toDouble() / height
    val targetArea = width.toDouble() * height
    return supported.minWithOrNull(
        compareBy<Resolution> { size ->
            if ((size.width >= size.height) == (width >= height)) 0 else 1
        }.thenBy { size ->
            abs(size.width.toDouble() / size.height - targetAspect)
        }.thenBy { size ->
            abs(size.width.toDouble() * size.height - targetArea)
        }
    ) ?: Resolution(width, height)
}

class CameraManager(private val context: Context) {

    companion object {
        const val MAX_VIEWERS = 10
        const val VIEWER_IDLE_TIMEOUT_MS = 10_000L
        private val PROBE_FPS_CANDIDATES = listOf(15, 30, 60)
    }

    private var cameraProvider: ProcessCameraProvider? = null
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private val encodeExecutor = Executors.newSingleThreadExecutor()
    private val encoding = AtomicBoolean(false)
    private val recycledNv21Buffer = AtomicReference<ByteArray?>(null)
    private val encodeOutputStream = ByteArrayOutputStream(256 * 1024)
    private val cameraFlows = ConcurrentHashMap<String, MutableSharedFlow<ByteArray>>()
    private val h264Flows = ConcurrentHashMap<String, MutableSharedFlow<ByteArray>>()
    @Volatile private var h264Encoder: HardwareH264Encoder? = null
    @Volatile private var camera2Pipeline: Camera2H264Pipeline? = null
    @Volatile private var activeH264Pipeline: String = "camerax"
    @Volatile private var activeH264Config: String? = null
    @Volatile private var lastLifecycleOwner: LifecycleOwner? = null
    @Volatile private var lastError: String? = null
    @Volatile private var lastEncodedFrameAtMs: Long = 0L
    @Volatile private var grayscaleModeRequested: String = "off"
    @Volatile private var manualExposureMsRequested: Double = 0.0
    @Volatile private var manualIsoRequested: Int = 0
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var activeCameraId: String? = null
    @Volatile private var activeResolution: Resolution? = null
    @Volatile private var activeAnalyzedResolution: Resolution? = null
    @Volatile private var activeFps: Int = 30
    @Volatile private var selectedFpsRange: String? = null
    @Volatile private var targetFpsApplied: Boolean = true
    @Volatile private var targetFpsControlEnabled: Boolean = true
    private var activeGrayscale: Boolean = false
    private var activeRawGray: Boolean = false
    private var activeQuality: Int = 50
    private var lastFrameTimeMs: Long = 0L
    @Volatile private var boundCamera: Camera? = null
    private var isFlashlightOn = false

    private var totalFramesCaptured = 0L
    private var totalFramesDropped = 0L
    private var throttleDrops = 0L
    private var encoderBusyDrops = 0L
    private var queueDrops = 0L
    private var totalBytesStreamed = 0L
    private var lastFpsCalcTime = SystemClock.elapsedRealtime()
    private var framesInLastWindow = 0
    private var bytesInLastWindow = 0L
    private var analyzerFramesInWindow = 0
    private var encodedFramesInWindow = 0
    private var currentCalculatedFps = 0f
    private var currentAnalyzerFps = 0f
    private var currentEncodedFps = 0f
    private var currentAvgCopyUs = 0f
    private var copyTimeUsSum = 0L
    private var copyTimeCount = 0
    private var currentCalculatedBitrate = 0L
    private val viewers = ConcurrentHashMap<Long, Long>()
    private val nextViewerId = AtomicLong(0L)
    private val viewerCleanupHandler = Handler(Looper.getMainLooper())
    private var consecutiveEmptyChecks = 0

    init {
        viewerCleanupHandler.postDelayed(object : Runnable {
            override fun run() {
                purgeStaleViewers()
                viewerCleanupHandler.postDelayed(this, 5000L)
            }
        }, 5000L)
    }

    fun purgeStaleViewers() {
        val cutoff = SystemClock.elapsedRealtime() - VIEWER_IDLE_TIMEOUT_MS
        viewers.entries.removeAll { entry -> entry.value < cutoff }
        if (viewers.isEmpty()) {
            consecutiveEmptyChecks++
            if (consecutiveEmptyChecks >= 3 && boundCamera != null) {
                Log.i("CameraManager", "No active viewers for 15s. Releasing camera resources.")
                stopStreaming()
            }
        } else {
            consecutiveEmptyChecks = 0
        }
    }

    fun acquireViewer(): Long? {
        purgeStaleViewers()
        if (viewers.size >= MAX_VIEWERS) return null
        val id = nextViewerId.incrementAndGet()
        viewers[id] = SystemClock.elapsedRealtime()
        consecutiveEmptyChecks = 0
        restartCameraIfNeeded()
        return id
    }

    fun touchViewer(id: Long) {
        viewers[id] = SystemClock.elapsedRealtime()
        consecutiveEmptyChecks = 0
        restartCameraIfNeeded()
    }

    private fun restartCameraIfNeeded() {
        if (boundCamera == null && camera2Pipeline == null && activeCameraId != null && activeH264Config == null) {
            mainHandler.post {
                if (boundCamera == null && camera2Pipeline == null && activeH264Config == null) {
                    val owner = lastLifecycleOwner ?: return@post
                    val id = activeCameraId ?: return@post
                    val res = activeResolution ?: Resolution(640, 480)
                    startCamera(owner, id, res.width, res.height, activeFps, activeQuality, activeGrayscale)
                }
            }
        }
    }

    fun releaseViewer(id: Long) {
        viewers.remove(id)
    }

    fun recordFrameProcessed(bytes: Int) {
        lastEncodedFrameAtMs = SystemClock.elapsedRealtime()
        totalFramesCaptured++
        totalBytesStreamed += bytes
        framesInLastWindow++
        encodedFramesInWindow++
        bytesInLastWindow += bytes
    }

    fun recordAnalyzerFrame() {
        analyzerFramesInWindow++
    }

    fun recordCopyTimeUs(micros: Long) {
        copyTimeUsSum += micros
        copyTimeCount++
    }

    fun recordFrameDropped() {
        totalFramesDropped++
    }

    fun recordThrottleDrop() {
        totalFramesDropped++
        throttleDrops++
    }

    fun recordEncoderBusyDrop() {
        totalFramesDropped++
        encoderBusyDrops++
    }

    fun recordQueueDrop() {
        totalFramesDropped++
        queueDrops++
    }

    private fun refreshFps() {
        val now = SystemClock.elapsedRealtime()
        val dt = now - lastFpsCalcTime
        if (dt >= 1000L) {
            currentCalculatedFps = (framesInLastWindow * 1000f) / dt
            currentAnalyzerFps = (analyzerFramesInWindow * 1000f) / dt
            currentEncodedFps = (encodedFramesInWindow * 1000f) / dt
            currentAvgCopyUs = if (copyTimeCount > 0) copyTimeUsSum.toFloat() / copyTimeCount else 0f
            currentCalculatedBitrate = (bytesInLastWindow * 8 * 1000L) / dt
            framesInLastWindow = 0
            bytesInLastWindow = 0L
            analyzerFramesInWindow = 0
            encodedFramesInWindow = 0
            copyTimeUsSum = 0L
            copyTimeCount = 0
            lastFpsCalcTime = now
        }
    }

    fun setTargetFpsControlEnabled(enabled: Boolean) {
        targetFpsControlEnabled = enabled
        Log.i("CameraManager", "Target FPS control ${if (enabled) "enabled" else "disabled (manual fallback)"}")
    }

    fun setZoomRatio(ratio: Float): Boolean {
        camera2Pipeline?.let { return it.setZoomRatio(ratio) }
        return try {
            val camera = boundCamera ?: return false
            val zoomState = camera.cameraInfo.zoomState.value ?: return false
            val clampedRatio = ratio.coerceIn(zoomState.minZoomRatio, zoomState.maxZoomRatio)
            camera.cameraControl.setZoomRatio(clampedRatio)
            true
        } catch (e: Exception) {
            Log.w("CameraManager", "Failed to set zoom ratio", e)
            false
        }
    }

    fun setExposureCompensation(index: Int): Boolean {
        camera2Pipeline?.let { return it.setExposureCompensation(index) }
        return try {
            val camera = boundCamera ?: return false
            val exposureState = camera.cameraInfo.exposureState
            if (!exposureState.isExposureCompensationSupported) return false
            val clamped = index.coerceIn(exposureState.exposureCompensationRange.lower, exposureState.exposureCompensationRange.upper)
            camera.cameraControl.setExposureCompensationIndex(clamped)
            true
        } catch (e: Exception) {
            Log.w("CameraManager", "Failed to set exposure compensation", e)
            false
        }
    }

    fun getCameraStats(): CameraStats {
        val zoom = boundCamera?.cameraInfo?.zoomState?.value
        val exposure = boundCamera?.cameraInfo?.exposureState
        purgeStaleViewers()
        refreshFps()
        val totalViewers = viewers.size
        val nowMs = SystemClock.elapsedRealtime()
        val lastFrameAgeMs =
            if (lastEncodedFrameAtMs > 0L) nowMs - lastEncodedFrameAtMs else -1L
        val pipelineLive = camera2Pipeline != null || boundCamera != null

        return CameraStats(
            activeCameraId = activeCameraId,
            resolution = activeResolution?.toString(),
            analyzedResolution = activeAnalyzedResolution?.toString(),
            h264Pipeline = activeH264Pipeline,
            grayscaleMode = camera2Pipeline?.grayscaleMode ?: "off",
            monoEffectSupported = camera2Pipeline?.monoEffectSupported,
            locksApplied = camera2Pipeline?.locksApplied ?: false,
            targetFps = activeFps,
            selectedFpsRange = selectedFpsRange,
            targetFpsApplied = targetFpsApplied,
            currentFps = currentCalculatedFps,
            analyzerFps = currentAnalyzerFps,
            encodedFps = currentEncodedFps,
            avgCopyUs = currentAvgCopyUs,
            totalFramesCaptured = totalFramesCaptured,
            totalFramesDropped = totalFramesDropped,
            throttleDrops = throttleDrops,
            encoderBusyDrops = encoderBusyDrops,
            queueDrops = queueDrops,
            totalBytesStreamed = totalBytesStreamed,
            bitrateBps = currentCalculatedBitrate,
            activeViewers = totalViewers,
            zoomRatio = zoom?.zoomRatio ?: 1f,
            minZoomRatio = zoom?.minZoomRatio ?: 1f,
            maxZoomRatio = zoom?.maxZoomRatio ?: 1f,
            exposureIndex = exposure?.exposureCompensationIndex ?: 0,
            minExposureIndex = exposure?.exposureCompensationRange?.lower ?: 0,
            maxExposureIndex = exposure?.exposureCompensationRange?.upper ?: 0,
            torchEnabled = isFlashlightOn,
            streaming = pipelineLive && lastFrameAgeMs in 0..3000L,
            lastFrameAgeMs = lastFrameAgeMs,
            activityForeground = lastLifecycleOwner?.lifecycle?.currentState
                ?.isAtLeast(Lifecycle.State.STARTED) == true,
            processUptimeMs = nowMs - android.os.Process.getStartElapsedRealtime(),
            lastError = lastError,
            grayscaleModeRequested = grayscaleModeRequested,
            torchRequested = isFlashlightOn,
            torchApplied = camera2Pipeline?.torchApplied,
            lastPresentationTimeUs = camera2Pipeline?.lastPresentationTimeUs ?: 0L,
            lastElapsedRealtimeNs = camera2Pipeline?.lastElapsedRealtimeNs ?: 0L,
            lastUptimeMs = camera2Pipeline?.lastUptimeMs ?: 0L,
            manualExposureMsRequested = manualExposureMsRequested,
            manualIsoRequested = manualIsoRequested,
            manualExposureApplied = camera2Pipeline?.manualExposureApplied ?: false,
        )
    }

    fun setFlashlight(enabled: Boolean) {
        isFlashlightOn = enabled
        camera2Pipeline?.setFlashlight(enabled)
        if (enabled && camera2Pipeline != null) return
        // Off must also clear system torch mode: torch may have been
        // turned on via setTorchMode before the pipeline existed, and
        // FLASH_MODE_OFF in the repeating request does not clear that
        // (Galaxy 2027-01-01: stats torchEnabled=false, light still on).
        try {
            boundCamera?.cameraControl?.enableTorch(enabled)
        } catch (e: Exception) {
            Log.w("CameraManager", "Could not set torch via CameraX", e)
        }
        try {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as Camera2Manager
            val backCameraId = manager.cameraIdList.firstOrNull { id ->
                val c = manager.getCameraCharacteristics(id)
                c[CameraCharacteristics.FLASH_INFO_AVAILABLE] == true &&
                c[CameraCharacteristics.LENS_FACING] == CameraCharacteristics.LENS_FACING_BACK
            } ?: manager.cameraIdList.firstOrNull()

            backCameraId?.let { id ->
                manager.setTorchMode(id, enabled)
            }
        } catch (e: Exception) {
            Log.w("CameraManager", "Could not set torch via setTorchMode", e)
        }
    }

    fun isFlashlightOn(): Boolean = isFlashlightOn

    init {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener(
            {
                try {
                    cameraProvider = future.get()
                    lastLifecycleOwner?.let { owner ->
                        activeCameraId?.let { id ->
                            val res = activeResolution ?: Resolution(640, 480)
                            startCamera(owner, id, res.width, res.height, activeFps)
                        }
                    }
                } catch (e: Exception) {
                    Log.e("CameraManager", "Failed to initialize CameraProvider", e)
                }
            },
            ContextCompat.getMainExecutor(context),
        )
    }

    fun setLifecycleOwner(lifecycleOwner: LifecycleOwner) {
        lastLifecycleOwner = lifecycleOwner
        activeCameraId?.let { id ->
            val res = activeResolution ?: Resolution(640, 480)
            startCamera(lifecycleOwner, id, res.width, res.height, activeFps)
        }
    }

    fun isReady(): Boolean = cameraProvider != null

    fun getFlow(
        cameraId: String,
        width: Int = 640,
        height: Int = 480,
        fps: Int = 30,
        quality: Int = 50,
        grayscale: Boolean = false,
        rawGray: Boolean = false
    ): SharedFlow<ByteArray> {
        val flowKey = "$cameraId:$width:$height:$fps:$quality:$grayscale:$rawGray"
        val flow = cameraFlows.computeIfAbsent(flowKey) {
            MutableSharedFlow(
                replay = 0,
                extraBufferCapacity = 2,
                onBufferOverflow = BufferOverflow.DROP_OLDEST,
            )
        }
        
        mainHandler.post {
            lastLifecycleOwner?.let { owner ->
                if ((activeCameraId != cameraId) || (activeResolution?.width != width) || (activeResolution?.height != height) || (activeFps != fps) || (activeGrayscale != grayscale) || (activeRawGray != rawGray) || (activeQuality != quality)) {
                    startCamera(owner, cameraId, width, height, fps, quality, grayscale, rawGray)
                }
            }
        }
        
        return flow
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun startCamera(
        lifecycleOwner: LifecycleOwner,
        cameraId: String,
        width: Int = 640,
        height: Int = 480,
        fps: Int = 30,
        quality: Int = 50,
        grayscale: Boolean = false,
        rawGray: Boolean = false
    ) {
        if (boundCamera != null && activeCameraId == cameraId && activeResolution?.width == width && activeResolution?.height == height && activeFps == fps && activeGrayscale == grayscale && activeRawGray == rawGray && activeQuality == quality && lastLifecycleOwner == lifecycleOwner) {
            return
        }

        lastLifecycleOwner = lifecycleOwner
        activeCameraId = cameraId
        activeResolution = Resolution(width, height)
        activeFps = fps
        activeGrayscale = grayscale
        activeRawGray = rawGray
        activeQuality = quality
        activeH264Config = null
        activeH264Pipeline = "camerax"
        activeAnalyzedResolution = null
        lastFrameTimeMs = 0L

        camera2Pipeline?.stop()
        camera2Pipeline = null
        h264Encoder?.stop()
        h264Encoder = null

        val provider = cameraProvider ?: return
        
        // Stop everything else first to avoid conflicts - ensures only ONE camera/res/fps is active
        provider.unbindAll()

        val flowKey = "$cameraId:$width:$height:$fps:$quality:$grayscale:$rawGray"
        val flow = cameraFlows.computeIfAbsent(flowKey) {
            MutableSharedFlow(replay = 0, extraBufferCapacity = 2, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        }

        val parts = cameraId.split(":")
        val logicalId = parts[0]
        
        val builder = ImageAnalysis.Builder()
            .setBackpressureStrategy(STRATEGY_KEEP_ONLY_LATEST)

        val extender = Camera2Interop.Extender(builder)
        if (parts.size == 2 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            extender.setPhysicalCameraId(parts[1])
        }
        val resolved = configureAnalysis(builder, extender, cameraId, width, height, fps)

        val analysis = builder.build()
        analysis.setAnalyzer(cameraExecutor) { image ->
            processImage(image, flow, resolved.width, resolved.height, fps, quality, grayscale, rawGray)
        }

        val selector = CameraSelector.Builder()
            .addCameraFilter { infos ->
                infos.filter { Camera2CameraInfo.from(it).cameraId == logicalId }
            }
            .build()

        try {
            boundCamera = provider.bindToLifecycle(lifecycleOwner, selector, analysis)
            if (isFlashlightOn) {
                try { boundCamera?.cameraControl?.enableTorch(true) } catch (_: Exception) {}
            }
            Log.d("CameraManager", "Bound camera $cameraId at $resolved @ ${fps}FPS (AE $selectedFpsRange)")
        } catch (e: Exception) {
            Log.e("CameraManager", "Failed to bind camera $cameraId", e)
        }
    }

    fun getCameraInfos(): List<CameraInfo> {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as Camera2Manager
        val result = mutableListOf<CameraInfo>()

        manager.cameraIdList.forEach { id ->
            try {
                val c = manager.getCameraCharacteristics(id)
                val facingInt = c[CameraCharacteristics.LENS_FACING]
                val facing = when (facingInt) {
                    CameraCharacteristics.LENS_FACING_FRONT -> "Front"
                    CameraCharacteristics.LENS_FACING_BACK -> "Back"
                    else -> "External"
                }

                val focalLengths = c[CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]
                val focal = focalLengths?.maxOrNull() ?: 0f
                val type = when {
                    focal < 2.2f -> "UltraWide"
                    focal < 5.8f -> "Wide"
                    else -> "Telephoto"
                }

                val capabilities = c[CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES]
                val isLogical = capabilities?.any { it == 11 } == true

                val map = c[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]
                val resolutions = map?.getOutputSizes(ImageFormat.YUV_420_888)?.asSequence()?.map { 
                    Resolution(it.width, it.height) 
                }?.sortedByDescending { it.width * it.height }?.toList() ?: emptyList()

                result.add(CameraInfo(id, facing, type, focal, !isLogical, resolutions))

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && isLogical) {
                    c.physicalCameraIds.forEach { pId ->
                        val pC = manager.getCameraCharacteristics(pId)
                        val pFocal = pC[CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]?.maxOrNull() ?: 0f
                        val pType = when {
                            pFocal < 2.2f -> "UltraWide"
                            pFocal < 5.8f -> "Wide"
                            else -> "Telephoto"
                        }
                        val pMap = pC[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]
                        val pResolutions = pMap?.getOutputSizes(ImageFormat.YUV_420_888)?.asSequence()?.map { 
                            Resolution(it.width, it.height) 
                        }?.sortedByDescending { it.width * it.height }?.toList() ?: emptyList()
                        
                        result.add(CameraInfo("$id:$pId", facing, "$pType (Sensor $pId)", pFocal, isPhysical = true, pResolutions))
                    }
                }
            } catch (e: Exception) {
                Log.e("CameraManager", "Error querying camera $id", e)
            }
        }
        return result.distinctBy { it.id }
    }

    fun getDeviceName(): String = "${Build.MANUFACTURER} ${Build.MODEL}"

    private fun getSupportedYuvSizes(cameraId: String): List<Resolution> {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? Camera2Manager ?: return emptyList()
        return try {
            manager.getCameraCharacteristics(cameraId)[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]
                ?.getOutputSizes(ImageFormat.YUV_420_888)
                ?.map { Resolution(it.width, it.height) }
                .orEmpty()
        } catch (e: Exception) {
            Log.w("CameraManager", "Cannot read YUV sizes for $cameraId", e)
            emptyList()
        }
    }

    private fun getAvailableFpsRanges(cameraId: String): List<FpsRange> {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? Camera2Manager ?: return emptyList()
        return try {
            manager.getCameraCharacteristics(cameraId)[CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES]
                ?.map { FpsRange(it.lower, it.upper) }
                .orEmpty()
        } catch (e: Exception) {
            Log.w("CameraManager", "Cannot read AE FPS ranges for $cameraId", e)
            emptyList()
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun configureAnalysis(
        builder: ImageAnalysis.Builder,
        extender: Camera2Interop.Extender<*>,
        cameraId: String,
        width: Int,
        height: Int,
        fps: Int,
    ): Resolution {
        val supported = getSupportedYuvSizes(cameraId)
        val resolved = resolveAnalysisSize(supported, width, height)
        if (resolved.width != width || resolved.height != height) {
            Log.w("CameraManager", "Requested ${width}x${height} unsupported for $cameraId; using $resolved")
        }
        builder.setResolutionSelector(
            ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(Size(resolved.width, resolved.height), ResolutionStrategy.FALLBACK_RULE_NONE)
                )
                .build()
        )

        if (!targetFpsControlEnabled) {
            targetFpsApplied = false
            Log.i("CameraManager", "Manual fallback active: AE target FPS range not applied")
            return resolved
        }

        val range = selectAeFpsRange(getAvailableFpsRanges(cameraId), fps)
        if (range == null) {
            targetFpsApplied = false
            Log.w("CameraManager", "No supported AE FPS range for $fps on $cameraId; leaving default")
            return resolved
        }
        try {
            extender.setCaptureRequestOption(
                CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                Range(range.lower, range.upper)
            )
            selectedFpsRange = "${range.lower}-${range.upper}"
            targetFpsApplied = true
            Log.d("CameraManager", "Selected AE FPS range ${range.lower}-${range.upper} for request $fps")
        } catch (e: Exception) {
            targetFpsApplied = false
            Log.w("CameraManager", "Could not set AE target FPS range", e)
        }
        return resolved
    }

    fun getCameraCapabilities(cameraId: String): CameraCapabilities? {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? Camera2Manager ?: return null
        val characteristics = try {
            manager.getCameraCharacteristics(cameraId)
        } catch (e: Exception) {
            Log.w("CameraManager", "Camera $cameraId not found while probing capabilities", e)
            return null
        }

        val facing = when (characteristics[CameraCharacteristics.LENS_FACING]) {
            CameraCharacteristics.LENS_FACING_FRONT -> "Front"
            CameraCharacteristics.LENS_FACING_BACK -> "Back"
            else -> "External"
        }
        val focal = characteristics[CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]?.maxOrNull() ?: 0f
        val type = when {
            focal < 2.2f -> "UltraWide"
            focal < 5.8f -> "Wide"
            else -> "Telephoto"
        }

        val map = characteristics[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]
        val yuvSizes = map?.getOutputSizes(ImageFormat.YUV_420_888)?.toList().orEmpty()
        val yuvOutputSizes = yuvSizes.map { size ->
            val minFrameDurationNs = try {
                map?.getOutputMinFrameDuration(ImageFormat.YUV_420_888, size) ?: 0L
            } catch (e: Exception) {
                Log.w("CameraManager", "No min frame duration for ${size.width}x${size.height}", e)
                0L
            }
            YuvOutputSize(size.width, size.height, minFrameDurationNs)
        }

        val aeAvailableFpsRanges = characteristics[CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES]
            ?.map { FpsRange(it.lower, it.upper) }
            .orEmpty()

        val pipeline = when {
            camera2Pipeline != null -> "camera2-surface"
            activeH264Config != null -> "h264"
            boundCamera != null -> "jpeg"
            else -> "idle"
        }

        return CameraCapabilities(
            deviceManufacturer = Build.MANUFACTURER,
            deviceModel = Build.MODEL,
            cameraId = cameraId,
            facing = facing,
            type = type,
            yuvOutputSizes = yuvOutputSizes,
            aeAvailableFpsRanges = aeAvailableFpsRanges,
            h264Encoders = probeH264Encoders(yuvSizes),
            highSpeedVideoSizes = map?.highSpeedVideoSizes?.map { size ->
                size.toString() + " fps=" + map.getHighSpeedVideoFpsRangesFor(size).joinToString(",")
            }.orEmpty(),
            availableCapabilities = characteristics[CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES]?.toList().orEmpty(),
            sensorExposureRangeNs = characteristics[CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE]?.toString(),
            sensorSensitivityRange = characteristics[CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE]?.toString(),
            streamUseCases = if (android.os.Build.VERSION.SDK_INT >= 33) characteristics[CameraCharacteristics.SCALER_AVAILABLE_STREAM_USE_CASES]?.toList().orEmpty() else emptyList(),
            activePipeline = pipeline,
            analyzedResolution = activeAnalyzedResolution?.toString(),
        )
    }

    private fun probeH264Encoders(yuvSizes: List<Size>): List<H264EncoderCapabilities> {
        val result = mutableListOf<H264EncoderCapabilities>()
        try {
            val codecInfos = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
            for (info in codecInfos) {
                if (!info.isEncoder) continue
                val supportsAvc = info.supportedTypes?.any {
                    it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true)
                } == true
                if (!supportsAvc) continue

                val avcCapabilities = try {
                    info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                } catch (e: Exception) {
                    Log.w("CameraManager", "Cannot read H.264 capabilities for ${info.name}", e)
                    null
                } ?: continue
                val videoCapabilities = avcCapabilities.videoCapabilities ?: continue

                val sizeAndRateSupport = mutableListOf<SizeRateSupport>()
                val supportedFrameRates = mutableListOf<FrameRateRangeForSize>()
                for (size in yuvSizes) {
                    var anySupported = false
                    for (fps in PROBE_FPS_CANDIDATES) {
                        val supported = try {
                            videoCapabilities.areSizeAndRateSupported(size.width, size.height, fps.toDouble())
                        } catch (_: Exception) {
                            false
                        }
                        if (supported) anySupported = true
                        sizeAndRateSupport.add(SizeRateSupport(size.width, size.height, fps, supported))
                    }
                    if (!anySupported) continue
                    val range = try {
                        videoCapabilities.getSupportedFrameRatesFor(size.width, size.height)
                    } catch (e: Exception) {
                        Log.w("CameraManager", "Frame-rate range probe failed for ${size.width}x${size.height}", e)
                        null
                    }
                    if (range != null) {
                        supportedFrameRates.add(
                            FrameRateRangeForSize(size.width, size.height, range.lower, range.upper)
                        )
                    }
                }
                result.add(
                    H264EncoderCapabilities(
                        name = info.name,
                        sizeAndRateSupport = sizeAndRateSupport,
                        supportedFrameRates = supportedFrameRates,
                        colorFormats = avcCapabilities.colorFormats.toList(),
                    )
                )
            }
        } catch (e: Exception) {
            Log.w("CameraManager", "Failed to enumerate H.264 encoders", e)
        }
        return result
    }

    private fun copyYuv420ToNv21(imageProxy: ImageProxy, nv21: ByteArray, grayscale: Boolean = false) {
        val imgW = imageProxy.width
        val imgH = imageProxy.height
        val yPlane = imageProxy.planes[0]
        val uPlane = imageProxy.planes[1]
        val vPlane = imageProxy.planes[2]

        val yBuffer = yPlane.buffer
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer

        val yRowStride = yPlane.rowStride
        val uvRowStride = uPlane.rowStride
        val uvPixelStride = uPlane.pixelStride

        var nv21Offset = 0
        if (yRowStride == imgW) {
            yBuffer.get(nv21, 0, imgW * imgH)
            nv21Offset = imgW * imgH
        } else {
            for (row in 0 until imgH) {
                yBuffer.position(row * yRowStride)
                yBuffer.get(nv21, nv21Offset, imgW)
                nv21Offset += imgW
            }
        }

        if (grayscale) {
            Arrays.fill(nv21, nv21Offset, nv21.size, 128.toByte())
            return
        }

        val uvHeight = imgH / 2
        val uvWidth = imgW / 2
        val uPos = uBuffer.position()
        val vPos = vBuffer.position()

        for (row in 0 until uvHeight) {
            val rowStart = row * uvRowStride
            for (col in 0 until uvWidth) {
                val uvOffset = rowStart + col * uvPixelStride
                val vVal = if (vPos + uvOffset < vBuffer.limit()) vBuffer.get(vPos + uvOffset) else 128.toByte()
                val uVal = if (uPos + uvOffset < uBuffer.limit()) uBuffer.get(uPos + uvOffset) else 128.toByte()
                nv21[nv21Offset++] = vVal
                nv21[nv21Offset++] = uVal
            }
        }
    }

    private fun processImage(
        imageProxy: ImageProxy,
        flow: MutableSharedFlow<ByteArray>,
        targetWidth: Int,
        targetHeight: Int,
        targetFps: Int,
        quality: Int = 30,
        grayscale: Boolean = false,
        rawGray: Boolean = false
    ) {
        try {
            recordAnalyzerFrame()
            if (flow.subscriptionCount.value == 0) {
                imageProxy.close()
                return
            }
            val now = SystemClock.elapsedRealtime()
            val minIntervalMs = if (targetFps > 0) 1000L / targetFps else 0L
            if (minIntervalMs > 0 && (now - lastFrameTimeMs) < minIntervalMs) {
                imageProxy.close()
                recordThrottleDrop()
                return
            }

            val imgW = imageProxy.width
            val imgH = imageProxy.height
            activeAnalyzedResolution = Resolution(imgW, imgH)

            if (rawGray) {
                // Copy the Y plane directly into one exact-size array.
                // Going through a full NV21 buffer plus a copy allocated
                // 30 MB per 4000x3000 frame and OOM-crashed the app
                // (256 MB heap) during corner-deviation capture.
                val yPlane = imageProxy.planes[0]
                val yBuffer = yPlane.buffer.duplicate()
                val yBytes = ByteArray(imgW * imgH)
                if (yPlane.rowStride == imgW) {
                    yBuffer.get(yBytes, 0, imgW * imgH)
                } else {
                    var offset = 0
                    for (row in 0 until imgH) {
                        yBuffer.position(row * yPlane.rowStride)
                        yBuffer.get(yBytes, offset, imgW)
                        offset += imgW
                    }
                }
                imageProxy.close()
                lastFrameTimeMs = now
                recordFrameProcessed(yBytes.size)
                flow.tryEmit(yBytes)
                return
            }

            val requiredNv21Size = imgW * imgH * 3 / 2
            var nv21 = recycledNv21Buffer.getAndSet(null)
            if (nv21 == null || nv21.size != requiredNv21Size) {
                nv21 = ByteArray(requiredNv21Size)
            }

            copyYuv420ToNv21(imageProxy, nv21, grayscale)

            // Close imageProxy immediately so CameraX analyzer pipeline can proceed
            imageProxy.close()

            if (encoding.getAndSet(true)) {
                recycledNv21Buffer.set(nv21)
                recordEncoderBusyDrop()
                return // encoder busy -> drop this frame without updating lastFrameTimeMs
            }

            lastFrameTimeMs = now

            val nv21Buf = nv21
            val jpegQuality = quality.coerceIn(10, 100)
            encodeExecutor.execute {
                try {
                    val yuv = YuvImage(nv21Buf, ImageFormat.NV21, imgW, imgH, null)
                    encodeOutputStream.reset()
                    yuv.compressToJpeg(Rect(0, 0, imgW, imgH), jpegQuality, encodeOutputStream)
                    val bytes = encodeOutputStream.toByteArray()
                    recordFrameProcessed(bytes.size)
                    flow.tryEmit(bytes)
                } catch (e: Exception) {
                    Log.e("CameraManager", "Encoding error", e)
                } finally {
                    recycledNv21Buffer.set(nv21Buf)
                    encoding.set(false)
                }
            }
        } catch (e: Exception) {
            Log.e("CameraManager", "Processing error", e)
            try {
                imageProxy.close()
            } catch (_: Exception) {}
        }
    }

    fun getH264SpsPps(): ByteArray? = camera2Pipeline?.getSpsPps() ?: h264Encoder?.getSpsPps()

    fun requestH264Keyframe() {
        camera2Pipeline?.requestKeyframe() ?: h264Encoder?.requestKeyframe()
    }

    // One builder for flow key AND active config: when they drifted
    // (manual exposure in flow key only), switching exposure created
    // a new flow nobody fed and the client hung with viewer stuck.
    private fun h264ConfigKey(
        cameraId: String, width: Int, height: Int, fps: Int, bitrate: Int,
        grayscaleMode: String, manualExposureMs: Double, manualIso: Int,
    ) = "$cameraId:$width:$height:$fps:$bitrate:$grayscaleMode:$manualExposureMs:$manualIso"

    fun getH264Flow(
        cameraId: String,
        width: Int = 640,
        height: Int = 480,
        fps: Int = 30,
        bitrate: Int = 2_000_000,
        grayscaleMode: String = "off",
        manualExposureMs: Double = 0.0,
        manualIso: Int = 0
    ): SharedFlow<ByteArray> {
        val flowKey = h264ConfigKey(cameraId, width, height, fps, bitrate, grayscaleMode, manualExposureMs, manualIso)
        val flow = h264Flows.computeIfAbsent(flowKey) {
            // Small drop-oldest buffer: a 32-frame suspend buffer
            // plus the route queue held ~3 s of stale frames on TCL
            // (frame-age header measured it). Live frames are
            // worthless old; drop and resync at next keyframe (1 s).
            MutableSharedFlow(
                replay = 0,
                extraBufferCapacity = 2,
                onBufferOverflow = BufferOverflow.DROP_OLDEST,
            )
        }

        grayscaleModeRequested = grayscaleMode
        manualExposureMsRequested = manualExposureMs
        manualIsoRequested = manualIso
        mainHandler.post {
            val owner = lastLifecycleOwner
            if (owner == null) {
                // Service restarted without activity: flow would
                // silently never emit. Say so in stats.
                lastError = "H.264 requested but no activity/lifecycle owner; camera not streaming"
                Log.w("CameraManager", lastError!!)
            }
            owner?.let { owner ->
                val config = h264ConfigKey(cameraId, width, height, fps, bitrate, grayscaleMode, manualExposureMs, manualIso)
                if (activeH264Config != config || boundCamera == null) {
                    startH264Camera(owner, cameraId, width, height, fps, bitrate, flow, grayscaleMode, manualExposureMs = manualExposureMs, manualIso = manualIso)
                }
            }
        }

        return flow
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun startH264Camera(
        lifecycleOwner: LifecycleOwner,
        cameraId: String,
        width: Int,
        height: Int,
        fps: Int,
        bitrate: Int,
        flow: MutableSharedFlow<ByteArray>,
        grayscaleMode: String = "off",
        forceCameraX: Boolean = false,
        manualExposureMs: Double = 0.0,
        manualIso: Int = 0
    ) {
        val config = h264ConfigKey(cameraId, width, height, fps, bitrate, grayscaleMode, manualExposureMs, manualIso)
        if (activeH264Config == config && (boundCamera != null || camera2Pipeline != null)) return

        camera2Pipeline?.stop()
        camera2Pipeline = null
        h264Encoder?.stop()
        h264Encoder = null
        cameraProvider?.unbindAll()
        boundCamera = null
        activeH264Pipeline = "camerax"

        lastLifecycleOwner = lifecycleOwner
        activeCameraId = cameraId
        activeResolution = Resolution(width, height)
        activeFps = fps
        // Keep shared active state truthful: without this, a later
        // raw/MJPEG request at same res/fps thinks it is already
        // active and never switches (zero frames).
        activeGrayscale = grayscaleMode != "off"
        activeRawGray = false
        activeQuality = 50
        activeH264Config = config
        activeAnalyzedResolution = null
        lastFrameTimeMs = 0L

        // Frame-age header, prepended to every flow message; routes
        // strip it unless the client asked ?timestamps=1. 32 bytes:
        // magic VGTS, version, flags (bit0 config), reserved, seq,
        // capture elapsedRealtime ns, dequeue elapsedRealtime ns.
        // presentationTimeUs clock is mode-dependent on Galaxy (GL:
        // elapsedRealtime, colour/mono/CameraX: monotonic), so
        // normalise to elapsedRealtime here, one clock on the wire.
        val emitSeq = AtomicLong(0)
        val emitNal: (ByteArray, Boolean, Long) -> Unit = { bytes, isConfig, ptsUs ->
            val dequeueNs = SystemClock.elapsedRealtimeNanos()
            val captureNs = when {
                isConfig || ptsUs <= 0L -> 0L
                grayscaleMode == "gl" || ptsUs > SystemClock.uptimeMillis() * 1000L + 10_000_000L -> ptsUs * 1000L // GL/CameraX pts already elapsedRealtime (>> monotonic when sleep offset exists)
                else -> ptsUs * 1000L +
                    (dequeueNs - SystemClock.uptimeMillis() * 1_000_000L)
            }
            val header = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN).apply {
                put("VGTS".toByteArray(Charsets.US_ASCII))
                put(1.toByte())
                put(if (isConfig) 1.toByte() else 0.toByte())
                putShort(0)
                putLong(emitSeq.getAndIncrement())
                putLong(captureNs)
                putLong(dequeueNs)
            }.array()
            if (!flow.tryEmit(header + bytes)) recordQueueDrop()
        }
        val caps = getCameraCapabilities(cameraId)
        val aeRange = selectAeFpsRange(getAvailableFpsRanges(cameraId), fps)
        if (caps != null && aeRange != null && !forceCameraX) {
            val pipeline = Camera2H264Pipeline(
                context,
                cameraId,
                width,
                height,
                fps,
                bitrate,
                grayscaleMode,
                manualExposureMs,
                manualIso,
                Range(aeRange.lower, aeRange.upper),
                onOutputNal = emitNal,
                onBytesEncoded = { bytesSent -> recordFrameProcessed(bytesSent) },
                onError = { reason ->
                    mainHandler.post {
                        fallbackToCameraX(lifecycleOwner, config, cameraId, width, height, fps, bitrate, flow, grayscaleMode, manualExposureMs, manualIso, reason)
                    }
                },
            )
            // Store torch before start so startRepeating applies it
            // in-session; applying after start() raced a null builder.
            pipeline.setFlashlight(isFlashlightOn)
            if (pipeline.start()) {
                camera2Pipeline = pipeline
                lastError = null
                activeH264Pipeline = "camera2-surface"
                activeAnalyzedResolution = Resolution(width, height)
                selectedFpsRange = "${aeRange.lower}-${aeRange.upper}"
                targetFpsApplied = true
                Log.d("CameraManager", "Started Camera2 input-surface H.264 at ${width}x${height} @ ${fps}FPS (AE $selectedFpsRange)")
                val framesAtStart = totalFramesCaptured
                mainHandler.postDelayed({
                    if (camera2Pipeline === pipeline && activeH264Pipeline == "camera2-surface" &&
                        totalFramesCaptured <= framesAtStart
                    ) {
                        fallbackToCameraX(
                            lifecycleOwner, config, cameraId, width, height, fps, bitrate, flow,
                            grayscaleMode, manualExposureMs, manualIso,
                            "no encoded frames within 3s",
                        )
                    }
                }, 3000L)
                return
            }
            pipeline.stop()
            Log.w("CameraManager", "Camera2 input-surface pipeline failed to start; falling back to CameraX")
        }

        val provider = cameraProvider ?: return
        provider.unbindAll()

        val parts = cameraId.split(":")
        val logicalId = parts[0]

        val builder = ImageAnalysis.Builder()
            .setBackpressureStrategy(STRATEGY_KEEP_ONLY_LATEST)

        val extender = Camera2Interop.Extender(builder)
        if (parts.size == 2 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            extender.setPhysicalCameraId(parts[1])
        }
        val resolved = configureAnalysis(builder, extender, cameraId, width, height, fps)

        val encoder = HardwareH264Encoder(
            resolved.width, resolved.height, fps, bitrate,
            onOutputNal = emitNal,
            onBytesEncoded = { bytesSent -> recordFrameProcessed(bytesSent) },
            onCopyTiming = { micros -> recordCopyTimeUs(micros) },
        )
        encoder.start()
        h264Encoder = encoder

        val analysis = builder.build()
        analysis.setAnalyzer(cameraExecutor) { image ->
            processH264Image(image, flow, fps, encoder)
        }

        val selector = CameraSelector.Builder()
            .addCameraFilter { infos ->
                infos.filter { Camera2CameraInfo.from(it).cameraId == logicalId }
            }
            .build()

        try {
            boundCamera = provider.bindToLifecycle(lifecycleOwner, selector, analysis)
            if (isFlashlightOn) {
                try { boundCamera?.cameraControl?.enableTorch(true) } catch (_: Exception) {}
            }
            Log.d("CameraManager", "Bound camera $cameraId for H.264 at $resolved @ ${fps}FPS (AE $selectedFpsRange)")
        } catch (e: Exception) {
            lastError = "Failed to bind camera $cameraId for H.264: ${e.message}"
            Log.e("CameraManager", "Failed to bind camera $cameraId for H.264", e)
        }
    }

    private fun fallbackToCameraX(
        lifecycleOwner: LifecycleOwner,
        failedConfig: String,
        cameraId: String,
        width: Int,
        height: Int,
        fps: Int,
        bitrate: Int,
        flow: MutableSharedFlow<ByteArray>,
        grayscaleMode: String,
        manualExposureMs: Double,
        manualIso: Int,
        reason: String,
    ) {
        if (activeH264Config != failedConfig || activeH264Pipeline != "camera2-surface") return
        lastError = "Camera2 path failed ($reason); fell back to CameraX" +
            if (manualExposureMs > 0 && manualIso > 0)
                "; manual exposure ${manualExposureMs}ms/ISO$manualIso NOT applied (CameraX ignores it)" else ""
        Log.w("CameraManager", "Camera2 input-surface path failed ($reason); falling back to CameraX")
        camera2Pipeline?.stop()
        camera2Pipeline = null
        activeH264Pipeline = "camerax"
        activeH264Config = null
        startH264Camera(lifecycleOwner, cameraId, width, height, fps, bitrate, flow, grayscaleMode = grayscaleMode, forceCameraX = true, manualExposureMs = manualExposureMs, manualIso = manualIso)
    }

    private fun processH264Image(
        imageProxy: ImageProxy,
        flow: MutableSharedFlow<ByteArray>,
        targetFps: Int,
        encoder: HardwareH264Encoder
    ) {
        try {
            recordAnalyzerFrame()
            if (flow.subscriptionCount.value == 0) {
                imageProxy.close()
                return
            }
            val now = SystemClock.elapsedRealtime()
            val minIntervalMs = if (targetFps > 0) 1000L / (targetFps + 3) else 0L
            if (minIntervalMs > 0 && (now - lastFrameTimeMs) < minIntervalMs) {
                imageProxy.close()
                recordThrottleDrop()
                return
            }

            activeAnalyzedResolution = Resolution(imageProxy.width, imageProxy.height)
            val ptsUs = imageProxy.imageInfo.timestamp / 1000L // sensor elapsedRealtime ns; nanoTime here hid sensor->analyzer age
            val result = encoder.encodeImage(imageProxy, ptsUs)
            imageProxy.close()

            when (result) {
                EncodeResult.ACCEPTED -> lastFrameTimeMs = now
                EncodeResult.BUSY -> recordEncoderBusyDrop()
                EncodeResult.QUEUE_FULL -> recordQueueDrop()
                EncodeResult.ERROR -> recordEncoderBusyDrop()
            }
        } catch (e: Exception) {
            Log.e("CameraManager", "Processing H264 error", e)
            try {
                imageProxy.close()
            } catch (_: Exception) {}
        }
    }

    fun stopStreaming() {
        camera2Pipeline?.stop()
        camera2Pipeline = null
        h264Encoder?.stop()
        h264Encoder = null
        activeH264Pipeline = "camerax"
        activeH264Config = null
        cameraProvider?.unbindAll()
        boundCamera = null
        activeCameraId = null
        activeResolution = null
        activeAnalyzedResolution = null
        activeFps = 30
    }
}

enum class EncodeResult { ACCEPTED, BUSY, QUEUE_FULL, ERROR }

internal fun copyYuvPlane(
    src: ByteBuffer,
    srcRowStride: Int,
    srcPixelStride: Int,
    dst: ByteBuffer,
    dstRowStride: Int,
    dstPixelStride: Int,
    width: Int,
    height: Int,
    rowBuffer: ByteArray? = null,
) {
    if (srcPixelStride == 1 && dstPixelStride == 1) {
        val rowScratch = rowBuffer ?: ByteArray(width)
        for (row in 0 until height) {
            val srcRow = row * srcRowStride
            if (srcRow + width <= src.limit()) {
                src.position(srcRow)
                src.get(rowScratch)
                dst.position(row * dstRowStride)
                dst.put(rowScratch)
            }
        }
        return
    }
    for (row in 0 until height) {
        val srcRow = row * srcRowStride
        val dstRow = row * dstRowStride
        for (col in 0 until width) {
            val s = srcRow + col * srcPixelStride
            val d = dstRow + col * dstPixelStride
            if (s >= src.position() && s < src.limit() && d >= 0 && d < dst.capacity()) {
                dst.put(d, src.get(s))
            }
        }
    }
}

internal fun interleaveUvBlocks(
    uBlock: ByteArray,
    uRowStride: Int,
    uPixelStride: Int,
    vBlock: ByteArray,
    vRowStride: Int,
    vPixelStride: Int,
    uvWidth: Int,
    uvHeight: Int,
    out: ByteArray,
    outRowStride: Int,
    outOffset: Int = 0,
) {
    for (row in 0 until uvHeight) {
        val uRow = row * uRowStride
        val vRow = row * vRowStride
        val outRow = outOffset + row * outRowStride
        for (col in 0 until uvWidth) {
            out[outRow + col * 2] = uBlock[uRow + col * uPixelStride]
            out[outRow + col * 2 + 1] = vBlock[vRow + col * vPixelStride]
        }
    }
}

@Suppress("DEPRECATION")
class HardwareH264Encoder(
    private val width: Int,
    private val height: Int,
    private val fps: Int = 30,
    private val bitrate: Int = 2_000_000,
    private val onOutputNal: (ByteArray, Boolean, Long) -> Unit,
    private val onBytesEncoded: ((Int) -> Unit)? = null,
    private val onCopyTiming: ((Long) -> Unit)? = null,
) {
    companion object {
        private const val MAX_FRAMES_IN_FLIGHT = 3
    }

    private data class ScratchKey(
        val width: Int,
        val height: Int,
        val yRowStride: Int,
        val yPixelStride: Int,
        val uRowStride: Int,
        val vRowStride: Int,
        val uPixelStride: Int,
        val vPixelStride: Int,
    )

    private class CopyScratch(val key: ScratchKey) {
        val lumaSize = key.width * key.height
        val uvWidth = key.width / 2
        val uvHeight = key.height / 2
        val yFast = key.yRowStride == key.width && key.yPixelStride == 1
        val yBlock: ByteArray? = if (yFast) ByteArray(lumaSize) else null
        val yRow = ByteArray(key.width)
        val uBlock = ByteArray((uvHeight - 1) * key.uRowStride + (uvWidth - 1) * key.uPixelStride + 1)
        val vBlock = ByteArray((uvHeight - 1) * key.vRowStride + (uvWidth - 1) * key.vPixelStride + 1)
        val uvRow = ByteArray(uvWidth * 2)
        val frameBlock = ByteArray(lumaSize + uvHeight * key.width)
    }

    private var mediaCodec: MediaCodec? = null
    @Volatile private var isRunning = false
    @Volatile private var spsPpsData: ByteArray? = null
    private val framesInFlight = AtomicInteger(0)
    private val outputExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "h264-output-drain").apply { isDaemon = true }
    }
    private var scratch: CopyScratch? = null

    fun getSpsPps(): ByteArray? = spsPpsData

    fun start() {
        if (isRunning) return
        try {
            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
                )
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(MediaFormat.KEY_LATENCY, 1)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            }
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            mediaCodec = codec
            isRunning = true
            Log.d(
                "H264Encoder",
                "Started ${width}x${height} @ ${fps}FPS (${bitrate / 1000}kbps), input=YUV420SemiPlanar"
            )
            outputExecutor.execute { drainOutput(codec) }
        } catch (e: Exception) {
            Log.e("H264Encoder", "Failed to start MediaCodec H.264 encoder", e)
            stop()
        }
    }

    fun encodeImage(image: ImageProxy, ptsUs: Long): EncodeResult {
        val codec = mediaCodec ?: return EncodeResult.ERROR
        if (!isRunning) return EncodeResult.ERROR
        if (framesInFlight.get() >= MAX_FRAMES_IN_FLIGHT) return EncodeResult.QUEUE_FULL

        val copyStart = System.nanoTime()
        return try {
            val inputIndex = codec.dequeueInputBuffer(0L)
            if (inputIndex < 0) return EncodeResult.BUSY

            val inputBuffer = codec.getInputBuffer(inputIndex) ?: return EncodeResult.BUSY
            val lumaSize = width * height
            val required = lumaSize * 3 / 2
            inputBuffer.clear()
            if (inputBuffer.remaining() < required) return EncodeResult.BUSY

            val y = image.planes[0]
            val u = image.planes[1]
            val v = image.planes[2]
            val key = ScratchKey(
                image.width, image.height, y.rowStride, y.pixelStride,
                u.rowStride, v.rowStride, u.pixelStride, v.pixelStride,
            )
            var localScratch = scratch
            if (localScratch == null || localScratch.key != key) {
                localScratch = CopyScratch(key)
                scratch = localScratch
            }
            copyToSemiPlanar(y, u, v, inputBuffer, lumaSize, width, localScratch)

            codec.queueInputBuffer(inputIndex, 0, required, ptsUs, 0)
            framesInFlight.incrementAndGet()
            onCopyTiming?.invoke((System.nanoTime() - copyStart) / 1000L)
            EncodeResult.ACCEPTED
        } catch (e: Exception) {
            Log.e("H264Encoder", "Encoding error", e)
            EncodeResult.ERROR
        }
    }

    private fun copyToSemiPlanar(
        y: ImageProxy.PlaneProxy,
        u: ImageProxy.PlaneProxy,
        v: ImageProxy.PlaneProxy,
        inputBuffer: ByteBuffer,
        lumaSize: Int,
        dstRowStride: Int,
        scratch: CopyScratch,
    ) {
        val frameBlock = scratch.frameBlock
        val yHeap = ByteBuffer.wrap(frameBlock, 0, lumaSize)
        val yFast = scratch.yBlock
        if (yFast != null && y.buffer.remaining() >= lumaSize) {
            y.buffer.get(yFast)
            yHeap.put(yFast)
        } else {
            copyYuvPlane(
                y.buffer, y.rowStride, y.pixelStride,
                yHeap, dstRowStride, 1,
                scratch.key.width, scratch.key.height,
                scratch.yRow,
            )
        }

        if (u.buffer.remaining() >= scratch.uBlock.size && v.buffer.remaining() >= scratch.vBlock.size) {
            u.buffer.get(scratch.uBlock)
            v.buffer.get(scratch.vBlock)
            interleaveUvBlocks(
                scratch.uBlock, scratch.key.uRowStride, scratch.key.uPixelStride,
                scratch.vBlock, scratch.key.vRowStride, scratch.key.vPixelStride,
                scratch.uvWidth, scratch.uvHeight,
                frameBlock, dstRowStride, lumaSize,
            )
            inputBuffer.put(frameBlock)
        } else {
            inputBuffer.put(frameBlock, 0, lumaSize)
            for (row in 0 until scratch.uvHeight) {
                val uRow = row * u.rowStride
                val vRow = row * v.rowStride
                if (uRow + scratch.uvRow.size <= u.buffer.limit()) {
                    u.buffer.position(uRow)
                    u.buffer.get(scratch.uvRow)
                } else {
                    Arrays.fill(scratch.uvRow, 128.toByte())
                }
                for (col in 0 until scratch.uvWidth) {
                    val vIdx = vRow + col * v.pixelStride
                    scratch.uvRow[col * 2 + 1] = if (vIdx >= v.buffer.position() && vIdx < v.buffer.limit()) {
                        v.buffer.get(vIdx)
                    } else {
                        128.toByte()
                    }
                }
                inputBuffer.position(lumaSize + row * dstRowStride)
                inputBuffer.put(scratch.uvRow)
            }
        }
    }

    fun requestKeyframe() {
        val codec = mediaCodec ?: return
        if (!isRunning) return
        try {
            codec.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            })
        } catch (e: Exception) {
            Log.w("H264Encoder", "Could not request keyframe", e)
        }
    }

    private fun drainOutput(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (isRunning) {
            try {
                when (val index = codec.dequeueOutputBuffer(info, 10_000L)) {
                    MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Log.d("H264Encoder", "Output format changed: ${codec.outputFormat}")
                    MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit
                    else -> {
                        if (index >= 0) {
                            val outputBuffer = codec.getOutputBuffer(index)
                            if (outputBuffer != null && info.size > 0) {
                                outputBuffer.position(info.offset)
                                outputBuffer.limit(info.offset + info.size)
                                val data = ByteArray(info.size)
                                outputBuffer.get(data)
                                val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                                val isKeyFrame = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                if (isConfig) {
                                    spsPpsData = data
                                    onOutputNal(data, true, 0L)
                                } else {
                                    framesInFlight.updateAndGet { (it - 1).coerceAtLeast(0) }
                                    onBytesEncoded?.invoke(data.size)
                                    onOutputNal(data, false, info.presentationTimeUs)
                                }
                            }
                            codec.releaseOutputBuffer(index, false)
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                        }
                    }
                }
            } catch (e: Exception) {
                if (isRunning) {
                    Log.e("H264Encoder", "Output drain error", e)
                }
                break
            }
        }
    }

    fun stop() {
        isRunning = false
        framesInFlight.set(0)
        scratch = null
        try {
            mediaCodec?.stop()
            mediaCodec?.release()
        } catch (e: Exception) {
            Log.w("H264Encoder", "Error stopping MediaCodec", e)
        } finally {
            mediaCodec = null
        }
        outputExecutor.shutdownNow()
    }
}
