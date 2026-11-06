package com.weartak.plugin.somewearlabs

import com.github.luben.zstd.ZstdInputStreamNoFinalizer
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

internal object SomewearCotCompression {
    const val MAX_BYTES = 65536

    fun decompress(bytes: ByteArray): ByteArray {
        require(bytes.size in 6..MAX_BYTES) { "Invalid compressed CoT size" }
        singleFrame(bytes)
        try {
            ZstdInputStreamNoFinalizer(ByteArrayInputStream(bytes)).use { stream ->
                stream.setLongMax(18)
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                try {
                    while (true) {
                        val count = stream.read(buffer, 0, minOf(buffer.size, MAX_BYTES - output.size() + 1))
                        if (count == -1) return output.toByteArray()
                        require(count > 0) { "CoT decompressor made no progress" }
                        require(count <= MAX_BYTES - output.size()) { "Decompressed CoT exceeds local bound" }
                        output.write(buffer, 0, count)
                    }
                } finally {
                    buffer.fill(0)
                }
            }
        } catch (error: IOException) {
            throw IllegalArgumentException("Invalid or unsupported Zstd CoT frame", error)
        }
    }

    // Exactly one standard frame, no external dictionary, skippable frame or trailing data.
    private fun singleFrame(bytes: ByteArray) {
        var position = 0
        fun read(count: Int): Long {
            require(count <= bytes.size - position) { "Truncated Zstd CoT frame" }
            var result = 0L
            repeat(count) { result = result or ((bytes[position++].toLong() and 255) shl (it * 8)) }
            return result
        }
        require(read(4) == 0xfd2fb528L) { "Standard Zstd CoT frame required" }
        val descriptor = read(1).toInt()
        require(descriptor and 24 == 0) { "Reserved Zstd frame flags" }
        val singleSegment = descriptor and 32 != 0
        if (!singleSegment) {
            val window = read(1).toInt()
            val base = 1L shl (10 + (window shr 3))
            require(base + (base shr 3) * (window and 7) <= 262144) { "Zstd window exceeds local bound" }
        }
        val dictionaryBytes = when (descriptor and 3) { 0 -> 0; 1 -> 1; 2 -> 2; else -> 4 }
        require(read(dictionaryBytes) == 0L) { "External Zstd dictionary unsupported" }
        val sizeBytes = when (descriptor shr 6) { 0 -> if (singleSegment) 1 else 0; 1 -> 2; 2 -> 4; else -> 8 }
        val encodedSize = read(sizeBytes)
        val contentSize = if (sizeBytes == 2) encodedSize + 256 else encodedSize
        require(sizeBytes == 0 || contentSize in 0..MAX_BYTES.toLong()) { "Zstd content size exceeds local bound" }
        var last: Boolean
        do {
            val header = read(3).toInt()
            last = header and 1 != 0
            val kind = (header shr 1) and 3
            val size = header ushr 3
            require(kind != 3 && size <= 131072) { "Invalid Zstd block" }
            val stored = if (kind == 1) 1 else size
            require(stored <= bytes.size - position) { "Truncated Zstd block" }
            position += stored
        } while (!last)
        if (descriptor and 4 != 0) read(4)
        require(position == bytes.size) { "Multiple or trailing Zstd frames unsupported" }
    }
}
