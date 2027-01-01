package com.commandhub.server.routes

import android.util.Log
import com.commandhub.server.WebAssetLoader
import com.commandhub.viewmodel.CameraManager
import com.commandhub.viewmodel.CameraStats
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.websocket.webSocket
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writeStringUtf8
import io.ktor.websocket.CloseReason
import io.ktor.websocket.close
import io.ktor.websocket.Frame
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.Serializable

import com.commandhub.server.escapeHtml

@Serializable
data class ErrorResponse(val error: String)

@Serializable
data class CameraControlResponse(
    val success: Boolean,
    val stats: CameraStats,
)

private val MJPEG_PREFIX = "--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ".toByteArray(Charsets.UTF_8)
private val MJPEG_HEADER_END = "\r\n\r\n".toByteArray(Charsets.UTF_8)
private val MJPEG_FRAME_END = "\r\n".toByteArray(Charsets.UTF_8)

private suspend fun ByteWriteChannel.streamCamera(
    flow: Flow<ByteArray>,
    boundary: String,
    cameraManager: CameraManager,
    viewerId: Long,
) {
    val prefix = if (boundary == "frame") MJPEG_PREFIX else "--$boundary\r\nContent-Type: image/jpeg\r\nContent-Length: ".toByteArray(Charsets.UTF_8)
    try {
        flow.conflate().collect { jpegBytes ->
            cameraManager.touchViewer(viewerId)
            withTimeout(5.seconds) {
                writeFully(prefix)
                writeStringUtf8(jpegBytes.size.toString())
                writeFully(MJPEG_HEADER_END)
                writeFully(jpegBytes)
                writeFully(MJPEG_FRAME_END)
                flush()
            }
        }
    } catch (_: Exception) {
        // Client disconnected
    }
}

