package com.commandhub.server.routes

import com.commandhub.server.WebAssetLoader
import com.commandhub.viewmodel.BluetoothClassicManager
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

import com.commandhub.server.escapeHtml

private fun isValidBluetoothInput(text: String): Boolean {
    return text.isNotBlank() && (text.length <= 200)
}

fun Route.configureBluetoothRoutes(
    assetLoader: WebAssetLoader,
    bluetoothManager: BluetoothClassicManager,
    register: (path: String, name: String, body: suspend RoutingContext.() -> Unit) -> Unit,
) {
    register("/bluetooth", "Bluetooth Console") {
        val devices = bluetoothManager.getPairedDevices()
        val deviceOptions = devices.joinToString("") { (name, address) ->
            val safeName = escapeHtml(name)
            val safeAddress = escapeHtml(address)
            "<option value=\"$safeAddress\">$safeName ($safeAddress)</option>"
        }

        val controls = """
            <select id="device" aria-label="Bluetooth Device Selector">
                $deviceOptions
            </select>

            <button onclick="
                const addr = document.getElementById('device').value;
                fetch('/bluetooth-connect', {
                    method:'POST',
                    body: addr
                })
                .then(r => r.text())
                .then(m => appendLog('SYSTEM: ' + m));
            ">
                Connect
            </button>

            <br><br>
        """.trimIndent()

        call.respondText(
            assetLoader.loadTerminalPage(
                title = "Bluetooth Console",
                wsEndpoint = "/bluetooth-ws",
                sendEndpoint = "/bluetooth-send",
                extraControls = controls,
            ),
            ContentType.Text.Html,
        )
    }

    get("/api/bluetooth/devices") {
        call.respond(bluetoothManager.getPairedDevices())
    }

    webSocket("/bluetooth-ws") {
        val sendJob = launch {
            try {
                bluetoothManager.dataFlow.collect {
                    send(it)
                }
            } catch (_: Exception) {
                cancel()
            }
        }

        try {
            for (frame in incoming) {
                val text = (frame as? Frame.Text)?.readText()?.trim() ?: continue
                if (isValidBluetoothInput(text)) {
                    bluetoothManager.send(text)
                }
            }
        } finally {
            sendJob.cancel()
        }
    }

    post("/bluetooth-send") {
        val text = call.receiveText()
        when {
            !isValidBluetoothInput(text) -> call.respondText(
                "Send failed: invalid Bluetooth input",
                status = HttpStatusCode.BadRequest,
            )
            bluetoothManager.send(text) -> call.respond(HttpStatusCode.OK)
            else -> call.respondText(
                "Send failed: Bluetooth not connected or write error",
                status = HttpStatusCode.ServiceUnavailable,
            )
        }
    }

    post("/bluetooth-connect") {
        val address = call.receiveText()
        val result = bluetoothManager.connect(address)
        call.respondText(result)
    }
}
