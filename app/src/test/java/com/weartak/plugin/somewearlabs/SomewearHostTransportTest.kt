package com.weartak.plugin.somewearlabs

import android.os.Bundle
import android.os.Process
import com.weartak.plugin.sdk.model.PluginInitParcel
import com.weartak.plugin.sdk.transport.*
import com.weartak.plugin.sdk.transport.aidl.*
import com.weartak.plugin.sdk.transport.model.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SomewearHostTransportTest {
    private class Host : IPluginTransportHostV1.Stub() {
        var callback: IPluginTransportCallbackV1? = null
        var capabilities: TransportCapabilitiesParcel? = null
        var registrations = 0
        var unregistered: String? = null
        override fun getHostCapabilities() = TransportCapabilitiesParcel()
        override fun registerTransport(c: TransportCapabilitiesParcel?, value: IPluginTransportCallbackV1?): TransportResultParcel {
            capabilities = c
            callback = value
            registrations++
            if (c == null || c.outboundPayloadKinds.isEmpty() || c.inboundPayloadKinds.isEmpty()) {
                return TransportResultParcel(TransportResultCode.UNSUPPORTED,
                    detail = "No mutually supported payload kinds")
            }
            return TransportResultParcel(0, sessionId = "session-$registrations")
        }
        override fun unregisterTransport(id: String?): TransportResultParcel {
            unregistered = id
            return TransportResultParcel(0)
        }
        override fun receiveMessage(id: String?, channel: String?, message: TransportMessageParcel?) =
            throw AssertionError("Unprovisioned adapter forwarded inbound message")
        override fun reportDelivery(id: String?, delivery: TransportDeliveryParcel?) =
            throw AssertionError("Unprovisioned adapter fabricated receipt")
    }

    private fun init(host: Host, uid: Int = Process.myUid()) = PluginInitParcel(
        "host", uid, BuildConfig.APPLICATION_ID,
        hostExtras = Bundle().apply {
            putInt(TransportContract.EXTRA_VERSION, 1)
            putBinder(TransportContract.EXTRA_CONTROL, host)
        },
    )

    private fun request(id: String = "session-1") = TransportSendRequestParcel(
        id, "somewear-radio", TransportMessageParcel("message-1", 1, "fixture".toByteArray(), "tak-uid"),
        System.currentTimeMillis() + 10000,
    )

    @Test fun unsupportedRegistrationCreatesNoSessionAndNeverClaimsPayloadSupport() {
        val host = Host()
        val transport = SomewearHostTransport()
        transport.initialize(init(host))
        val caps = checkNotNull(host.capabilities)
        assertFalse(caps.runtimeAvailable)
        assertTrue(caps.outboundPayloadKinds.isEmpty())
        assertTrue(caps.inboundPayloadKinds.isEmpty())
        assertFalse(caps.deviceReceipts)
        assertFalse(caps.recipientReceipts)
        assertEquals(TransportResultCode.INACTIVE_SESSION, host.callback!!.sendMessage(request()).code)
        assertEquals(TransportResultCode.INACTIVE_SESSION,
            host.callback!!.cancelMessage("session-1", "message-1").code)
        transport.close()
        assertNull(host.unregistered)
        assertEquals(TransportResultCode.UNAUTHORIZED, host.callback!!.sendMessage(request()).code)
    }

    @Test fun stopAndRestartCannotCreateSessionWithoutSupportedMapping() {
        val host = Host()
        val transport = SomewearHostTransport()
        transport.initialize(init(host))
        transport.stop()
        assertEquals(TransportResultCode.INACTIVE_SESSION, host.callback!!.sendMessage(request()).code)
        transport.register()
        assertEquals(2, host.registrations)
        assertEquals(TransportResultCode.INACTIVE_SESSION, host.callback!!.sendMessage(request()).code)
        assertEquals(TransportResultCode.INACTIVE_SESSION, host.callback!!.sendMessage(request("session-2")).code)
        assertNull(host.unregistered)
        transport.close()
    }

    @Test fun wrongPeerAndHostClosureAreFenced() {
        val host = Host()
        val transport = SomewearHostTransport()
        transport.initialize(init(host, Process.myUid() + 1))
        assertEquals(TransportResultCode.UNAUTHORIZED, host.callback!!.sendMessage(request()).code)
        assertThrows(SecurityException::class.java) {
            host.callback!!.onSessionClosed("session-1", TransportCloseReason.DISCONNECTED)
        }
        transport.close()
        transport.initialize(init(host))
        host.callback!!.onSessionClosed("session-2", TransportCloseReason.DISCONNECTED)
        assertEquals(TransportResultCode.INACTIVE_SESSION, host.callback!!.sendMessage(request("session-2")).code)
        transport.close()
    }

    @Test fun oldHostWithoutExtensionRemainsSupported() {
        val transport = SomewearHostTransport()
        transport.initialize(PluginInitParcel("host", Process.myUid(), BuildConfig.APPLICATION_ID))
        transport.register()
        transport.stop()
        transport.close()
        assertFalse(transport.capabilities.runtimeAvailable)
    }
}
