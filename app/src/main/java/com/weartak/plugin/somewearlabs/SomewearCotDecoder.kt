package com.weartak.plugin.somewearlabs

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.time.Instant
import kotlin.math.truncate

/** Offline receive conversion only. Outer radio identities never become TAK sender UIDs. */
internal object SomewearCotDecoder {
    const val MAX_EVENTS = 32
    const val MAX_XML_BYTES = 49152
    private const val MAX_TIME = 253402300799999L
    private const val MAX_FIELDS = 256
    private val uuid = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

    class Provenance(
        val sourceUserId: ULong, val workspaceId: ULong, val packageId: ULong,
        val channelId: String, val eventIndex: Int, val eventCount: Int,
        val targetUserId: ULong, val targetIdentityId: ULong,
        val encryptedFlag: Boolean, val sentByBackhaul: Boolean,
    ) {
        override fun toString() = "CotProvenance(redacted)"
    }

    class Received(val eventUid: String, val sentAtEpochMillis: Long, val xml: String, val provenance: Provenance) {
        override fun toString() = "ReceivedCot(redacted)"
    }

    fun decode(packet: SomewearWire.Packet, channelId: String): List<Received> {
        require(channelId.isNotBlank() && channelId.length <= 128 && channelId.none { it.isISOControl() }) {
            "Explicit source channel required"
        }
        require(!packet.encrypted) { "Encrypted package must be decrypted by an authorized receiver before CoT decoding" }
        val envelope = SomewearCotEnvelope.decode(packet, strict = true)
        require(envelope.version in 3L..4L && envelope.raw.isEmpty() && envelope.compressed.isNotEmpty()) {
            "Unambiguous modern compressed CoT required"
        }
        val bytes = SomewearCotCompression.decompress(envelope.compressed)
        try {
            val events = if (envelope.version == 3L) listOf(event(bytes)) else bundle(bytes)
            var total = 0
            // Build all events before returning any: malformed bundle cannot partially forward.
            return events.mapIndexed { index, value ->
                val rendered = render(value)
                total += rendered.toByteArray(Charsets.UTF_8).size
                require(total <= SomewearCotCompression.MAX_BYTES) { "CoT bundle XML exceeds aggregate bound" }
                Received(value.uid, value.send, rendered, Provenance(
                    packet.sourceUserId, packet.workspaceId, packet.id, channelId, index, events.size,
                    packet.targetUserId, packet.targetIdentityId, packet.encrypted, packet.sentByBackhaul,
                ))
            }
        } finally {
            bytes.fill(0)
        }
    }

    private enum class Kind(val wire: Int) { TEXT(2), BYTES(2), LONG(0), UINT(0), SINT(0), FIXED(5), DOUBLE(1), BOOL(0) }
    private class Fields {
        val text = mutableMapOf<Int, String>()
        val numbers = mutableMapOf<Int, Long>()
        val real = mutableMapOf<Int, Double>()
        val data = mutableMapOf<Int, MutableList<ByteArray>>()
        fun s(tag: Int) = text[tag] ?: ""
        fun n(tag: Int) = numbers[tag] ?: 0L
        fun d(tag: Int) = real[tag] ?: 0.0
        fun b(tag: Int) = data[tag]?.singleOrNull()
        fun all(tag: Int): List<ByteArray> = data[tag] ?: emptyList()
    }

