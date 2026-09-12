package com.example

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

class BatteryTelemetryService {

    companion object {
        const val ENDPOINT_URL = "https://site--monitoramento-veicular-api--5w6bdqql7crx.code.run/api/veiculos/bateria"
        private const val TAG = "BatteryTelemetry"
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val _syncStatus = MutableStateFlow<SyncStatus>(SyncStatus.Idle)
    val syncStatus: StateFlow<SyncStatus> = _syncStatus.asStateFlow()

    private val _lastSentTime = MutableStateFlow<String?>(null)
    val lastSentTime: StateFlow<String?> = _lastSentTime.asStateFlow()

    suspend fun sendBatteryVoltage(voltageRaw: String, deviceName: String): Boolean {
        return withContext(Dispatchers.IO) {
            try {
                _syncStatus.value = SyncStatus.Sending

                // Extract numerical voltage value if possible (e.g., "12.4V" -> 12.4)
                val numericRegex = "([0-9]+(?:\\.[0-9]+)?)".toRegex()
                val numericMatch = numericRegex.find(voltageRaw)?.value
                val numericVoltage = numericMatch?.toDoubleOrNull()

                val timeFormatIso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
                val currentTimeStr = timeFormatIso.format(Date())

                val jsonObject = JSONObject().apply {
                    put("valor", voltageRaw)
                    put("tensao", numericVoltage ?: voltageRaw)
                    put("voltagem", numericVoltage ?: voltageRaw)
                    put("voltage", numericVoltage ?: voltageRaw)
                    put("dispositivo", deviceName)
                    put("timestamp", System.currentTimeMillis())
                    put("dataHora", currentTimeStr)
                }

                val mediaType = "application/json; charset=utf-8".toMediaType()
                val body = jsonObject.toString().toRequestBody(mediaType)

                val request = Request.Builder()
                    .url(ENDPOINT_URL)
                    .post(body)
                    .addHeader("Content-Type", "application/json")
                    .addHeader("Accept", "application/json")
                    .build()

                Log.d(TAG, "Enviando POST para $ENDPOINT_URL com payload: $jsonObject")
                val response = client.newCall(request).execute()
                val isSuccessful = response.isSuccessful
                val responseCode = response.code
                val responseBody = response.body?.string() ?: ""
                response.close()

                val timeDisplayFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
                val displayTime = timeDisplayFormat.format(Date())

                if (isSuccessful) {
                    _lastSentTime.value = displayTime
                    _syncStatus.value = SyncStatus.Success(displayTime, responseCode)
                    Log.d(TAG, "Telemetria enviada com sucesso: $voltageRaw ($responseCode - $responseBody)")
                    true
                } else {
                    _syncStatus.value = SyncStatus.Error("HTTP $responseCode: ${responseBody.take(50)}")
                    Log.w(TAG, "Erro do servidor ao enviar telemetria: $responseCode - $responseBody")
                    false
                }
            } catch (e: Exception) {
                Log.e(TAG, "Exceção ao enviar telemetria para Northflank", e)
                _syncStatus.value = SyncStatus.Error(e.localizedMessage ?: "Erro de rede")
                false
            }
        }
    }

    sealed class SyncStatus {
        object Idle : SyncStatus()
        object Sending : SyncStatus()
        data class Success(val time: String, val statusCode: Int) : SyncStatus()
        data class Error(val message: String) : SyncStatus()
    }
}
