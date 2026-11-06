package com.weartak.plugin.somewearlabs

import android.bluetooth.*
import android.bluetooth.le.ScanResult
import android.content.Context
import android.os.Looper
import android.os.ParcelUuid
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBluetoothGatt
import org.robolectric.shadows.ShadowBluetoothLeScanner
import org.robolectric.shadows.ShadowLooper
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SomewearSessionTest {
    private val app: SomewearApplication get() = RuntimeEnvironment.getApplication() as SomewearApplication
    private lateinit var session: SomewearSession
    private lateinit var adapter: BluetoothAdapter

    @Before fun setup() {
        session = app.session
        shadowOf(app).grantPermissions(*session.permissions())
        adapter = app.getSystemService(BluetoothManager::class.java).adapter
        shadowOf(adapter).setEnabled(true)
    }

    private fun idle() = ShadowLooper.idleMainLooper()
    private fun discovered(bonded: Boolean = true): BluetoothDevice {
        session.scan()
        idle()
        val scanner: ShadowBluetoothLeScanner = shadowOf(adapter.bluetoothLeScanner)
        assertEquals(ParcelUuid(SomewearProtocol.SERVICE), scanner.activeScans.single().scanFilters().single().serviceUuid)
        val device = adapter.getRemoteDevice("00:11:22:33:44:55")
        shadowOf(device).setName("Somewear test")
        shadowOf(device).setBondState(if (bonded) BluetoothDevice.BOND_BONDED else BluetoothDevice.BOND_NONE)
        scanner.scanCallbacks.single().onScanResult(1, ScanResult(device, null, -50, 1))
        idle()
        return device
    }

    private fun link(): Pair<BluetoothGatt, BluetoothGattCharacteristic> {
        val device = discovered()
        session.connect(device.address)
        idle()
        val gatt = shadowOf(device).bluetoothGatts.single()
        val shadow: ShadowBluetoothGatt = shadowOf(gatt)
        val service = BluetoothGattService(SomewearProtocol.SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val tx = BluetoothGattCharacteristic(SomewearProtocol.RADIO_TX,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY, BluetoothGattCharacteristic.PERMISSION_READ)
        tx.addDescriptor(BluetoothGattDescriptor(SomewearProtocol.CCCD, BluetoothGattDescriptor.PERMISSION_WRITE))
        val rx = BluetoothGattCharacteristic(SomewearProtocol.RADIO_RX,
            BluetoothGattCharacteristic.PROPERTY_WRITE, BluetoothGattCharacteristic.PERMISSION_WRITE)
        service.addCharacteristic(tx)
        service.addCharacteristic(rx)
        shadow.addDiscoverableService(service)
        shadow.allowCharacteristicNotification(tx)
        shadow.gattCallback.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_CONNECTED)
        idle()
        shadow.gattCallback.onDescriptorWrite(gatt, tx.getDescriptor(SomewearProtocol.CCCD), 0)
        idle()
        return gatt to tx
    }

    @Test fun permissionDenialDoesNotScan() {
        shadowOf(app).denyPermissions(*session.permissions())
        session.scan()
        idle()
        assertEquals(SomewearSession.Phase.ERROR, session.state.phase)
        assertTrue(shadowOf(adapter.bluetoothLeScanner).scanCallbacks.isEmpty())
    }

    @Test fun unbondedDeviceCannotConnectOrPairAutomatically() {
        val device = discovered(false)
        session.connect(device.address)
        idle()
        assertEquals(SomewearSession.Phase.ERROR, session.state.phase)
        assertTrue(shadowOf(device).bluetoothGatts.isEmpty())
        assertEquals(BluetoothDevice.BOND_NONE, device.bondState)
    }

    @Test fun discoveryIsBoundedAndLateFailureIsIgnored() {
        session.scan()
        idle()
        val callback = shadowOf(adapter.bluetoothLeScanner).scanCallbacks.single()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(15))
        assertEquals(SomewearSession.Phase.IDLE, session.state.phase)
        callback.onScanFailed(1)
        idle()
        assertEquals(SomewearSession.Phase.IDLE, session.state.phase)
    }

    @Test fun notificationSetupAndStartHandshakeDecodeRealFormat() {
        val (gatt, tx) = link()
        assertEquals(SomewearSession.Phase.LINK_READY, session.state.phase)
        assertNull(session.state.firmware)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
        assertArrayEquals(byteArrayOf(20, 0, 0), shadowOf(gatt).latestWrittenBytes)
        assertTrue(session.state.readPending)
        val payload = byteArrayOf(10, 5) + "1.2.3".toByteArray() + byteArrayOf(40, 77)
        val frame = byteArrayOf(6, 0, payload.size.toByte()) + payload
        shadowOf(gatt).gattCallback.onCharacteristicChanged(gatt, tx, frame.copyOfRange(0, 2))
        shadowOf(gatt).gattCallback.onCharacteristicChanged(gatt, tx, frame.copyOfRange(2, frame.size))
        idle()
        assertEquals("1.2.3", session.state.firmware)
        assertEquals(77, session.state.batteryPercent)
        assertEquals(1L, session.state.frames)
        assertFalse(session.state.readPending)
        assertTrue(session.state.message.contains("messaging unavailable"))
    }

    @Test fun malformedFrameDisconnectsAndStaleCallbackCannotReviveLink() {
        val (gatt, tx) = link()
        shadowOf(gatt).gattCallback.onCharacteristicChanged(gatt, tx, byteArrayOf(5, 2, 0))
        idle()
        assertEquals(SomewearSession.Phase.ERROR, session.state.phase)
        assertTrue(shadowOf(gatt).isClosed)
        shadowOf(gatt).gattCallback.onDescriptorWrite(gatt, tx.getDescriptor(SomewearProtocol.CCCD), 0)
        idle()
        assertEquals(SomewearSession.Phase.ERROR, session.state.phase)
    }

    @Test fun missingTelemetryResponseTimesOutAndClosesLink() {
        val (gatt, _) = link()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(14))
        assertEquals(SomewearSession.Phase.ERROR, session.state.phase)
        assertTrue(shadowOf(gatt).isClosed)
    }
}
