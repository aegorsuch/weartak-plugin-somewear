package com.weartak.plugin.somewearlabs

import org.junit.Assert.*
import org.junit.Test

class SomewearParcelReceiptTest {
    @Test fun writeAcknowledgementNeverImpliesChannelDelivery() {
        val receipt = SomewearParcelReceipt(1, 2)
        assertNull(receipt.writeAccepted)
        receipt.onWriteCompleted(true)
        assertEquals(true, receipt.writeAccepted)
        assertFalse(receipt.deliveryReported)
        assertFalse(receipt.terminal)
        receipt.onReport(SomewearWire.Parcel(id = 1, channel = 2, status = 5))
        assertFalse(receipt.deliveryReported)
        receipt.onReport(SomewearWire.Parcel(id = 1, channel = 2, status = 3))
        assertTrue(receipt.deliveryReported)
        assertTrue(receipt.terminal)
    }

    @Test fun reportBeforeWriteCallbackIsNotOverwritten() {
        val receipt = SomewearParcelReceipt(1, 1)
        receipt.onReport(SomewearWire.Parcel(id = 1, channel = 1, status = 3))
        receipt.onWriteCompleted(true)
        assertTrue(receipt.deliveryReported)
        assertEquals(3, receipt.reportedStatus)
    }

    @Test fun unrelatedParcelAndChannelCannotReportSuccess() {
        val receipt = SomewearParcelReceipt(1, 2)
        assertThrows(IllegalArgumentException::class.java) {
            receipt.onReport(SomewearWire.Parcel(id = 2, channel = 2, status = 3))
        }
        assertThrows(IllegalArgumentException::class.java) {
            receipt.onReport(SomewearWire.Parcel(id = 1, channel = 1, status = 3))
        }
        assertNull(receipt.reportedStatus)
        assertFalse(receipt.deliveryReported)
    }

    @Test fun errorThenRetryDoesNotGetFrozenByNumericStatusOrdering() {
        val receipt = SomewearParcelReceipt(1, 1)
        receipt.onReport(SomewearWire.Parcel(id = 1, channel = 1, status = 4, errorCode = 2))
        assertTrue(receipt.terminal)
        assertFalse(receipt.deliveryReported)
        receipt.onReport(SomewearWire.Parcel(id = 1, channel = 1, status = 2))
        assertFalse(receipt.terminal)
        receipt.onReport(SomewearWire.Parcel(id = 1, channel = 1, status = 3))
        assertTrue(receipt.deliveryReported)
    }

    @Test fun unknownAndContradictoryReportsDoNotInventSuccess() {
        val receipt = SomewearParcelReceipt(1, 6)
        receipt.onWriteCompleted(false)
        assertFalse(receipt.deliveryReported)
        receipt.onReport(SomewearWire.Parcel(id = 1, channel = 6, status = 3, errorCode = 1))
        assertFalse(receipt.deliveryReported)
        assertThrows(IllegalArgumentException::class.java) {
            receipt.onReport(SomewearWire.Parcel(id = 1, channel = 6, status = 99))
        }
        assertThrows(IllegalArgumentException::class.java) {
            receipt.onReport(SomewearWire.Parcel(id = 1, channel = 6, errorCode = 99))
        }
        assertEquals(1, receipt.reportedError)
    }

    @Test fun uint32CorrelationIsNotSignedOrPackageIdCorrelation() {
        val receipt = SomewearParcelReceipt(0xffffffffL, 2)
        receipt.onReport(SomewearWire.Parcel(
            id = 0xffffffffL, channel = 2, status = 3,
            packet = SomewearWire.Packet(id = 7u),
        ))
        assertTrue(receipt.deliveryReported)
        assertThrows(IllegalArgumentException::class.java) { SomewearParcelReceipt(-1, 2) }
        assertThrows(IllegalArgumentException::class.java) { SomewearParcelReceipt(1, 0) }
    }
}
