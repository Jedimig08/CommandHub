package com.commandhub.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import com.commandhub.viewmodel.SensorManager

class SettingsManager(context: Context, private val sensorManager: SensorManager) {
    private val prefs = context.applicationContext.getSharedPreferences("dashboard_prefs", Context.MODE_PRIVATE)
    private val mainHandler = Handler(Looper.getMainLooper())

    var keepScreenOn by mutableStateOf(prefs.getBoolean("keep_screen_on", true))
        private set

    var processingUiUrl by mutableStateOf(prefs.getString("processing_ui_url", "http://127.0.0.1:5000/") ?: "http://127.0.0.1:5000/")
        private set

    var sensorDelayFastest by mutableStateOf(prefs.getBoolean("sensor_delay_fastest", false))
        private set

    init {
        if (sensorDelayFastest) {
            sensorManager.setSensorDelayMode(android.hardware.SensorManager.SENSOR_DELAY_FASTEST)
        }
    }

    private fun updateStateOnMainThread(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post(action)
        }
    }

    fun setKeepScreenOnEnabled(enabled: Boolean) {
        prefs.edit { putBoolean("keep_screen_on", enabled) }
        updateStateOnMainThread { keepScreenOn = enabled }
    }

    fun updateProcessingUiUrl(url: String) {
        prefs.edit { putString("processing_ui_url", url) }
        updateStateOnMainThread { processingUiUrl = url }
    }

    fun updateSensorDelayMode(fastest: Boolean) {
        prefs.edit { putBoolean("sensor_delay_fastest", fastest) }
        updateStateOnMainThread { sensorDelayFastest = fastest }
        sensorManager.setSensorDelayMode(
            if (fastest) android.hardware.SensorManager.SENSOR_DELAY_FASTEST
            else android.hardware.SensorManager.SENSOR_DELAY_UI,
        )
    }
}