internal suspend fun <T> Flow<T>.collectIntoBoundedQueue(
    capacity: Int = 32,
    onOverflow: suspend () -> Unit,
    onItem: suspend (T) -> Unit,
) = coroutineScope {
    val queue = Channel<T>(capacity)
    val collector = launch {
        try {
            collect { item ->
                if (!queue.trySend(item).isSuccess) {
                    queue.cancel()
                    // Closing a reset viewer socket can itself throw
                    // IOException; that must not escape and crash us.
                    runCatching { onOverflow() }
                        .onFailure { runCatching { Log.w("CameraRoutes", "Overflow close failed: ${it.message}") } }
                    cancel()
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            runCatching { Log.w("CameraRoutes", "Frame collector ended: ${e.message}") }
            queue.cancel()
        }
    }
    try {
        while (true) {
            val result = queue.receiveCatching()
            if (result.isClosed) break
            val item = result.getOrNull() ?: continue
            onItem(item)
        }
    } finally {
        collector.cancel()
    }
}

private fun clampWidth(w: Int) = w.coerceIn(64, 4096)
private fun clampHeight(h: Int) = h.coerceIn(64, 4096)
private fun clampFps(fps: Int) = fps.coerceIn(1, 60)
private fun clampQuality(q: Int) = q.coerceIn(1, 100)
private fun clampBitrate(b: Int) = b.coerceIn(100_000, 50_000_000)

fun Route.configureCameraRoutes(
    assetLoader: WebAssetLoader,
    cameraManager: CameraManager,
    register: (path: String, name: String, body: suspend RoutingContext.() -> Unit) -> Unit,
) {
    register("/camera", "Camera Dashboard") {
        if (!cameraManager.isReady()) {
            call.respondText(
                """
                <html><head><script>setTimeout(() => location.reload(), 2000);</script></head>
                <body style="font-family:sans-serif; text-align:center; padding-top:100px;">
                    <h1>Camera system loading...</h1>
                    <p>Initializing CameraX provider. Please wait.</p>
                </body></html>
                """.trimIndent(),
                ContentType.Text.Html,
            )
            return@register
        }

        val device = escapeHtml(cameraManager.getDeviceName())
        val cameras = cameraManager.getCameraInfos()

        val cameraRows = cameras.joinToString("") { info ->
            val safeId = escapeHtml(info.id)
            val safeFacing = escapeHtml(info.facing)
            val safeType = escapeHtml(info.type)
            val resLinks = info.supportedResolutions.asSequence().take(8).joinToString(" ") { res ->
                "<a href='/stream/$safeId?res=${res.width}x${res.height}' style='color:#007AFF; text-decoration:none; font-size:0.85em; margin-right:5px;'>[$res]</a>"
            }
            """
            <tr>
                <td><strong>$safeId</strong></td>
                <td>$safeFacing</td>
                <td>$safeType</td>
                <td>
                    <a href='/camera/$safeId' style="background:#007AFF; color:white; padding:4px 10px; border-radius:4px; text-decoration:none; font-weight:bold;">Viewer</a>
                    <div style="margin-top:8px; color:#666;">Streams: $resLinks</div>
                </td>
            </tr>
            """
        }

        val html = assetLoader.load(
            "camera_hub.html",
            mapOf("device" to device, "cameraRows" to cameraRows),
        )
        call.respondText(html, ContentType.Text.Html)
    }

    get("/camera/{id}") {
        val cameraId = call.parameters["id"] ?: ""
        val safeCameraId = escapeHtml(cameraId)
        val isMinimal = call.request.queryParameters["minimal"] == "true"
        val initialRes = call.request.queryParameters["res"] ?: "640x480"
        val initialFps = call.request.queryParameters["fps"]?.toIntOrNull() ?: 30
        val initialQuality = call.request.queryParameters["quality"]?.toIntOrNull() ?: 50
        val cameras = cameraManager.getCameraInfos()
        val currentCamera = cameras.find { it.id == cameraId }

        val otherCamerasLinks = cameras.asSequence().filter { it.id != cameraId }.joinToString(" | ") {
            val safeOtherId = escapeHtml(it.id)
            "<a href='/camera/$safeOtherId'>Camera $safeOtherId</a>"
        }

        val resOptions = currentCamera?.supportedResolutions?.joinToString("") {
            "<button onclick=\"changeRes('${it.width}x${it.height}')\">${it.width}x${it.height}</button>"
        } ?: "No resolutions found"

        val fpsList = listOf(5, 10, 15, 20, 25, 30, 60)
        val fpsOptions = fpsList.joinToString("") { fps ->
            "<button onclick=\"changeFps($fps)\">$fps FPS</button>"
        }

        val qualityList = listOf(20, 35, 50, 75, 90)
        val qualityOptions = qualityList.joinToString("") { q ->
            "<button onclick=\"changeQuality($q)\">$q%</button>"
        }

        val html = assetLoader.load(
            "camera_viewer.html",
            mapOf(
                "cameraId" to safeCameraId,
                "headerDisplay" to if (isMinimal) "none" else "block",
                "canvasMarginTop" to if (isMinimal) "0" else "10px",
                "pickerPosition" to if (isMinimal) "fixed" else "static",
                "initialRes" to initialRes,
                "initialFps" to initialFps.toString(),
                "initialQuality" to initialQuality.toString(),
                "otherCamerasLinks" to otherCamerasLinks,
                "resOptions" to resOptions,
                "fpsOptions" to fpsOptions,
                "qualityOptions" to qualityOptions,
                "toggleMinimal" to (!isMinimal).toString(),
            ),
        )
        call.respondText(html, ContentType.Text.Html)
    }

    webSocket("/h264-ws/{id}") {
        val cameraId = call.parameters["id"] ?: return@webSocket
        val resParam = call.request.queryParameters["res"] ?: "640x480"
        val fpsParam = clampFps(call.request.queryParameters["fps"]?.toIntOrNull() ?: 30)
        val bitrateParam = clampBitrate(call.request.queryParameters["bitrate"]?.toIntOrNull() ?: 2_000_000)
        val parts = resParam.split("x")
        val width = clampWidth(parts.getOrNull(0)?.toIntOrNull() ?: 640)
        val height = clampHeight(parts.getOrNull(1)?.toIntOrNull() ?: 480)

        val viewerId = cameraManager.acquireViewer()
        if (viewerId == null) {
            close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "Too many camera viewers"))
            return@webSocket
        }

        val grayscaleMode = when (call.request.queryParameters["grayscale"]?.lowercase()) {
            "true", "mono" -> "mono"
            "gl" -> "gl"
            else -> "off"
        }
        val manualExposureMs = (call.request.queryParameters["exposureMs"]?.toDoubleOrNull() ?: 0.0).coerceIn(0.0, 100.0)
        val manualIso = (call.request.queryParameters["iso"]?.toIntOrNull() ?: 0).coerceIn(0, 12800)
        val flow = cameraManager.getH264Flow(cameraId, width, height, fpsParam, bitrateParam, grayscaleMode, manualExposureMs, manualIso)
        val wantTimestamps = call.request.queryParameters["timestamps"] == "1"

        try {
            cameraManager.getH264SpsPps()?.let {
                try {
                    send(Frame.Binary(fin = true, data = it))
                } catch (_: Exception) {}
            }
            cameraManager.requestH264Keyframe()

            flow.collectIntoBoundedQueue(
                capacity = 4,
                onOverflow = {
                    close(CloseReason(CloseReason.Codes.GOING_AWAY, "Viewer cannot keep up"))
                },
            ) { nalBytes ->
                cameraManager.touchViewer(viewerId)
                val out = if (!wantTimestamps && nalBytes.size > 32 &&
                    nalBytes.copyOfRange(0, 4).contentEquals("VGTS".toByteArray(Charsets.US_ASCII))
                ) nalBytes.copyOfRange(32, nalBytes.size) else nalBytes
                withTimeout(5000L) { send(Frame.Binary(fin = true, data = out)) }
            }
        } catch (_: Exception) {
            // Disconnected
        } finally {
            cameraManager.releaseViewer(viewerId)
        }
    }

    webSocket("/camera-ws/{id}") {
        val cameraId = call.parameters["id"] ?: return@webSocket
        val resParam = call.request.queryParameters["res"] ?: "640x480"
        val fpsParam = clampFps(call.request.queryParameters["fps"]?.toIntOrNull() ?: 30)
        val qualityParam = clampQuality(call.request.queryParameters["quality"]?.toIntOrNull() ?: 50)
        val grayscaleParam = call.request.queryParameters["grayscale"]?.toBooleanStrictOrNull() ?: false
        val parts = resParam.split("x")
        val width = clampWidth(parts.getOrNull(0)?.toIntOrNull() ?: 640)
        val height = clampHeight(parts.getOrNull(1)?.toIntOrNull() ?: 480)

        val viewerId = cameraManager.acquireViewer()
        if (viewerId == null) {
            close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "Too many camera viewers"))
            return@webSocket
        }

        val flow = cameraManager.getFlow(cameraId, width, height, fpsParam, qualityParam, grayscaleParam)
        try {
            flow.conflate().collect { jpegBytes ->
                cameraManager.touchViewer(viewerId)
                withTimeout(5000L) { send(Frame.Binary(fin = true, data = jpegBytes)) }
            }
        } catch (_: Exception) {
            // Disconnected
        } finally {
            cameraManager.releaseViewer(viewerId)
        }
    }

    webSocket("/gray-ws/{id}") {
        val cameraId = call.parameters["id"] ?: return@webSocket
        val resParam = call.request.queryParameters["res"] ?: "640x480"
        val fpsParam = clampFps(call.request.queryParameters["fps"]?.toIntOrNull() ?: 30)
        val parts = resParam.split("x")
        val width = clampWidth(parts.getOrNull(0)?.toIntOrNull() ?: 640)
        val height = clampHeight(parts.getOrNull(1)?.toIntOrNull() ?: 480)
        val viewerId = cameraManager.acquireViewer()
        if (viewerId == null) {
            close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "Too many camera viewers"))
            return@webSocket
        }
        val flow = cameraManager.getFlow(cameraId, width, height, fpsParam, 50, true, true)
        try {
            flow.conflate().collect { yBytes ->
                cameraManager.touchViewer(viewerId)
                // flush() waits for the frame to actually leave the
                // socket. Without it, Ktor queues 12 MB raw frames
                // faster than they drain and the heap OOMs at
                // 4000x3000 (corner-deviation capture, 2026-12-28).
                withTimeout(5000L) {
                    send(Frame.Binary(fin = true, data = yBytes))
                    flush()
                }
            }
        } catch (_: Exception) {
        } finally {
            cameraManager.releaseViewer(viewerId)
        }
    }

    get("/stream/{id}") {
        val cameraId = call.parameters["id"] ?: return@get
        val resParam = call.request.queryParameters["res"] ?: "640x480"
        val fpsParam = clampFps(call.request.queryParameters["fps"]?.toIntOrNull() ?: 30)
        val qualityParam = clampQuality(call.request.queryParameters["quality"]?.toIntOrNull() ?: 50)
        val grayscaleParam = call.request.queryParameters["grayscale"]?.toBooleanStrictOrNull() ?: false
        val parts = resParam.split("x")
        val width = clampWidth(parts.getOrNull(0)?.toIntOrNull() ?: 640)
        val height = clampHeight(parts.getOrNull(1)?.toIntOrNull() ?: 480)

        val viewerId = cameraManager.acquireViewer()
        if (viewerId == null) {
            call.respond(HttpStatusCode.TooManyRequests, ErrorResponse("Too many camera viewers"))
            return@get
        }

        val boundary = "frame"
        call.respondBytesWriter(contentType = ContentType.parse("multipart/x-mixed-replace; boundary=$boundary")) {
            try {
                streamCamera(
                    cameraManager.getFlow(cameraId, width, height, fpsParam, qualityParam, grayscaleParam),
                    boundary,
                    cameraManager,
                    viewerId,
                )
            } finally {
                cameraManager.releaseViewer(viewerId)
            }
        }
    }

    get("/api/cameras") {
        if (!cameraManager.isReady()) {
            call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("Camera provider not ready"))
        } else {
            call.respond(cameraManager.getCameraInfos())
        }
    }

    get("/api/camera/stats") {
        call.respond(cameraManager.getCameraStats())
    }

    get("/api/camera/capabilities") {
        val cameraId = call.request.queryParameters["cameraId"] ?: "0"
        val capabilities = cameraManager.getCameraCapabilities(cameraId)
        if (capabilities == null) {
            call.respond(HttpStatusCode.NotFound, ErrorResponse("Camera $cameraId not found"))
        } else {
            call.respond(capabilities)
        }
    }

    post("/api/camera/control") {
        val params = call.request.queryParameters
        val zoom = params["zoom"]?.toFloatOrNull()
        val exposure = params["exposure"]?.toIntOrNull()
        val torch = params["torch"]?.toBooleanStrictOrNull()

        var updated = false
        if (zoom != null) {
            updated = cameraManager.setZoomRatio(zoom) || updated
        }
        if (exposure != null) {
            updated = cameraManager.setExposureCompensation(exposure) || updated
        }
        if (torch != null) {
            cameraManager.setFlashlight(torch)
            updated = true
        }

        call.respond(CameraControlResponse(success = updated, stats = cameraManager.getCameraStats()))
    }
}
