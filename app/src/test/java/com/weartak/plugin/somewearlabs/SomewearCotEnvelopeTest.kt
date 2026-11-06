package com.weartak.plugin.somewearlabs

import org.junit.Assert.*
import org.junit.Test

class SomewearCotEnvelopeTest {
    @Test fun goldenEnvelopePreservesExplicitCompressionDiscriminant() {
        val bytes = byteArrayOf(0x12, 3, 0x28, 0x01, 0x00, 0x18, 3)
        val decoded = SomewearCotEnvelope.decode(SomewearWire.Packet(type = 41, data = bytes))
        assertEquals(3L, decoded.version)
        assertEquals("", decoded.raw)
        assertArrayEquals(byteArrayOf(0x28, 1, 0), decoded.compressed)
        assertArrayEquals(bytes, SomewearCotEnvelope.encode(decoded))
        assertFalse(decoded.toString().contains("28"))
    }

    @Test fun bundleLegacyAndUnknownVersionsNeverGetGuessedAsXml() {
        for (version in listOf(0L, 3L, 4L, 0xffffffffL)) {
            val content = SomewearCotEnvelope.Content(compressed = byteArrayOf(0xff.toByte()), version = version)
            val decoded = SomewearCotEnvelope.decode(SomewearWire.Packet(type = 41,
                data = SomewearCotEnvelope.encode(content)))
            assertEquals(version, decoded.version)
            assertArrayEquals(content.compressed, decoded.compressed)
        }
    }

    @Test fun rawFieldAndCompressedFieldArePreservedWithoutInventedPrecedence() {
        val content = SomewearCotEnvelope.Content("<event>\n</event>", byteArrayOf(1, 2), 3)
        val decoded = SomewearCotEnvelope.decode(SomewearWire.Packet(type = 41,
            data = SomewearCotEnvelope.encode(content)))
        assertEquals(content.raw, decoded.raw)
        assertArrayEquals(content.compressed, decoded.compressed)
    }

    @Test fun rawXmlType41WrongWireTypeAndTruncationAreNotReadableCot() {
        for (bytes in listOf("<event/>".toByteArray(), byteArrayOf(0x12, 3, 1), byteArrayOf(0x18, 0xff.toByte()))) {
            assertThrows(IllegalArgumentException::class.java) {
                SomewearCotEnvelope.decode(SomewearWire.Packet(type = 41, data = bytes))
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            SomewearCotEnvelope.decode(SomewearWire.Packet(type = 17))
        }
    }
}
