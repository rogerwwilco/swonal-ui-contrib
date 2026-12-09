package com.swonal.kiosk.heartrate

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import android.provider.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

enum class HeartRateConnection { IDLE, SCANNING, CONNECTING, BONDING, STREAMING }

data class HeartRateDevice(
    val address: String,
    val name: String,
    val rssi: Int = 0
)

data class HeartRateStatus(
    val connection: HeartRateConnection = HeartRateConnection.IDLE,
    val message: String = "Scan for a watch or heart rate strap",
    val devices: List<HeartRateDevice> = emptyList(),
    val sensorName: String? = null,
    val sensorAddress: String? = null,
    val bpm: Int? = null
)

/**
 * Standard Bluetooth SIG Heart Rate Service (0x180D / 0x2A37) central monitor.
 *
 * Hardened for wearables on Android 6.0 (API 23 / Tonal V1):
 * - Uses `BluetoothDevice.TRANSPORT_LE` on `connectGatt` to avoid GATT 133 errors on dual-mode
 *   watches such as Google Pixel Watch (Wear OS Connected Fitness).
 * - Handles BLE bonding/encryption challenges (`GATT_INSUFFICIENT_AUTHENTICATION` / `137`) by
 *   calling `createBond()` and automatically retrying the CCCD notification write once bonded.
 * - Supports quick reconnect by address or device name (handles wearable RPA address rotation).
 *
 * Main-thread state machine: all Android BLE callbacks are marshaled onto the main Looper.
 */
