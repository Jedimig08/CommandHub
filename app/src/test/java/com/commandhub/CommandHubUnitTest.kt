package com.commandhub

import com.commandhub.data.AccessMode
import com.commandhub.data.PrivacyState
import com.commandhub.data.evaluateAccess
import com.commandhub.server.routes.CameraControlResponse
import com.commandhub.server.routes.SensorReadingResponse
import com.commandhub.server.routes.collectIntoBoundedQueue
import com.commandhub.viewmodel.CameraCapabilities
import com.commandhub.viewmodel.CameraStats
import com.commandhub.viewmodel.FpsRange
import com.commandhub.viewmodel.copyYuvPlane
import com.commandhub.viewmodel.interleaveUvBlocks
import com.commandhub.viewmodel.resolveAnalysisSize
import com.commandhub.viewmodel.selectAeFpsRange
import com.commandhub.viewmodel.supportsCamera2SurfacePath
import com.commandhub.viewmodel.FrameRateRangeForSize
import com.commandhub.viewmodel.H264EncoderCapabilities
import com.commandhub.viewmodel.HardwareTelemetry
import com.commandhub.viewmodel.ImuData
import com.commandhub.viewmodel.Resolution
import com.commandhub.viewmodel.SensorData
import com.commandhub.viewmodel.SizeRateSupport
import com.commandhub.viewmodel.YuvOutputSize
import kotlinx.serialization.json.Json
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

class CommandHubUnitTest {

    @Test
    fun testResolutionToString() {
        val res = Resolution(1920, 1080)
        assertEquals("1920x1080", res.toString())
    }

    @Test
    fun testCameraStatsSerialization() {
        val stats = CameraStats(
            activeCameraId = "0",
            resolution = "1280x720",
            targetFps = 30,
            currentFps = 29.5f,
            totalFramesCaptured = 100L,
            totalFramesDropped = 2L,
            totalBytesStreamed = 1024000L,
            bitrateBps = 2000000L,
            activeViewers = 1,
            zoomRatio = 2.0f,
            torchEnabled = true,
        )

        val jsonString = Json.encodeToString(stats)
        assertTrue(jsonString.contains("\"activeCameraId\":\"0\""))
        assertTrue(jsonString.contains("\"torchEnabled\":true"))

        val decoded = Json.decodeFromString<CameraStats>(jsonString)
        assertEquals(stats.activeCameraId, decoded.activeCameraId)
        assertEquals(stats.currentFps, decoded.currentFps, 0.01f)
    }

    @Test
    fun testCameraStatsFpsDiagnosticsSerialization() {
        val stats = CameraStats(
            analyzedResolution = "2400x1080",
            selectedFpsRange = "30-30",
            targetFpsApplied = false,
            analyzerFps = 29.5f,
            encodedFps = 24.2f,
            throttleDrops = 3L,
            encoderBusyDrops = 2L,
            queueDrops = 1L,
        )

        val json = Json { encodeDefaults = true }.encodeToString(stats)
        assertTrue(json.contains("\"analyzedResolution\":\"2400x1080\""))
        assertTrue(json.contains("\"selectedFpsRange\":\"30-30\""))

        val decoded = Json.decodeFromString<CameraStats>(json)
        assertEquals(29.5f, decoded.analyzerFps, 0.01f)
        assertEquals(24.2f, decoded.encodedFps, 0.01f)
        assertEquals(3L, decoded.throttleDrops)
        assertEquals(2L, decoded.encoderBusyDrops)
        assertEquals(1L, decoded.queueDrops)
        assertFalse(decoded.targetFpsApplied)
        assertEquals(0f, decoded.avgCopyUs, 0.01f)
    }

    @Test
    fun testSelectAeFpsRange() {
        val ranges = listOf(FpsRange(15, 15), FpsRange(24, 24), FpsRange(7, 30), FpsRange(30, 30))

        assertEquals(30, selectAeFpsRange(ranges, 30)?.upper)
        assertEquals(30, selectAeFpsRange(ranges, 30)?.lower)
        assertEquals(24, selectAeFpsRange(ranges, 24)?.upper)
        assertEquals(7, selectAeFpsRange(ranges, 10)?.lower)
        assertEquals(30, selectAeFpsRange(ranges, 60)?.upper)
        assertNull(selectAeFpsRange(emptyList(), 30))
    }