    private fun fields(bytes: ByteArray, schema: Map<Int, Kind>, repeated: Set<Int> = emptySet()): Fields {
        require(bytes.size <= SomewearCotCompression.MAX_BYTES) { "CoT protobuf exceeds local bound" }
        val result = Fields()
        val seen = mutableSetOf<Int>()
        val reader = SomewearProtocol.ProtoReader(bytes)
        var count = 0
        while (reader.hasNext()) {
            require(++count <= MAX_FIELDS) { "Too many CoT protobuf fields" }
            val (tag, wire) = reader.field()
            val kind = requireNotNull(schema[tag]) { "Unsupported CoT protobuf field $tag" }
            require(kind.wire == wire && (seen.add(tag) || tag in repeated)) { "Ambiguous CoT protobuf field" }
            when (kind) {
                Kind.TEXT -> result.text[tag] = reader.text("CoT", 16384, allowLineBreaks = true).also(::xmlText)
                Kind.BYTES -> result.data.getOrPut(tag) { mutableListOf() }.add(reader.data())
                Kind.DOUBLE -> result.real[tag] = Double.fromBits(reader.fixed64()).also {
                    require(it.isFinite()) { "Nonfinite CoT number" }
                }
                Kind.LONG -> result.numbers[tag] = reader.varint()
                Kind.UINT -> result.numbers[tag] = reader.uint32()
                Kind.FIXED -> result.numbers[tag] = reader.fixed32().toInt().toLong()
                Kind.SINT -> {
                    val encoded = reader.uint32()
                    result.numbers[tag] = (encoded ushr 1) xor -(encoded and 1)
                }
                Kind.BOOL -> result.numbers[tag] = reader.varint().also {
                    require(it in 0..1) { "Invalid CoT boolean" }
                }
            }
        }
        return result
    }

    private fun textSchema(vararg names: String): Map<Int, Kind> = names.indices.associate { it + 1 to Kind.TEXT }
    private fun strings(bytes: ByteArray, vararg names: String): Fields = fields(bytes, textSchema(*names))

    private class Event(
        val fields: Fields, var send: Long, var lat: Double, var lon: Double,
        var uid: String, val detail: Fields,
    )

    private val eventSchema = mapOf(
        1 to Kind.TEXT, 2 to Kind.TEXT, 3 to Kind.TEXT, 4 to Kind.TEXT, 5 to Kind.TEXT,
        6 to Kind.LONG, 7 to Kind.LONG, 8 to Kind.LONG, 9 to Kind.TEXT,
        10 to Kind.DOUBLE, 11 to Kind.DOUBLE, 12 to Kind.DOUBLE, 13 to Kind.DOUBLE, 14 to Kind.DOUBLE,
        15 to Kind.BYTES, 16 to Kind.TEXT, 17 to Kind.TEXT,
    )
    private val detailSchema = mapOf(
        1 to Kind.TEXT, 2 to Kind.BYTES, 3 to Kind.BYTES, 4 to Kind.BYTES, 5 to Kind.BYTES,
        6 to Kind.BYTES, 7 to Kind.BYTES, 100 to Kind.BYTES, 101 to Kind.BYTES,
        102 to Kind.BYTES, 103 to Kind.BYTES,
    )

    private fun event(bytes: ByteArray): Event {
        val value = fields(bytes, eventSchema)
        val detail = fields(value.b(15) ?: byteArrayOf(), detailSchema, setOf(100))
        return Event(value, value.n(6), value.d(10), value.d(11), value.s(5), detail)
    }

    private fun bundle(bytes: ByteArray): List<Event> {
        val value = fields(bytes, mapOf(1 to Kind.LONG, 2 to Kind.BYTES, 3 to Kind.FIXED, 4 to Kind.FIXED), setOf(2))
        val entries = value.all(2)
        require(entries.size in 1..MAX_EVENTS) { "Invalid CoT bundle event count" }
        return entries.map { bytesEntry ->
            val entry = fields(bytesEntry, mapOf(1 to Kind.SINT, 2 to Kind.BYTES, 3 to Kind.SINT, 4 to Kind.SINT))
            val event = event(requireNotNull(entry.b(2)) { "CoT bundle entry lacks event" })
            event.send = time(value.n(1), entry.n(1))
            event.lat = coordinate(value.n(3), entry.n(3), 90.0)
            event.lon = coordinate(value.n(4), entry.n(4), 180.0)
            event
        }
    }

    private fun time(base: Long, delta: Long = 0): Long {
        require(base in 0..MAX_TIME && delta in -base..MAX_TIME - base) { "CoT timestamp out of range" }
        return base + delta
    }

