package com.pixhawk.gcslab.companion

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

data class BleDevice(val name: String, val address: String, val rssi: Int)

/**
 * BLE GATT client for the Pi's provisioning service (UUIDs in PI_API_SPEC.md, "BLE provisioning"):
 * write SSID, password, then a command (APPLY_WIFI, TRACK_START, TRACK_STOP).
 * Callers must hold BLUETOOTH_SCAN/BLUETOOTH_CONNECT (Android 12+) or location (older).
 */
@SuppressLint("MissingPermission")
class BleProvisioner(private val context: Context) {
    companion object {
        val SERVICE: UUID = UUID.fromString("0000abcd-0000-1000-8000-00805f9b34fb")
        val SSID: UUID = UUID.fromString("0000abce-0000-1000-8000-00805f9b34fb")
        val PASSWORD: UUID = UUID.fromString("0000abcf-0000-1000-8000-00805f9b34fb")
        val COMMAND: UUID = UUID.fromString("0000abd0-0000-1000-8000-00805f9b34fb")
    }

    private val adapter get() = context.getSystemService(BluetoothManager::class.java)?.adapter
    private val _devices = MutableStateFlow<List<BleDevice>>(emptyList())
    val devices: StateFlow<List<BleDevice>> = _devices.asStateFlow()
    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val d = BleDevice(result.device.name ?: result.scanRecord?.deviceName ?: "Pi companion", result.device.address, result.rssi)
            _devices.value = (_devices.value.filter { it.address != d.address } + d).sortedByDescending { it.rssi }
        }
    }

    suspend fun scan(seconds: Int = 8) {
        val scanner = adapter?.bluetoothLeScanner ?: return
        _devices.value = emptyList()
        _scanning.value = true
        val filters = listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE)).build())
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        try {
            scanner.startScan(filters, settings, scanCallback)
            delay(seconds * 1000L)
        } finally {
            runCatching { scanner.stopScan(scanCallback) }
            _scanning.value = false
        }
    }

    /** Connects, writes each (characteristic, value) pair in order, disconnects. */
    suspend fun writeAll(address: String, writes: List<Pair<UUID, String>>): Result<Unit> {
        val device: BluetoothDevice = adapter?.getRemoteDevice(address) ?: return Result.failure(IllegalStateException("Bluetooth off"))
        val connected = CompletableDeferred<Boolean>()
        val discovered = CompletableDeferred<Boolean>()
        var writeDone = CompletableDeferred<Int>()
        val cb = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED) { connected.complete(true); gatt.discoverServices() }
                else if (newState == BluetoothProfile.STATE_DISCONNECTED) { connected.complete(false); discovered.complete(false) }
            }
            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) { discovered.complete(status == BluetoothGatt.GATT_SUCCESS) }
            override fun onCharacteristicWrite(gatt: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) { writeDone.complete(status) }
        }
        val gatt = device.connectGatt(context, false, cb, BluetoothDevice.TRANSPORT_LE)
        try {
            if (withTimeoutOrNull(10_000) { connected.await() } != true) return Result.failure(IllegalStateException("Could not connect"))
            if (withTimeoutOrNull(10_000) { discovered.await() } != true) return Result.failure(IllegalStateException("Service discovery failed"))
            val service = gatt.getService(SERVICE) ?: return Result.failure(IllegalStateException("Provisioning service not found"))
            for ((uuid, value) in writes) {
                val ch = service.getCharacteristic(uuid) ?: return Result.failure(IllegalStateException("Characteristic $uuid missing"))
                writeDone = CompletableDeferred()
                val bytes = value.toByteArray(Charsets.UTF_8)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    gatt.writeCharacteristic(ch, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
                } else {
                    @Suppress("DEPRECATION")
                    ch.value = bytes
                    @Suppress("DEPRECATION")
                    gatt.writeCharacteristic(ch)
                }
                val st = withTimeoutOrNull(5000) { writeDone.await() }
                if (st != BluetoothGatt.GATT_SUCCESS) return Result.failure(IllegalStateException("Write failed ($st)"))
            }
            return Result.success(Unit)
        } finally {
            runCatching { gatt.disconnect(); gatt.close() }
        }
    }

    suspend fun provisionWifi(address: String, ssid: String, password: String) =
        writeAll(address, listOf(SSID to ssid, PASSWORD to password, COMMAND to "APPLY_WIFI"))

    suspend fun sendCommand(address: String, command: String) = writeAll(address, listOf(COMMAND to command))
}
