package com.weartak.plugin.somewearlabs

import android.app.Application
import android.content.Intent
import android.content.ComponentName
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Process
import com.weartak.plugin.sdk.WearTakPluginContract
import com.weartak.plugin.sdk.aidl.IWearTakPluginControl
import com.weartak.plugin.sdk.lifecycle.PluginLifecycleEvent
import com.weartak.plugin.sdk.lifecycle.PluginLifecycleMachine
import com.weartak.plugin.sdk.model.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SomewearPluginBinderTest {
    private val context: Application get() = RuntimeEnvironment.getApplication()
    private fun binder() = SomewearPluginBinder(context, PluginLifecycleMachine().apply {
        dispatch(PluginLifecycleEvent.BIND_ATTACHED)
    })
    private fun control() = Proxy.newProxyInstance(
        IWearTakPluginControl::class.java.classLoader, arrayOf(IWearTakPluginControl::class.java),
    ) { _, _, _ -> null } as IWearTakPluginControl
    private fun init() = PluginInitParcel(context.packageName, Process.myUid(), BuildConfig.APPLICATION_ID)

    @Test fun capabilitiesNeverClaimOperationalMessaging() {
        val binder = binder()
        assertFalse(binder.getCapabilities().cotReadyEvents)
        assertFalse(binder.getCapabilities().hostedMainUi)
        assertTrue(binder.getCapabilities().externalMainActivity)
        assertFalse(binder.getMainUiState().getBoolean("messagingAvailable"))
        binder.dispose()
    }

    @Test fun pluginListMetadataUsesRequestedSubtitleAndOfficialApplicationIcon() {
        val binder = binder()
        val info = binder.getPluginInfo()
        assertEquals("Somewear", info.displayName)
        assertEquals("Development BLE telemetry integration; messaging unavailable", info.description)
        assertEquals(R.drawable.ic_somewear, context.applicationInfo.icon)
        assertNotNull(context.getDrawable(R.drawable.ic_somewear))
        val service = context.packageManager.getServiceInfo(
            ComponentName(context, SomewearPluginService::class.java), PackageManager.GET_META_DATA,
        )
        val isOfflineFixture = BuildConfig.BUILD_TYPE == "offlineFixture"
        val appLabel = if (isOfflineFixture) "Somewear OFFLINE fixture" else "Somewear"
        val launcherLabel = if (isOfflineFixture) "Somewear OFFLINE fixture" else "WearTAK Plugin Somewear"
        assertEquals(appLabel, context.applicationInfo.loadLabel(context.packageManager).toString())
        val activity = context.packageManager.getActivityInfo(
            ComponentName(context, MainActivity::class.java), 0,
        )
        assertEquals(launcherLabel, activity.loadLabel(context.packageManager).toString())
        assertEquals("Unfunded Request", service.metaData.getString("com.weartak.plugin.MENU_SUBTITLE"))
        binder.dispose()
    }

    @Test fun validInitAndLifecycleDoNotAutomaticallyConnect() {
        val binder = binder()
        binder.initializePluginV2(init(), control(), null)
        assertEquals(PluginLifecycleState.READY, binder.getStatus().state)
        binder.startPlugin()
        assertEquals(PluginLifecycleState.RUNNING, binder.getStatus().state)
        assertNotEquals("LINK_READY", binder.getMainUiState().getString("bleState"))
        binder.stopPlugin()
        assertEquals(PluginLifecycleState.STOPPED, binder.getStatus().state)
        binder.shutdownPlugin()
        assertEquals(PluginLifecycleState.SHUTDOWN, binder.getStatus().state)
        assertThrows(IllegalStateException::class.java) { binder.startPlugin() }
    }

    @Test fun mismatchedUidAndPluginAreRejectedBeforeReady() {
        val binder = binder()
        assertThrows(SecurityException::class.java) {
            binder.initializePluginV2(init().copy(hostUid = Process.myUid() + 1), control(), null)
        }
        assertThrows(IllegalArgumentException::class.java) {
            binder.initializePluginV2(init().copy(pluginIdExpected = "wrong.plugin"), control(), null)
        }
        assertEquals(PluginLifecycleState.BOUND, binder.getStatus().state)
        binder.dispose()
    }

    @Test fun invalidSettingsReturnStructuredFailure() {
        val binder = binder()
        assertTrue(binder.applySettingsWithResult(Bundle(), SettingsApplyMode.FULL_REPLACEMENT).success)
        assertFalse(binder.applySettingsWithResult(Bundle().apply { putString("token", "not-a-credential") }, 0).success)
        assertFalse(binder.applySettingsWithResult(null, 0).success)
        assertFalse(binder.applySettingsWithResult(Bundle(), 999).success)
        binder.dispose()
    }

    @Test fun serviceOnlyBindsToContractAndRebindCreatesFreshLifecycle() {
        val service = Robolectric.buildService(SomewearPluginService::class.java).create().get()
        assertNull(service.onBind(Intent("invalid")))
        val first = service.onBind(Intent(WearTakPluginContract.ACTION_PLUGIN_SERVICE))
        assertNotNull(first)
        service.onUnbind(Intent(WearTakPluginContract.ACTION_PLUGIN_SERVICE))
        val second = service.onBind(Intent(WearTakPluginContract.ACTION_PLUGIN_SERVICE))
        assertNotSame(first, second)
        service.onDestroy()
    }
}
