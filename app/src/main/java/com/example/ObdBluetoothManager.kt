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
import kotlin.math.round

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

    // Resultado de temperatura mantido em memória enquanto a API não confirmar o recebimento.
    // Observação: pode ser perdido se o processo Android for encerrado.
    private var pendingTemperatureResult: BatteryTelemetryService.TemperatureResult? = null

    private companion object {
        const val TAG = "ObdBluetoothManager"
        const val COMMAND_COOLANT_TEMP = "221139"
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
                // 1. Read Battery Voltage (ATRV) continuously
                sendCommand("ATRV")
                val response = readUntilPrompt()
                val parsed = parseVoltage(response)
                if (parsed != null) {
                    val currentDevName = (_connectionState.value as? ConnectionState.Connected)?.deviceName ?: "OBD Device"
                    telemetryService.sendBatteryVoltage(parsed, currentDevName)
                }

                // 2. Process pending temperature result retry or check for a new dashboard request
                handleTemperatureRequests()

                delay(2000) // Delay between cycles (~2s)
            }
        } catch (e: Exception) {
            Log.e(TAG, "OBD loop error", e)
            _connectionState.value = ConnectionState.Error("Connection lost")
            disconnect()
        }
    }

    private suspend fun handleTemperatureRequests() {
        // Se houver resultado ainda não confirmado pela API, tenta reenviar sem repetir o comando na ECU
        val storedResult = pendingTemperatureResult
        if (storedResult != null) {
            val confirmed = telemetryService.sendTemperatureResult(storedResult)
            if (confirmed) {
                Log.d(TAG, "Resultado de temperatura pendente confirmado pela API: id=${storedResult.idSolicitacao}")
                pendingTemperatureResult = null
            } else {
                Log.w(TAG, "Falha ao reenviar resultado de temperatura: id=${storedResult.idSolicitacao}. Nova tentativa no próximo ciclo.")
            }
            return
        }

        // Sem resultado pendente de confirmação: consulta a API por nova solicitação
        val pendingCommand = telemetryService.checkPendingCommand() ?: return
        val comandoRecebido = pendingCommand.comando.trim()

        if (comandoRecebido != COMMAND_COOLANT_TEMP) {
            Log.w(TAG, "Solicitação ignorada por comando inválido: id=${pendingCommand.idSolicitacao}, comando='$comandoRecebido'")
            val invalidCommandResult = BatteryTelemetryService.TemperatureResult(
                idSolicitacao = pendingCommand.idSolicitacao,
                sucesso = false,
                temperaturaCelsius = null,
                mensagem = "Comando inválido para consulta da temperatura do motor."
            )
            storeAndSendTemperatureResult(invalidCommandResult)
            return
        }

        if (_connectionState.value !is ConnectionState.Connected) {
            return
        }

        Log.d(TAG, "Executando solicitação de temperatura: id=${pendingCommand.idSolicitacao}")
        val result = try {
            // Execute command sequentially on the same Bluetooth stream
            sendCommand(COMMAND_COOLANT_TEMP)
            val tempResponse = readUntilPrompt()
            buildTemperatureResultFromResponse(pendingCommand.idSolicitacao, tempResponse)
        } catch (e: IOException) {
            Log.e(TAG, "Falha de comunicação Bluetooth ao consultar temperatura (id=${pendingCommand.idSolicitacao})", e)
            _coolantTemp.value = "Erro na leitura"
            val btErrorResult = BatteryTelemetryService.TemperatureResult(
                idSolicitacao = pendingCommand.idSolicitacao,
                sucesso = false,
                temperaturaCelsius = null,
                mensagem = "Falha de comunicação Bluetooth ao consultar a temperatura do motor."
            )
            storeAndSendTemperatureResult(btErrorResult)
            throw e
        }

        storeAndSendTemperatureResult(result)
    }

    private suspend fun storeAndSendTemperatureResult(result: BatteryTelemetryService.TemperatureResult) {
        pendingTemperatureResult = result
        val confirmed = telemetryService.sendTemperatureResult(result)
        if (confirmed) {
            Log.d(TAG, "Resultado de temperatura enviado e confirmado pela API: id=${result.idSolicitacao}")
            pendingTemperatureResult = null
        } else {
            Log.w(TAG, "Falha ao enviar resultado de temperatura (id=${result.idSolicitacao}). Mantido em memória para nova tentativa.")
        }
    }

    private fun buildTemperatureResultFromResponse(
        idSolicitacao: Long,
        rawResponse: String
    ): BatteryTelemetryService.TemperatureResult {
        val celsius = parseCoolantTemp(rawResponse)
        return if (celsius != null) {
            val roundedCelsius = round(celsius * 10.0) / 10.0
            val formattedTemp = String.format(Locale("pt", "BR"), "%.1f °C", roundedCelsius)
            _coolantTemp.value = formattedTemp
            Log.d(TAG, "Temperatura do motor calculada: $formattedTemp")
            BatteryTelemetryService.TemperatureResult(
                idSolicitacao = idSolicitacao,
                sucesso = true,
                temperaturaCelsius = roundedCelsius,
                mensagem = null
            )
        } else {
            _coolantTemp.value = "Erro na leitura"
            val errorMessage = buildTemperatureErrorMessage(rawResponse)
            Log.w(TAG, "Falha ao interpretar resposta da temperatura (id=$idSolicitacao): $errorMessage | raw='$rawResponse'")
            BatteryTelemetryService.TemperatureResult(
                idSolicitacao = idSolicitacao,
                sucesso = false,
                temperaturaCelsius = null,
                mensagem = errorMessage
            )
        }
    }

    private fun buildTemperatureErrorMessage(rawResponse: String): String {
        val upper = rawResponse.uppercase(Locale.US)
        return when {
            upper.isBlank() -> "Resposta vazia do adaptador OBD-II ao consultar a temperatura."
            upper.contains("NO DATA") -> "A ECU não retornou dados de temperatura do motor."
            upper.contains("7F") -> "A ECU retornou uma resposta negativa ao consultar a temperatura."
            upper.contains("?") -> "O adaptador OBD-II não reconheceu o comando de temperatura."
            else -> "Não foi possível obter a temperatura do motor a partir da resposta da ECU."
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

    internal fun parseCoolantTemp(rawResponse: String): Double? {
        if (rawResponse.isBlank()) {
            return null
        }
        val upper = rawResponse.uppercase(Locale.US)
        if (upper.contains("NO DATA") || upper.contains("?") || upper.contains("7F")) {
            return null
        }
        val clean = upper.replace("\r", " ").replace("\n", " ")
        val tokens = clean.split("\\s+".toRegex()).filter { it.isNotBlank() }

        // Must strictly validate sequence "62", "11", "39" followed by a 2-char hex byte
        for (i in 0 until tokens.size - 2) {
            if (tokens[i] == "62" && tokens[i + 1] == "11" && tokens[i + 2] == "39") {
                if (i + 3 >= tokens.size) {
                    return null
                }
                val hexVal = tokens[i + 3]
                if (!isValidHexByte(hexVal)) {
                    return null
                }
                val a = hexVal.toIntOrNull(16) ?: return null
                return calculateExperimentalCoolantTempCelsius(a)
            }
        }

        // Fallback for compact response without spaces (e.g., "62113965")
        val joined = tokens.joinToString("")
        val idx = joined.indexOf("621139")
        if (idx != -1 && joined.length >= idx + 8) {
            val hexVal = joined.substring(idx + 6, idx + 8)
            if (isValidHexByte(hexVal)) {
                val a = hexVal.toIntOrNull(16) ?: return null
                return calculateExperimentalCoolantTempCelsius(a)
            }
        }

        return null
    }

    private fun isValidHexByte(value: String): Boolean {
        return value.length == 2 && value.all { it in '0'..'9' || it in 'A'..'F' }
    }

    // Fórmula experimental baseada nas medições realizadas no Ford Fiesta 2006 Zetec 1.0.
    // Centralizada para facilitar eventual calibração futura.
    internal fun calculateExperimentalCoolantTempCelsius(a: Int): Double {
        return ((a * 2.0) - 32.0) / 1.8
    }

    sealed class ConnectionState {
        object Disconnected : ConnectionState()
        object Connecting : ConnectionState()
        data class Connected(val deviceName: String) : ConnectionState()
        data class Error(val message: String) : ConnectionState()
    }
}
