package com.weartak.plugin.somewearlabs

import java.io.ByteArrayOutputStream

// Offline wire primitives. Encoding is not permission to register or transmit.
internal object SomewearWire {
    const val PARCEL = 0
    const val REGISTRATION = 14
    const val MAX_PACKET_BYTES = 65536 // Local decode bound, not a negotiated channel MTU.

    data class Packet(
        val type: Int = 0,
        val data: ByteArray = byteArrayOf(),
        val encrypted: Boolean = false,
        val sourceUserId: ULong = 0u,
        val targetUserId: ULong = 0u,
        val id: ULong = 0u,
        val workspaceId: ULong = 0u,
        val targetIdentityId: ULong = 0u,
        val sentByBackhaul: Boolean = false,
        val timestamp: Long = 0,
        val imei: ULong = 0u,
        val datagramSequence: ULong = 0u,
    )

    data class TakMessage(
        val callsign: String = "",
        val content: String = "",
        val timestamp: ULong = 0u,
        val workspaceId: ULong = 0u,
    )

    data class TrafficKeyReport(
        val status: Int = 0,
        val stampCreatedTime: Long = 0,
        val stampCreatedBy: ULong = 0u,
        val baseKeyCreatedTime: Long = 0,
        val appliedTime: Long = 0,
        val workspaceId: ULong = 0u,
    )

    data class SystemKeyReport(
        val status: Int = 0,
        val createdTime: Long = 0,
        val appliedTime: Long = 0,
    )

    class WorkspaceKeys(
        val systemKey: ByteArray,
        val systemCreatedTime: Long,
        val baseKey: ByteArray,
        val baseCreatedTime: Long,
        val stamp: ByteArray,
        val stampCreatedTime: Long,
        val stampCreatedBy: ULong,
    ) {
        override fun toString() = "WorkspaceKeys(redacted)"
    }

    fun systemKeyCommand(keys: WorkspaceKeys): ByteArray {
        val material = Writer().apply {
            data(1, keys.systemKey)
            fixed32(2, keys.systemCreatedTime)
        }.bytes()
        return keyCommand(59, material)
    }

    fun trafficKeyCommand(keys: WorkspaceKeys): ByteArray {
        val material = Writer().apply {
            data(1, keys.stamp)
            fixed32(2, keys.stampCreatedTime)
            uint(3, keys.stampCreatedBy)
            data(4, keys.baseKey)
            fixed32(5, keys.baseCreatedTime)
        }.bytes()
        return keyCommand(58, material)
    }

    private fun keyCommand(command: Int, material: ByteArray): ByteArray {
        try {
            val envelope = Writer().apply { data(1, material) }.bytes()
            try { return frame(command, envelope) } finally { envelope.fill(0) }
        } finally { material.fill(0) }
    }

    fun decodeTrafficKeyReport(packet: Packet): TrafficKeyReport {
        require(packet.type == 57) { "Package is not a traffic key report" }
        require(packet.data.size <= MAX_PACKET_BYTES) { "Traffic key report exceeds local decode bound" }
        val r = SomewearProtocol.ProtoReader(packet.data)
        var result = TrafficKeyReport()
        while (r.hasNext()) {
            val (number, wire) = r.field()
            if (number in 1..6) {
                require(wire == if (number in setOf(2, 4, 5)) 5 else 0) {
                    "Invalid traffic key report field encoding"
                }
                result = when (number) {
                    1 -> result.copy(status = enum(r))
                    2 -> result.copy(stampCreatedTime = r.fixed32())
                    3 -> result.copy(stampCreatedBy = r.varint().toULong())
                    4 -> result.copy(baseKeyCreatedTime = r.fixed32())
                    5 -> result.copy(appliedTime = r.fixed32())
                    else -> result.copy(workspaceId = r.varint().toULong())
                }
            } else r.skip(wire)
        }
        return result
    }

