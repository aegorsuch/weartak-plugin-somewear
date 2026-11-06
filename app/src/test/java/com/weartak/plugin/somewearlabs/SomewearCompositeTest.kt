package com.weartak.plugin.somewearlabs

import org.junit.Assert.*
import org.junit.Test

class SomewearCompositeTest {
    private fun part(id: Int, index: Int, last: Boolean, vararg body: Byte) =
        SomewearComposite.encode(SomewearComposite.Part(id, index, last, body))

    @Test fun goldenHeaderUsesBigEndianIdAndHighBitFinalFlag() {
        val bytes = byteArrayOf(0x12, 0x34, 0x82.toByte(), 8, 17)
        val decoded = SomewearComposite.decode(bytes)
        assertEquals(0x1234, decoded.id)
        assertEquals(2, decoded.index)
        assertTrue(decoded.last)
        assertArrayEquals(byteArrayOf(8, 17), decoded.body)
        assertArrayEquals(bytes, SomewearComposite.encode(decoded))
    }

    @Test fun finalPartArrivingFirstDoesNotCompleteWithGaps() {
        val assembly = SomewearComposite.Assembly(7, 10)
        assertNull(assembly.add(part(7, 2, true, 3)))
        assertNull(assembly.add(part(7, 0, false, 1)))
        assertArrayEquals(byteArrayOf(1, 2, 3), assembly.add(part(7, 1, false, 2)))
    }

    @Test fun splitAndReassembleEncodedPackageAtEveryMtu() {
        val bytes = SomewearWire.encode(SomewearWire.Packet(type = 17, data = ByteArray(120) { it.toByte() }))
        for (mtu in 1..bytes.size) {
            val parts = SomewearComposite.split(bytes, 65535, mtu)
            val assembly = SomewearComposite.Assembly(65535, bytes.size)
            var complete: ByteArray? = null
            parts.reversed().forEach { complete = assembly.add(SomewearComposite.encode(it)) }
            assertArrayEquals(bytes, complete)
        }
    }

    @Test fun identicalDuplicateDoesNotIncreaseSizeOrCompleteEarly() {
        val assembly = SomewearComposite.Assembly(1, 2)
        assertNull(assembly.add(part(1, 0, false, 1)))
        assertNull(assembly.add(part(1, 0, false, 1)))
        assertArrayEquals(byteArrayOf(1, 2), assembly.add(part(1, 1, true, 2)))
    }

    @Test fun conflictingDuplicateFailsClosedAndClearAllowsReuse() {
        val assembly = SomewearComposite.Assembly(1, 2)
        assembly.add(part(1, 0, false, 1))
        assertThrows(IllegalArgumentException::class.java) { assembly.add(part(1, 0, false, 2)) }
        assertThrows(IllegalStateException::class.java) { assembly.add(part(1, 0, true, 1)) }
        assembly.clear()
        assertArrayEquals(byteArrayOf(1), assembly.add(part(1, 0, true, 1)))
    }

    @Test fun differentCompositeIdCannotBeMerged() {
        val assembly = SomewearComposite.Assembly(1, 10)
        assertThrows(IllegalArgumentException::class.java) { assembly.add(part(2, 0, true, 1)) }
    }

    @Test fun inconsistentFinalIndicesAreRejectedInEitherArrivalOrder() {
        val first = SomewearComposite.Assembly(1, 10)
        first.add(part(1, 2, true, 3))
        assertThrows(IllegalArgumentException::class.java) { first.add(part(1, 1, true, 2)) }
        val second = SomewearComposite.Assembly(1, 10)
        second.add(part(1, 2, false, 3))
        assertThrows(IllegalArgumentException::class.java) { second.add(part(1, 1, true, 2)) }
    }

    @Test fun memoryAndPartCountLimitsAreExact() {
        val assembly = SomewearComposite.Assembly(1, 2)
        assembly.add(part(1, 0, false, 1, 2))
        assertThrows(IllegalArgumentException::class.java) { assembly.add(part(1, 1, true, 3)) }
        assertEquals(127, SomewearComposite.split(ByteArray(127), 1, 1).size)
        assertThrows(IllegalArgumentException::class.java) { SomewearComposite.split(ByteArray(128), 1, 1) }
    }

    @Test fun clearDropsPartialDataAndMissingFinalFlagNeverCompletes() {
        val assembly = SomewearComposite.Assembly(1, 2)
        assertNull(assembly.add(part(1, 0, false, 1)))
        assembly.clear()
        assertNull(assembly.add(part(1, 1, true, 2)))
    }

