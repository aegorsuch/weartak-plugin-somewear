package com.weartak.plugin.somewearlabs

/**
 * Connection-scoped orchestration for externally authenticated contexts.
 * No production backend is provided: callers must establish account/device authority
 * and firmware capabilities, serialize events, enforce deadlines and clear write buffers.
 */
internal class SomewearOperationalFlow {
    enum class Phase { CONTEXT_REQUIRED, REGISTERING, CHECKING_DEVICE, APPLYING_KEYS, CONTEXT_VERIFIED, FAILED }
    enum class Write { REGISTRATION, SYSTEM_KEY, TRAFFIC_KEY, MESSAGE }

    class Context(
        val registration: SomewearWire.Registration,
        val imei: String,
        val keyRotationCapable: Boolean,
        val keys: SomewearWire.WorkspaceKeys,
    ) {
        override fun toString() = "Context(redacted)"
    }

    class WriteRequest(val attempt: Long, val kind: Write, val bytes: ByteArray) {
        override fun toString() = "WriteRequest(attempt=$attempt, kind=$kind, redacted)"
    }

    data class DeviceCheck(val attempt: Long, val imei: String) {
        override fun toString() = "DeviceCheck(attempt=$attempt, redacted)"
    }

    var phase = Phase.CONTEXT_REQUIRED
        private set
    var error: String? = null
        private set
    var attempt = 0L
        private set
    private var registration: SomewearWire.Registration? = null
    private var imei = ""
    private var systemTime = 0L
    private var baseTime = 0L
    private var stampTime = 0L
    private var stampBy = 0uL
    private var systemWritten = false
    private var trafficWritten = false
    private var systemReported = false
    private var trafficReported = false
    private var systemCommand: ByteArray? = null
    private var trafficCommand: ByteArray? = null
    private var receipt: SomewearParcelReceipt? = null
    private var messageWritePending = false

    fun begin(context: Context): WriteRequest {
        check(phase == Phase.CONTEXT_REQUIRED) { "Reset connection before beginning registration" }
        val r = context.registration
        require(r.identityId != 0uL && r.userAccountId != 0uL && r.workspaceId != 0uL) {
            "Authenticated account, identity and workspace required"
        }
        require(context.imei.isNotBlank()) { "Actual device IMEI required" }
        require(context.keyRotationCapable) { "Verified key-rotation firmware capability required" }
        require(r.clientId.size == 16 && r.applicationType == 1 &&
            r.clientPackageApiVersion == 2L && r.keyMethodVersion == 2L &&
            r.legacyMeshKey.isEmpty()) { "Unsupported registration context" }
        require(r.timestamp > 0 && r.timestampMillis in 0..999 && r.applicationVersion.isNotBlank()) {
            "Current registration timestamp and application version required"
        }
        val k = context.keys
        require(k.systemKey.isNotEmpty() && k.baseKey.isNotEmpty() && k.stamp.isNotEmpty()) {
            "Provisioned system/base/stamp key material required"
        }
        require(k.systemCreatedTime > 0 && k.baseCreatedTime > 0 && k.stampCreatedTime > 0) {
            "Immutable key generation times required"
        }
        // Encode everything before accepting context; partial encoding cannot authorize writes.
        val regBytes = SomewearWire.frame(SomewearWire.REGISTRATION, SomewearWire.encode(r))
        var system: ByteArray? = null
        var traffic: ByteArray? = null
        try {
            system = SomewearWire.systemKeyCommand(k)
            traffic = SomewearWire.trafficKeyCommand(k)
        } catch (ex: IllegalArgumentException) {
            regBytes.fill(0)
            system?.fill(0)
            traffic?.fill(0)
            throw ex
        }
        attempt++
        // Retain routing metadata only, not the caller's profile/client/key buffers.
        registration = r.copy(profile = null, clientId = byteArrayOf(), legacyMeshKey = byteArrayOf())
        imei = context.imei
        systemTime = k.systemCreatedTime
        baseTime = k.baseCreatedTime
        stampTime = k.stampCreatedTime
        stampBy = k.stampCreatedBy
        systemCommand = system
        trafficCommand = traffic
        phase = Phase.REGISTERING
        return WriteRequest(attempt, Write.REGISTRATION, regBytes)
    }

    fun registrationWritten(token: Long, accepted: Boolean): DeviceCheck? {
        current(token)
        check(phase == Phase.REGISTERING) { "Registration write not pending" }
        if (!accepted) { fail("Registration write rejected"); return null }
        phase = Phase.CHECKING_DEVICE
        return DeviceCheck(attempt, imei)
    }

    // Backend adapter must produce these values from authenticated CheckDevice, never UI input.
    fun deviceChecked(token: Long, active: Boolean, returnedImei: String?): List<WriteRequest> {
        current(token)
        check(phase == Phase.CHECKING_DEVICE) { "Device check not pending" }
        if (!active || returnedImei != imei) {
            fail(if (!active) "Somewear account/device activation required" else "Activated device context mismatch")
            return emptyList()
        }
        phase = Phase.APPLYING_KEYS
        return listOf(
            WriteRequest(attempt, Write.SYSTEM_KEY, checkNotNull(systemCommand)),
            WriteRequest(attempt, Write.TRAFFIC_KEY, checkNotNull(trafficCommand)),
        ).also { systemCommand = null; trafficCommand = null }
    }

