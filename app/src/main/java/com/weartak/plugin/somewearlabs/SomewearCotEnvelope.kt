package com.weartak.plugin.somewearlabs

/** Type 41 is a protobuf envelope, NOT raw XML. Compression payload stays opaque. */
internal object SomewearCotEnvelope {
    class Content(val raw: String = "", val compressed: ByteArray = byteArrayOf(), val version: Long = 0) {
        override fun toString() = "CotContent(version=$version, redacted)"
    }

    fun encode(content: Content): ByteArray = SomewearWire.Writer().apply {
        text(1, content.raw, allowLineBreaks = true)
        data(2, content.compressed)
        uint32(3, content.version)
    }.bytes().also {
        require(it.size <= SomewearWire.MAX_PACKET_BYTES) { "CoT envelope exceeds local decode bound" }
    }

    fun decode(packet: SomewearWire.Packet, strict: Boolean = false): Content {
        require(packet.type == 41) { "Package is not a CoT envelope" }
        require(packet.data.size <= SomewearWire.MAX_PACKET_BYTES) { "CoT envelope exceeds local decode bound" }
        val reader = SomewearProtocol.ProtoReader(packet.data)
        var raw = ""
        var compressed = byteArrayOf()
        var version = 0L
        val seen = mutableSetOf<Int>()
        while (reader.hasNext()) {
            val (number, wire) = reader.field()
            require(!strict || (number in 1..3 && seen.add(number))) { "Ambiguous or unsupported CoT envelope field" }
            if (number in 1..3) {
                require(wire == if (number == 3) 0 else 2) { "Invalid CoT envelope encoding" }
                when (number) {
                    1 -> raw = reader.text("CoT raw field", SomewearWire.MAX_PACKET_BYTES, allowLineBreaks = true)
                    2 -> { compressed.fill(0); compressed = reader.data() }
                    3 -> version = reader.uint32()
                }
            } else reader.skip(wire)
        }
        // Versions 3/4 use the vendor pipeline; version 0 also has legacy gzip paths.
        // None is declared readable XML merely because it uses the Cot package enum.
        return Content(raw, compressed, version)
    }
}