    private fun coordinate(base: Long, delta: Long, limit: Double): Double {
        val sum = base + delta
        require(sum in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) { "CoT coordinate delta overflow" }
        val degreesMinutes = sum.toDouble() / 10000.0
        val degrees = truncate(degreesMinutes / 100.0)
        val minutes = degreesMinutes - degrees * 100.0
        require(kotlin.math.abs(minutes) < 60) { "Invalid CoT degree-minute coordinate" }
        return (Math.rint((degrees + minutes / 60) * 1000000) / 1000000).also {
            require(it in -limit..limit) { "CoT coordinate out of range" }
        }
    }

    private fun render(event: Event): String {
        val value = event.fields
        val detail = event.detail
        time(event.send)
        val start = time(event.send, value.n(7))
        val stale = maxOf(time(event.send, value.n(8)), time(event.send, 600000))
        require(event.lat in -90.0..90.0 && event.lon in -180.0..180.0) { "CoT point out of range" }
        require(value.s(1).isNotBlank() && value.s(9).isNotBlank()) { "CoT type/how required" }
        val chat = detail.b(103)?.let(::chatFields)
        if (value.s(1) == "b-t-f" && event.uid.isEmpty() && chat != null) {
            val room = if (chat.n(12) == 1L) "All Chat Rooms" else chat.s(2)
            require(chat.s(8).isNotBlank() && room.isNotBlank() && chat.s(5).isNotBlank()) {
                "GeoChat UID derivation lacks source fields"
            }
            event.uid = "GeoChat.${chat.s(8)}.$room.${chat.s(5)}"
        }
        require(event.uid.isNotBlank() && event.uid.toByteArray().size <= 1024) { "CoT event UID required" }
        val output = LimitedOutput()
        val xml = Xml.newSerializer().apply { setOutput(output, "UTF-8") }
        fun tag(name: String, attributes: Map<String, String>, text: String? = null) {
            xml.startTag("", name)
            attributes.forEach { (key, v) -> xml.attribute("", key, v) }
            text?.let { xml.text(it) }
            xml.endTag("", name)
        }
        fun attrs(data: Fields, vararg names: String) = names.mapIndexedNotNull { index, name ->
            data.s(index + 1).takeIf { it.isNotEmpty() }?.let { name to it }
        }.toMap()
        xml.startTag("", "event")
        val attributes = linkedMapOf("version" to "2.0", "uid" to event.uid, "type" to value.s(1), "how" to value.s(9),
            "time" to Instant.ofEpochMilli(event.send).toString(), "start" to Instant.ofEpochMilli(start).toString(),
            "stale" to Instant.ofEpochMilli(stale).toString())
        mapOf(2 to "access", 3 to "qos", 4 to "opex", 16 to "caveat", 17 to "releaseableTo").forEach { (key, name) ->
            if (value.s(key).isNotEmpty()) attributes[name] = value.s(key)
        }
        attributes.forEach { (key, v) -> xml.attribute("", key, v) }
        fun restore(number: Double, sentinel: Double) = if (number == Double.MAX_VALUE) sentinel else number
        tag("point", mapOf("lat" to event.lat.toString(), "lon" to event.lon.toString(),
            "hae" to restore(value.d(12), 999999.0).toString(),
            "ce" to restore(value.d(13), 9999999.0).toString(), "le" to restore(value.d(14), 9999999.0).toString()))
        xml.startTag("", "detail")
        val rehydrate = value.s(1).startsWith("a-f-G") && !uuid.matches(event.uid)
        val contact = detail.b(2)?.let { strings(it, "endpoint", "callsign") }
        contact?.let {
            if (rehydrate && it.s(1).isEmpty()) it.text[1] = "*:-1:stcp"
            tag("contact", attrs(it, "endpoint", "callsign"))
        }
        detail.b(3)?.let { tag("__group", attrs(strings(it, "name", "role"), "name", "role")) }
        val precision = detail.b(4)?.let { strings(it, "geopointsrc", "altsrc") }
        if (precision != null) tag("precisionlocation", attrs(precision, "geopointsrc", "altsrc"))
        else if (rehydrate && contact != null) tag("precisionlocation", mapOf("geopointsrc" to "GPS", "altsrc" to "GPS"))
        detail.b(5)?.let {
            val status = fields(it, mapOf(1 to Kind.UINT))
            require(status.n(1) in 0..100) { "CoT battery out of range" }
            tag("status", mapOf("battery" to status.n(1).toString()))
        }
        detail.b(6)?.let { tag("takv", attrs(strings(it, "device", "platform", "os", "version"), "device", "platform", "os", "version")) }
        detail.b(7)?.let {
            val track = fields(it, mapOf(1 to Kind.DOUBLE, 2 to Kind.DOUBLE))
            tag("track", mapOf("speed" to track.d(1).toString(), "course" to track.d(2).toString()))
        }
        chat?.let {
            val all = it.n(12) == 1L
            fun room(field: Int) = if (all) "All Chat Rooms" else it.s(field)
            xml.startTag("", "__chat")
            val chatAttrs = attrs(it, "id", "chatroom", "senderCallsign", "", "messageId", "parent").toMutableMap()
            chatAttrs["id"] = room(1)
            chatAttrs["chatroom"] = room(2)
            chatAttrs["groupOwner"] = (it.n(4) == 1L).toString()
            chatAttrs["conversationName"] = room(10)
            chatAttrs["conversationId"] = room(11)
            chatAttrs.filterValues(String::isNotEmpty).forEach { (key, v) -> xml.attribute("", key, v) }
            tag("chatgrp", mapOf("id" to room(7), "uid0" to it.s(8), "uid1" to room(9)).filterValues(String::isNotEmpty))
            xml.endTag("", "__chat")
        }
        detail.all(100).forEach {
            tag("link", attrs(strings(it, "uid", "type", "relation", "parent_callsign", "production_time", "point", "remarks"),
                "uid", "type", "relation", "parent_callsign", "production_time", "point", "remarks"))
        }
        detail.b(101)?.let {
            val remarks = fields(it, textSchema("content", "source", "sourceID", "to") + (5 to Kind.LONG))
            val a = mapOf("source" to remarks.s(2), "sourceID" to remarks.s(3), "to" to remarks.s(4))
                .filterValues(String::isNotEmpty).toMutableMap()
            if (remarks.n(5) != 0L) a["time"] = Instant.ofEpochMilli(time(remarks.n(5))).toString()
            tag("remarks", a, remarks.s(1))
        }
        detail.b(102)?.let { shape(it, ::tag, xml) }
        val raw = detail.s(1)
        val rawTags = copyFragment(raw, xml)
        if (rehydrate && contact?.s(2)?.isNotEmpty() == true && "uid" !in rawTags) {
            tag("uid", mapOf("Droid" to contact.s(2)))
        }
        if ("__swl" !in rawTags) tag("__swl", emptyMap())
        xml.endTag("", "detail")
        xml.endTag("", "event")
        xml.flush()
        return output.toString(Charsets.UTF_8.name())
    }

