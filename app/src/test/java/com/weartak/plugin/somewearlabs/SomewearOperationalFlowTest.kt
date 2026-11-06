package com.weartak.plugin.somewearlabs

import org.junit.Assert.*
import org.junit.Test

class SomewearOperationalFlowTest {
    private fun context() = SomewearOperationalFlow.Context(
        SomewearWire.Registration(
            1u, 2u, 100, 0, null, ByteArray(16) { it.toByte() }, 1, "test",
            byteArrayOf(), 2, 1, 0, "", 3u, 2,
        ),
        "fixture-device", true,
        SomewearWire.WorkspaceKeys(ByteArray(32) { 1 }, 10, ByteArray(32) { 2 }, 20,
            ByteArray(32) { 3 }, 30, 2u),
    )

    private fun message() = SomewearWire.Parcel(
        packet = SomewearWire.Packet(
            type = 17, data = SomewearWire.encode(SomewearWire.TakMessage("Test", "Fixture")),
            encrypted = true, sourceUserId = 2u, targetUserId = 4u, workspaceId = 3u, id = 5u,
        ),
        id = 7, requestedChannels = 4, flags = 2,
    )

    private fun systemReport(status: Int = 1) = SomewearWire.Packet(
        type = 59, sourceUserId = 2u, workspaceId = 3u,
        data = byteArrayOf(8, status.toByte(), 0x15, 10, 0, 0, 0),
    )

    private fun trafficReport(status: Int = 1) = SomewearWire.Packet(
        type = 57, sourceUserId = 2u, workspaceId = 3u,
        data = byteArrayOf(8, status.toByte(), 0x15, 30, 0, 0, 0, 0x18, 2,
            0x25, 20, 0, 0, 0, 0x30, 3),
    )

    private class FakeBle {
        val commands = mutableListOf<Int>()
        fun consume(request: SomewearOperationalFlow.WriteRequest) {
            val frames = mutableListOf<SomewearProtocol.Frame>()
            SomewearProtocol.Decoder().feed(request.bytes) { frames.add(it) }
            assertEquals(1, frames.size)
            commands.add(frames.single().command)
            frames.forEach { it.payload.fill(0) }
            request.bytes.fill(0)
        }
    }

    private fun provision(flow: SomewearOperationalFlow, ble: FakeBle = FakeBle()) {
        val write = flow.begin(context())
        ble.consume(write)
        val backendRequest = checkNotNull(flow.registrationWritten(write.attempt, true))
        assertEquals("fixture-device", backendRequest.imei)
        // Fake authenticated backend: deterministic fixture, never a production implementation.
        flow.deviceChecked(backendRequest.attempt, true, backendRequest.imei).forEach {
            ble.consume(it)
            flow.keyWritten(it.attempt, it.kind, true)
        }
        assertEquals(SomewearOperationalFlow.Phase.APPLYING_KEYS, flow.phase)
        flow.keyReport(write.attempt, systemReport())
        flow.keyReport(write.attempt, trafficReport())
        assertEquals(SomewearOperationalFlow.Phase.CONTEXT_VERIFIED, flow.phase)
    }

    @Test fun fakeBleBackendRegistrationKeysThenMessageDoNotConfuseWriteWithDelivery() {
        val flow = SomewearOperationalFlow()
        val ble = FakeBle()
        provision(flow, ble)
        val request = flow.prepareMessage(flow.attempt, message(), 340)
        ble.consume(request)
        flow.messageWritten(request.attempt, true)
        assertFalse(flow.deliveryReported)
        flow.parcelReport(request.attempt, SomewearWire.Parcel(id = 7, channel = 2, status = 5))
        assertFalse(flow.deliveryReported)
        flow.parcelReport(request.attempt, SomewearWire.Parcel(id = 7, channel = 2, status = 3))
        assertTrue(flow.deliveryReported)
        assertEquals(listOf(14, 59, 58, 0), ble.commands)
        flow.retireMessage(request.attempt)
        assertFalse(flow.deliveryReported)
    }

    @Test fun registrationWriteAloneDoesNotEnableMessage() {
        val flow = SomewearOperationalFlow()
        val request = flow.begin(context())
        flow.registrationWritten(request.attempt, true)
        assertThrows(IllegalStateException::class.java) {
            flow.prepareMessage(request.attempt, message(), 340)
        }
        assertEquals(SomewearOperationalFlow.Phase.CHECKING_DEVICE, flow.phase)
        request.bytes.fill(0)
        flow.reset()
    }

    @Test fun inactiveOrDifferentDeviceNeverGetsKeyWrites() {
        for (reply in listOf(false to "fixture-device", true to null, true to "different-device")) {
            val flow = SomewearOperationalFlow()
            val write = flow.begin(context())
            flow.registrationWritten(write.attempt, true)
            assertTrue(flow.deviceChecked(write.attempt, reply.first, reply.second).isEmpty())
            assertEquals(SomewearOperationalFlow.Phase.FAILED, flow.phase)
            assertNotNull(flow.error)
            write.bytes.fill(0)
        }
    }

