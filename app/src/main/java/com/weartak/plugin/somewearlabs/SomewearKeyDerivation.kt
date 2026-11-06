package com.weartak.plugin.somewearlabs

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal object SomewearKeyDerivation {
    // WorkspaceMeshKeySourceImpl uses base as IKM, stamp as info, default salt, 32-byte output.
    // This primitive does not establish provisioning rights or verify packet encryption.
    fun legacyRegistrationKey(base: ByteArray, stamp: ByteArray): ByteArray =
        hkdf(base, info = stamp, length = 32)

    fun hkdf(
        input: ByteArray,
        salt: ByteArray? = null,
        info: ByteArray? = null,
        length: Int,
    ): ByteArray {
        require(input.isNotEmpty()) { "HKDF input key material is empty" }
        require(length in 1..8160) { "HKDF output length outside 1..8160" }
        val effectiveSalt = if (salt == null || salt.isEmpty()) ByteArray(32) else salt.copyOf()
        val pseudorandomKey = try {
            hmac(effectiveSalt, input)
        } finally {
            effectiveSalt.fill(0)
        }
        val output = ByteArray(length)
        var previous = byteArrayOf()
        try {
            val context = info ?: byteArrayOf()
            var position = 0
            var counter = 1
            while (position < length) {
                val blockInput = previous + context + byteArrayOf(counter.toByte())
                val block = try {
                    hmac(pseudorandomKey, blockInput)
                } finally {
                    blockInput.fill(0)
                }
                previous.fill(0)
                previous = block
                val count = minOf(32, length - position)
                block.copyInto(output, position, 0, count)
                position += count
                counter++
            }
            return output
        } catch (error: java.security.GeneralSecurityException) {
            output.fill(0)
            throw error
        } finally {
            pseudorandomKey.fill(0)
            previous.fill(0)
        }
    }

    private fun hmac(key: ByteArray, input: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(key, "HmacSHA256"))
        }.doFinal(input)
}
