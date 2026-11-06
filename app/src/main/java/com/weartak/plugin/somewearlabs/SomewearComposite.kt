package com.weartak.plugin.somewearlabs

import java.io.ByteArrayOutputStream

internal object SomewearComposite {
    const val MAX_PARTS = 127

    data class Part(val id: Int, val index: Int, val last: Boolean, val body: ByteArray)

    fun decode(data: ByteArray): Part {
        require(data.size >= 3) { "Truncated composite header" }
        val flags = data[2].toInt() and 255
        val index = flags and 127
        return Part(
            ((data[0].toInt() and 255) shl 8) or (data[1].toInt() and 255),
            index, flags and 128 != 0, data.copyOfRange(3, data.size),
        )
    }

    fun encode(part: Part): ByteArray {
        require(part.id in 0..65535 && part.index in 0..127) { "Invalid composite header" }
        return byteArrayOf(
            (part.id shr 8).toByte(), part.id.toByte(),
            (part.index or if (part.last) 128 else 0).toByte(),
        ) + part.body
    }

    // Caller must establish the usable body MTU from channel/firmware negotiation.
    fun split(encodedPacket: ByteArray, id: Int, bodyMtu: Int): List<Part> {
        require(encodedPacket.isNotEmpty()) { "Cannot split empty package" }
        require(id in 0..65535 && bodyMtu > 0) { "Invalid composite ID or body MTU" }
        val count = (encodedPacket.size - 1) / bodyMtu + 1
        require(count <= MAX_PARTS) { "Composite exceeds 127 parts" }
        return List(count) { index ->
            val start = index * bodyMtu
            val end = start + minOf(bodyMtu, encodedPacket.size - start)
            Part(id, index, index == count - 1, encodedPacket.copyOfRange(start, end))
        }
    }

    // Budgets must come from established channel/firmware context. Templates must
    // reserve the largest metadata/IDs among the parts this body size will serve.
    fun bodyMtu(
        partTemplate: SomewearWire.Packet,
        parcelTemplate: SomewearWire.Parcel,
        channelTotalBytes: Int,
        firmwareOverheadBytes: Int,
    ): Int {
        require(partTemplate.type == 2 && partTemplate.data.isEmpty()) { "Empty part package template required" }
        require(parcelTemplate.packet == null) { "Parcel template must not contain a package" }
        require(channelTotalBytes in 1..SomewearWire.MAX_PACKET_BYTES &&
            firmwareOverheadBytes in 0 until channelTotalBytes) { "Established channel/firmware byte budget required" }
        val packageLimit = channelTotalBytes - firmwareOverheadBytes
        var low = 0
        var high = minOf(packageLimit, SomewearProtocol.MAX_PAYLOAD)
        while (low < high) {
            val candidate = low + (high - low + 1) / 2
            val packet = partTemplate.copy(data = encode(Part(65535, 126, true, ByteArray(candidate))))
            val fits = SomewearWire.encode(packet).size <= packageLimit &&
                SomewearWire.encode(parcelTemplate.copy(packet = packet)).size <= SomewearProtocol.MAX_PAYLOAD
            if (fits) low = candidate else high = candidate - 1
        }
        require(low > 0) { "Channel or BLE envelope leaves no composite body capacity" }
        return low
    }

    // One instance per authenticated sender/workspace and composite ID. No cross-sender merging.
    class Assembly(private val id: Int, private val maxBytes: Int) {
        private val parts = sortedMapOf<Int, Part>()
        private var lastIndex: Int? = null
        private var size = 0
        private var failed = false
        private var completed = false

        init {
            require(id in 0..65535 && maxBytes > 0) { "Invalid composite assembly bounds" }
        }

        fun add(data: ByteArray): ByteArray? {
            check(!failed) { "Assembly requires clearing after invalid part" }
            check(!completed) { "Completed assembly must be cleared before reuse" }
            try {
                val part = decode(data)
                require(part.index < MAX_PARTS) { "Composite exceeds local 127-part assembly limit" }
                require(part.id == id) { "Composite ID mismatch" }
                val previous = parts[part.index]
                if (previous != null) {
                    require(previous.last == part.last && previous.body.contentEquals(part.body)) {
                        "Conflicting duplicate composite part"
                    }
                } else {
                    val last = lastIndex
                    require(last == null || part.index <= last) { "Part follows final composite index" }
                    if (part.last) {
                        require(last == null || last == part.index) { "Conflicting final composite index" }
                        require(parts.keys.none { it > part.index }) { "Final index precedes received part" }
                        lastIndex = part.index
                    }
                    require(part.body.size <= maxBytes - size) { "Composite exceeds memory bound" }
                    parts[part.index] = part
                    size += part.body.size
                }
                val last = lastIndex ?: return null
                if (parts.size != last + 1 || (0..last).any { it !in parts }) return null
                val complete = ByteArrayOutputStream(size).apply {
                    parts.values.forEach { write(it.body) }
                }.toByteArray()
                clear()
                completed = true
                return complete
            } catch (error: IllegalArgumentException) {
                clear()
                failed = true
                throw error
            }
        }

        fun clear() {
            parts.values.forEach { it.body.fill(0) }
            parts.clear()
            lastIndex = null
            size = 0
            failed = false
            completed = false
        }
    }
}