    fun decodeSystemKeyReport(packet: Packet): SystemKeyReport {
        require(packet.type == 59) { "Package is not a system key report" }
        require(packet.data.size <= MAX_PACKET_BYTES) { "System key report exceeds local decode bound" }
        val r = SomewearProtocol.ProtoReader(packet.data)
        var result = SystemKeyReport()
        while (r.hasNext()) {
            val (number, wire) = r.field()
            if (number in 1..3) {
                require(wire == if (number == 1) 0 else 5) { "Invalid system key report field encoding" }
                result = when (number) {
                    1 -> result.copy(status = enum(r))
                    2 -> result.copy(createdTime = r.fixed32())
                    else -> result.copy(appliedTime = r.fixed32())
                }
            } else r.skip(wire)
        }
        return result
    }

    fun encode(message: TakMessage): ByteArray = Writer().apply {
        text(1, message.callsign)
        text(2, message.content, allowLineBreaks = true)
        uint(3, message.timestamp)
        uint(4, message.workspaceId)
    }.bytes()

    fun decodeTakMessage(packet: Packet): TakMessage {
        require(packet.type == 17) { "Package is not a TAK message" }
        require(packet.data.size <= MAX_PACKET_BYTES) { "TAK message exceeds local decode bound" }
        val r = SomewearProtocol.ProtoReader(packet.data)
        var result = TakMessage()
        while (r.hasNext()) {
            val (number, wire) = r.field()
            if (number in 1..4) {
                require(wire == if (number <= 2) 2 else 0) { "Invalid TAK message field encoding" }
                result = when (number) {
                    1 -> result.copy(callsign = r.text("Callsign", MAX_PACKET_BYTES))
                    2 -> result.copy(content = r.text("Message", MAX_PACKET_BYTES, allowLineBreaks = true))
                    3 -> result.copy(timestamp = r.varint().toULong())
                    else -> result.copy(workspaceId = r.varint().toULong())
                }
            } else r.skip(wire)
        }
        // HotspotParcelReceiver prefers valid outer workspace context over legacy inner context.
        return if (packet.workspaceId != 0uL) result.copy(workspaceId = packet.workspaceId) else result
    }

    // Preserve numeric enums: unknown future status/channel values are not successes.
    data class Parcel(
        val packet: Packet? = null,
        val id: Long = 0,
        val status: Int = 0,
        val timeout: Long = 0,
        val collapseKey: Long = 0,
        val priority: Long = 0,
        val sendQuality: Long = 0,
        val timestamp: Long = 0,
        val retry: Int = 0,
        val compositeId: Long = 0,
        val channel: Int = 0,
        val timestampMillis: Long = 0,
        val errorCode: Int = 0,
        val backhaulId: ULong = 0u,
        val flags: Long = 0,
        val requestedChannels: Long = 0,
    ) {
        // Device/channel report, not authenticated end-recipient or composite delivery.
        val delivered: Boolean get() = status == 3 && errorCode == 0
        val terminal: Boolean get() = status in setOf(3, 4, 6, 7)
    }

    data class Registration(
        val identityId: ULong,
        val userAccountId: ULong,
        val timestamp: Long,
        val timestampMillis: Long,
        val profile: ByteArray?,
        val clientId: ByteArray,
        val applicationType: Int,
        val applicationVersion: String,
        val legacyMeshKey: ByteArray,
        val clientPackageApiVersion: Long,
        val identityType: Int,
        val localId: Long,
        val legacyKeyName: String,
        val workspaceId: ULong,
        val keyMethodVersion: Long,
    ) {
        override fun toString(): String = "Registration(redacted)"
    }

    fun encode(registration: Registration): ByteArray = Writer().apply {
        uint(1, registration.identityId)
        uint(2, registration.userAccountId)
        fixed32(3, registration.timestamp)
        uint32(4, registration.timestampMillis)
        registration.profile?.let { data(5, it, includeEmpty = true) }
        data(6, registration.clientId)
        enum(7, registration.applicationType)
        text(8, registration.applicationVersion)
        data(9, registration.legacyMeshKey)
        uint32(10, registration.clientPackageApiVersion)
        enum(11, registration.identityType)
        uint32(12, registration.localId)
        text(13, registration.legacyKeyName)
        uint(14, registration.workspaceId)
        uint32(15, registration.keyMethodVersion)
    }.bytes()

