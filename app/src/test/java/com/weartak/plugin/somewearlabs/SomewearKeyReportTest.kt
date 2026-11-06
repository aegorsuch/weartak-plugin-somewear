package com.weartak.plugin.somewearlabs

import org.junit.Assert.*
import org.junit.Test

class SomewearKeyReportTest {
    @Test fun trafficReportGoldenFieldsUseFixed32LittleEndian() {
        val report = SomewearWire.decodeTrafficKeyReport(SomewearWire.Packet(
            type = 57,
            data = bytes(
                0x08, 1, 0x15, 4, 3, 2, 1, 0x18, 9,
                0x25, 8, 7, 6, 5, 0x2d, 12, 11, 10, 9, 0x30, 7,
            ),
            workspaceId = 99u,
        ))
        assertEquals(SomewearWire.TrafficKeyReport(
            status = 1, stampCreatedTime = 0x01020304,
            stampCreatedBy = 9u, baseKeyCreatedTime = 0x05060708,
            appliedTime = 0x090a0b0c, workspaceId = 7u,
        ), report)
    }

    @Test fun systemReportGoldenFieldsAndFutureStatuses() {
        val report = SomewearWire.decodeSystemKeyReport(SomewearWire.Packet(
            type = 59, data = bytes(0x08, 7, 0x15, 4, 3, 2, 1, 0x1d, 8, 7, 6, 5),
        ))
        assertEquals(SomewearWire.SystemKeyReport(7, 0x01020304, 0x05060708), report)
        assertEquals(99, SomewearWire.decodeSystemKeyReport(
            SomewearWire.Packet(type = 59, data = bytes(0x08, 99)),
        ).status)
    }

    @Test fun emptyReportNeverBecomesSuccessfulKeyApplication() {
        assertEquals(0, SomewearWire.decodeTrafficKeyReport(SomewearWire.Packet(type = 57)).status)
        assertEquals(0, SomewearWire.decodeSystemKeyReport(SomewearWire.Packet(type = 59)).status)
    }

    @Test fun wrongPackageAndMalformedWireAreRejected() {
        for (type in listOf(12, 58, 60)) {
            assertThrows(IllegalArgumentException::class.java) {
                SomewearWire.decodeTrafficKeyReport(SomewearWire.Packet(type = type))
            }
            assertThrows(IllegalArgumentException::class.java) {
                SomewearWire.decodeSystemKeyReport(SomewearWire.Packet(type = type))
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            SomewearWire.decodeTrafficKeyReport(SomewearWire.Packet(type = 57, data = bytes(0x10, 1)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            SomewearWire.decodeSystemKeyReport(SomewearWire.Packet(type = 59, data = bytes(0x15, 1)))
        }
    }

    @Test fun unknownFieldsSkippedAndFullUnsignedMetadataPreserved() {
        val report = SomewearWire.decodeTrafficKeyReport(SomewearWire.Packet(
            type = 57,
            data = bytes(
                0x08, 10, 0x18,
                255, 255, 255, 255, 255, 255, 255, 255, 255, 1,
                0x15, 255, 255, 255, 255, 0x7a, 2, 1, 2,
            ),
        ))
        assertEquals(10, report.status)
        assertEquals(ULong.MAX_VALUE, report.stampCreatedBy)
        assertEquals(0xffffffffL, report.stampCreatedTime)
    }

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
}
