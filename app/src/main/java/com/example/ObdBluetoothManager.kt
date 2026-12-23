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
import java.util.Locale

class ObdBluetoothManager {

    private val bluetoothAdapter: BluetoothAdapter? = BluetoothAdapter.getDefaultAdapter()
    
    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _batteryVoltage = MutableStateFlow("-- V")
    val batteryVoltage: StateFlow<String> = _batteryVoltage.asStateFlow()

    private val _coolantTemp = MutableStateFlow("-- °C")
    val coolantTemp: StateFlow<String> = _coolantTemp.asStateFlow()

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
        _coolantTemp.value = "-- °C"
    }

    private var lastExecutedIdSolicitacao: Long = -1L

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
                // 1. Read Battery Voltage (ATRV) continuously
                sendCommand("ATRV")
                val response = readUntilPrompt()
                val parsed = parseVoltage(response)
                if (parsed != null) {
                    val currentDevName = (_connectionState.value as? ConnectionState.Connected)?.deviceName ?: "OBD Device"
                    telemetryService.sendBatteryVoltage(parsed, currentDevName)
                }

                // 2. Check pending temperature command from API (~every cycle)
                val pendingCommand = telemetryService.checkPendingCommand()
                if (pendingCommand != null && pendingCommand.idSolicitacao != lastExecutedIdSolicitacao) {
                    lastExecutedIdSolicitacao = pendingCommand.idSolicitacao
                    Log.d("ObdBluetoothManager", "Solicitação de temperatura pendente encontrada: id=${pendingCommand.idSolicitacao}, comando=${pendingCommand.comando}")

                    if (_connectionState.value is ConnectionState.Connected) {
                        // Execute command sequentially on the same Bluetooth stream
                        sendCommand(pendingCommand.comando)
                        val tempResponse = readUntilPrompt()
                        val celsius = parseCoolantTemp(tempResponse)

                        if (celsius != null) {
                            val formattedTemp = String.format(Locale.US, "%.1f °C", celsius)
                            _coolantTemp.value = formattedTemp
                            telemetryService.sendTemperatureResult(
                                idSolicitacao = pendingCommand.idSolicitacao,
                                sucesso = true,
                                temperaturaCelsius = celsius,
                                mensagem = null
                            )
                            Log.d("ObdBluetoothManager", "Temperatura calculada e enviada com sucesso: $formattedTemp")
                        } else {
                            _coolantTemp.value = "Erro na leitura"
                            telemetryService.sendTemperatureResult(
                                idSolicitacao = pendingCommand.idSolicitacao,
                                sucesso = false,
                                temperaturaCelsius = null,
                                mensagem = "Não foi possível obter a temperatura do motor. Resposta ECU inválida: $tempResponse"
                            )
                            Log.w("ObdBluetoothManager", "Falha na leitura da temperatura. Resposta ECU: $tempResponse")
                        }
                    }
                }

                delay(2000) // Delay between cycles (~2s)
            }
        } catch (e: Exception) {
            Log.e("ObdBluetoothManager", "OBD loop error", e)
            _connectionState.value = ConnectionState.Error("Connection lost")
            disconnect()
        }
    }

    fun sendCommand(cmd: String) {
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

    private fun parseCoolantTemp(rawResponse: String): Double? {
        val upper = rawResponse.uppercase(Locale.US)
        if (upper.contains("NO DATA") || upper.contains("?") || upper.contains("7F")) {
            return null
        }
        val clean = upper.replace("\r", " ").replace("\n", " ")
        val tokens = clean.split("\\s+".toRegex()).filter { it.isNotBlank() }

        // Must strictly validate sequence "62", "11", "39"
        for (i in 0 until tokens.size - 3) {
            if (tokens[i] == "62" && tokens[i+1] == "11" && tokens[i+2] == "39") {
                val hexVal = tokens[i+3]
                val a = hexVal.toIntOrNull(16)
                if (a != null) {
                    // Formula: ((A * 2) - 32) / 1.8
                    return ((a * 2.0) - 32.0) / 1.8
                }
            }
        }

        // Fallback: joined search for "621139"
        val joined = tokens.joinToString("")
        val idx = joined.indexOf("621139")
        if (idx != -1 && joined.length >= idx + 8) {
            val hexVal = joined.substring(idx + 6, idx + 8)
            val a = hexVal.toIntOrNull(16)
            if (a != null) {
                return ((a * 2.0) - 32.0) / 1.8
            }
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
