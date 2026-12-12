package com.commandhub.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.commandhub.viewmodel.BluetoothClassicManager
import com.commandhub.viewmodel.CameraManager
import com.commandhub.viewmodel.DashboardServer
import com.commandhub.viewmodel.HardwareManager
import com.commandhub.viewmodel.SensorManager
import com.commandhub.viewmodel.TcpManager
import com.commandhub.viewmodel.UartManager

class CommandHubContainer(context: Context) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    val privacyManager = PrivacyManager(appContext)
    val uartManager = UartManager(appContext)
    val bluetoothManager = BluetoothClassicManager(appContext)
    val cameraManager = CameraManager(appContext)
    val sensorManager = SensorManager(appContext)
    val tcpManager = TcpManager()
    val hardwareManager = HardwareManager(appContext)
    val settingsManager = SettingsManager(appContext, sensorManager)

    val server: DashboardServer

    init {
        server = DashboardServer(
            context = appContext,
            port = 8080,
            uartManager = uartManager,
            bluetoothManager = bluetoothManager,
            cameraManager = cameraManager,
            sensorManager = sensorManager,
            tcpManager = tcpManager,
            hardwareManager = hardwareManager,
            privacyManager = privacyManager,
            getProcessingUrl = { settingsManager.processingUiUrl },
            setProcessingUrl = { url -> mainHandler.post { settingsManager.updateProcessingUiUrl(url) } },
            publishDomain = { mainHandler.post { server.registerService() } },
            getKeepScreenOn = { settingsManager.keepScreenOn },
            setKeepScreenOnEnabled = { enabled -> mainHandler.post { settingsManager.setKeepScreenOnEnabled(enabled) } },
            getSensorDelayFastest = { settingsManager.sensorDelayFastest },
            updateSensorDelayMode = { fastest -> mainHandler.post { settingsManager.updateSensorDelayMode(fastest) } },
        )
    }

    companion object {
        @Volatile
        private var instance: CommandHubContainer? = null

        fun getInstance(context: Context): CommandHubContainer {
            return instance ?: synchronized(this) {
                instance ?: CommandHubContainer(context).also { instance = it }
            }
        }
    }
}
