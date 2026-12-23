package com.example

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class MainViewModel : ViewModel() {

    val obdManager = ObdBluetoothManager()

    val connectionState = obdManager.connectionState.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        ObdBluetoothManager.ConnectionState.Disconnected
    )

    val batteryVoltage = obdManager.batteryVoltage.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        "-- V"
    )

    val coolantTemp = obdManager.coolantTemp.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        "-- °C"
    )

    val syncStatus = obdManager.telemetryService.syncStatus.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        BatteryTelemetryService.SyncStatus.Idle
    )

    val lastSentTime = obdManager.telemetryService.lastSentTime.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        null
    )

    fun connect(device: BluetoothDevice) {
        viewModelScope.launch {
            obdManager.connectToDevice(device)
        }
    }

    fun requestCoolantTemperature() {
        viewModelScope.launch {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                obdManager.sendCommand("221139")
            }
        }
    }

    fun disconnect() {
        obdManager.disconnect()
    }

    @SuppressLint("MissingPermission")
    fun getPairedDevices(): List<BluetoothDevice> {
        return obdManager.getPairedDevices()
    }

    override fun onCleared() {
        super.onCleared()
        obdManager.disconnect()
    }
}