    @Test fun reportsBeforeWriteCallbacksStillNeedBothWritesAndBothMatchingReports() {
        val flow = SomewearOperationalFlow()
        val write = flow.begin(context())
        flow.registrationWritten(write.attempt, true)
        val keys = flow.deviceChecked(write.attempt, true, "fixture-device")
        flow.keyReport(write.attempt, systemReport(7))
        flow.keyReport(write.attempt, trafficReport(7))
        assertEquals(SomewearOperationalFlow.Phase.APPLYING_KEYS, flow.phase)
        keys.forEach {
            flow.keyWritten(write.attempt, it.kind, true)
            it.bytes.fill(0)
        }
        assertEquals(SomewearOperationalFlow.Phase.CONTEXT_VERIFIED, flow.phase)
        write.bytes.fill(0)
    }

    @Test fun keyContextAndGenerationMismatchesRevokeReadyState() {
        for (packet in listOf(
            systemReport().copy(workspaceId = 99u),
            trafficReport().copy(sourceUserId = 99u),
            systemReport(3),
            trafficReport().copy(data = byteArrayOf(8, 1, 0x30, 3)),
        )) {
            val flow = SomewearOperationalFlow()
            provision(flow)
            flow.keyReport(flow.attempt, packet)
            assertEquals(SomewearOperationalFlow.Phase.FAILED, flow.phase)
            assertFalse(flow.deliveryReported)
            assertThrows(IllegalStateException::class.java) {
                flow.prepareMessage(flow.attempt, message(), 340)
            }
        }
    }

    @Test fun malformedKeyReportCannotLeaveVerifiedContextUsable() {
        val flow = SomewearOperationalFlow()
        provision(flow)
        assertThrows(IllegalArgumentException::class.java) {
            flow.keyReport(flow.attempt, systemReport().copy(data = byteArrayOf(0x15, 1)))
        }
        assertEquals(SomewearOperationalFlow.Phase.FAILED, flow.phase)
    }

    @Test fun logoutAndReconnectRejectOldCallbacks() {
        val flow = SomewearOperationalFlow()
        provision(flow)
        val old = flow.attempt
        flow.reset()
        assertEquals(SomewearOperationalFlow.Phase.CONTEXT_REQUIRED, flow.phase)
        assertThrows(IllegalStateException::class.java) { flow.keyReport(old, systemReport()) }
        assertThrows(IllegalStateException::class.java) { flow.prepareMessage(old, message(), 340) }
        provision(flow)
        assertThrows(IllegalStateException::class.java) { flow.registrationWritten(old, true) }
    }

    @Test fun reportBeforeMessageWriteDoesNotPermitSecondPendingSend() {
        val flow = SomewearOperationalFlow()
        provision(flow)
        val write = flow.prepareMessage(flow.attempt, message(), 340)
        flow.parcelReport(write.attempt, SomewearWire.Parcel(id = 7, channel = 2, status = 3))
        assertTrue(flow.deliveryReported)
        assertThrows(IllegalStateException::class.java) { flow.retireMessage(write.attempt) }
        assertThrows(IllegalStateException::class.java) {
            flow.prepareMessage(write.attempt, message(), 340)
        }
        flow.messageWritten(write.attempt, true)
        assertTrue(flow.deliveryReported)
        flow.retireMessage(write.attempt)
        write.bytes.fill(0)
    }

    @Test fun failedWriteAndTimeoutDoNotReportSuccess() {
        val flow = SomewearOperationalFlow()
        provision(flow)
        val write = flow.prepareMessage(flow.attempt, message(), 340)
        flow.messageWritten(write.attempt, false)
        assertEquals(SomewearOperationalFlow.Phase.FAILED, flow.phase)
        assertFalse(flow.deliveryReported)
        write.bytes.fill(0)
        flow.reset()
        provision(flow)
        flow.expire(flow.attempt)
        assertEquals(SomewearOperationalFlow.Phase.FAILED, flow.phase)
        assertNotNull(flow.error)
    }

    @Test fun expiryDuringPartialKeyApplicationRejectsLateCallbacksAcrossReconnect() {
        val flow = SomewearOperationalFlow()
        val write = flow.begin(context())
        flow.registrationWritten(write.attempt, true)
        val keys = flow.deviceChecked(write.attempt, true, "fixture-device")
        flow.keyWritten(write.attempt, SomewearOperationalFlow.Write.SYSTEM_KEY, true)
        flow.keyReport(write.attempt, systemReport())
        flow.expire(write.attempt)
        assertEquals(SomewearOperationalFlow.Phase.FAILED, flow.phase)
        assertThrows(IllegalStateException::class.java) {
            flow.keyWritten(write.attempt, SomewearOperationalFlow.Write.TRAFFIC_KEY, true)
        }
        assertThrows(IllegalStateException::class.java) { flow.keyReport(write.attempt, trafficReport()) }
        flow.reset()
        provision(flow)
        assertThrows(IllegalStateException::class.java) { flow.keyReport(write.attempt, trafficReport()) }
        assertEquals(SomewearOperationalFlow.Phase.CONTEXT_VERIFIED, flow.phase)
        assertFalse(flow.deliveryReported)
        write.bytes.fill(0)
        keys.forEach { it.bytes.fill(0) }
        flow.reset()
    }

