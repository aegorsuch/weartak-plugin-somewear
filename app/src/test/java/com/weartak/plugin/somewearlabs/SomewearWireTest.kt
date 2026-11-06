package com.weartak.plugin.somewearlabs

import org.junit.Assert.*
import org.junit.Test

class SomewearWireTest {
    private fun hex(text: String) = text.split(" ").map { it.toInt(16).toByte() }.toByteArray()

    @Test fun packageGoldenFixtureMatchesEmbeddedSchema() {
        // Synthetic values, independently laid out by protobuf field number/wire type.
        val bytes = hex("08 11 12 02 68 69 18 01 20 7f 28 80 01 30 01 38 02 40 03 48 01 55 78 56 34 12 58 04 60 05")
        val packet = SomewearWire.decodePacket(bytes)
        assertEquals(17, packet.type)
        assertArrayEquals("hi".toByteArray(), packet.data)
        assertEquals(127uL, packet.sourceUserId)
        assertEquals(128uL, packet.targetUserId)
        assertEquals(0x12345678L, packet.timestamp)
        assertTrue(packet.encrypted)
        assertTrue(packet.sentByBackhaul)
        assertArrayEquals(bytes, SomewearWire.encode(packet))
    }

    @Test fun parcelGoldenFixturePreservesBothIdentifiersAndRouting() {
        val bytes = hex("0a 04 08 11 30 09 10 ac 02 18 05 20 e8 07 28 02 30 0a 38 03 40 04 48 01 50 34 58 02 60 05 68 01 70 06 78 12 80 01 06")
        val parcel = SomewearWire.decodeParcel(bytes)
        assertEquals(300L, parcel.id)
        assertEquals(9uL, parcel.packet?.id)
        assertEquals(52L, parcel.compositeId)
        assertEquals(1000L, parcel.timeout)
        assertEquals(2, parcel.channel)
        assertEquals(18L, parcel.flags)
        assertEquals(6L, parcel.requestedChannels)
        assertFalse(parcel.delivered)
        assertArrayEquals(bytes, SomewearWire.encode(parcel))
    }

    @Test fun uint64FullRangeAndUint32FullRangeAreNotTruncated() {
        val packet = SomewearWire.Packet(id = ULong.MAX_VALUE, timestamp = 0xffffffffL)
        val decoded = SomewearWire.decodePacket(SomewearWire.encode(packet))
        assertEquals(ULong.MAX_VALUE, decoded.id)
        assertEquals(0xffffffffL, decoded.timestamp)
        val parcel = SomewearWire.Parcel(id = 0xffffffffL, backhaulId = ULong.MAX_VALUE)
        val decodedParcel = SomewearWire.decodeParcel(SomewearWire.encode(parcel))
        assertEquals(parcel, decodedParcel)
    }

    @Test fun protobufDefaultParcelDoesNotIndicateDelivery() {
        assertArrayEquals(byteArrayOf(), SomewearWire.encode(SomewearWire.Parcel()))
        assertFalse(SomewearWire.decodeParcel(byteArrayOf()).delivered)
        assertFalse(SomewearWire.Parcel(status = 5).delivered)
        assertFalse(SomewearWire.Parcel(status = 2).delivered)
        assertTrue(SomewearWire.Parcel(status = 3).delivered)
        assertFalse(SomewearWire.Parcel(status = 3, errorCode = 1).delivered)
    }

    @Test fun absentAndPresentEmptyPackagesRemainDistinct() {
        assertNull(SomewearWire.decodeParcel(byteArrayOf()).packet)
        val bytes = hex("0a 00")
        assertNotNull(SomewearWire.decodeParcel(bytes).packet)
        assertArrayEquals(bytes, SomewearWire.encode(SomewearWire.decodeParcel(bytes)))
    }

    @Test fun unknownEnumsArePreservedWithoutSuccessInterpretation() {
        val bytes = hex("18 63 58 64")
        val parcel = SomewearWire.decodeParcel(bytes)
        assertEquals(99, parcel.status)
        assertEquals(100, parcel.channel)
        assertFalse(parcel.delivered)
        assertArrayEquals(bytes, SomewearWire.encode(parcel))
    }

    @Test fun unknownFieldsAreSkippedAndDuplicateSingularFieldUsesLastValue() {
        val bytes = hex("10 01 a0 01 01 aa 01 02 12 34 10 02")
        assertEquals(2L, SomewearWire.decodeParcel(bytes).id)
    }

    @Test fun malformedFieldsFailExplicitly() {
        listOf(
            "00", "10 80", "12 00", "0a 05 08", "10 80 80 80 80 10",
            "18 ff ff ff ff 0f", "0a 03 55 01 02", "a3 01",
            "70 ff ff ff ff ff ff ff ff ff 02",
        ).forEach { fixture ->
            assertThrows(fixture, IllegalArgumentException::class.java) {
                SomewearWire.decodeParcel(hex(fixture))
            }
        }
    }

