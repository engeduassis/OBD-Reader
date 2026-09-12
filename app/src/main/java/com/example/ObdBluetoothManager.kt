package com.example

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

class ObdBluetoothManager {

    private val bluetoothAdapter: BluetoothAdapter? = BluetoothAdapter.getDefaultAdapter()
    
    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _batteryVoltage = MutableStateFlow("-- V")
    val batteryVoltage: StateFlow<String> = _batteryVoltage.asStateFlow()

    val telemetryService = BatteryTelemetryService()

    private var socket: BluetoothSocket? = null
    private var inputStream: InputStream? = null
    private var outputStream: OutputStream? = null

    // Standard SerialPort UUID
    private val uuid = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

    @SuppressLint("MissingPermission")
    fun getPairedDevices(): List<BluetoothDevice> {
        return bluetoothAdapter?.bondedDevices?.toList() ?: emptyList()
    }

    @SuppressLint("MissingPermission")
    suspend fun connectToDevice(device: BluetoothDevice) {
        _connectionState.value = ConnectionState.Connecting
        withContext(Dispatchers.IO) {
            try {
                socket = device.createRfcommSocketToServiceRecord(uuid)
                bluetoothAdapter?.cancelDiscovery()
                socket?.connect()
                
                inputStream = socket?.inputStream
                outputStream = socket?.outputStream

                if (socket?.isConnected == true) {
                    _connectionState.value = ConnectionState.Connected(device.name ?: "Unknown")
                    initializeObdAndStartReading()
                } else {
                    _connectionState.value = ConnectionState.Error("Failed to connect")
                }
            } catch (e: IOException) {
                Log.e("ObdBluetoothManager", "Connection error", e)
                _connectionState.value = ConnectionState.Error(e.message ?: "Connection error")
                disconnect()
            }
        }
    }

    fun disconnect() {
        try {
            socket?.close()
        } catch (e: IOException) {
            Log.e("ObdBluetoothManager", "Error closing socket", e)
        }
        socket = null
        inputStream = null
        outputStream = null
        _connectionState.value = ConnectionState.Disconnected
        _batteryVoltage.value = "-- V"
    }

    private suspend fun initializeObdAndStartReading() {
        try {
            _batteryVoltage.value = "Initializing..."
            // Reset
            sendCommand("ATZ")
            delay(1000) // ATZ takes a bit longer
            readUntilPrompt()

            // Echo off
            sendCommand("ATE0")
            readUntilPrompt()

            // Auto protocol
            sendCommand("ATSP0")
            readUntilPrompt()

            // Start reading loop
            while (_connectionState.value is ConnectionState.Connected) {
                sendCommand("ATRV")
                val response = readUntilPrompt()
                val parsed = parseVoltage(response)
                if (parsed != null) {
                    val currentDevName = (_connectionState.value as? ConnectionState.Connected)?.deviceName ?: "OBD Device"
                    telemetryService.sendBatteryVoltage(parsed, currentDevName)
                }
                delay(2000) // Delay between reads
            }
        } catch (e: Exception) {
            Log.e("ObdBluetoothManager", "OBD loop error", e)
            _connectionState.value = ConnectionState.Error("Connection lost")
            disconnect()
        }
    }

    private fun sendCommand(cmd: String) {
        outputStream?.write("$cmd\r".toByteArray())
        outputStream?.flush()
    }

    private fun readUntilPrompt(): String {
        val stream = inputStream ?: return ""
        val builder = java.lang.StringBuilder()
        try {
            var b: Char
            while (true) {
                val byteRead = stream.read()
                if (byteRead == -1) break
                b = byteRead.toChar()
                if (b == '>') break
                builder.append(b)
            }
        } catch (e: IOException) {
            Log.e("ObdBluetoothManager", "Read error", e)
            throw e
        }
        return builder.toString()
    }

    private fun parseVoltage(rawResponse: String): String? {
        // e.g., "12.4V", "12.4 V"
        val lines = rawResponse.split("\r", "\n")
        val voltageLine = lines.find { it.contains("V", ignoreCase = true) }
        if (voltageLine != null) {
            val trimmed = voltageLine.trim()
            _batteryVoltage.value = trimmed
            return trimmed
        }
        return null
    }

    sealed class ConnectionState {
        object Disconnected : ConnectionState()
        object Connecting : ConnectionState()
        data class Connected(val deviceName: String) : ConnectionState()
        data class Error(val message: String) : ConnectionState()
    }
}
