package com.weartak.plugin.somewearlabs

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import java.nio.charset.CharacterCodingException
import java.util.concurrent.CopyOnWriteArraySet

@SuppressLint("MissingPermission")
class SomewearSession internal constructor(private val context: Context) {
    enum class Phase { IDLE, SCANNING, CONNECTING, LINK_READY, ERROR }
    data class Device(val address: String, val name: String, val bonded: Boolean)
    data class State(
        val phase: Phase = Phase.IDLE,
        val message: String = "Disconnected",
        val devices: List<Device> = emptyList(),
        val firmware: String? = null,
        val batteryPercent: Int? = null,
        val frames: Long = 0,
        val readPending: Boolean = false,
    )

    private val handler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<(State) -> Unit>()
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val decoder = SomewearProtocol.Decoder()
    private var gatt: BluetoothGatt? = null
    private var scanCallback: ScanCallback? = null
    private var writeCharacteristic: BluetoothGattCharacteristic? = null
    private var operationTimeout: Runnable? = null
    private var delayedRead: Runnable? = null
    private var generation = 0L
    @Volatile var state = State()
        private set
    @Volatile var hostRunning = false
        internal set

    fun observe(listener: (State) -> Unit) {
        listeners.add(listener)
        handler.post { if (listeners.contains(listener)) listener(state) }
    }

    fun removeObserver(listener: (State) -> Unit) { listeners.remove(listener) }

    fun permissions(): Array<String> = if (Build.VERSION.SDK_INT >= 31) {
        arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    } else {
        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
    }

    fun hasPermissions() = permissions().all {
        context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }

    fun userError(message: String) = handler.post { fail(message) }

