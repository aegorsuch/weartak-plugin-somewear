package com.weartak.plugin.somewearlabs

import java.nio.charset.CharacterCodingException
import org.junit.Assert.*
import org.junit.Test

class SomewearApiTicketTest {
    private fun flow() = SomewearTicketFlow("fixture", setOf("auth.example.test"))
    private fun issued(url: String = "https://auth.example.test/approve") = SomewearWire.Writer().apply {
        text(1, "fixture-ticket")
        data(2, byteArrayOf(8, 100))
        text(3, url)
    }.bytes()
    private fun checked(status: Int, name: String = "", key: ByteArray = byteArrayOf()) =
        SomewearWire.Writer().apply { enum(1, status); text(2, name); data(3, key) }.bytes()

    @Test fun fakeBackendIssueBrowserApprovalPollAndOneTimeKeyTransfer() {
        val flow = flow()
        assertArrayEquals(byteArrayOf(10, 7) + "fixture".toByteArray(), flow.beginAfterUserApproval())
        val token = flow.generation
        flow.ticketIssued(token, issued(), 1000)
        assertEquals("auth.example.test", flow.approvalUri(token, 1000).host)
        assertArrayEquals(byteArrayOf(10, 14) + "fixture-ticket".toByteArray(), flow.pollRequest(token, 1000))
        flow.ticketChecked(token, checked(0), 1000)
        assertEquals(SomewearTicketFlow.Phase.WAITING_APPROVAL, flow.phase)
        flow.ticketChecked(token, checked(1, "fixture", "fixture-key".toByteArray()), 1001)
        assertEquals(SomewearTicketFlow.Phase.KEY_AVAILABLE, flow.phase)
        val key = flow.takeApiKey(token)
        assertArrayEquals("fixture-key".toByteArray(), key)
        key.fill(0)
        assertEquals(SomewearTicketFlow.Phase.KEY_CONSUMED, flow.phase)
        assertThrows(IllegalStateException::class.java) { flow.takeApiKey(token) }
    }

    @Test fun localExpiryPreventsPollingAndKeyAcceptanceAtBoundary() {
        val flow = flow()
        flow.beginAfterUserApproval()
        val token = flow.generation
        flow.ticketIssued(token, issued(), 99999)
        assertThrows(IllegalStateException::class.java) { flow.pollRequest(token, 100000) }
        assertEquals(SomewearTicketFlow.Phase.EXPIRED, flow.phase)
        assertThrows(IllegalStateException::class.java) {
            flow.ticketChecked(token, checked(1, "fixture", "fixture-key".toByteArray()), 100000)
        }
        assertThrows(IllegalStateException::class.java) { flow.takeApiKey(token) }
    }

    @Test fun backendExpiryUnknownStatusAndClientMismatchNeverYieldKey() {
        for (response in listOf(checked(2), checked(99), checked(1, "wrong-client", "fixture-key".toByteArray()))) {
            val flow = flow()
            flow.beginAfterUserApproval()
            flow.ticketIssued(flow.generation, issued(), 1000)
            flow.ticketChecked(flow.generation, response, 1000)
            assertTrue(flow.phase in setOf(SomewearTicketFlow.Phase.EXPIRED, SomewearTicketFlow.Phase.FAILED))
            assertThrows(IllegalStateException::class.java) { flow.takeApiKey(flow.generation) }
        }
    }

    @Test fun nonReadyCredentialsAndMissingReadyFieldsRejected() {
        for (response in listOf(checked(0, "fixture"), checked(2, key = byteArrayOf(1)),
            checked(1), checked(1, "fixture"))) {
            assertThrows(IllegalArgumentException::class.java) { SomewearApiTicket.checked(response) }
        }
    }

    @Test fun approvalUrlCannotDowngradeOrUseUnapprovedLookalikeAuthority() {
        for (url in listOf("http://auth.example.test/approve", "https://auth.example.test.evil/approve",
            "https://auth.example.test@evil.test/approve", "https://evil.test@auth.example.test/approve",
            "https://auth.example.test:444/approve", "file:///approve", "https://auth.example.test/[%ticket]")) {
            val flow = flow()
            flow.beginAfterUserApproval()
            val ex = assertThrows(IllegalArgumentException::class.java) {
                flow.ticketIssued(flow.generation, issued(url), 1000)
            }
            assertFalse(ex.toString().contains(url))
            assertEquals(SomewearTicketFlow.Phase.FAILED, flow.phase)
        }
    }

    @Test fun emptyAuthorityConfigurationCannotIssueTicket() {
        val flow = SomewearTicketFlow("fixture", emptySet())
        assertThrows(IllegalArgumentException::class.java) { flow.beginAfterUserApproval() }
        assertEquals(SomewearTicketFlow.Phase.IDLE, flow.phase)
    }

    @Test fun resetInvalidatesDelayedBackendResponses() {
        val flow = flow()
        flow.beginAfterUserApproval()
        val old = flow.generation
        flow.reset()
        flow.beginAfterUserApproval()
        assertThrows(IllegalStateException::class.java) { flow.ticketIssued(old, issued(), 1000) }
        flow.ticketIssued(flow.generation, issued(), 1000)
        assertThrows(IllegalStateException::class.java) {
            flow.ticketChecked(old, checked(1, "fixture", "fixture-key".toByteArray()), 1000)
        }
        assertEquals(SomewearTicketFlow.Phase.WAITING_APPROVAL, flow.phase)
    }

    @Test fun malformedAndControlContainingKeyTextFailClosed() {
        for (key in listOf(byteArrayOf(0xc3.toByte(), 0x28), "key\r\nheader".toByteArray())) {
            val flow = flow()
            flow.beginAfterUserApproval()
            flow.ticketIssued(flow.generation, issued(), 1000)
            if (key.first() == 0xc3.toByte()) {
                assertThrows(CharacterCodingException::class.java) {
                    flow.ticketChecked(flow.generation, checked(1, "fixture", key), 1000)
                }
            } else {
                assertThrows(IllegalArgumentException::class.java) {
                    flow.ticketChecked(flow.generation, checked(1, "fixture", key), 1000)
                }
            }
            assertEquals(SomewearTicketFlow.Phase.FAILED, flow.phase)
        }
    }

    @Test fun schemaTimestampValidationAndRedactedObjects() {
        val ticket = SomewearApiTicket.issued(issued(), setOf("auth.example.test"))
        assertEquals(100000L, ticket.expiresAtMillis)
        assertEquals("Issued(redacted)", ticket.toString())
        val reply = SomewearApiTicket.checked(checked(1, "fixture", "fixture-key".toByteArray()))
        assertFalse(reply.toString().contains("fixture-key"))
        reply.apiKey.fill(0)
        assertThrows(IllegalArgumentException::class.java) {
            SomewearApiTicket.issued(SomewearWire.Writer().apply {
                text(1, "fixture-ticket"); data(2, byteArrayOf()); text(3, "https://auth.example.test")
            }.bytes(), setOf("auth.example.test"))
        }
        assertThrows(IllegalArgumentException::class.java) { SomewearApiTicket.checked(byteArrayOf(0x0a, 0)) }
    }
}
