package com.weartak.plugin.somewearlabs

import android.os.Binder
import android.os.RemoteException
import android.util.Log
import com.weartak.plugin.sdk.model.PluginInitParcel
import com.weartak.plugin.sdk.transport.TransportHostSupport
import com.weartak.plugin.sdk.transport.TransportResultCode
import com.weartak.plugin.sdk.transport.TransportSession
import com.weartak.plugin.sdk.transport.TransportValidator
import com.weartak.plugin.sdk.transport.aidl.IPluginTransportCallbackV1
import com.weartak.plugin.sdk.transport.aidl.IPluginTransportHostV1
import com.weartak.plugin.sdk.transport.model.TransportCapabilitiesParcel
import com.weartak.plugin.sdk.transport.model.TransportSendRequestParcel
import com.weartak.plugin.sdk.transport.model.TransportResultParcel

/** Unprovisioned bridge: no supported mapping, so the real host rejects registration. */
internal class SomewearHostTransport {
    val capabilities = TransportCapabilitiesParcel(
        channelIds = listOf("somewear-radio", "somewear-satellite", "somewear-cellular"),
        maxPayloadBytes = 500,
        maxPendingMessages = 1,
        runtimeAvailable = false,
    )
    private var host: IPluginTransportHostV1? = null
    @Volatile private var hostUid = -1
    @Volatile private var active: TransportSession? = null
    @Volatile private var epoch = 0L
    private var linked = false
    private val death = android.os.IBinder.DeathRecipient { invalidate() }

    private val callback = object : IPluginTransportCallbackV1.Stub() {
        override fun sendMessage(request: TransportSendRequestParcel?) =
            if (Binder.getCallingUid() != hostUid) {
                rejected(TransportResultCode.UNAUTHORIZED, "Host UID mismatch")
            } else if (request == null) {
                rejected(TransportResultCode.INVALID_REQUEST, "Message request required")
            } else {
                active?.admitOutbound(request)
                    ?: rejected(TransportResultCode.INACTIVE_SESSION, "Transport session closed")
            }

        override fun cancelMessage(sessionId: String?, messageId: String?) =
            if (Binder.getCallingUid() != hostUid) {
                rejected(TransportResultCode.UNAUTHORIZED, "Host UID mismatch")
            } else if (sessionId == null || messageId == null) {
                rejected(TransportResultCode.INVALID_REQUEST, "Correlation required")
            } else {
                active?.cancel(sessionId, messageId)
                    ?: rejected(TransportResultCode.INACTIVE_SESSION, "Transport session closed")
            }

        override fun onSessionClosed(sessionId: String?, reason: Int) {
            if (Binder.getCallingUid() != hostUid) throw SecurityException("Host UID mismatch")
            if (sessionId == active?.sessionId) invalidate()
        }
    }

    /** Owning plugin verifies normal host binding identity before this call. */
    fun initialize(init: PluginInitParcel) {
        close()
        hostUid = init.hostUid
        host = TransportHostSupport.fromInit(init)
        register()
    }

    fun register() {
        if (active != null) return
        val peer = host ?: return
        val registrationEpoch = epoch
        try {
            peer.asBinder().linkToDeath(death, 0)
            linked = true
            val result = peer.registerTransport(capabilities, callback)
            val id = result.sessionId
            if (result.code != TransportResultCode.ACCEPTED || !TransportValidator.id(id)) {
                peer.asBinder().unlinkToDeath(death, 0)
                linked = false
                Log.w(TAG, "Host rejected unavailable transport registration (${result.code})")
                return
            }
            synchronized(this) {
                if (epoch != registrationEpoch || host !== peer) return
                active = TransportSession(checkNotNull(id), hostUid, capabilities)
            }
            if (!peer.asBinder().isBinderAlive) invalidate()
        } catch (ex: RemoteException) {
            invalidate()
            Log.w(TAG, "Transport host unavailable", ex)
        }
    }

    fun stop() {
        val id = active?.sessionId
        invalidate()
        val peer = host ?: return
        if (linked) {
            peer.asBinder().unlinkToDeath(death, 0)
            linked = false
        }
        if (id != null) {
            try { peer.unregisterTransport(id) }
            catch (ex: RemoteException) { Log.w(TAG, "Transport unregister failed", ex) }
        }
    }

    fun close() {
        stop()
        host = null
        hostUid = -1
    }

    @Synchronized private fun invalidate() {
        epoch++
        val previous = active
        active = null
        previous?.close()
    }

    private fun rejected(code: Int, detail: String) = TransportResultParcel(code, detail = detail)

    companion object { private const val TAG = "SomewearTransport" }
}
