package com.weartak.plugin.somewearlabs

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.UUID

object SomewearProtocol {
    val SERVICE: UUID = UUID.fromString("569a1101-b87f-490c-92cb-11ba5ea5167c")
    // Names are from the radio's perspective, not the Android client's.
    val RADIO_TX: UUID = UUID.fromString("569a2000-b87f-490c-92cb-11ba5ea5167c")
    val RADIO_RX: UUID = UUID.fromString("569a2001-b87f-490c-92cb-11ba5ea5167c")
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    const val MAX_PAYLOAD = 500
    const val BATTERY = 5
    const val INFO = 6
    const val START = 20

    fun startRequest(): ByteArray = byteArrayOf(START.toByte(), 0, 0)

    data class Frame(val command: Int, val payload: ByteArray)
    data class Telemetry(val firmware: String? = null, val batteryPercent: Int? = null)

    class Decoder {
        private val header = ByteArray(3)
        private var headerSize = 0
        private var payload = ByteArray(0)
        private var payloadSize = 0
        private var failed = false

        fun reset() {
            headerSize = 0
            payload.fill(0)
            payload = ByteArray(0)
            payloadSize = 0
            failed = false
        }

        fun feed(bytes: ByteArray, accept: (Frame) -> Unit) {
            check(!failed) { "Decoder requires reset after invalid frame" }
            for (byte in bytes) {
                if (headerSize < 3) {
                    header[headerSize++] = byte
                    if (headerSize != 3) continue
                    val size = ((header[1].toInt() and 255) shl 8) or (header[2].toInt() and 255)
                    if (size > MAX_PAYLOAD) {
                        failed = true
                        throw IllegalArgumentException("Somewear frame length exceeds 500 bytes")
                    }
                    payload = ByteArray(size)
                    payloadSize = 0
                    if (size != 0) continue
                } else {
                    payload[payloadSize++] = byte
                    if (payloadSize != payload.size) continue
                }
                val frame = Frame(header[0].toInt() and 255, payload)
                headerSize = 0
                payload = ByteArray(0)
                payloadSize = 0
                accept(frame)
            }
        }
    }

    fun telemetry(frame: Frame): Telemetry? {
        if (frame.command != BATTERY && frame.command != INFO) return null
        val reader = ProtoReader(frame.payload)
        var firmware: String? = null
        var battery = 0
        while (reader.hasNext()) {
            val tag = reader.varint()
            val number = tag ushr 3
            val wire = (tag and 7).toInt()
            require(number in 1..536870911) { "Invalid protobuf field number" }
            when {
                frame.command == INFO && number == 1L -> {
                    require(wire == 2) { "Invalid firmware encoding" }
                    firmware = reader.text()
                }
                number == (if (frame.command == BATTERY) 1L else 5L) -> {
                    require(wire == 0) { "Invalid battery encoding" }
                    val value = reader.varint()
                    require(value in 0..100) { "Battery percentage outside 0..100" }
                    battery = value.toInt()
                }
                else -> reader.skip(wire)
            }
        }
        return Telemetry(firmware, battery)
    }

    internal class ProtoReader(private val bytes: ByteArray) {
        private var position = 0
        fun hasNext() = position < bytes.size

        fun varint(): Long {
            var result = 0L
            for (shift in 0..63 step 7) {
                require(hasNext()) { "Truncated protobuf varint" }
                val value = bytes[position++].toInt() and 255
                require(shift != 63 || value <= 1) { "Overflowing protobuf varint" }
                result = result or ((value and 127).toLong() shl shift)
                if (value and 128 == 0) return result
            }
            throw IllegalArgumentException("Overflowing protobuf varint")
        }

        private fun length(): Int {
            val length = varint()
            require(length >= 0 && length <= bytes.size - position) { "Truncated protobuf field" }
            return length.toInt()
        }

        fun field(): Pair<Int, Int> {
            val tag = varint()
            val number = tag ushr 3
            require(number in 1..536870911) { "Invalid protobuf field number" }
            return number.toInt() to (tag and 7).toInt()
        }

        fun uint32(): Long {
            val value = varint()
            require(value in 0..0xffffffffL) { "Overflowing protobuf uint32" }
            return value
        }

        fun fixed32(): Long {
            require(bytes.size - position >= 4) { "Truncated protobuf fixed32" }
            var result = 0L
            repeat(4) { shift ->
                result = result or ((bytes[position++].toLong() and 255) shl (shift * 8))
            }
            return result
        }

        fun fixed64(): Long {
            require(bytes.size - position >= 8) { "Truncated protobuf fixed64" }
            var result = 0L
            repeat(8) { shift ->
                result = result or ((bytes[position++].toLong() and 255) shl (shift * 8))
            }
            return result
        }

        fun data(): ByteArray {
            val size = length()
            return bytes.copyOfRange(position, position + size).also { position += size }
        }

        fun text(label: String = "Firmware", maxBytes: Int = 128, allowLineBreaks: Boolean = false): String {
            val length = length()
            require(length <= maxBytes) { "$label text exceeds $maxBytes bytes" }
            val text = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes, position, length)).toString()
            position += length
            require(text.none { it.isISOControl() && !(allowLineBreaks && it in "\t\r\n") }) {
                "$label text contains control characters"
            }
            return text
        }

        fun skip(wire: Int) {
            val count = when (wire) {
                0 -> { varint(); return }
                1 -> 8
                2 -> length()
                5 -> 4
                else -> throw IllegalArgumentException("Unsupported protobuf wire type")
            }
            require(count <= bytes.size - position) { "Truncated protobuf field" }
            position += count
        }
    }
}