    private fun chatFields(bytes: ByteArray) = fields(bytes,
        (1..12).associateWith { if (it in setOf(4, 12)) Kind.BOOL else Kind.TEXT })

    private fun shape(bytes: ByteArray, tag: (String, Map<String, String>, String?) -> Unit,
        xml: org.xmlpull.v1.XmlSerializer) {
        val shape = fields(bytes, mapOf(1 to Kind.BYTES, 2 to Kind.BYTES))
        xml.startTag("", "shape")
        shape.b(1)?.let {
            val ellipse = fields(it, (1..3).associateWith { Kind.DOUBLE })
            tag("ellipse", mapOf("major" to ellipse.d(1).toString(), "minor" to ellipse.d(2).toString(),
                "angle" to ellipse.d(3).toString()), null)
        }
        shape.b(2)?.let {
            val line = fields(it, mapOf(1 to Kind.BOOL, 2 to Kind.TEXT, 3 to Kind.FIXED, 4 to Kind.FIXED, 5 to Kind.BYTES), setOf(5))
            xml.startTag("", "polyline")
            xml.attribute("", "closed", (line.n(1) == 1L).toString())
            if (line.s(2).isNotEmpty()) xml.attribute("", "ownerUID", line.s(2))
            line.all(5).forEach { data ->
                val vertex = fields(data, mapOf(1 to Kind.SINT, 2 to Kind.SINT, 3 to Kind.DOUBLE))
                tag("vertex", mapOf("lat" to coordinate(line.n(3), vertex.n(1), 90.0).toString(),
                    "lon" to coordinate(line.n(4), vertex.n(2), 180.0).toString(), "hae" to vertex.d(3).toString()), null)
            }
            xml.endTag("", "polyline")
        }
        xml.endTag("", "shape")
    }