    fun decodeRegistration(bytes: ByteArray): Registration {
        require(bytes.size <= SomewearProtocol.MAX_PAYLOAD) { "BLE registration exceeds 500 bytes" }
        val r = SomewearProtocol.ProtoReader(bytes)
        var result = Registration(0u, 0u, 0, 0, null, byteArrayOf(), 0, "",
            byteArrayOf(), 0, 0, 0, "", 0u, 0)
        while (r.hasNext()) {
            val (number, wire) = r.field()
            if (number in 1..15) {
                require(wire == when (number) { 3 -> 5; 5, 6, 8, 9, 13 -> 2; else -> 0 }) {
                    "Invalid registration field encoding"
                }
                result = when (number) {
                    1 -> result.copy(identityId = r.varint().toULong())
                    2 -> result.copy(userAccountId = r.varint().toULong())
                    3 -> result.copy(timestamp = r.fixed32())
                    4 -> result.copy(timestampMillis = r.uint32())
                    5 -> result.copy(profile = r.data())
                    6 -> result.copy(clientId = r.data())
                    7 -> result.copy(applicationType = enum(r))
                    8 -> result.copy(applicationVersion = r.text("Application version", 500))
                    9 -> result.copy(legacyMeshKey = r.data())
                    10 -> result.copy(clientPackageApiVersion = r.uint32())
                    11 -> result.copy(identityType = enum(r))
                    12 -> result.copy(localId = r.uint32())
                    13 -> result.copy(legacyKeyName = r.text("Legacy key name", 500))
                    14 -> result.copy(workspaceId = r.varint().toULong())
                    else -> result.copy(keyMethodVersion = r.uint32())
                }
            } else r.skip(wire)
        }
        return result
    }

    fun frame(command: Int, payload: ByteArray): ByteArray {
        require(command in 0..255) { "Invalid command byte" }
        require(payload.size <= SomewearProtocol.MAX_PAYLOAD) { "BLE payload exceeds 500 bytes" }
        return byteArrayOf(command.toByte(), (payload.size shr 8).toByte(), payload.size.toByte()) + payload
    }

    fun encode(packet: Packet): ByteArray = Writer().apply {
        require(packet.type >= 0) { "Negative package type" }
        uint(1, packet.type.toULong())
        data(2, packet.data)
        uint(3, if (packet.encrypted) 1u else 0u)
        uint(4, packet.sourceUserId)
        uint(5, packet.targetUserId)
        uint(6, packet.id)
        uint(7, packet.workspaceId)
        uint(8, packet.targetIdentityId)
        uint(9, if (packet.sentByBackhaul) 1u else 0u)
        fixed32(10, packet.timestamp)
        uint(11, packet.imei)
        uint(12, packet.datagramSequence)
    }.bytes()

    fun decodePacket(bytes: ByteArray): Packet {
        require(bytes.size <= MAX_PACKET_BYTES) { "Package exceeds local decode bound" }
        val r = SomewearProtocol.ProtoReader(bytes)
        var result = Packet()
        while (r.hasNext()) {
            val (number, wire) = r.field()
            if (number in 1..12) {
                require(wire == when (number) { 2 -> 2; 10 -> 5; else -> 0 }) {
                    "Invalid package field encoding"
                }
                result = when (number) {
                    1 -> result.copy(type = enum(r))
                    2 -> result.copy(data = r.data())
                    3 -> result.copy(encrypted = r.varint() != 0L)
                    4 -> result.copy(sourceUserId = r.varint().toULong())
                    5 -> result.copy(targetUserId = r.varint().toULong())
                    6 -> result.copy(id = r.varint().toULong())
                    7 -> result.copy(workspaceId = r.varint().toULong())
                    8 -> result.copy(targetIdentityId = r.varint().toULong())
                    9 -> result.copy(sentByBackhaul = r.varint() != 0L)
                    10 -> result.copy(timestamp = r.fixed32())
                    11 -> result.copy(imei = r.varint().toULong())
                    else -> result.copy(datagramSequence = r.varint().toULong())
                }
            } else r.skip(wire)
        }
        return result
    }

