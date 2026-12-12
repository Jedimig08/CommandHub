package com.commandhub.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import com.commandhub.data.CommandHubContainer

class DashboardViewModel(application: Application) : AndroidViewModel(application) {
    private val container = CommandHubContainer.getInstance(application)
    val uartManager = container.uartManager
    val bluetoothManager = container.bluetoothManager
    val cameraManager = container.cameraManager
    val sensorManager = container.sensorManager
    val tcpManager = container.tcpManager
    val hardwareManager = container.hardwareManager
    val privacyManager = container.privacyManager
    val settingsManager = container.settingsManager

    val keepScreenOn: Boolean
        get() = settingsManager.keepScreenOn

    val processingUiUrl: String
        get() = settingsManager.processingUiUrl

    val sensorDelayFastest: Boolean
        get() = settingsManager.sensorDelayFastest

    override fun onCleared() {
        super.onCleared()
        // Activities can clear, but background service keeps server running persistently
    }
}
