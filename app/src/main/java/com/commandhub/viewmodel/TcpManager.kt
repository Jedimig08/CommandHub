package com.commandhub.viewmodel

import android.util.Log
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.concurrent.thread

class TcpManager {

    private var socket: Socket? = null
    private var outputStream: OutputStream? = null
    private var inputStream: InputStream? = null
    @Volatile private var isRunning = false

    private val connectionLock = Any()
    private val writeLock = Any()

    // Flow for real-time WebSocket push
    private val _dataFlow = MutableSharedFlow<String>(extraBufferCapacity = 100)
    val dataFlow: SharedFlow<String> = _dataFlow.asSharedFlow()

    fun connect(ip: String, port: Int): String = synchronized(connectionLock) {
        val targetIp = ip.trim()
        if (targetIp.isBlank() || port !in 1..65535) {
            return "Error: Invalid IP/hostname or port out of range (1-65535)"
        }

        return try {
            disconnectInternal()
            var result = ""
            var tempSocket: Socket? = null
            val t = thread {
                try {
                    val s = Socket()
                    tempSocket = s
                    s.tcpNoDelay = true
                    s.connect(InetSocketAddress(targetIp, port), 5000)
                    socket = s
                    outputStream = s.getOutputStream()
                    inputStream = s.getInputStream()
                    startReading()
                    result = "Connected to $targetIp:$port"
                } catch (e: Exception) {
                    Log.e("TcpManager", "Connection failed", e)
                    result = "Error: ${e.message}"
                    runCatching { tempSocket?.close() }
                }
            }
            t.join(5000)
            if (t.isAlive) {
                runCatching { tempSocket?.close() }
                "Connection timed out"
            } else {
                result.ifEmpty { "Connection timed out" }
            }
        } catch (e: Exception) {
            "Connection logic failed: ${e.message}"
        }
    }

    private fun startReading() {
        isRunning = true
        thread(start = true, name = "WifiReadThread") {
            val buffer = ByteArray(4096)
            while (isRunning) {
                try {
                    val bytes = inputStream?.read(buffer) ?: -1
                    if (bytes > 0) {
                        val message = String(buffer, 0, bytes, Charsets.UTF_8)
                        _dataFlow.tryEmit(message)
                    } else if (bytes == -1) {
                        isRunning = false
                        break
                    }
                } catch (e: Exception) {
                    if (isRunning) Log.e("TcpManager", "Read error", e)
                    isRunning = false
                    break
                }
            }
            disconnect()
        }
    }

    /** Returns true only if the bytes were written and flushed. */
    fun send(data: String): Boolean {
        synchronized(writeLock) {
            return try {
                val stream = outputStream ?: return false
                val bytes = (data + "\n").toByteArray(Charsets.UTF_8)
                stream.write(bytes)
                stream.flush()
                true
            } catch (e: Exception) {
                Log.e("TcpManager", "Write failed", e)
                false
            }
        }
    }

    fun disconnect() = synchronized(connectionLock) {
        disconnectInternal()
    }

    private fun disconnectInternal() {
        isRunning = false
        try {
            inputStream?.close()
            outputStream?.close()
            socket?.close()
        } catch (e: Exception) {
            Log.e("TcpManager", "Disconnect error", e)
        } finally {
            inputStream = null
            outputStream = null
            socket = null
        }
    }
}
