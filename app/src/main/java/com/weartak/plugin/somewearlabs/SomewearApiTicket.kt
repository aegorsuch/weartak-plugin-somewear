package com.weartak.plugin.somewearlabs

import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Locale

/** Local issue/check schemas only. Browser-side claiming and HTTP/gRPC are not implemented. */
internal object SomewearApiTicket {
    class Issued(val ticket: String, val expiresAtMillis: Long, val approvalUri: URI) {
        override fun toString() = "Issued(redacted)"
    }

    class Checked(val status: Int, val clientName: String, val apiKey: ByteArray) {
        override fun toString() = "Checked(status=$status, redacted)"
    }

    fun issueRequest(clientName: String): ByteArray {
        require(clientName.isNotBlank()) { "API client name required" }
        return SomewearWire.Writer().apply { text(1, clientName) }.bytes()
    }

    fun checkRequest(ticket: String): ByteArray {
        require(ticket.isNotBlank()) { "API client ticket required" }
        return SomewearWire.Writer().apply { text(1, ticket) }.bytes()
    }

    fun issued(bytes: ByteArray, approvedAuthorities: Set<String>): Issued {
        val reader = reader(bytes)
        var ticket = ""
        var expiry: Long? = null
        var url = ""
        while (reader.hasNext()) {
            val (number, wire) = reader.field()
            if (number in 1..3) {
                require(wire == 2) { "Invalid issued ticket field encoding" }
                when (number) {
                    1 -> ticket = reader.text("API ticket", SomewearWire.MAX_PACKET_BYTES)
                    2 -> expiry = timestamp(reader.data())
                    3 -> url = reader.text("Approval URL", SomewearWire.MAX_PACKET_BYTES)
                }
            } else reader.skip(wire)
        }
        require(ticket.isNotBlank() && expiry != null) { "Incomplete issued ticket" }
        val uri = try { URI(url) } catch (ex: java.net.URISyntaxException) {
            // URI exceptions may contain the full ticket-bearing URL; never chain or log them.
            throw IllegalArgumentException("Invalid approval URL")
        }
        require(uri.scheme == "https" && uri.host != null && uri.userInfo == null &&
            uri.rawAuthority.lowercase(Locale.ROOT) in approvedAuthorities.map { it.lowercase(Locale.ROOT) }) {
            "Approval URL is not an approved HTTPS authority"
        }
        return Issued(ticket, expiry, uri)
    }

    fun checked(bytes: ByteArray): Checked {
        val reader = reader(bytes)
        var status = 0
        var name = ""
        var key = byteArrayOf()
        try {
            while (reader.hasNext()) {
                val (number, wire) = reader.field()
                if (number in 1..3) {
                    require(wire == if (number == 1) 0 else 2) { "Invalid ticket check field encoding" }
                    when (number) {
                        1 -> {
                            val value = reader.varint()
                            require(value in 0..Int.MAX_VALUE.toLong()) { "Invalid ticket check status" }
                            status = value.toInt()
                        }
                        2 -> name = reader.text("API client name", SomewearWire.MAX_PACKET_BYTES)
                        3 -> { key.fill(0); key = reader.data() }
                    }
                } else reader.skip(wire)
            }
            require(status == 1 || (name.isEmpty() && key.isEmpty())) {
                "Credentials returned without READY ticket status"
            }
            require(status != 1 || (name.isNotBlank() && key.isNotEmpty())) { "Incomplete READY ticket response" }
            if (key.isNotEmpty()) {
                val decoded = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(key))
                require(decoded.none { it.isISOControl() }) { "API key contains control characters" }
            }
            return Checked(status, name, key)
        } catch (ex: IllegalArgumentException) {
            key.fill(0)
            throw ex
        } catch (ex: CharacterCodingException) {
            key.fill(0)
            throw ex
        }
    }

    private fun reader(bytes: ByteArray): SomewearProtocol.ProtoReader {
        require(bytes.size <= SomewearWire.MAX_PACKET_BYTES) { "API ticket exceeds local decode limit" }
        return SomewearProtocol.ProtoReader(bytes)
    }

    private fun timestamp(bytes: ByteArray): Long {
        val reader = reader(bytes)
        var seconds = 0L
        var nanos = 0L
        while (reader.hasNext()) {
            val (number, wire) = reader.field()
            if (number in 1..2) {
                require(wire == 0) { "Invalid API ticket timestamp encoding" }
                if (number == 1) seconds = reader.varint() else nanos = reader.varint()
            } else reader.skip(wire)
        }
        require(seconds in 1..253402300799L && nanos in 0..999999999L) { "Invalid API ticket expiration" }
        return seconds * 1000 + nanos / 1000000
    }
}