    private fun copyFragment(fragment: String, xml: org.xmlpull.v1.XmlSerializer): Set<String> {
        require(!fragment.contains("<!") && !fragment.contains("<?")) { "CoT XML declarations unsupported" }
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        parser.setInput(StringReader("<fragment>$fragment</fragment>"))
        val tags = mutableSetOf<String>()
        var nodes = 0
        try {
            var token = parser.nextToken()
            while (token != XmlPullParser.END_DOCUMENT) {
                require(++nodes <= 1024 && parser.depth <= 16) { "CoT detail XML exceeds structural bound" }
                when (token) {
                    XmlPullParser.START_TAG -> if (parser.depth > 1) {
                        require(parser.namespace.isNullOrEmpty() && parser.name.none { it == ':' }) { "Namespaced CoT detail unsupported" }
                        require(parser.attributeCount <= 32) { "Too many CoT detail attributes" }
                        if (parser.depth == 2) tags.add(parser.name)
                        xml.startTag("", parser.name)
                        repeat(parser.attributeCount) { index ->
                            val name = parser.getAttributeName(index)
                            require(!name.contains(':') && name != "xmlns" && parser.getAttributeNamespace(index).isNullOrEmpty()) {
                                "Namespaced CoT detail attribute unsupported"
                            }
                            xml.attribute("", name, parser.getAttributeValue(index).also(::xmlText))
                        }
                    }
                    XmlPullParser.END_TAG -> if (parser.depth > 1) xml.endTag("", parser.name)
                    XmlPullParser.TEXT -> xml.text(parser.text.also(::xmlText))
                    XmlPullParser.ENTITY_REF -> {
                        require(parser.name in setOf("amp", "lt", "gt", "apos", "quot") || parser.name.startsWith("#")) {
                            "CoT XML entity unsupported"
                        }
                        xml.text(requireNotNull(parser.text).also(::xmlText))
                    }
                    XmlPullParser.DOCDECL, XmlPullParser.PROCESSING_INSTRUCTION ->
                        throw IllegalArgumentException("CoT XML declaration unsupported")
                }
                token = parser.nextToken()
            }
        } catch (error: XmlPullParserException) {
            throw IllegalArgumentException("Invalid CoT detail XML", error)
        }
        return tags
    }

    private fun xmlText(value: String) {
        var index = 0
        while (index < value.length) {
            val point = value.codePointAt(index)
            require(point == 9 || point == 10 || point == 13 || point in 32..0xd7ff ||
                point in 0xe000..0xfffd || point in 0x10000..0x10ffff) { "Invalid XML character" }
            index += Character.charCount(point)
        }
    }

    private class LimitedOutput : ByteArrayOutputStream() {
        override fun write(value: Int) {
            require(size() < MAX_XML_BYTES) { "CoT XML exceeds byte bound" }
            super.write(value)
        }
        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            require(length <= MAX_XML_BYTES - size()) { "CoT XML exceeds byte bound" }
            super.write(buffer, offset, length)
        }
    }
}
