package com.weartak.plugin.somewearlabs

import org.junit.Assert.*
import org.junit.Test

class SomewearProtocolTest {
    private fun framed(command: Int, payload: ByteArray) =
        byteArrayOf(command.toByte(), (payload.size shr 8).toByte(), payload.size.toByte()) + payload

    @Test fun startMatchesUpstreamBytecode() {
        assertArrayEquals(byteArrayOf(20, 0, 0), SomewearProtocol.startRequest())
    }

    @Test fun everyFragmentBoundaryPreservesFrame() {
        val encoded = framed(5, byteArrayOf(8, 75, 16, 1))
        for (split in 0..encoded.size) {
            val decoder = SomewearProtocol.Decoder()
            val received = mutableListOf<SomewearProtocol.Frame>()
            decoder.feed(encoded.copyOfRange(0, split), received::add)
            decoder.feed(encoded.copyOfRange(split, encoded.size), received::add)
            assertEquals(1, received.size)
            assertEquals(5, received.single().command)
            assertArrayEquals(byteArrayOf(8, 75, 16, 1), received.single().payload)
        }
    }

    @Test fun concatenatedFramesAndEmptyPayloadAreParsed() {
        val decoder = SomewearProtocol.Decoder()
        val frames = mutableListOf<SomewearProtocol.Frame>()
        decoder.feed(framed(20, byteArrayOf()) + framed(5, byteArrayOf(8, 42)), frames::add)
        assertEquals(listOf(20, 5), frames.map { it.command })
        assertEquals(42, SomewearProtocol.telemetry(frames.last())?.batteryPercent)
    }

    @Test fun maximumPayloadAndUnsignedLengthAreSupported() {
        val frames = mutableListOf<SomewearProtocol.Frame>()
        SomewearProtocol.Decoder().feed(framed(64, ByteArray(500)), frames::add)
        assertEquals(500, frames.single().payload.size)
    }

    @Test fun oversizedPayloadFailsClosedUntilReset() {
        val decoder = SomewearProtocol.Decoder()
        assertThrows(IllegalArgumentException::class.java) {
            decoder.feed(byteArrayOf(5, 1, -11)) { fail("Invalid frame emitted") }
        }
        assertThrows(IllegalStateException::class.java) {
            decoder.feed(byteArrayOf(5, 0, 0)) { fail("Desynchronized frame emitted") }
        }
        decoder.reset()
        val frames = mutableListOf<SomewearProtocol.Frame>()
        decoder.feed(byteArrayOf(5, 0, 0), frames::add)
        assertEquals(1, frames.size)
    }

    @Test fun resetDiscardsPartialFrame() {
        val decoder = SomewearProtocol.Decoder()
        val frames = mutableListOf<SomewearProtocol.Frame>()
        decoder.feed(byteArrayOf(5, 0, 2, 8), frames::add)
        decoder.reset()
        decoder.feed(byteArrayOf(5, 0, 0), frames::add)
        assertEquals(0, frames.single().payload.size)
    }

    @Test fun firmwareAndBatteryMatchInfoSchema() {
        val bytes = byteArrayOf(10, 5) + "1.2.3".toByteArray() + byteArrayOf(40, 90)
        val telemetry = SomewearProtocol.telemetry(SomewearProtocol.Frame(6, bytes))
        assertEquals("1.2.3", telemetry?.firmware)
        assertEquals(90, telemetry?.batteryPercent)
    }

    @Test fun zeroBatteryUsesProtobufDefault() {
        assertEquals(0, SomewearProtocol.telemetry(SomewearProtocol.Frame(5, byteArrayOf()))?.batteryPercent)
    }

    @Test fun unknownFieldsAreSkippedWithoutExposingThem() {
        val payload = byteArrayOf(18, 3, 1, 2, 3, 40, 66)
        assertEquals(66, SomewearProtocol.telemetry(SomewearProtocol.Frame(6, payload))?.batteryPercent)
    }

    @Test fun registrationAndEncryptedParcelsAreNotDecoded() {
        assertNull(SomewearProtocol.telemetry(SomewearProtocol.Frame(14, byteArrayOf(-1))))
        assertNull(SomewearProtocol.telemetry(SomewearProtocol.Frame(0, byteArrayOf(-1))))
    }

    @Test fun malformedTelemetryIsRejected() {
        val malformed = listOf(
            byteArrayOf(8, 101), byteArrayOf(8, -128), byteArrayOf(0),
            byteArrayOf(10, 1, 8), byteArrayOf(18, 5, 1), byteArrayOf(11),
            byteArrayOf(9, 1, 2), ByteArray(12) { -1 },
        )
        malformed.forEach {
            assertThrows(IllegalArgumentException::class.java) {
                SomewearProtocol.telemetry(SomewearProtocol.Frame(5, it))
            }
        }
    }

    @Test fun malformedFirmwareIsRejected() {
        assertThrows(java.nio.charset.CharacterCodingException::class.java) {
            SomewearProtocol.telemetry(SomewearProtocol.Frame(6, byteArrayOf(10, 1, -1)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            SomewearProtocol.telemetry(SomewearProtocol.Frame(6, byteArrayOf(10, 1, 10)))
        }
    }
}