    @Test
    fun testResolveAnalysisSize() {
        val supported = listOf(Resolution(4000, 3000), Resolution(1920, 1440), Resolution(2400, 1080))

        assertEquals(Resolution(2400, 1080), resolveAnalysisSize(supported, 2400, 1080))
        assertEquals(Resolution(1920, 1440), resolveAnalysisSize(supported, 1920, 1440))
        assertEquals(Resolution(640, 480), resolveAnalysisSize(listOf(Resolution(640, 480), Resolution(1920, 1440)), 1000, 1000))
        assertEquals(Resolution(480, 640), resolveAnalysisSize(listOf(Resolution(640, 480), Resolution(480, 640)), 480, 640))
        assertEquals(Resolution(123, 456), resolveAnalysisSize(emptyList(), 123, 456))
    }

    @Test
    fun testSupportsCamera2SurfacePath() {
        val caps = CameraCapabilities(
            deviceManufacturer = "samsung",
            deviceModel = "SM-G781B",
            cameraId = "2",
            facing = "Back",
            type = "UltraWide",
            yuvOutputSizes = listOf(
                YuvOutputSize(1920, 1440, 33_333_333L),
                YuvOutputSize(3840, 2160, 33_333_333L),
            ),
            aeAvailableFpsRanges = listOf(FpsRange(30, 30)),
            h264Encoders = listOf(
                H264EncoderCapabilities(
                    name = "OMX.qcom.video.encoder.avc",
                    sizeAndRateSupport = listOf(SizeRateSupport(3840, 2160, 30, true)),
                )
            ),
        )

        assertTrue(supportsCamera2SurfacePath(caps, 3840, 2160, 30))
        assertFalse(supportsCamera2SurfacePath(caps, 1920, 1440, 30))
        assertFalse(supportsCamera2SurfacePath(caps, 960, 720, 30))
        assertFalse(supportsCamera2SurfacePath(caps, 3840, 2160, 60))
    }

    @Test
    fun testCopyYuvPlaneWithPaddedStride() {
        val src = ByteBuffer.wrap(byteArrayOf(1, 2, 77, 77, 3, 4, 77, 77))
        val dst = ByteBuffer.allocate(4)
        copyYuvPlane(src, srcRowStride = 4, srcPixelStride = 1, dst, dstRowStride = 2, dstPixelStride = 1, width = 2, height = 2)
        assertEquals(listOf<Byte>(1, 2, 3, 4), dst.array().toList())
    }

    @Test
    fun testCopyYuvPlaneInterleavedToPlanar() {
        val src = ByteBuffer.wrap(byteArrayOf(10, 99, 20, 99))
        val dst = ByteBuffer.allocate(2)
        copyYuvPlane(src, srcRowStride = 4, srcPixelStride = 2, dst, dstRowStride = 2, dstPixelStride = 1, width = 2, height = 1)
        assertEquals(listOf<Byte>(10, 20), dst.array().toList())
    }

    @Test
    fun testInterleaveUvBlocksWithStrides() {
        val uBlock = byteArrayOf(1, 99, 2, 99, 3, 99, 4, 99)
        val vBlock = byteArrayOf(11, 99, 12, 99, 13, 99, 14, 99)
        val out = ByteArray(8)
        interleaveUvBlocks(
            uBlock = uBlock,
            uRowStride = 4,
            uPixelStride = 2,
            vBlock = vBlock,
            vRowStride = 4,
            vPixelStride = 2,
            uvWidth = 2,
            uvHeight = 2,
            out = out,
            outRowStride = 4,
        )
        assertEquals(listOf<Byte>(1, 11, 2, 12, 3, 13, 4, 14), out.toList())
    }

    @Test
    fun testCopyYuvPlanePlanarToSemiPlanar() {
        val src = ByteBuffer.wrap(byteArrayOf(10, 20))
        val dst = ByteBuffer.allocate(6)
        copyYuvPlane(src, srcRowStride = 2, srcPixelStride = 1, dst, dstRowStride = 4, dstPixelStride = 2, width = 2, height = 1)
        assertEquals(listOf<Byte>(10, 0, 20, 0, 0, 0), dst.array().toList())
    }

