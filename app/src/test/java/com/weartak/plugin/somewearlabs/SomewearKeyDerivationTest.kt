package com.weartak.plugin.somewearlabs

import org.junit.Assert.*
import org.junit.Test

class SomewearKeyDerivationTest {
    private fun hex(text: String) = text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun rfc5869CaseOneMatchesIndependentKnownAnswer() {
        val output = SomewearKeyDerivation.hkdf(
            ByteArray(22) { 0x0b },
            hex("000102030405060708090a0b0c"),
            hex("f0f1f2f3f4f5f6f7f8f9"),
            42,
        )
        assertArrayEquals(
            hex("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865"),
            output,
        )
    }

    @Test fun rfc5869CaseThreeVerifiesDefaultSaltAndInfo() {
        val input = ByteArray(22) { 0x0b }
        val expected = hex("8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8")
        assertArrayEquals(expected, SomewearKeyDerivation.hkdf(input, length = 42))
        assertArrayEquals(expected, SomewearKeyDerivation.hkdf(input, byteArrayOf(), byteArrayOf(), 42))
    }

    @Test fun registrationStampIsInfoNotSaltAndInputsRemainUntouched() {
        val base = ByteArray(32) { it.toByte() }
        val stamp = ByteArray(16) { (it + 1).toByte() }
        val originalBase = base.copyOf()
        val originalStamp = stamp.copyOf()
        val key = SomewearKeyDerivation.legacyRegistrationKey(base, stamp)
        assertArrayEquals(SomewearKeyDerivation.hkdf(base, info = stamp, length = 32), key)
        assertFalse(SomewearKeyDerivation.hkdf(base, salt = stamp, length = 32).contentEquals(key))
        assertArrayEquals(originalBase, base)
        assertArrayEquals(originalStamp, stamp)
    }

    @Test fun exactMaximumLengthAndInvalidInputs() {
        assertEquals(8160, SomewearKeyDerivation.hkdf(byteArrayOf(1), length = 8160).size)
        listOf(0, -1, 8161, Int.MAX_VALUE).forEach { length ->
            assertThrows(IllegalArgumentException::class.java) {
                SomewearKeyDerivation.hkdf(byteArrayOf(1), length = length)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            SomewearKeyDerivation.hkdf(byteArrayOf(), length = 32)
        }
    }
}
