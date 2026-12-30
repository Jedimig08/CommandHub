package com.commandhub.viewmodel

import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import com.commandhub.data.PrivacyManager
import com.commandhub.server.WebAssetLoader
import com.commandhub.server.routes.configureBluetoothRoutes
import com.commandhub.server.routes.configureCameraRoutes
import com.commandhub.server.routes.configureCoreRoutes
import com.commandhub.server.routes.configureFlashlightRoutes
import com.commandhub.server.routes.configureHardwareRoutes
import com.commandhub.server.routes.configurePrivacyRoutes
import com.commandhub.server.routes.configureProcessingProxyRoutes
import com.commandhub.server.routes.configureSensorRoutes
import com.commandhub.server.routes.configureTcpRoutes
import com.commandhub.server.routes.configureUartRoutes
import com.commandhub.server.routes.installPrivacyInterceptor
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.Serializable
import java.io.IOException
import java.util.Collections
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

@Serializable
data class TcpConnectRequest(val ip: String = "", val port: Int = 8888)

@Serializable
data class FlashlightRequest(val enabled: Boolean = false)

class DashboardServer(
    private val context: Context,
    private val port: Int = 8080,
    private val getProcessingUrl: () -> String = { "" },
    private val setProcessingUrl: (String) -> Unit = {},
    private val publishDomain: () -> Unit = {},
    private val getKeepScreenOn: () -> Boolean = { true },
    private val setKeepScreenOnEnabled: (Boolean) -> Unit = {},
    private val getSensorDelayFastest: () -> Boolean = { false },
    private val updateSensorDelayMode: (Boolean) -> Unit = {},
    private val uartManager: UartManager,
    private val bluetoothManager: BluetoothClassicManager,
    private val cameraManager: CameraManager,
    private val sensorManager: SensorManager,
    private val tcpManager: TcpManager,
    private val hardwareManager: HardwareManager,
    val privacyManager: PrivacyManager = PrivacyManager(context),
) {
    private val webAssetLoader = WebAssetLoader(context)
    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null
    private var nsdManager: NsdManager? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val privacyHandler = Handler(Looper.getMainLooper())

    private val serviceName = "command-hub"
    private val serviceType = "_http._tcp."
    private val nsdLock = Any()
    private var registrationListener: NsdManager.RegistrationListener? = null

    private val registeredEndpoints =
        Collections.synchronizedList(mutableListOf<Pair<String, String>>())

    companion object {
        @Volatile private var guardInstalled = false
        // Ktor ws-pinger runs on Dispatchers.IO standalone, outside the
        // server parent context, so its IOException escapes coroutines
        // entirely (TCL crash 2026-12-30 after supervisor guard).
        // Swallow only connection-reset IOExceptions; delegate the rest.
        fun installConnectionResetGuard() {
            if (guardInstalled) return
            guardInstalled = true
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, e ->
                val cause = generateSequence(e) { it.cause }.firstOrNull { it is IOException }
                if (cause != null && (cause.message?.contains("Connection reset") == true ||
                        cause.message?.contains("Broken pipe") == true)) {
                    Log.w("DashboardServer", "Swallowed client reset on ${thread.name}: ${cause.message}")
                } else {
                    previous?.uncaughtException(thread, e)
                }
            }
        }
    }

    @SuppressLint("WakelockTimeout")
    fun start() {
        installConnectionResetGuard()
        registeredEndpoints.clear()

        // Hook up privacy state changes to immediate stream/hardware teardowns.
        // CameraX requires the main thread for unbind calls, and a failing teardown
        // must never fail the request that triggered it.
        privacyManager.onPrivacyStateChanged = { state ->
            privacyHandler.post {
                val isOffline = state.accessMode == com.commandhub.data.AccessMode.OFFLINE
                runCatching { if (isOffline || !state.cameraEnabled) cameraManager.stopStreaming() }
                    .onFailure { Log.e("DashboardServer", "Camera teardown failed", it) }
                runCatching { if (isOffline || !state.flashlightEnabled) cameraManager.setFlashlight(false) }
                    .onFailure { Log.e("DashboardServer", "Flashlight teardown failed", it) }
                runCatching { if (isOffline || !state.sensorsEnabled) sensorManager.stopAll() }
                    .onFailure { Log.e("DashboardServer", "Sensor teardown failed", it) }
                runCatching { if (isOffline || !state.bluetoothEnabled) bluetoothManager.disconnect() }
                    .onFailure { Log.e("DashboardServer", "Bluetooth teardown failed", it) }
                runCatching { if (isOffline || !state.uartEnabled) uartManager.disconnect() }
                    .onFailure { Log.e("DashboardServer", "UART teardown failed", it) }
                runCatching { if (isOffline || !state.tcpEnabled) tcpManager.disconnect() }
                    .onFailure { Log.e("DashboardServer", "TCP teardown failed", it) }
            }
        }
        privacyManager.onPrivacyStateChanged?.invoke(privacyManager.getState())

        // Acquire Locks to prevent sleep and throttling
        try {
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            multicastLock = wifiManager.createMulticastLock("CommandHubLock").apply {
                setReferenceCounted(true)
                acquire()
            }

            val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "CommandHub:WakeLock",
            ).apply {
                setReferenceCounted(false)
                // 24-hour max safety timeout so system can release if app crashes unexpectedly
                acquire(24 * 60 * 60 * 1000L)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        try {
            // A viewer resetting its socket must never kill the process:
            // Ktor's ws-pinger/copyTo IOException escaped uncaught twice
            // on Galaxy (2026-12-30). Supervisor + handler log and drop
            // the connection instead of reaching the default handler.
            val serverScopeGuard = SupervisorJob() + CoroutineExceptionHandler { _, e ->
                if (e is CancellationException) return@CoroutineExceptionHandler
                if (e is IOException) {
                    Log.w("DashboardServer", "Client connection dropped: ${e.message}")
                } else {
                    Log.e("DashboardServer", "Unhandled server coroutine error", e)
                }
            }
            server = CoroutineScope(serverScopeGuard).embeddedServer(CIO, port = port, host = "0.0.0.0", parentCoroutineContext = serverScopeGuard) {
                installPrivacyInterceptor(privacyManager)
                install(ContentNegotiation) { json() }
                install(WebSockets) {
                    pingPeriod = Duration.ZERO // ws-pinger IOException crash; viewer liveness via frame flow
                    timeout = 40.seconds
                    maxFrameSize = 10 * 1024 * 1024L
                    masking = false
                }

                routing {
                    fun register(path: String, name: String, body: suspend RoutingContext.() -> Unit) {
                        registeredEndpoints.add(path to name)
                        get(path) { body() }
                    }

                    configurePrivacyRoutes(webAssetLoader, privacyManager, ::register)
                    configureProcessingProxyRoutes(context, getProcessingUrl)
                    configureCoreRoutes(
                        assetLoader = webAssetLoader,
                        context = context,
                        getProcessingUrl = getProcessingUrl,
                        setProcessingUrl = setProcessingUrl,
                        publishDomain = publishDomain,
                        getKeepScreenOn = getKeepScreenOn,
                        setKeepScreenOnEnabled = setKeepScreenOnEnabled,
                        getSensorDelayFastest = getSensorDelayFastest,
                        updateSensorDelayMode = updateSensorDelayMode,
                        registeredEndpoints = registeredEndpoints,
                        register = ::register,
                    )
                    configureBluetoothRoutes(webAssetLoader, bluetoothManager, ::register)
                    configureTcpRoutes(webAssetLoader, tcpManager, ::register)
                    configureUartRoutes(webAssetLoader, uartManager, ::register)
                    configureCameraRoutes(webAssetLoader, cameraManager, ::register)
                    configureSensorRoutes(webAssetLoader, sensorManager, ::register)
                    configureHardwareRoutes(webAssetLoader, hardwareManager, ::register)
                    configureFlashlightRoutes(cameraManager)
                }
            }.start(wait = false)
            registerService(port)
        } catch (e: Exception) {
            Log.e("DashboardServer", "Failed to start Ktor server on port $port", e)
        }
    }

    fun registerService(port: Int = this.port) {
        synchronized(nsdLock) {
            nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager

            registrationListener?.let {
                try {
                    nsdManager?.unregisterService(it)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
                registrationListener = null
            }

            val serviceInfo = NsdServiceInfo().apply {
                serviceName = this@DashboardServer.serviceName
                serviceType = this@DashboardServer.serviceType
                this.port = port
            }

            registrationListener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(info: NsdServiceInfo) {
                    println("mDNS: Service registered")
                }

                override fun onRegistrationFailed(info: NsdServiceInfo, error: Int) {}
                override fun onServiceUnregistered(info: NsdServiceInfo) {}
                override fun onUnregistrationFailed(info: NsdServiceInfo, error: Int) {}
            }

            try {
                nsdManager?.registerService(
                    serviceInfo,
                    NsdManager.PROTOCOL_DNS_SD,
                    registrationListener,
                )
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    @Volatile private var isServerRunning = false

    fun stop() {
        synchronized(nsdLock) {
            if (!isServerRunning && server == null) return
            isServerRunning = false
            try {
                multicastLock?.let { if (it.isHeld) it.release() }
            } catch (e: Exception) {
                Log.w("DashboardServer", "Error releasing multicast lock", e)
            } finally {
                multicastLock = null
            }
            try {
                wakeLock?.let { if (it.isHeld) it.release() }
            } catch (e: Exception) {
                Log.w("DashboardServer", "Error releasing wake lock", e)
            } finally {
                wakeLock = null
            }
            try {
                server?.stop(1000, 2000)
            } catch (e: Exception) {
                Log.w("DashboardServer", "Error stopping Ktor engine", e)
            } finally {
                server = null
            }
            registrationListener?.let {
                try {
                    nsdManager?.unregisterService(it)
                } catch (e: Exception) {
                    Log.w("DashboardServer", "Error unregistering NSD service", e)
                }
                registrationListener = null
            }
        }
    }
}
