package com.weartak.plugin.somewearlabs

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.github.luben.zstd.ZstdCompressCtx
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Emulator-only offline fixture: no host binding, Bluetooth, account or network. */
@RunWith(AndroidJUnit4::class)
class SomewearCotNativeTest {
    private fun assertIsolatedFixture() {
        assertEquals("com.weartak.plugin.somewearlabs.offlinefixture",
            InstrumentationRegistry.getInstrumentation().targetContext.packageName)
    }

    @Test fun independentRawFrameDecodesOnAndroidNativeLibrary() {
        assertIsolatedFixture()
        // CotEvent: type=a-f-G, uid=fixture, send=1ms, how=m-g, default point.
        val event = byteArrayOf(10, 5, 97, 45, 102, 45, 71, 42, 7, 102, 105, 120, 116, 117, 114, 101,
            48, 1, 74, 3, 109, 45, 103)
        val frame = byteArrayOf(0x28, 0xb5.toByte(), 0x2f, 0xfd.toByte(), 0x20, event.size.toByte(),
            ((event.size shl 3) or 1).toByte(), 0, 0) + event
        val packet = SomewearWire.Packet(type = 41, sourceUserId = 12u, workspaceId = 34u, id = 56u,
            data = SomewearCotEnvelope.encode(SomewearCotEnvelope.Content(compressed = frame, version = 3)))
        val result = SomewearCotDecoder.decode(packet, "offline-native-fixture").single()
        assertEquals("fixture", result.eventUid)
        assertEquals(1L, result.sentAtEpochMillis)
        assertTrue(result.xml.contains("1970-01-01T00:00:00.001Z"))
        assertTrue(result.xml.contains("__swl"))
        assertEquals(12uL, result.provenance.sourceUserId)
    }

    @Test fun nativeUnknownSizeStreamEnforcesExactDecompressionCeiling() {
        assertIsolatedFixture()
        ZstdCompressCtx().use { encoder ->
            encoder.setContentSize(false).setChecksum(true)
            val payload = ByteArray(65536) { 42 }
            assertArrayEquals(payload, SomewearCotCompression.decompress(encoder.compress(payload)))
            val failure = assertThrows(IllegalArgumentException::class.java) {
                SomewearCotCompression.decompress(encoder.compress(payload + byteArrayOf(42)))
            }
            assertEquals("Decompressed CoT exceeds local bound", failure.message)
            val corrupted = encoder.compress(payload)
            corrupted[corrupted.lastIndex] = (corrupted.last().toInt() xor 1).toByte()
            assertThrows(IllegalArgumentException::class.java) { SomewearCotCompression.decompress(corrupted) }
        }
    }
}