    @Test fun frameUsesObservedHeaderAndRejectsOversizeWithoutTruncation() {
        val payload = ByteArray(500)
        val frame = SomewearWire.frame(0, payload)
        assertArrayEquals(hex("00 01 f4"), frame.copyOfRange(0, 3))
        assertThrows(IllegalArgumentException::class.java) { SomewearWire.frame(0, ByteArray(501)) }
        assertThrows(IllegalArgumentException::class.java) { SomewearWire.frame(256, byteArrayOf()) }
        assertThrows(IllegalArgumentException::class.java) { SomewearWire.decodeParcel(ByteArray(501)) }
        assertThrows(IllegalArgumentException::class.java) {
            SomewearWire.decodePacket(ByteArray(SomewearWire.MAX_PACKET_BYTES + 1))
        }
    }

    @Test fun encodingRejectsValuesOutsideSchemaRange() {
        assertThrows(IllegalArgumentException::class.java) {
            SomewearWire.encode(SomewearWire.Parcel(id = -1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            SomewearWire.encode(SomewearWire.Parcel(timeout = 0x100000000L))
        }
        assertThrows(IllegalArgumentException::class.java) {
            SomewearWire.encode(SomewearWire.Packet(timestamp = -1))
        }
    }

    @Test fun registrationGoldenFixturePreservesIdentityClientAndKeyMethod() {
        val bytes = hex("08 01 10 02 1d 78 56 34 12 20 03 2a 02 08 04 32 02 aa bb 38 01 42 03 64 65 76 4a 02 cc dd 50 02 58 01 60 05 6a 01 6b 70 06 78 02")
        val registration = SomewearWire.decodeRegistration(bytes)
        assertEquals(1uL, registration.identityId)
        assertEquals(2uL, registration.userAccountId)
        assertEquals(0x12345678L, registration.timestamp)
        assertEquals(6uL, registration.workspaceId)
        assertEquals(2L, registration.keyMethodVersion)
        assertEquals(2L, registration.clientPackageApiVersion)
        assertEquals(1, registration.applicationType)
        assertEquals("dev", registration.applicationVersion)
        assertArrayEquals(hex("aa bb"), registration.clientId)
        assertArrayEquals(hex("cc dd"), registration.legacyMeshKey)
        assertEquals("Registration(redacted)", registration.toString())
        assertArrayEquals(bytes, SomewearWire.encode(registration))
    }

    @Test fun registrationMalformedFieldsAndTextFailExplicitly() {
        listOf("18 01", "32 02 aa", "78 80 80 80 80 10", "42 01 0a").forEach {
            assertThrows(IllegalArgumentException::class.java) { SomewearWire.decodeRegistration(hex(it)) }
        }
        assertThrows(java.nio.charset.CharacterCodingException::class.java) {
            SomewearWire.decodeRegistration(hex("42 01 ff"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            SomewearWire.decodeRegistration(ByteArray(501))
        }
    }

    @Test fun terminalStatusesMatchUpstreamQueueNotEnumOrdering() {
        for (status in 0..10) {
            assertEquals(status in setOf(3, 4, 6, 7), SomewearWire.Parcel(status = status).terminal)
        }
        assertFalse(SomewearWire.Parcel(status = 99).terminal)
    }

    @Test fun takMessageGoldenFixtureAndOuterWorkspacePrecedence() {
        val bytes = hex("0a 03 52 45 44 12 02 68 69 18 80 01 20 09")
        val legacy = SomewearWire.decodeTakMessage(SomewearWire.Packet(type = 17, data = bytes))
        assertEquals(SomewearWire.TakMessage("RED", "hi", 128u, 9u), legacy)
        assertArrayEquals(bytes, SomewearWire.encode(legacy))
        val current = SomewearWire.decodeTakMessage(
            SomewearWire.Packet(type = 17, data = bytes, workspaceId = 10u, encrypted = true),
        )
        assertEquals(10uL, current.workspaceId)
    }

    @Test fun takTextPreservesUnicodeAndNewlinesWithoutTreatingCiphertextAsText() {
        val message = SomewearWire.TakMessage("Alpha", "Line 1\nLine 2\t\u03b1", 123u, 9u)
        assertEquals(message, SomewearWire.decodeTakMessage(
            SomewearWire.Packet(type = 17, data = SomewearWire.encode(message)),
        ))
        assertThrows(IllegalArgumentException::class.java) {
            SomewearWire.decodeTakMessage(SomewearWire.Packet(type = 12, data = byteArrayOf(1)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            SomewearWire.encode(message.copy(content = "bad\u0000text"))
        }
        assertThrows(java.nio.charset.CharacterCodingException::class.java) {
            SomewearWire.decodeTakMessage(SomewearWire.Packet(type = 17, data = hex("12 01 ff")))
        }
    }
}