    @Test fun unrelatedParcelOrChannelCannotCompletePendingMessage() {
        val flow = SomewearOperationalFlow()
        provision(flow)
        val write = flow.prepareMessage(flow.attempt, message(), 340)
        flow.messageWritten(write.attempt, true)
        assertThrows(IllegalArgumentException::class.java) {
            flow.parcelReport(write.attempt, SomewearWire.Parcel(id = 8, channel = 2, status = 3))
        }
        assertThrows(IllegalArgumentException::class.java) {
            flow.parcelReport(write.attempt, SomewearWire.Parcel(id = 7, channel = 1, status = 3))
        }
        assertFalse(flow.deliveryReported)
        assertThrows(IllegalStateException::class.java) { flow.retireMessage(write.attempt) }
        flow.parcelReport(write.attempt, SomewearWire.Parcel(id = 7, channel = 2, status = 3))
        assertTrue(flow.deliveryReported)
        flow.retireMessage(write.attempt)
        write.bytes.fill(0)
        flow.reset()
    }

    @Test fun routingAndActualChannelBudgetAreRequired() {
        val flow = SomewearOperationalFlow()
        provision(flow)
        val parcel = message()
        for (bad in listOf(
            parcel.copy(packet = parcel.packet!!.copy(encrypted = false)),
            parcel.copy(packet = parcel.packet!!.copy(workspaceId = 99u)),
            parcel.copy(requestedChannels = 6),
            parcel.copy(status = 3),
            parcel.copy(compositeId = 1),
            parcel.copy(flags = 0),
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                flow.prepareMessage(flow.attempt, bad, 340)
            }
        }
        assertThrows(IllegalArgumentException::class.java) { flow.prepareMessage(flow.attempt, parcel, 1) }
        assertThrows(IllegalArgumentException::class.java) { flow.prepareMessage(flow.attempt, parcel, 0) }
        assertFalse(flow.deliveryReported)
        val write = flow.prepareMessage(flow.attempt, parcel, 340)
        write.bytes.fill(0)
        flow.reset()
    }

    @Test fun noInventedAccountOrLegacyFallbackKeys() {
        val valid = context()
        for (bad in listOf(
            SomewearOperationalFlow.Context(valid.registration.copy(userAccountId = 0u), valid.imei, true, valid.keys),
            SomewearOperationalFlow.Context(valid.registration, "", true, valid.keys),
            SomewearOperationalFlow.Context(valid.registration, valid.imei, false, valid.keys),
            SomewearOperationalFlow.Context(valid.registration.copy(legacyMeshKey = byteArrayOf(1)), valid.imei, true, valid.keys),
        )) {
            val flow = SomewearOperationalFlow()
            assertThrows(IllegalArgumentException::class.java) { flow.begin(bad) }
            assertEquals(SomewearOperationalFlow.Phase.CONTEXT_REQUIRED, flow.phase)
        }
    }

    @Test fun registrationAndKeyWriteFailuresNeverEnableOperationalState() {
        val flow = SomewearOperationalFlow()
        var write = flow.begin(context())
        assertNull(flow.registrationWritten(write.attempt, false))
        assertEquals(SomewearOperationalFlow.Phase.FAILED, flow.phase)
        write.bytes.fill(0)
        flow.reset()
        write = flow.begin(context())
        flow.registrationWritten(write.attempt, true)
        val keys = flow.deviceChecked(write.attempt, true, "fixture-device")
        flow.keyWritten(write.attempt, SomewearOperationalFlow.Write.SYSTEM_KEY, false)
        assertEquals(SomewearOperationalFlow.Phase.FAILED, flow.phase)
        assertThrows(IllegalStateException::class.java) { flow.keyReport(write.attempt, trafficReport()) }
        keys.forEach { it.bytes.fill(0) }
        write.bytes.fill(0)
    }

    @Test fun keyCommandsHaveIndependentGoldenNestedEnvelopes() {
        val keys = SomewearWire.WorkspaceKeys(byteArrayOf(0xaa.toByte()), 0x01020304,
            byteArrayOf(0xbb.toByte()), 0x05060708, byteArrayOf(0xcc.toByte()), 0x090a0b0c, 9u)
        val system = SomewearWire.systemKeyCommand(keys)
        val traffic = SomewearWire.trafficKeyCommand(keys)
        assertArrayEquals(byteArrayOf(
            59, 0, 10, 0x0a, 8, 0x0a, 1, 0xaa.toByte(), 0x15, 4, 3, 2, 1,
        ), system)
        assertArrayEquals(byteArrayOf(
            58, 0, 20, 0x0a, 18, 0x0a, 1, 0xcc.toByte(), 0x15, 12, 11, 10, 9,
            0x18, 9, 0x22, 1, 0xbb.toByte(), 0x2d, 8, 7, 6, 5,
        ), traffic)
        assertEquals("WorkspaceKeys(redacted)", keys.toString())
        assertArrayEquals(byteArrayOf(0xaa.toByte()), keys.systemKey)
        system.fill(0)
        traffic.fill(0)
    }
}