    fun keyWritten(token: Long, kind: Write, accepted: Boolean) {
        current(token)
        check(phase == Phase.APPLYING_KEYS) { "Key write not pending" }
        require(kind == Write.SYSTEM_KEY || kind == Write.TRAFFIC_KEY) { "Not a key write" }
        if (!accepted) { fail("Workspace key write rejected"); return }
        if (kind == Write.SYSTEM_KEY) systemWritten = true else trafficWritten = true
        updateKeyState()
    }

    fun keyReport(token: Long, packet: SomewearWire.Packet) {
        current(token)
        check(phase == Phase.APPLYING_KEYS || phase == Phase.CONTEXT_VERIFIED) { "Key reports not expected" }
        val r = checkNotNull(registration)
        if (packet.sourceUserId != r.userAccountId || packet.workspaceId != r.workspaceId) {
            fail("Workspace key report context mismatch"); return
        }
        when (packet.type) {
            59 -> {
                val report = try { SomewearWire.decodeSystemKeyReport(packet) }
                catch (ex: IllegalArgumentException) { fail("Malformed system key report"); throw ex }
                systemReported = report.status in setOf(1, 7) && report.createdTime == systemTime
            }
            57 -> {
                val report = try { SomewearWire.decodeTrafficKeyReport(packet) }
                catch (ex: IllegalArgumentException) { fail("Malformed traffic key report"); throw ex }
                trafficReported = report.status in setOf(1, 7) &&
                    report.workspaceId == r.workspaceId && report.baseKeyCreatedTime == baseTime &&
                    report.stampCreatedTime == stampTime && report.stampCreatedBy == stampBy
            }
            else -> throw IllegalArgumentException("Not a workspace key report")
        }
        if ((packet.type == 59 && !systemReported) || (packet.type == 57 && !trafficReported)) {
            fail("Workspace key application not confirmed"); return
        }
        updateKeyState()
    }

    fun prepareMessage(token: Long, parcel: SomewearWire.Parcel, channelPackageLimit: Int): WriteRequest {
        current(token)
        check(phase == Phase.CONTEXT_VERIFIED) { "Account/device/key context not verified" }
        check(receipt == null) { "Previous message receipt must be retired first" }
        val packet = requireNotNull(parcel.packet) { "Message package required" }
        val r = checkNotNull(registration)
        require(packet.type == 17 && packet.encrypted && packet.sourceUserId == r.userAccountId &&
            packet.workspaceId == r.workspaceId && packet.targetUserId != 0uL && packet.id != 0uL) {
            "Explicit encrypted TAK message routing required"
        }
        require(parcel.status == 0 && parcel.errorCode == 0 && parcel.channel == 0 &&
            parcel.retry == 0 && parcel.compositeId == 0L) { "Only fresh unfragmented single-channel sends supported" }
        require(parcel.flags in setOf(2L, 3L, 18L, 19L)) { "Explicit firmware outbound flags required" }
        val channel = when (parcel.requestedChannels) { 2L -> 1; 4L -> 2; 64L -> 6
            else -> throw IllegalArgumentException("Explicit single transport required")
        }
        SomewearWire.decodeTakMessage(packet)
        require(channelPackageLimit in 1..SomewearWire.MAX_PACKET_BYTES) { "Established channel package limit required" }
        require(SomewearWire.encode(packet).size <= channelPackageLimit) { "Message requires channel fragmentation" }
        val candidate = SomewearParcelReceipt(parcel.id, channel)
        val bytes = SomewearWire.frame(SomewearWire.PARCEL, SomewearWire.encode(parcel))
        receipt = candidate
        messageWritePending = true
        return WriteRequest(attempt, Write.MESSAGE, bytes)
    }

    fun messageWritten(token: Long, accepted: Boolean) {
        current(token)
        check(phase == Phase.CONTEXT_VERIFIED && messageWritePending) { "Message write not pending" }
        checkNotNull(receipt).onWriteCompleted(accepted)
        messageWritePending = false
        if (!accepted) fail("Message write rejected")
    }

    fun parcelReport(token: Long, parcel: SomewearWire.Parcel) {
        current(token)
        check(phase == Phase.CONTEXT_VERIFIED) { "Operational context not verified" }
        checkNotNull(receipt) { "No message receipt pending" }.onReport(parcel)
    }

    val deliveryReported: Boolean get() = phase == Phase.CONTEXT_VERIFIED && receipt?.deliveryReported == true

    fun retireMessage(token: Long) {
        current(token)
        check(!messageWritePending && receipt?.terminal == true) { "Message still pending" }
        receipt = null
    }

    fun expire(token: Long) {
        current(token)
        check(phase != Phase.CONTEXT_REQUIRED && phase != Phase.FAILED) { "No active operation" }
        fail("Operational context or request expired")
    }

    fun reset() {
        attempt++
        clear()
        error = null
        phase = Phase.CONTEXT_REQUIRED
    }

    private fun current(token: Long) {
        check(token == attempt) { "Stale connection event" }
    }

    private fun updateKeyState() {
        if (systemWritten && trafficWritten && systemReported && trafficReported) {
            phase = Phase.CONTEXT_VERIFIED
        }
    }

    private fun fail(reason: String) {
        clear()
        error = reason
        phase = Phase.FAILED
    }

    private fun clear() {
        systemCommand?.fill(0)
        trafficCommand?.fill(0)
        systemCommand = null
        trafficCommand = null
        registration = null
        imei = ""
        systemTime = 0
        baseTime = 0
        stampTime = 0
        stampBy = 0u
        systemWritten = false
        trafficWritten = false
        systemReported = false
        trafficReported = false
        receipt = null
        messageWritePending = false
    }
}
