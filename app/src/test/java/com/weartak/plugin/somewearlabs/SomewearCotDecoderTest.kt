package com.weartak.plugin.somewearlabs

import android.util.Xml
import com.github.luben.zstd.Zstd
import com.github.luben.zstd.ZstdCompressCtx
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.nio.charset.CharacterCodingException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SomewearCotDecoderTest {
    // Independent fixture writer; tags/types recovered from generated Wire adapters.
    private class Proto {
        private val out = ByteArrayOutputStream()
        fun integer(tag: Int, value: Long) = apply { varint((tag shl 3).toLong()); varint(value) }
        fun sint(tag: Int, value: Int) = integer(tag, ((value.toLong() shl 1) xor (value.toLong() shr 31)) and 0xffffffffL)
        fun fixed(tag: Int, value: Int) = apply {
            varint(((tag shl 3) or 5).toLong())
            repeat(4) { out.write(value ushr (it * 8)) }
        }
        fun real(tag: Int, value: Double) = apply {
            varint(((tag shl 3) or 1).toLong())
            repeat(8) { out.write((value.toBits() ushr (it * 8)).toInt()) }
        }
        fun text(tag: Int, value: String) = data(tag, value.toByteArray(Charsets.UTF_8))
        fun data(tag: Int, value: ByteArray) = apply {
            varint(((tag shl 3) or 2).toLong()); varint(value.size.toLong()); out.write(value)
        }
        private fun varint(number: Long) {
            var value = number
            while (value and -128L != 0L) { out.write((value.toInt() and 127) or 128); value = value ushr 7 }
            out.write(value.toInt())
        }
        fun bytes(): ByteArray = out.toByteArray()
    }

    private fun event(uid: String = "fixture-uid", type: String = "a-f-G-U-C", detail: ByteArray? = null,
        startDelta: Long = -1000, staleDelta: Long = 120000) =
        Proto().text(1, type).text(5, uid).integer(6, 1700000000000)
            .integer(7, startDelta).integer(8, staleDelta).text(9, "m-g")
            .real(10, 37.5).real(11, -122.5).real(12, Double.MAX_VALUE)
            .real(13, Double.MAX_VALUE).real(14, Double.MAX_VALUE).apply {
                if (detail != null) data(15, detail)
            }.bytes()

    // Standard single-segment Zstd frame with a raw final block, no compression-library oracle.
    private fun rawZstd(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x28, 0xb5.toByte(), 0x2f, 0xfd.toByte(), 0xa0.toByte()))
        repeat(4) { out.write(bytes.size ushr (it * 8)) }
        val block = (bytes.size shl 3) or 1
        repeat(3) { out.write(block ushr (it * 8)) }
        out.write(bytes)
        return out.toByteArray()
    }

    private fun packet(bytes: ByteArray, version: Long = 3, compressed: Boolean = false) =
        SomewearWire.Packet(type = 41, sourceUserId = ULong.MAX_VALUE, workspaceId = 7u, id = 9u,
            data = SomewearCotEnvelope.encode(SomewearCotEnvelope.Content(
                compressed = if (compressed) bytes else rawZstd(bytes), version = version)))

    private fun decode(bytes: ByteArray, version: Long = 3) = SomewearCotDecoder.decode(packet(bytes, version), "somewear-radio")
    private fun attributes(xml: String, name: String): List<Map<String, String>> {
        val parser = Xml.newPullParser()
        parser.setInput(StringReader(xml))
        val values = mutableListOf<Map<String, String>>()
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.START_TAG && parser.name == name) {
                values.add((0 until parser.attributeCount).associate { parser.getAttributeName(it) to parser.getAttributeValue(it) })
            }
        }
        return values
    }

    @Test fun v3IndependentFrameRestoresTimesSentinelsAndPreservesSeparateProvenance() {
        val result = decode(event()).single()
        assertEquals("fixture-uid", result.eventUid)
        assertEquals(1700000000000, result.sentAtEpochMillis)
        val root = attributes(result.xml, "event").single()
        assertEquals("2023-11-14T22:13:20Z", root["time"])
        assertEquals("2023-11-14T22:13:19Z", root["start"])
        assertEquals("2023-11-14T22:23:20Z", root["stale"])
        assertEquals("999999.0", attributes(result.xml, "point").single()["hae"])
        assertEquals("9999999.0", attributes(result.xml, "point").single()["ce"])
        assertEquals(ULong.MAX_VALUE, result.provenance.sourceUserId)
        assertEquals(7uL, result.provenance.workspaceId)
        assertEquals(9uL, result.provenance.packageId)
        assertEquals(0, result.provenance.eventIndex)
        assertEquals(1, result.provenance.eventCount)
        assertEquals(1, attributes(result.xml, "__swl").size)
        assertEquals("ReceivedCot(redacted)", result.toString())
        assertEquals("CotProvenance(redacted)", result.provenance.toString())
    }

    @Test fun v4BundleRestoresSignedTimeCoordinateDeltasAndKeepsOrderedEvents() {
        val first = Proto().sint(1, -500).data(2, event("first")).sint(3, 300000).sint(4, -300000).bytes()
        val second = Proto().sint(1, 1500).data(2, event("second")).sint(3, -700000).sint(4, 700000).bytes()
        val bundle = Proto().integer(1, 1700000000000).data(2, first).data(2, second)
            .fixed(3, 37000000).fixed(4, -122000000).bytes()
        val results = decode(bundle, 4)
        assertEquals(listOf("first", "second"), results.map { it.eventUid })
        assertEquals(listOf(1699999999500L, 1700000001500L), results.map { it.sentAtEpochMillis })
        assertEquals("37.5", attributes(results[0].xml, "point").single()["lat"])
        assertEquals("-122.5", attributes(results[0].xml, "point").single()["lon"])
        assertEquals("36.5", attributes(results[1].xml, "point").single()["lat"])
        assertEquals(listOf(0, 1), results.map { it.provenance.eventIndex })
        assertTrue(results.all { it.provenance.eventCount == 2 })
    }

    @Test fun compressedBlockAndChecksumUseActualBoundedZstdDecoder() {
        val raw = event(detail = Proto().text(1, "<extension text=\"${"fixture".repeat(200)}\"/>").bytes())
        val compressed = ZstdCompressCtx().use { it.setChecksum(true).compress(raw) }
        assertTrue(compressed.size < raw.size)
        assertEquals("fixture-uid", SomewearCotDecoder.decode(packet(compressed, compressed = true), "radio").single().eventUid)
        compressed[compressed.lastIndex] = (compressed.last().toInt() xor 1).toByte()
        assertThrows(IllegalArgumentException::class.java) {
            SomewearCotDecoder.decode(packet(compressed, compressed = true), "radio")
        }
    }

    @Test fun allTypedDetailsRenderWithoutInventingRadioIdentityMapping() {
        val contact = Proto().text(2, "Fixture & <Watch>").bytes()
        val group = Proto().text(1, "Blue").text(2, "Team Member").bytes()
        val track = Proto().real(1, 3.5).real(2, 45.0).bytes()
        val remarks = Proto().text(1, "hello <world>\n").text(2, "fixture").integer(5, 1700000000000).bytes()
        val chat = Proto().text(1, "recipient").text(2, "room").text(3, "Sender").integer(4, 1)
            .text(5, "message-id").text(6, "parent").text(7, "group").text(8, "sender-uid")
            .text(9, "recipient-uid").text(10, "conversation").text(11, "conversation-id").bytes()
        val detail = Proto().data(2, contact).data(3, group).data(5, Proto().integer(1, 85).bytes())
            .data(6, Proto().text(1, "Watch").text(2, "WearTAK").text(3, "Android").text(4, "fixture").bytes())
            .data(7, track).data(100, Proto().text(1, "linked-uid").text(3, "p-p").bytes())
            .data(101, remarks).data(103, chat).text(1, "<extension a=\"&amp;\"/>").bytes()
        val result = decode(event(detail = detail)).single()
        assertEquals("*:-1:stcp", attributes(result.xml, "contact").single()["endpoint"])
        assertEquals("Fixture & <Watch>", attributes(result.xml, "contact").single()["callsign"])
        assertEquals("GPS", attributes(result.xml, "precisionlocation").single()["altsrc"])
        assertEquals("Fixture & <Watch>", attributes(result.xml, "uid").single()["Droid"])
        assertEquals("85", attributes(result.xml, "status").single()["battery"])
        assertEquals("3.5", attributes(result.xml, "track").single()["speed"])
        assertEquals("WearTAK", attributes(result.xml, "takv").single()["platform"])
        assertEquals("sender-uid", attributes(result.xml, "chatgrp").single()["uid0"])
        assertEquals("linked-uid", attributes(result.xml, "link").single()["uid"])
        assertTrue(result.xml.contains("hello &lt;world&gt;"))
        assertEquals("&", attributes(result.xml, "extension").single()["a"])
    }

    @Test fun geochatUidUsesProvenChatFieldsAndAllChatRoomsFlagOnly() {
        val chat = Proto().text(5, "message-id").text(8, "tak-sender").integer(12, 1).bytes()
        val result = decode(event(uid = "", type = "b-t-f", detail = Proto().data(103, chat).bytes())).single()
        assertEquals("GeoChat.tak-sender.All Chat Rooms.message-id", result.eventUid)
        assertEquals("All Chat Rooms", attributes(result.xml, "__chat").single()["id"])
        assertEquals("All Chat Rooms", attributes(result.xml, "chatgrp").single()["uid1"])
        assertThrows(IllegalArgumentException::class.java) {
            decode(event(uid = "", type = "b-t-f", detail = Proto().data(103, byteArrayOf()).bytes()))
        }
    }

    @Test fun shapeEllipseAndPolylineUseRecoveredDegreeMinuteQuantization() {
        val vertex = Proto().sint(1, -700000).sint(2, 700000).real(3, 15.0).bytes()
        val line = Proto().integer(1, 1).text(2, "owner").fixed(3, 37000000).fixed(4, -122000000).data(5, vertex).bytes()
        val ellipse = Proto().real(1, 30.0).real(2, 10.0).real(3, 90.0).bytes()
        val shape = Proto().data(1, ellipse).data(2, line).bytes()
        val result = decode(event(detail = Proto().data(102, shape).bytes())).single()
        assertEquals("30.0", attributes(result.xml, "ellipse").single()["major"])
        assertEquals("true", attributes(result.xml, "polyline").single()["closed"])
        assertEquals("36.5", attributes(result.xml, "vertex").single()["lat"])
        assertEquals("-121.5", attributes(result.xml, "vertex").single()["lon"])
    }

    @Test fun existingLoopMarkerAndPrecisionAreNotDuplicatedAndUuidIsNotRehydrated() {
        val detail = Proto().data(2, Proto().text(2, "Fixture").bytes())
            .data(4, Proto().text(1, "USER").text(2, "DTED").bytes())
            .text(1, "<__swl/><uid Droid=\"existing\"/>").bytes()
        val result = decode(event(uid = "00000000-0000-0000-0000-000000000001", detail = detail)).single()
        assertEquals(1, attributes(result.xml, "__swl").size)
        assertEquals("existing", attributes(result.xml, "uid").single()["Droid"])
        assertNull(attributes(result.xml, "contact").single()["endpoint"])
        assertEquals("DTED", attributes(result.xml, "precisionlocation").single()["altsrc"])
    }

    @Test fun unsupportedVersionsRawFieldAndMalformedEnvelopeNeverFallbackToXml() {
        for (version in listOf(0L, 1L, 2L, 5L, 0xffffffffL)) {
            assertThrows(IllegalArgumentException::class.java) { decode(event(), version) }
        }
        val ambiguous = SomewearWire.Packet(type = 41, data = SomewearCotEnvelope.encode(
            SomewearCotEnvelope.Content("<event/>", rawZstd(event()), 3)))
        assertThrows(IllegalArgumentException::class.java) { SomewearCotDecoder.decode(ambiguous, "radio") }
        assertThrows(IllegalArgumentException::class.java) { SomewearCotDecoder.decode(packet(event()), "") }
    }

    @Test fun ambiguousEnvelopeRejectedAndOuterRoutingFieldsNeverBecomeTakIdentities() {
        val packet = packet(event()).copy(targetUserId = ULong.MAX_VALUE, targetIdentityId = 123u,
            sentByBackhaul = true)
        val result = SomewearCotDecoder.decode(packet, "radio").single()
        assertEquals(ULong.MAX_VALUE, result.provenance.targetUserId)
        assertEquals(123uL, result.provenance.targetIdentityId)
        assertFalse(result.provenance.encryptedFlag)
        assertTrue(result.provenance.sentByBackhaul)
        assertEquals("fixture-uid", result.eventUid)
        assertThrows(IllegalArgumentException::class.java) {
            SomewearCotDecoder.decode(packet.copy(encrypted = true), "radio")
        }
        for (extra in listOf(Proto().integer(3, 4).bytes(), Proto().text(99, "future").bytes(),
            Proto().data(2, rawZstd(event("other"))).bytes())) {
            assertThrows(IllegalArgumentException::class.java) {
                SomewearCotDecoder.decode(packet.copy(data = packet.data + extra), "radio")
            }
        }
    }

    @Test fun unknownDuplicateWrongWireTruncatedAndInvalidUtf8FieldsFailClosed() {
        val valid = event()
        for (extra in listOf(Proto().text(99, "unknown").bytes(), Proto().text(5, "second").bytes(),
            Proto().integer(1, 1).bytes(), byteArrayOf(0x7a, 2, 1))) {
            assertThrows(IllegalArgumentException::class.java) { decode(valid + extra) }
        }
        assertThrows(CharacterCodingException::class.java) {
            decode(valid + Proto().data(2, byteArrayOf(0xc0.toByte(), 0x80.toByte())).bytes())
        }
        assertThrows(IllegalArgumentException::class.java) {
            decode(event(detail = Proto().data(2, Proto().text(3, "unknown").bytes()).bytes()))
        }
    }

    @Test fun invalidTimesNonfiniteCoordinatesAndIntegerOverflowsFailClosed() {
        assertThrows(IllegalArgumentException::class.java) { decode(event(startDelta = Long.MAX_VALUE)) }
        for (point in listOf(Double.NaN, Double.POSITIVE_INFINITY, 91.0)) {
            val raw = Proto().text(1, "a-f-G").text(5, "uid").text(9, "m-g").integer(6, 1700000000000).real(10, point).bytes()
            assertThrows(IllegalArgumentException::class.java) { decode(raw) }
        }
        val entry = Proto().data(2, event()).sint(3, Int.MAX_VALUE).bytes()
        assertThrows(IllegalArgumentException::class.java) {
            decode(Proto().integer(1, 1700000000000).fixed(3, Int.MAX_VALUE).data(2, entry).bytes(), 4)
        }
        assertThrows(IllegalArgumentException::class.java) {
            decode(Proto().integer(1, -1).data(2, Proto().data(2, event()).bytes()).bytes(), 4)
        }
    }

    @Test fun bundleBoundsAndMalformedLaterEventCannotProducePartialOutput() {
        val entry = Proto().data(2, event()).bytes()
        val atLimit = Proto().integer(1, 1700000000000).apply { repeat(32) { data(2, entry) } }.bytes()
        assertEquals(32, decode(atLimit, 4).size)
        assertThrows(IllegalArgumentException::class.java) {
            decode(atLimit + Proto().data(2, entry).bytes(), 4)
        }
        assertThrows(IllegalArgumentException::class.java) { decode(Proto().data(2, byteArrayOf()).bytes(), 4) }
        assertThrows(IllegalArgumentException::class.java) {
            decode(Proto().integer(1, 1700000000000).data(2, entry)
                .data(2, Proto().data(2, event(uid = "")).bytes()).bytes(), 4)
        }
    }

    @Test fun hostileXmlNeverExpandsEntitiesOrEscapesDetailContainer() {
        for (fragment in listOf("<!DOCTYPE x SYSTEM \"file:///not-accessed\">", "<!ENTITY x \"boom\">",
            "</fragment><event/>", "<x>&undefined;</x>", "<?xml version=\"1.0\"?>", "<x:node/>",
            "<x xmlns=\"urn:test\"/>", "<x>".repeat(17) + "</x>".repeat(17),
            "<x/>".repeat(1100))) {
            assertThrows(IllegalArgumentException::class.java) { decode(event(detail = Proto().text(1, fragment).bytes())) }
        }
    }

    @Test fun decompressionBombWindowDictionaryMultipleFramesAndTruncationRejected() {
        val compressed = Zstd.compress(ByteArray(65537))
        assertThrows(IllegalArgumentException::class.java) { SomewearCotCompression.decompress(compressed) }
        val frame = rawZstd(event())
        for (bad in listOf(frame + frame, frame + byteArrayOf(0), frame.copyOf(frame.size - 1),
            byteArrayOf(0x28, 0xb5.toByte(), 0x2f, 0xfd.toByte(), 0, 0x88.toByte()),
            byteArrayOf(0x28, 0xb5.toByte(), 0x2f, 0xfd.toByte(), 0x21, 1, 0),
            byteArrayOf(0x50, 0x2a, 0x4d, 0x18, 0, 0, 0, 0))) {
            assertThrows(IllegalArgumentException::class.java) { SomewearCotCompression.decompress(bad) }
        }
    }

    @Test fun xmlOutputAndAggregateBudgetsAreMeasuredInUtf8Bytes() {
        val tooLarge = Proto().data(101, Proto().text(1, "&".repeat(10000)).bytes()).bytes()
        assertThrows(IllegalArgumentException::class.java) { decode(event(detail = tooLarge)) }
        val detail = Proto().data(101, Proto().text(1, "😀".repeat(3000)).bytes()).bytes()
        val entry = Proto().data(2, event(detail = detail)).bytes()
        val two = Proto().integer(1, 1700000000000).apply { repeat(2) { data(2, entry) } }.bytes()
        assertEquals(2, decode(two, 4).size)
        assertThrows(IllegalArgumentException::class.java) {
            // Same small protobuf strings expand fivefold while escaping XML.
            val expanded = Proto().data(101, Proto().text(1, "&".repeat(3000)).bytes()).bytes()
            val small = Proto().data(2, event(detail = expanded)).bytes()
            decode(Proto().integer(1, 1700000000000).apply { repeat(5) { data(2, small) } }.bytes(), 4)
        }
    }

    @Test fun exactUtf8OutputLimitAccepts49152BytesAndRejectsOneMore() {
        fun sized(padding: Int) = event() + Proto().text(2, "\u00e9".repeat(6000))
            .text(3, "\u00e9".repeat(6000)).text(4, "\u00e9".repeat(6000)).text(16, "x".repeat(padding)).bytes()
        val baseline = decode(sized(1)).single().xml
        assertTrue(baseline.contains("\u00e9"))
        val padding = SomewearCotDecoder.MAX_XML_BYTES - baseline.toByteArray(Charsets.UTF_8).size + 1
        val exact = decode(sized(padding)).single().xml
        assertTrue(exact.length < SomewearCotDecoder.MAX_XML_BYTES)
        assertEquals(49152, exact.toByteArray(Charsets.UTF_8).size)
        val failure = assertThrows(IllegalArgumentException::class.java) { decode(sized(padding + 1)) }
        assertEquals("CoT XML exceeds byte bound", failure.message)
    }

    @Test fun exactAggregateLimitAccepts65536BytesAndRejectsOneMoreAtomically() {
        fun bundle(padding: Int): ByteArray {
            fun entry(extra: Int) = Proto().data(2, event(detail = Proto().data(101,
                Proto().text(1, "&".repeat(6000) + "x".repeat(extra)).bytes()).bytes())).bytes()
            return Proto().integer(1, 1700000000000).data(2, entry(0)).data(2, entry(padding)).bytes()
        }
        val baseline = decode(bundle(0), 4).sumOf { it.xml.toByteArray(Charsets.UTF_8).size }
        val padding = 65536 - baseline
        assertEquals(65536, decode(bundle(padding), 4).sumOf { it.xml.toByteArray(Charsets.UTF_8).size })
        val failure = assertThrows(IllegalArgumentException::class.java) { decode(bundle(padding + 1), 4) }
        assertEquals("CoT bundle XML exceeds aggregate bound", failure.message)
    }

    @Test fun streamingBoundHandlesAbsentFrameSizeAndExactDecompressionCeiling() {
        val atLimit = ByteArray(65536) { 42 }
        ZstdCompressCtx().use { encoder ->
            encoder.setContentSize(false)
            assertArrayEquals(atLimit, SomewearCotCompression.decompress(encoder.compress(atLimit)))
            val failure = assertThrows(IllegalArgumentException::class.java) {
                SomewearCotCompression.decompress(encoder.compress(atLimit + byteArrayOf(42)))
            }
            assertEquals("Decompressed CoT exceeds local bound", failure.message)
        }
    }
}