@SuppressLint("MissingPermission")
class BleHeartRateMonitor(
    private val context: Context,
    private val onSample: (bpm: Int, elapsedMs: Long, sensorName: String, ownerUserId: String?) -> Unit,
    private val onGap: () -> Unit,
    private val onConnected: (address: String, name: String, ownerUserId: String?) -> Unit = { _, _, _ -> }
) {
    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val adapter get() = (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    private val _status = MutableStateFlow(HeartRateStatus())
    val status = _status.asStateFlow()

    private val found = linkedMapOf<String, BluetoothDevice>()
    private var scan: Pair<BluetoothLeScanner, ScanCallback>? = null
    private var gatt: BluetoothGatt? = null
    private var activeDeviceName: String = "Heart rate sensor"
    private var activeDeviceAddress: String? = null
    private var activeOwnerUserId: String? = null
    private var lastReadingElapsedMs: Long? = null
    private var pendingBondAddress: String? = null
    private var bondReceiverRegistered = false
    private var autoConnectTargetAddress: String? = null
    private var autoConnectTargetName: String? = null

    private val scanTimeout = Runnable {
        stopScan()
        autoConnectTargetAddress = null
        autoConnectTargetName = null
        _status.value = _status.value.copy(
            connection = HeartRateConnection.IDLE,
            message = if (found.isEmpty()) {
                "No sensors found. On Pixel Watch enable Connected Fitness; on Apple Watch start a BLE broadcaster."
            } else {
                "Choose a wearable or sensor"
            }
        )
    }

    private val connectTimeout = Runnable {
        disconnect("Sensor connection timed out. Make sure heart-rate sharing is active and scan again.")
    }

    private val staleTimeout = Runnable {
        onGap()
        _status.value = _status.value.copy(bpm = null, message = "Waiting for a fresh reading")
    }

    private val bondReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
            @Suppress("DEPRECATION")
            val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
            val bondState = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)
            handler.post {
                val target = pendingBondAddress ?: return@post
                if (device.address != target) return@post
                val currentGatt = gatt ?: return@post
                when (bondState) {
                    BluetoothDevice.BOND_BONDED -> {
                        pendingBondAddress = null
                        unregisterBondReceiver()
                        _status.value = _status.value.copy(
                            connection = HeartRateConnection.CONNECTING,
                            message = "Paired with $activeDeviceName — enabling heart rate…"
                        )
                        subscribeToHeartRate(currentGatt)
                    }
                    BluetoothDevice.BOND_NONE -> {
                        pendingBondAddress = null
                        unregisterBondReceiver()
                        disconnect("Pairing with $activeDeviceName was cancelled or failed. Try again.")
                    }
                }
            }
        }
    }

    fun missingPermissions(): Array<String> {
        val required = if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        return required.filter { appContext.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }.toTypedArray()
    }

    /**
     * Scans for BLE Heart Rate Service (`0x180D`) peripherals.
     * If [autoConnectAddress] or [autoConnectName] is provided, automatically connects to the
     * first matching peripheral (handling RPA rotation on Pixel Watch / Apple Watch).
     */
    fun scan(autoConnectAddress: String? = null, autoConnectName: String? = null, ownerUserId: String? = null) {
        disconnect()
        activeOwnerUserId = ownerUserId?.takeIf { it.isNotBlank() }
        if (missingPermissions().isNotEmpty()) {
            disconnect("Allow Bluetooth scanning permission in Android settings")
            return
        }
        val bluetooth = adapter
        if (bluetooth == null || !appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) {
            disconnect("Bluetooth Low Energy is unavailable on this device")
            return
        }
        val scanner = bluetooth.bluetoothLeScanner
        if (scanner == null) {
            disconnect("Turn on Bluetooth in Android settings")
            return
        }
        if (Build.VERSION.SDK_INT < 31 &&
            Settings.Secure.getInt(appContext.contentResolver, Settings.Secure.LOCATION_MODE, 0) == 0
        ) {
            disconnect("Turn on Location in Android settings to scan BLE sensors on Android 6")
            return
        }

        autoConnectTargetAddress = autoConnectAddress?.takeIf { it.isNotBlank() }
        autoConnectTargetName = autoConnectName
            ?.takeIf { it.isNotBlank() && !it.equals(DEFAULT_SENSOR_NAME, ignoreCase = true) }

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                handler.post {
                    if (scan?.second !== this) return@post
                    val uuids = result.scanRecord?.serviceUuids.orEmpty()
                    if (SERVICE_ID !in uuids) return@post
                    val address = result.device.address
                    val name = (result.scanRecord?.deviceName ?: runCatching { result.device.name }.getOrNull())
                        ?.takeIf { it.isNotBlank() } ?: "Heart rate sensor"
                    val isNew = address !in found
                    found[address] = result.device
                    if (isNew) {
                        val devices = _status.value.devices + HeartRateDevice(address, name, result.rssi)
                        _status.value = _status.value.copy(
                            devices = devices,
                            message = "Found ${devices.size} sensor${if (devices.size == 1) "" else "s"} — tap to connect"
                        )
                    }
                    val targetAddr = autoConnectTargetAddress
                    val targetName = autoConnectTargetName
                    val matchesAuto = (targetAddr != null && address.equals(targetAddr, ignoreCase = true)) ||
                        (targetName != null && !name.equals(DEFAULT_SENSOR_NAME, ignoreCase = true) &&
                            name.equals(targetName, ignoreCase = true))
                    if (matchesAuto) {
                        autoConnectTargetAddress = null
                        autoConnectTargetName = null
                        connect(HeartRateDevice(address, name, result.rssi), activeOwnerUserId)
                    }
                }
            }

            override fun onScanFailed(errorCode: Int) {
                handler.post {
                    if (scan?.second !== this) return@post
                    disconnect("Bluetooth scan failed (code $errorCode). Try again.")
                }
            }
        }

        val filter = ScanFilter.Builder().setServiceUuid(SERVICE_ID).build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        scan = scanner to callback
        _status.value = HeartRateStatus(
            connection = HeartRateConnection.SCANNING,
            message = if (autoConnectName != null) {
                "Searching for $autoConnectName…"
            } else {
                "Scanning for watches & heart rate sensors…"
            }
        )
        runCatching {
            scanner.startScan(listOf(filter), settings, callback)
        }.onFailure {
            scan = null
            disconnect("Couldn’t start Bluetooth scan: ${it.message ?: "unknown error"}")
            return
        }
        handler.postDelayed(scanTimeout, SCAN_TIMEOUT_MS)
    }

    fun cancelScan() {
        if (_status.value.connection != HeartRateConnection.SCANNING) return
        stopScan()
        autoConnectTargetAddress = null
        autoConnectTargetName = null
        _status.value = _status.value.copy(
            connection = HeartRateConnection.IDLE,
            message = if (found.isEmpty()) "Scan stopped" else "Choose a wearable or sensor"
        )
    }

    fun connect(device: HeartRateDevice, ownerUserId: String? = activeOwnerUserId) {
        val btDevice = found[device.address] ?: runCatching { adapter?.getRemoteDevice(device.address) }.getOrNull()
        if (btDevice == null) {
            disconnect("Sensor is no longer available. Scan again.")
            return
        }
        stopScan()
        handler.removeCallbacks(connectTimeout)
        handler.removeCallbacks(staleTimeout)
        pendingBondAddress = null
        unregisterBondReceiver()
        runCatching { gatt?.disconnect() }
        runCatching { gatt?.close() }
        gatt = null
        lastReadingElapsedMs = null

        activeDeviceName = device.name
        activeDeviceAddress = device.address
        activeOwnerUserId = ownerUserId?.takeIf { it.isNotBlank() }
        _status.value = HeartRateStatus(
            connection = HeartRateConnection.CONNECTING,
            message = "Connecting to ${device.name}…",
            sensorName = device.name,
            sensorAddress = device.address
        )
        val connection = runCatching {
            // TRANSPORT_LE (API 23+) is critical for dual-mode watches like Pixel Watch to avoid GATT 133.
            btDevice.connectGatt(appContext, false, callback, BluetoothDevice.TRANSPORT_LE)
        }.getOrNull()
        if (connection == null) {
            disconnect("Couldn’t open BLE connection to ${device.name}")
            return
        }
        gatt = connection
        handler.postDelayed(connectTimeout, CONNECT_TIMEOUT_MS)
    }

    fun freshBpm(): Int? {
        val elapsed = lastReadingElapsedMs ?: return null
        if (SystemClock.elapsedRealtime() - elapsed >= HEART_RATE_STALE_MS) return null
        return _status.value.bpm
    }

    fun disconnect(message: String = "Scan for a watch or heart rate strap") {
        stopScan()
        autoConnectTargetAddress = null
        autoConnectTargetName = null
        pendingBondAddress = null
        unregisterBondReceiver()
        handler.removeCallbacks(connectTimeout)
        handler.removeCallbacks(staleTimeout)
        val connection = gatt
        gatt = null
        lastReadingElapsedMs = null
        activeDeviceAddress = null
        activeOwnerUserId = null
        runCatching { connection?.disconnect() }
        runCatching { connection?.close() }
        found.clear()
        onGap()
        _status.value = HeartRateStatus(message = message)
    }

    private fun stopScan() {
        handler.removeCallbacks(scanTimeout)
        val current = scan
        scan = null
        if (current != null) runCatching { current.first.stopScan(current.second) }
    }

    private fun registerBondReceiver() {
        if (bondReceiverRegistered) return
        runCatching {
            appContext.registerReceiver(bondReceiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED))
            bondReceiverRegistered = true
        }
    }

    private fun unregisterBondReceiver() {
        if (!bondReceiverRegistered) return
        runCatching { appContext.unregisterReceiver(bondReceiver) }
        bondReceiverRegistered = false
    }

    @Suppress("DEPRECATION")
    private fun subscribeToHeartRate(connection: BluetoothGatt) {
        val measurement = connection.getService(SERVICE_ID.uuid)?.getCharacteristic(MEASUREMENT_ID)
        val notifications = measurement?.getDescriptor(NOTIFICATION_ID)
        if (measurement == null || notifications == null || !connection.setCharacteristicNotification(measurement, true)) {
            disconnect("This device did not offer standard Heart Rate notifications (0x2A37)")
            return
        }
        notifications.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        if (!connection.writeDescriptor(notifications)) {
            disconnect("Couldn’t subscribe to heart rate notifications")
        }
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(connection: BluetoothGatt, status: Int, newState: Int) {
            onCurrent(connection) {
                if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                    disconnect("$activeDeviceName disconnected. Tap Reconnect or Scan.")
                } else if (newState == BluetoothProfile.STATE_CONNECTED) {
                    if (!connection.discoverServices()) {
                        disconnect("Couldn’t read services from $activeDeviceName")
                    }
                }
            }
        }

        override fun onServicesDiscovered(connection: BluetoothGatt, status: Int) {
            onCurrent(connection) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    disconnect("Couldn’t read heart rate service from $activeDeviceName")
                    return@onCurrent
                }
                subscribeToHeartRate(connection)
            }
        }

        override fun onDescriptorWrite(connection: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (descriptor.uuid != NOTIFICATION_ID || descriptor.characteristic.uuid != MEASUREMENT_ID) return
            onCurrent(connection) {
                when (status) {
                    BluetoothGatt.GATT_SUCCESS -> {
                        handler.removeCallbacks(connectTimeout)
                        val addr = activeDeviceAddress
                        if (addr != null) onConnected(addr, activeDeviceName, activeOwnerUserId)
                        _status.value = _status.value.copy(
                            connection = HeartRateConnection.STREAMING,
                            message = "Connected to $activeDeviceName — waiting for BPM"
                        )
                    }
                    BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION,
                    BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION,
                    GATT_AUTH_FAIL -> {
                        // Wearables like Pixel Watch may require bonding before allowing CCCD writes.
                        val device = connection.device
                        if (pendingBondAddress == null && device.bondState != BluetoothDevice.BOND_BONDED) {
                            pendingBondAddress = device.address
                            registerBondReceiver()
                            _status.value = _status.value.copy(
                                connection = HeartRateConnection.BONDING,
                                message = "Accept the Bluetooth pairing prompt on $activeDeviceName…"
                            )
                            handler.removeCallbacks(connectTimeout)
                            handler.postDelayed(connectTimeout, BOND_TIMEOUT_MS)
                            if (!device.createBond()) {
                                pendingBondAddress = null
                                unregisterBondReceiver()
                                disconnect("Couldn’t initiate pairing with $activeDeviceName")
                            }
                        } else {
                            disconnect("$activeDeviceName refused heart rate notifications. Check pairing settings.")
                        }
                    }
                    else -> {
                        disconnect("$activeDeviceName refused heart rate notifications (status $status)")
                    }
                }
            }
        }

        @Deprecated("Used by the Android 6 Bluetooth stack")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(connection: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (characteristic.uuid == MEASUREMENT_ID) {
                measurement(connection, characteristic.value?.copyOf() ?: return)
            }
        }

        override fun onCharacteristicChanged(
            connection: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (characteristic.uuid == MEASUREMENT_ID) measurement(connection, value)
        }
    }

    private fun measurement(connection: BluetoothGatt, data: ByteArray) {
        val elapsed = SystemClock.elapsedRealtime()
        val bpm = decodeHeartRateMeasurement(data)
        onCurrent(connection) {
            if (_status.value.connection != HeartRateConnection.STREAMING) return@onCurrent
            handler.removeCallbacks(staleTimeout)
            if (bpm == null || SystemClock.elapsedRealtime() - elapsed >= HEART_RATE_STALE_MS) {
                staleTimeout.run()
                return@onCurrent
            }
            lastReadingElapsedMs = elapsed
            onSample(bpm, elapsed, activeDeviceName, activeOwnerUserId)
            _status.value = _status.value.copy(bpm = bpm, message = "Live from $activeDeviceName")
            val delayMs = (HEART_RATE_STALE_MS - (SystemClock.elapsedRealtime() - elapsed)).coerceAtLeast(100L)
            handler.postDelayed(staleTimeout, delayMs)
        }
    }

    private fun onCurrent(connection: BluetoothGatt, block: () -> Unit) {
        handler.post {
            if (gatt !== connection) return@post
            runCatching(block).onFailure { disconnect("Bluetooth connection interrupted") }
        }
    }

    private companion object {
        const val SCAN_TIMEOUT_MS = 15_000L
        const val CONNECT_TIMEOUT_MS = 15_000L
        const val BOND_TIMEOUT_MS = 30_000L
        const val GATT_AUTH_FAIL = 137
        const val DEFAULT_SENSOR_NAME = "Heart rate sensor"

        fun sigUuid(short: String): UUID = UUID.fromString("0000" + short + "-0000-1000-8000-00805f9b34fb")
        val SERVICE_ID = ParcelUuid(sigUuid("180d"))
        val MEASUREMENT_ID = sigUuid("2a37")
        val NOTIFICATION_ID = sigUuid("2902")
    }
}