    @Test fun invalidHeadersAndSplitInputsAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { SomewearComposite.decode(byteArrayOf(1, 2)) }
        assertEquals(127, SomewearComposite.decode(byteArrayOf(1, 2, 127)).index)
        assertThrows(IllegalArgumentException::class.java) {
            SomewearComposite.Assembly(258, 10).add(byteArrayOf(1, 2, 127))
        }
        assertThrows(IllegalArgumentException::class.java) { SomewearComposite.split(byteArrayOf(), 1, 10) }
        assertThrows(IllegalArgumentException::class.java) { SomewearComposite.split(byteArrayOf(1), 1, 0) }
        assertThrows(IllegalArgumentException::class.java) { SomewearComposite.split(byteArrayOf(1), 65536, 1) }
    }

    @Test fun completeAssemblyCannotEmitDuplicateDeliveryAndExplicitClearAllowsReuse() {
        val assembly = SomewearComposite.Assembly(1, 2)
        val bytes = part(1, 0, true, 1, 2)
        val output = assembly.add(bytes)
        assertArrayEquals(byteArrayOf(1, 2), output)
        assertThrows(IllegalStateException::class.java) { assembly.add(bytes) }
        assembly.clear()
        assertArrayEquals(byteArrayOf(1, 2), assembly.add(bytes))
        assertArrayEquals(byteArrayOf(1, 2), output)
    }

    @Test fun exactEnvelopeBudgetIncludesUint64AndVarintBoundaries() {
        for (total in listOf(64, 127, 128, 255, 340, 500, 1000)) {
            val template = SomewearWire.Packet(type = 2, encrypted = true,
                id = ULong.MAX_VALUE, sourceUserId = ULong.MAX_VALUE, targetUserId = ULong.MAX_VALUE)
            val parcel = SomewearWire.Parcel(id = 0xffffffffL, flags = 19, requestedChannels = 2)
            val overhead = 8
            if (total < 80) continue
            val mtu = SomewearComposite.bodyMtu(template, parcel, total, overhead)
            fun packet(size: Int) = template.copy(data = SomewearComposite.encode(
                SomewearComposite.Part(65535, 126, true, ByteArray(size))))
            assertTrue(SomewearWire.encode(packet(mtu)).size + overhead <= total)
            assertTrue(SomewearWire.encode(parcel.copy(packet = packet(mtu))).size <= 500)
            assertTrue(SomewearWire.encode(packet(mtu + 1)).size + overhead > total ||
                SomewearWire.encode(parcel.copy(packet = packet(mtu + 1))).size > 500)
        }
    }

    @Test fun emptyOrGuessedBudgetsCannotSilentlyProduceBodyCapacity() {
        val part = SomewearWire.Packet(type = 2)
        val parcel = SomewearWire.Parcel()
        assertThrows(IllegalArgumentException::class.java) { SomewearComposite.bodyMtu(part, parcel, 0, 0) }
        assertThrows(IllegalArgumentException::class.java) { SomewearComposite.bodyMtu(part, parcel, 1, 0) }
        assertThrows(IllegalArgumentException::class.java) { SomewearComposite.bodyMtu(part, parcel, 100, -1) }
        assertThrows(IllegalArgumentException::class.java) { SomewearComposite.bodyMtu(part, parcel, 100, 100) }
        assertThrows(IllegalArgumentException::class.java) {
            SomewearComposite.bodyMtu(part.copy(type = 17), parcel, 100, 0)
        }
    }

    @Test fun reconstructedStaticReservationIsNotUniversalCapacityForFullUint64Ids() {
        // CompositePackager.computePackageReservedBytes uses 42 FF bytes and Int.MAX_VALUE metadata.
        val synthetic = SomewearWire.Packet(data = ByteArray(42) { -1 }, encrypted = true,
            sourceUserId = 2147483647u, targetUserId = 2147483647u, id = 2147483647u,
            workspaceId = 2147483647u, targetIdentityId = 2147483647u,
            sentByBackhaul = true, timestamp = 2147483647, imei = 2147483647u)
        assertEquals(89, SomewearWire.encode(synthetic).size)
        assertEquals(57, SomewearWire.encode(synthetic).size - 32)
        assertEquals(283, 340 - (SomewearWire.encode(synthetic).size - 32))
        assertTrue(SomewearWire.encode(synthetic.copy(id = ULong.MAX_VALUE)).size > 89)
    }
}
