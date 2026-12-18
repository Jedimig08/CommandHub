package com.commandhub.server.routes

import com.commandhub.server.WebAssetLoader
import com.commandhub.viewmodel.SensorData
import com.commandhub.viewmodel.SensorManager
import io.ktor.http.ContentType
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.send
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

import com.commandhub.server.escapeHtml

@Serializable
data class SensorReadingResponse(
    val id: Int,
    val value: SensorData? = null,
    val status: String = "ok",
)

fun Route.configureSensorRoutes(
    assetLoader: WebAssetLoader,
    sensorManager: SensorManager,
    register: (path: String, name: String, body: suspend RoutingContext.() -> Unit) -> Unit,
) {
    register("/sensors", "Sensors Hub") {
        val sensors = sensorManager.getAvailableSensors()
        val sensorCards = sensors.joinToString("") { info ->
            val safeName = escapeHtml(info.name)
            val safeType = escapeHtml(info.stringType)
            val safeVendor = escapeHtml(info.vendor)
            """
            <div style="background: white; padding: 20px; border-radius: 12px; box-shadow: 0 4px 6px rgba(0,0,0,0.1); margin-bottom: 10px;">
                <h3>$safeName</h3>
                <p>Type: $safeType | Vendor: $safeVendor</p>
                <a href='/sensors/${info.type}' style="display: inline-block; background: #007AFF; color: white; padding: 10px 20px; border-radius: 6px; text-decoration: none; font-weight: bold;">View Data</a>
            </div>
            """
        }

        val html = assetLoader.load("sensors_hub.html", mapOf("sensorCards" to sensorCards))
        call.respondText(html, ContentType.Text.Html)
    }

    get("/sensors/{type}") {
        val sensorType = call.parameters["type"]?.toIntOrNull() ?: return@get
        val sensors = sensorManager.getAvailableSensors()
        val info = sensors.find { it.type == sensorType }

        val html = assetLoader.load(
            "sensor_viewer.html",
            mapOf(
                "sensorName" to escapeHtml(info?.name ?: "Unknown Sensor"),
                "sensorVendor" to escapeHtml(info?.vendor ?: ""),
                "sensorType" to sensorType.toString(),
            ),
        )
        call.respondText(html, ContentType.Text.Html)
    }

    webSocket("/sensors-ws/{type}") {
        val sensorType = call.parameters["type"]?.toIntOrNull() ?: return@webSocket
        val flow = sensorManager.subscribeSensor(sensorType)
        val job = launch {
            flow.collect { data ->
                send(Json.encodeToString(data))
            }
        }
        try {
            incoming.consumeEach { }
        } finally {
            job.cancel()
            sensorManager.unsubscribeSensor(sensorType)
        }
    }

    get("/api/sensors") {
        call.respond(sensorManager.getAvailableSensors())
    }

    get("/api/sensors/{type}") {
        val type = call.parameters["type"]?.toIntOrNull() ?: return@get
        val flow = sensorManager.getSensorFlow(type)
        val latestValue = flow.replayCache.firstOrNull()
        call.respond(
            if (latestValue != null) {
                SensorReadingResponse(id = type, value = latestValue)
            } else {
                SensorReadingResponse(id = type, status = "waiting_for_data")
            },
        )
    }
}