    fun scan() = handler.post {
        release()
        if (!hasPermissions()) { fail("Bluetooth permission required"); return@post }
        try {
            val adapter = manager?.adapter
            if (adapter == null || !adapter.isEnabled) {
                fail("Bluetooth unavailable or switched off"); return@post
            }
            if (Build.VERSION.SDK_INT <= 30 &&
                !context.getSystemService(LocationManager::class.java).isLocationEnabled) {
                fail("Enable system location for Bluetooth scanning on Wear OS 3"); return@post
            }
            val scanner = adapter.bluetoothLeScanner
            if (scanner == null) { fail("Bluetooth LE scanner unavailable"); return@post }
            val id = generation
            val callback = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    handler.post {
                        if (id != generation || scanCallback !== this) return@post
                        try {
                            val device = result.device
                            val name = (result.scanRecord?.deviceName ?: device.name ?: "Somewear device")
                                .filterNot { it.isISOControl() }.take(40)
                            val candidate = Device(device.address, name, device.bondState == BluetoothDevice.BOND_BONDED)
                            val devices = state.devices.filterNot { it.address == candidate.address } + candidate
                            update(state.copy(devices = devices.takeLast(16)))
                        } catch (ex: SecurityException) {
                            fail("Bluetooth permission revoked during discovery", ex)
                        }
                    }
                }
                override fun onScanFailed(errorCode: Int) {
                    handler.post {
                        if (id == generation && scanCallback === this) fail("Bluetooth scan failed ($errorCode)")
                    }
                }
            }
            scanCallback = callback
            update(State(Phase.SCANNING, "Searching for Somewear hardware"))
            scanner.startScan(
                listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(SomewearProtocol.SERVICE)).build()),
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
                callback,
            )
            timeout(15_000) {
                stopScan()
                update(state.copy(phase = Phase.IDLE, message = "Discovery finished"))
            }
        } catch (ex: SecurityException) {
            fail("Bluetooth permission denied", ex)
        } catch (ex: IllegalStateException) {
            fail("Bluetooth scanner unavailable", ex)
        }
    }

    fun connect(address: String) = handler.post {
        val candidate = state.devices.firstOrNull { it.address == address }
        if (candidate == null || !candidate.bonded) {
            fail("Discover and pair Somewear hardware in system Bluetooth settings first")
            return@post
        }
        release()
        if (!hasPermissions()) { fail("Bluetooth permission required"); return@post }
        try {
            val adapter = manager?.adapter
            if (adapter == null || !adapter.isEnabled) {
                fail("Bluetooth unavailable or switched off"); return@post
            }
            val device = adapter.getRemoteDevice(address)
            if (device.bondState != BluetoothDevice.BOND_BONDED) {
                fail("Device no longer paired; use Bluetooth settings"); return@post
            }
            update(State(Phase.CONNECTING, "Connecting to ${candidate.name}", state.devices))
            gatt = device.connectGatt(context, false, callbacks, BluetoothDevice.TRANSPORT_LE)
            if (gatt == null) { fail("Bluetooth connection could not start"); return@post }
            timeout(20_000) { fail("Somewear Bluetooth connection timed out") }
        } catch (ex: SecurityException) {
            fail("Bluetooth connection permission denied", ex)
        } catch (ex: IllegalArgumentException) {
            fail("Invalid Bluetooth device", ex)
        }
    }

    fun disconnect() = handler.post {
        release()
        update(State(devices = state.devices))
    }

    fun readInformation() = handler.post { requestInformation() }

    private fun requestInformation() {
        delayedRead?.let(handler::removeCallbacks)
        delayedRead = null
        val link = gatt
        val characteristic = writeCharacteristic
        if (state.phase != Phase.LINK_READY || link == null || characteristic == null) {
            fail("Connect a paired Somewear device before reading information")
            return
        }
        if (state.readPending) { update(state.copy(message = "Device information request already pending")); return }
        try {
            characteristic.writeType = if (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) {
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            } else {
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            }
            characteristic.value = SomewearProtocol.startRequest()
            update(state.copy(message = "Requesting device information; messaging unavailable", readPending = true))
            if (!link.writeCharacteristic(characteristic)) { fail("Device information write rejected"); return }
            timeout(10_000) { fail("No device information response; reconnect and retry") }
        } catch (ex: SecurityException) {
            fail("Bluetooth permission revoked", ex)
        }
    }

    private val callbacks = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(source: BluetoothGatt, status: Int, newState: Int) = dispatch(source) {
            if (status != BluetoothGatt.GATT_SUCCESS) { fail("Bluetooth connection failed ($status)"); return@dispatch }
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    update(state.copy(message = "Validating Somewear services"))
                    if (!source.discoverServices()) fail("Service discovery rejected")
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    release()
                    update(State(message = "Bluetooth disconnected", devices = state.devices))
                }
            }
        }

        override fun onServicesDiscovered(source: BluetoothGatt, status: Int) = dispatch(source) {
            if (status != BluetoothGatt.GATT_SUCCESS) { fail("Service discovery failed ($status)"); return@dispatch }
            val service = source.getService(SomewearProtocol.SERVICE)
            val tx = service?.getCharacteristic(SomewearProtocol.RADIO_TX)
            val rx = service?.getCharacteristic(SomewearProtocol.RADIO_RX)
            val descriptor = tx?.getDescriptor(SomewearProtocol.CCCD)
            if (tx == null || rx == null || descriptor == null ||
                rx.properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or
                    BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) == 0) {
                fail("Somewear telemetry service unavailable; firmware or device incompatible")
                return@dispatch
            }
            val value = when {
                tx.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0 ->
                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                tx.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0 ->
                    BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                else -> { fail("Somewear notifications unsupported"); return@dispatch }
            }
            writeCharacteristic = rx
            if (!source.setCharacteristicNotification(tx, true)) {
                fail("Somewear notification subscription rejected"); return@dispatch
            }
            descriptor.value = value
            if (!source.writeDescriptor(descriptor)) fail("Somewear notification configuration rejected")
        }

        override fun onDescriptorWrite(source: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) = dispatch(source) {
            if (descriptor.uuid != SomewearProtocol.CCCD) return@dispatch
            if (status != BluetoothGatt.GATT_SUCCESS) { fail("Notification configuration failed ($status)"); return@dispatch }
            clearTimeout()
            update(state.copy(phase = Phase.LINK_READY, message = "BLE telemetry ready; messaging unavailable"))
            val id = generation
            delayedRead = Runnable { if (id == generation) requestInformation() }.also {
                handler.postDelayed(it, 3_000)
            }
        }

        override fun onCharacteristicWrite(source: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) = dispatch(source) {
            if (characteristic.uuid == SomewearProtocol.RADIO_RX && status != BluetoothGatt.GATT_SUCCESS) {
                fail("Device information write failed ($status)")
            }
        }

        @Deprecated("Pre-Android 13 callback")
        override fun onCharacteristicChanged(source: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            receive(source, characteristic.uuid, characteristic.value?.clone() ?: byteArrayOf())
        }

        override fun onCharacteristicChanged(source: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            receive(source, characteristic.uuid, value.clone())
        }
    }

    private fun receive(source: BluetoothGatt, uuid: java.util.UUID, bytes: ByteArray) = dispatch(source) {
        if (uuid != SomewearProtocol.RADIO_TX) return@dispatch
        try {
            decoder.feed(bytes) { frame ->
                try {
                    val telemetry = SomewearProtocol.telemetry(frame)
                    val infoReceived = frame.command == SomewearProtocol.INFO && !telemetry?.firmware.isNullOrEmpty()
                    if (infoReceived) clearTimeout()
                    update(state.copy(
                        firmware = telemetry?.firmware?.takeIf { it.isNotEmpty() } ?: state.firmware,
                        batteryPercent = telemetry?.batteryPercent ?: state.batteryPercent,
                        frames = state.frames + 1,
                        readPending = if (infoReceived) false else state.readPending,
                        message = if (infoReceived) "Device information received; messaging unavailable" else state.message,
                    ))
                } finally {
                    // Registration and parcel bytes are not logged, decoded, persisted or forwarded.
                    frame.payload.fill(0)
                }
            }
        } catch (ex: IllegalArgumentException) {
            fail("Malformed Somewear telemetry; disconnected", ex)
        } catch (ex: CharacterCodingException) {
            fail("Malformed Somewear firmware text; disconnected", ex)
        } finally {
            bytes.fill(0)
        }
    }

    private fun dispatch(source: BluetoothGatt, operation: () -> Unit) {
        handler.post {
            if (source !== gatt) return@post
            try { operation() } catch (ex: SecurityException) { fail("Bluetooth permission revoked", ex) }
        }
    }

    private fun update(value: State) {
        state = value
        listeners.forEach { it(value) }
    }

    private fun timeout(delay: Long, operation: () -> Unit) {
        clearTimeout()
        operationTimeout = Runnable(operation).also { handler.postDelayed(it, delay) }
    }

    private fun clearTimeout() {
        operationTimeout?.let(handler::removeCallbacks)
        operationTimeout = null
    }

    private fun stopScan() {
        val callback = scanCallback ?: return
        scanCallback = null
        try { manager?.adapter?.bluetoothLeScanner?.stopScan(callback) }
        catch (ex: SecurityException) { Log.w(TAG, "Permission revoked while stopping scan", ex) }
        catch (ex: IllegalStateException) { Log.w(TAG, "Scanner unavailable while stopping", ex) }
    }

    private fun release() {
        generation++
        clearTimeout()
        delayedRead?.let(handler::removeCallbacks)
        delayedRead = null
        stopScan()
        val old = gatt
        gatt = null
        writeCharacteristic = null
        decoder.reset()
        if (old != null) {
            try { old.disconnect() }
            catch (ex: SecurityException) { Log.w(TAG, "Permission revoked while disconnecting", ex) }
            finally {
                try { old.close() }
                catch (ex: SecurityException) { Log.w(TAG, "Permission revoked while closing Bluetooth connection", ex) }
            }
        }
    }

    private fun fail(message: String, cause: Exception? = null) {
        Log.w(TAG, message, cause)
        release()
        update(State(Phase.ERROR, message, state.devices))
    }

    companion object {
        private const val TAG = "SomewearSession"
        fun get(context: Context): SomewearSession =
            (context.applicationContext as SomewearApplication).session
    }
}