    @Test
    fun testImuDataSerialization() {
        val imu = ImuData(
            timestampNanos = 1234567890L,
            accelX = 0.1f,
            accelY = -9.81f,
            accelZ = 0.2f,
            gyroX = 0.01f,
            gyroY = 0.02f,
            gyroZ = -0.01f,
            quatX = 0f,
            quatY = 0f,
            quatZ = 0f,
            quatW = 1f,
        )

        val jsonString = Json.encodeToString(imu)
        assertTrue(jsonString.contains("\"accelY\":-9.81"))

        val decoded = Json.decodeFromString<ImuData>(jsonString)
        assertEquals(imu.accelY, decoded.accelY, 0.001f)
        assertEquals(imu.quatW, decoded.quatW, 0.001f)
    }

    @Test
    fun testHardwareTelemetrySerialization() {
        val telemetry = HardwareTelemetry(
            batteryLevelPct = 85,
            batteryTempCelsius = 32.5f,
            isCharging = true,
            chargingSource = "AC Charger",
            thermalStatus = "Normal",
        )

        val jsonString = Json.encodeToString(telemetry)
        val decoded = Json.decodeFromString<HardwareTelemetry>(jsonString)

        assertEquals(85, decoded.batteryLevelPct)
        assertEquals("AC Charger", decoded.chargingSource)
        assertTrue(decoded.isCharging)
    }

    @Test
    fun testSensorDataSerialization() {
        val sensorData = SensorData(
            type = 1,
            timestamp = 9876543210L,
            values = listOf(0.0f, 9.8f, 0.1f),
        )

        val jsonString = Json.encodeToString(sensorData)
        val decoded = Json.decodeFromString<SensorData>(jsonString)

        assertEquals(1, decoded.type)
        assertEquals(3, decoded.values.size)
        assertEquals(9.8f, decoded.values[1], 0.01f)
    }

    @Test
    fun testPrivacyStateDefaults() {
        val state = PrivacyState()
        assertEquals(AccessMode.ONLINE, state.accessMode)
        assertTrue(state.cameraEnabled)
        assertTrue(state.sensorsEnabled)
        assertTrue(state.hardwareEnabled)
        assertTrue(state.bluetoothEnabled)
        assertTrue(state.uartEnabled)
        assertTrue(state.tcpEnabled)
        assertTrue(state.flashlightEnabled)
    }

    @Test
    fun testPrivacyStateSerialization() {
        val state = PrivacyState(
            accessMode = AccessMode.LOCAL_ONLY,
            cameraEnabled = false,
            sensorsEnabled = true,
        )

        val jsonString = Json.encodeToString(state)
        assertTrue(jsonString.contains("\"accessMode\":\"LOCAL_ONLY\""))
        assertTrue(jsonString.contains("\"cameraEnabled\":false"))

        val decoded = Json.decodeFromString<PrivacyState>(jsonString)
        assertEquals(AccessMode.LOCAL_ONLY, decoded.accessMode)
        assertEquals(false, decoded.cameraEnabled)
        assertEquals(true, decoded.sensorsEnabled)
    }

    @Test
    fun testAccessModeEvaluation() {
        // ONLINE mode allows remote IP, except privacy routes which stay loopback-only
        val onlineState = PrivacyState(accessMode = AccessMode.ONLINE)
        assertNull(onlineState.evaluateAccess("/camera", "192.168.1.50"))
        assertNull(onlineState.evaluateAccess("/privacy", "127.0.0.1"))
        assertNotNull(onlineState.evaluateAccess("/privacy", "192.168.1.50"))
        assertNotNull(onlineState.evaluateAccess("/api/privacy/state", "192.168.1.50"))
        assertNotNull(onlineState.evaluateAccess("/api/privacy/update", "192.168.1.50"))

        // LOCAL_ONLY mode blocks remote IP, permits loopback IP
        val localOnlyState = PrivacyState(accessMode = AccessMode.LOCAL_ONLY)
        assertNotNull(localOnlyState.evaluateAccess("/camera", "192.168.1.50"))
        assertNull(localOnlyState.evaluateAccess("/camera", "127.0.0.1"))
        assertNull(localOnlyState.evaluateAccess("/camera", "localhost"))

        // OFFLINE mode blocks remote IP, permits local loopback to privacy settings
        val offlineState = PrivacyState(accessMode = AccessMode.OFFLINE)
        assertNotNull(offlineState.evaluateAccess("/camera", "192.168.1.50"))
        assertNull(offlineState.evaluateAccess("/privacy", "127.0.0.1"))
        assertNotNull(offlineState.evaluateAccess("/privacy", "192.168.1.50"))
    }