    fun encode(parcel: Parcel): ByteArray = Writer().apply {
        parcel.packet?.let { data(1, encode(it), includeEmpty = true) }
        uint32(2, parcel.id)
        enum(3, parcel.status)
        uint32(4, parcel.timeout)
        uint32(5, parcel.collapseKey)
        uint32(6, parcel.priority)
        uint32(7, parcel.sendQuality)
        uint32(8, parcel.timestamp)
        enum(9, parcel.retry)
        uint32(10, parcel.compositeId)
        enum(11, parcel.channel)
        uint32(12, parcel.timestampMillis)
        enum(13, parcel.errorCode)
        uint(14, parcel.backhaulId)
        uint32(15, parcel.flags)
        uint32(16, parcel.requestedChannels)
    }.bytes()

    fun decodeParcel(bytes: ByteArray): Parcel {
        require(bytes.size <= SomewearProtocol.MAX_PAYLOAD) { "BLE parcel exceeds 500 bytes" }
        val r = SomewearProtocol.ProtoReader(bytes)
        var result = Parcel()
        while (r.hasNext()) {
            val (number, wire) = r.field()
            if (number in 1..16) {
                require(wire == if (number == 1) 2 else 0) { "Invalid parcel field encoding" }
                result = when (number) {
                    1 -> result.copy(packet = decodePacket(r.data()))
                    2 -> result.copy(id = r.uint32())
                    3 -> result.copy(status = enum(r))
                    4 -> result.copy(timeout = r.uint32())
                    5 -> result.copy(collapseKey = r.uint32())
                    6 -> result.copy(priority = r.uint32())
                    7 -> result.copy(sendQuality = r.uint32())
                    8 -> result.copy(timestamp = r.uint32())
                    9 -> result.copy(retry = enum(r))
                    10 -> result.copy(compositeId = r.uint32())
                    11 -> result.copy(channel = enum(r))
                    12 -> result.copy(timestampMillis = r.uint32())
                    13 -> result.copy(errorCode = enum(r))
                    14 -> result.copy(backhaulId = r.varint().toULong())
                    15 -> result.copy(flags = r.uint32())
                    else -> result.copy(requestedChannels = r.uint32())
                }
            } else r.skip(wire)
        }
        return result
    }

    private fun enum(reader: SomewearProtocol.ProtoReader): Int {
        val value = reader.varint()
        require(value in 0..Int.MAX_VALUE.toLong()) { "Invalid nonnegative protocol enum" }
        return value.toInt()
    }

    internal class Writer {
        private val output = ByteArrayOutputStream()
        private fun varint(value: ULong) {
            var remaining = value
            while (remaining >= 128u) {
                output.write((remaining and 127u).toInt() or 128)
                remaining = remaining shr 7
            }
            output.write(remaining.toInt())
        }
        fun uint(field: Int, value: ULong) {
            if (value == 0uL) return
            varint((field * 8).toULong())
            varint(value)
        }
        fun uint32(field: Int, value: Long) {
            require(value in 0..0xffffffffL) { "Value outside uint32 range" }
            uint(field, value.toULong())
        }
        fun enum(field: Int, value: Int) {
            require(value >= 0) { "Negative protocol enum" }
            uint(field, value.toULong())
        }
        fun fixed32(field: Int, value: Long) {
            require(value in 0..0xffffffffL) { "Value outside fixed32 range" }
            if (value == 0L) return
            varint((field * 8 + 5).toULong())
            repeat(4) { output.write((value shr (it * 8)).toInt() and 255) }
        }
        fun data(field: Int, bytes: ByteArray, includeEmpty: Boolean = false) {
            if (bytes.isEmpty() && !includeEmpty) return
            varint((field * 8 + 2).toULong())
            varint(bytes.size.toULong())
            output.write(bytes)
        }
        fun text(field: Int, value: String, allowLineBreaks: Boolean = false) {
            require(value.none { it.isISOControl() && !(allowLineBreaks && it in "\t\r\n") }) {
                "Protocol text contains control characters"
            }
            val bytes = Charsets.UTF_8.newEncoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .encode(java.nio.CharBuffer.wrap(value))
            val encoded = ByteArray(bytes.remaining())
            bytes.get(encoded)
            data(field, encoded)
        }
        fun bytes(): ByteArray = output.toByteArray()
    }
}