/** Serialized, explicit-user-started onboarding; never grants operational device authority. */
internal class SomewearTicketFlow(private val clientName: String, private val approvedAuthorities: Set<String>) {
    enum class Phase { IDLE, ISSUING, WAITING_APPROVAL, KEY_AVAILABLE, KEY_CONSUMED, EXPIRED, FAILED }
    var phase = Phase.IDLE
        private set
    var error: String? = null
        private set
    var generation = 0L
        private set
    private var issued: SomewearApiTicket.Issued? = null
    private var apiKey = byteArrayOf()

    fun beginAfterUserApproval(): ByteArray {
        check(phase == Phase.IDLE) { "Reset onboarding before starting another ticket" }
        require(approvedAuthorities.isNotEmpty()) { "Somewear-approved HTTPS authorities must be configured" }
        val request = SomewearApiTicket.issueRequest(clientName)
        generation++
        phase = Phase.ISSUING
        return request
    }

    fun ticketIssued(token: Long, response: ByteArray, nowMillis: Long) {
        current(token)
        check(phase == Phase.ISSUING) { "Ticket issuance not pending" }
        try {
            issued = SomewearApiTicket.issued(response, approvedAuthorities)
            phase = Phase.WAITING_APPROVAL
            expireIfNeeded(nowMillis)
        } catch (ex: IllegalArgumentException) { fail("Ticket issuance response rejected"); throw ex }
        catch (ex: CharacterCodingException) { fail("Invalid ticket response text"); throw ex }
    }

    fun approvalUri(token: Long, nowMillis: Long): URI {
        current(token)
        expireIfNeeded(nowMillis)
        check(phase == Phase.WAITING_APPROVAL) { "No valid approval URL" }
        return checkNotNull(issued).approvalUri
    }

    // Adapter must rate-limit polling; no automatic polling/network access happens here.
    fun pollRequest(token: Long, nowMillis: Long): ByteArray {
        current(token)
        expireIfNeeded(nowMillis)
        check(phase == Phase.WAITING_APPROVAL) { "Ticket not awaiting approval" }
        return SomewearApiTicket.checkRequest(checkNotNull(issued).ticket)
    }

    fun ticketChecked(token: Long, response: ByteArray, nowMillis: Long) {
        current(token)
        expireIfNeeded(nowMillis)
        check(phase == Phase.WAITING_APPROVAL) { "Ticket check not pending" }
        val checked = try { SomewearApiTicket.checked(response) }
        catch (ex: IllegalArgumentException) { fail("Ticket check response rejected"); throw ex }
        catch (ex: CharacterCodingException) { fail("Invalid ticket check text"); throw ex }
        try {
            when (checked.status) {
                0 -> Unit
                1 -> {
                    if (checked.clientName != clientName) {
                        fail("API client name mismatch")
                    } else {
                        apiKey = checked.apiKey.copyOf()
                        issued = null
                        phase = Phase.KEY_AVAILABLE
                    }
                }
                2 -> { clear(); phase = Phase.EXPIRED }
                else -> fail("Unknown ticket check status")
            }
        } finally { checked.apiKey.fill(0) }
    }

    // Ownership transfers once to a secure backend adapter; nothing is persisted here.
    fun takeApiKey(token: Long): ByteArray {
        current(token)
        check(phase == Phase.KEY_AVAILABLE) { "API key unavailable" }
        val result = apiKey
        apiKey = byteArrayOf()
        phase = Phase.KEY_CONSUMED
        return result
    }

    fun backendFailed(token: Long) {
        current(token)
        check(phase == Phase.ISSUING || phase == Phase.WAITING_APPROVAL) { "No backend request pending" }
        fail("Somewear ticket backend request failed")
    }

    fun reset() {
        generation++
        clear()
        error = null
        phase = Phase.IDLE
    }

    private fun current(token: Long) { check(token == generation) { "Stale onboarding response" } }

    private fun expireIfNeeded(nowMillis: Long) {
        require(nowMillis >= 0) { "Valid current time required" }
        if (issued?.let { nowMillis >= it.expiresAtMillis } == true) {
            clear()
            phase = Phase.EXPIRED
        }
    }

    private fun fail(reason: String) { clear(); error = reason; phase = Phase.FAILED }
    private fun clear() { issued = null; apiKey.fill(0); apiKey = byteArrayOf() }
}