    @Test
    fun testIndividualFeatureToggles() {
        val baseState = PrivacyState(accessMode = AccessMode.ONLINE)

        // Camera toggle - should ONLY block camera, leaving everything else fully allowed
        val cameraDisabledState = baseState.copy(cameraEnabled = false)
        assertNotNull(cameraDisabledState.evaluateAccess("/camera", "127.0.0.1"))
        assertNotNull(cameraDisabledState.evaluateAccess("/stream/0", "127.0.0.1"))
        assertNotNull(cameraDisabledState.evaluateAccess("/camera-ws/0", "127.0.0.1"))
        assertNotNull(cameraDisabledState.evaluateAccess("/api/cameras", "127.0.0.1"))
        assertNull(cameraDisabledState.evaluateAccess("/sensors", "127.0.0.1"))
        assertNull(cameraDisabledState.evaluateAccess("/hardware", "127.0.0.1"))
        assertNull(cameraDisabledState.evaluateAccess("/bluetooth", "127.0.0.1"))
        assertNull(cameraDisabledState.evaluateAccess("/uart", "127.0.0.1"))
        assertNull(cameraDisabledState.evaluateAccess("/tcp", "127.0.0.1"))
        assertNull(cameraDisabledState.evaluateAccess("/api/flashlight", "127.0.0.1"))

        // Sensors toggle
        val sensorsDisabledState = baseState.copy(sensorsEnabled = false)
        assertNotNull(sensorsDisabledState.evaluateAccess("/sensors", "127.0.0.1"))
        assertNotNull(sensorsDisabledState.evaluateAccess("/sensors-ws/1", "127.0.0.1"))
        assertNotNull(sensorsDisabledState.evaluateAccess("/api/sensors", "127.0.0.1"))
        assertNull(sensorsDisabledState.evaluateAccess("/hardware", "127.0.0.1"))

        // Bluetooth toggle
        val bluetoothDisabledState = baseState.copy(bluetoothEnabled = false)
        assertNotNull(bluetoothDisabledState.evaluateAccess("/bluetooth", "127.0.0.1"))
        assertNotNull(bluetoothDisabledState.evaluateAccess("/bluetooth-connect", "127.0.0.1"))
        assertNotNull(bluetoothDisabledState.evaluateAccess("/api/bluetooth/devices", "127.0.0.1"))

        // Flashlight toggle
        val flashlightDisabledState = baseState.copy(flashlightEnabled = false)
        assertNotNull(flashlightDisabledState.evaluateAccess("/api/flashlight/toggle", "127.0.0.1"))
        assertNull(flashlightDisabledState.evaluateAccess("/hardware", "127.0.0.1"))
    }

    @Test
    fun testCameraControlResponseSerialization() {
        val response = CameraControlResponse(
            success = true,
            stats = CameraStats(activeCameraId = "0", resolution = "640x480"),
        )

        val jsonString = Json.encodeToString(response)
        assertTrue(jsonString.contains("\"success\":true"))
        assertTrue(jsonString.contains("\"stats\""))

        val decoded = Json.decodeFromString<CameraControlResponse>(jsonString)
        assertTrue(decoded.success)
        assertEquals("0", decoded.stats.activeCameraId)
    }

    @Test
    fun testSensorReadingResponseSerialization() {
        val reading = SensorReadingResponse(
            id = 1,
            value = SensorData(type = 1, timestamp = 100L, values = listOf(1f, 2f, 3f)),
        )

        val decoded = Json.decodeFromString<SensorReadingResponse>(Json.encodeToString(reading))
        assertEquals(1, decoded.id)
        assertEquals("ok", decoded.status)
        assertEquals(3, decoded.value?.values?.size)

        val waiting = Json.decodeFromString<SensorReadingResponse>("""{"id":1,"status":"waiting_for_data"}""")
        assertNull(waiting.value)
        assertEquals("waiting_for_data", waiting.status)
    }

    @Test
    fun testEscapeHtmlSanitization() {
        val unsafeString = "<script>alert(\"XSS & attack\")</script>"
        val sanitized = com.commandhub.server.escapeHtml(unsafeString)
        assertEquals("&lt;script&gt;alert(&quot;XSS &amp; attack&quot;)&lt;/script&gt;", sanitized)
    }

    @Test
    fun testEscapeHtmlWithDeviceNamesAndQuotes() {
        val deviceName = "Robot Arm <v1.0> \"Beta\""
        val sanitized = com.commandhub.server.escapeHtml(deviceName)
        assertEquals("Robot Arm &lt;v1.0&gt; &quot;Beta&quot;", sanitized)

        // Verify HTML option tag format when escaped
        val optionHtml = "<option value=\"00:11:22\">$sanitized (00:11:22)</option>"
        assertTrue(optionHtml.contains("&lt;v1.0&gt;"))
        assertTrue(!optionHtml.contains("<v1.0>"))
    }

    @Test
    fun testTcpManagerValidation() {
        val tcpManager = com.commandhub.viewmodel.TcpManager()
        val blankIpResult = tcpManager.connect("   ", 8080)
        assertTrue(blankIpResult.contains("Error"))

        val invalidPortResult = tcpManager.connect("127.0.0.1", 70000)
        assertTrue(invalidPortResult.contains("Error"))
    }

    @Test
    fun testErrorResponseSerialization() {
        val err = com.commandhub.server.routes.ErrorResponse("Camera provider not ready")
        val json = Json.encodeToString(err)
        assertTrue(json.contains("\"error\":\"Camera provider not ready\""))
        val decoded = Json.decodeFromString<com.commandhub.server.routes.ErrorResponse>(json)
        assertEquals("Camera provider not ready", decoded.error)
    }

    @Test
    fun testCapabilitiesResponseSerialization() {
        val caps = com.commandhub.server.routes.CapabilitiesResponse()
        val jsonFormat = Json { encodeDefaults = true }
        val json = jsonFormat.encodeToString(caps)
        assertTrue(json.contains("\"cameraAvailable\":true"))
        assertTrue(json.contains("\"microphoneAvailable\":false"))
        val decoded = jsonFormat.decodeFromString<com.commandhub.server.routes.CapabilitiesResponse>(json)
        assertTrue(decoded.cameraAvailable)
        assertTrue(decoded.bluetoothAvailable)
    }

    @Test
    fun testCameraCapabilitiesSerialization() {
        val caps = CameraCapabilities(
            deviceManufacturer = "Google",
            deviceModel = "Pixel",
            cameraId = "2",
            facing = "Back",
            type = "Wide",
            yuvOutputSizes = listOf(YuvOutputSize(1920, 1440, 33_333_333L)),
            aeAvailableFpsRanges = listOf(FpsRange(15, 30)),
            h264Encoders = listOf(
                H264EncoderCapabilities(
                    name = "OMX.google.h264.encoder",
                    sizeAndRateSupport = listOf(SizeRateSupport(1920, 1440, 30, true)),
                    supportedFrameRates = listOf(FrameRateRangeForSize(1920, 1440, 15.0, 30.0)),
                )
            ),
            activePipeline = "h264",
            analyzedResolution = "1920x1440",
        )

        val json = Json.encodeToString(caps)
        assertTrue(json.contains("\"cameraId\":\"2\""))
        assertTrue(json.contains("\"minFrameDurationNs\":33333333"))
        assertTrue(json.contains("\"activePipeline\":\"h264\""))

        val decoded = Json.decodeFromString<CameraCapabilities>(json)
        assertEquals("Pixel", decoded.deviceModel)
        assertEquals(33_333_333L, decoded.yuvOutputSizes[0].minFrameDurationNs)
        assertEquals(30, decoded.aeAvailableFpsRanges[0].upper)
        assertTrue(decoded.h264Encoders[0].sizeAndRateSupport[0].supported)
        assertEquals(30.0, decoded.h264Encoders[0].supportedFrameRates[0].maxFps, 0.01)
    }

    @Test
    fun testCollectIntoBoundedQueueOverflow() {
        runBlocking<Unit> {
            val source = MutableSharedFlow<Int>(
                extraBufferCapacity = 64,
                onBufferOverflow = BufferOverflow.DROP_OLDEST,
            )
            val delivered = mutableListOf<Int>()
            var overflowCount = 0

            val job = launch {
                source.collectIntoBoundedQueue(capacity = 2, onOverflow = { overflowCount++ }) { item ->
                    delay(50L)
                    delivered.add(item)
                }
            }
            delay(50L)
            repeat(20) { source.tryEmit(it) }
            delay(300L)
            job.cancel()

            assertTrue("overflow callback must fire for slow viewers", overflowCount > 0)
            assertTrue("delivery must stay bounded", delivered.size < 20)
        }
    }

    @Test
    fun testCollectIntoBoundedQueueOverflowCloseThrows() {
        // Viewer reset: overflow close() throwing IOException must
        // not escape collectIntoBoundedQueue (Galaxy crash 2026-12-30).
        runBlocking<Unit> {
            val source = MutableSharedFlow<Int>(
                extraBufferCapacity = 64,
                onBufferOverflow = BufferOverflow.DROP_OLDEST,
            )
            val job = launch {
                source.collectIntoBoundedQueue(
                    capacity = 2,
                    onOverflow = { throw java.io.IOException("Connection reset by peer") },
                ) { delay(50L) }
            }
            delay(50L)
            repeat(20) { source.tryEmit(it) }
            delay(300L)
            assertTrue("collector must survive overflow close failure", job.isActive || job.isCompleted)
            job.cancel()
        }
    }

    @Test
    fun testCameraStatsTruthfulDefaults() {
        val stats = CameraStats()
        assertFalse(stats.streaming)
        assertEquals(-1L, stats.lastFrameAgeMs)
        assertFalse(stats.activityForeground)
        assertEquals(null, stats.lastError)
        assertEquals("off", stats.grayscaleMode)
        assertEquals("off", stats.grayscaleModeRequested)
        assertFalse(stats.torchRequested)
        assertEquals(null, stats.torchApplied)
        val json = Json { encodeDefaults = true }.encodeToString(stats)
        assertTrue(json.contains("\"streaming\":false"))
    }

    @Test
    fun testKtorCameraCapabilitiesEndpoint() {
        runBlocking<Unit> {
            testApplication {
                application {
                    install(ContentNegotiation) {
                        json()
                    }
                    routing {
                        get("/api/camera/capabilities") {
                            val cameraId = call.request.queryParameters["cameraId"] ?: "0"
                            call.respond(
                                CameraCapabilities(
                                    deviceManufacturer = "Google",
                                    deviceModel = "Pixel",
                                    cameraId = cameraId,
                                    facing = "Back",
                                    type = "Wide",
                                )
                            )
                        }
                    }
                }
                val response = client.get("/api/camera/capabilities?cameraId=2")
                assertEquals(HttpStatusCode.OK, response.status)
                val body = response.bodyAsText()
                assertTrue(body.contains("\"cameraId\":\"2\""))
                assertTrue(body.contains("\"deviceModel\":\"Pixel\""))
            }
        }
    }

    @Test
    fun testSettingsResponsesSerialization() {
        val state = com.commandhub.server.routes.SettingsStateResponse(
            screenOn = true,
            sensorFastest = false,
            processingUrl = "http://127.0.0.1:5000/",
            serverIp = "192.168.1.100",
            serverUrl = "http://192.168.1.100:8080",
        )
        val json = Json.encodeToString(state)
        val decoded = Json.decodeFromString<com.commandhub.server.routes.SettingsStateResponse>(json)
        assertTrue(decoded.screenOn)
        assertEquals("192.168.1.100", decoded.serverIp)

        val status = com.commandhub.server.routes.SettingsStatusResponse(status = "ok", enabled = true)
        val decodedStatus = Json.decodeFromString<com.commandhub.server.routes.SettingsStatusResponse>(Json.encodeToString(status))
        assertEquals("ok", decodedStatus.status)
        assertTrue(decodedStatus.enabled)
    }

    @Test
    fun testTransportThreadSafetyAndDisconnect() {
        val tcpManager = com.commandhub.viewmodel.TcpManager()
        tcpManager.send("test_payload")
        tcpManager.disconnect()
    }

    @Test
    fun testKtorCapabilitiesEndpoint() {
        runBlocking<Unit> {
            testApplication {
                application {
                    install(ContentNegotiation) {
                        json()
                    }
                    routing {
                        get("/api/capabilities") {
                            call.respond(com.commandhub.server.routes.CapabilitiesResponse())
                        }
                    }
                }
                val response = client.get("/api/capabilities")
                assertEquals(HttpStatusCode.OK, response.status)
                val body = response.bodyAsText()
                assertTrue(body.contains("cameraAvailable"))
            }
        }
    }
}

