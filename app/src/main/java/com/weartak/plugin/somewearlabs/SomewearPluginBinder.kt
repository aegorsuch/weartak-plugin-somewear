package com.weartak.plugin.somewearlabs

import android.content.Context
import android.os.Binder
import android.os.Bundle
import android.util.Log
import com.weartak.plugin.sdk.WearTakPluginContract
import com.weartak.plugin.sdk.aidl.IWearTakHostCallback
import com.weartak.plugin.sdk.aidl.IWearTakPlugin
import com.weartak.plugin.sdk.aidl.IWearTakPluginControl
import com.weartak.plugin.sdk.binder.PluginBinderErrorReporter
import com.weartak.plugin.sdk.binder.PluginHostNotifier
import com.weartak.plugin.sdk.lifecycle.PluginLifecycleEvent
import com.weartak.plugin.sdk.lifecycle.PluginLifecycleMachine
import com.weartak.plugin.sdk.lifecycle.PluginLifecycleTransition
import com.weartak.plugin.sdk.model.*
import com.weartak.plugin.sdk.v2.aidl.IWearTakPluginHostControlV2
import com.weartak.plugin.sdk.v3.aidl.IWearTakPluginHostControlV3
import com.weartak.plugin.sdk.validation.ContractValidationResult
import com.weartak.plugin.sdk.validation.PluginMetadataValidator

class SomewearPluginBinder(
    private val context: Context,
    private val lifecycle: PluginLifecycleMachine,
) : IWearTakPlugin.Stub() {
    private val session = SomewearSession.get(context)
    private val transport = SomewearHostTransport()
    @Volatile private var callback: IWearTakHostCallback? = null
    private var disposed = false
    private val listener: (SomewearSession.State) -> Unit = {
        PluginHostNotifier.statusChanged(TAG, callback, getStatus())
        PluginHostNotifier.mainUiStateChanged(TAG, callback)
    }

    init { session.observe(listener) }

    override fun getPluginInfo() = PluginInfoParcel(
        BuildConfig.APPLICATION_ID, "Somewear", BuildConfig.VERSION_NAME,
        BuildConfig.APPLICATION_ID, "Development BLE telemetry integration; messaging unavailable",
    )

    override fun getApiVersion() = WearTakPluginContract.CONTRACT_API_VERSION
    override fun getCapabilities() = PluginCapabilitiesParcel(
        externalMainActivity = true,
        deviceIntegration = true,
    )

    override fun getStatus() = PluginStatusParcel(
        lifecycle.snapshot(), session.state.message,
        detailCode = if (session.state.phase == SomewearSession.Phase.ERROR) 1 else 0,
        extras = stateBundle(),
    )

    @Synchronized override fun initializePlugin(init: PluginInitParcel?, control: IWearTakPluginControl?) {
        initialize(init, control)
    }

    @Synchronized override fun initializePluginV2(
        init: PluginInitParcel?, control: IWearTakPluginControl?,
        controlV2: IWearTakPluginHostControlV2?,
    ) { initialize(init, control) }

    @Synchronized override fun initializePluginV3(
        init: PluginInitParcel?, control: IWearTakPluginControl?,
        controlV2: IWearTakPluginHostControlV2?, controlV3: IWearTakPluginHostControlV3?,
    ) { initialize(init, control) }

    private fun initialize(init: PluginInitParcel?, control: IWearTakPluginControl?) {
        requireActive()
        requireNotNull(init) { "Host initialization required" }
        requireNotNull(control) { "Host control required" }
        val validation = PluginMetadataValidator.validateInitAgainstPlugin(init, BuildConfig.APPLICATION_ID)
        if (validation is ContractValidationResult.Err) {
            error("Invalid host initialization")
            throw IllegalArgumentException("Invalid host initialization")
        }
        val uid = Binder.getCallingUid()
        if (init.hostUid != uid ||
            context.packageManager.getPackagesForUid(uid)?.contains(init.hostPackageName) != true) {
            error("Host identity does not match calling UID")
            throw SecurityException("Host identity does not match calling UID")
        }
        session.hostRunning = false
        session.disconnect()
        transition(PluginLifecycleEvent.INITIALIZED)
        transport.initialize(init)
    }

    @Synchronized override fun startPlugin() {
        requireActive()
        transition(PluginLifecycleEvent.HOST_STARTED)
        transport.register()
        session.hostRunning = true
    }

    @Synchronized override fun stopPlugin() {
        requireActive()
        transition(PluginLifecycleEvent.HOST_STOPPED)
        transport.stop()
        session.hostRunning = false
        session.disconnect()
    }

    @Synchronized override fun shutdownPlugin() {
        if (disposed) return
        transition(PluginLifecycleEvent.HOST_SHUTDOWN)
        dispose()
    }

    @Synchronized fun dispose() {
        if (disposed) return
        disposed = true
        transport.close()
        lifecycle.dispatch(PluginLifecycleEvent.HOST_SHUTDOWN)
        PluginHostNotifier.statusChanged(TAG, callback, getStatus())
        session.hostRunning = false
        session.disconnect()
        session.removeObserver(listener)
        callback = null
    }

    @Synchronized override fun registerHostCallback(value: IWearTakHostCallback?) {
        requireActive()
        requireNotNull(value) { "Host callback required" }
        callback = value
        transition(PluginLifecycleEvent.HOST_CALLBACK_REGISTERED)
        PluginHostNotifier.statusChanged(TAG, value, getStatus())
    }

    @Synchronized override fun unregisterHostCallback(value: IWearTakHostCallback?) {
        if (callback?.asBinder() == value?.asBinder()) callback = null
    }

    override fun getSettingsSchema() = SettingsSchemaParcel(title = "Somewear")
    override fun getSettingsValues() = Bundle()
    override fun onHostSettingsChanged(hostSettings: HostSettingsParcel?) = Unit
    override fun getMainUiSchema() = PluginMainUiSchemaParcel()
    override fun getMainUiState() = stateBundle()

    override fun applySettings(values: Bundle?) {
        val result = applySettingsWithResult(values, SettingsApplyMode.PARTIAL_PATCH)
        if (!result.success) error("Somewear has no hosted settings")
    }

    @Synchronized override fun applySettingsWithResult(values: Bundle?, applyMode: Int): SettingsApplyResultParcel {
        requireActive()
        val validMode = applyMode == SettingsApplyMode.PARTIAL_PATCH ||
            applyMode == SettingsApplyMode.FULL_REPLACEMENT ||
            applyMode == SettingsApplyMode.HOST_DRIVEN_RECOMPUTE
        val success = values != null && values.isEmpty && validMode
        return SettingsApplyResultParcel(
            success = success, applyMode = applyMode,
            errors = if (success) emptyList() else listOf(SettingsValidationErrorParcel(
                code = "UNSUPPORTED_SETTINGS", message = "Use the native Somewear screen; no hosted settings are supported",
            )),
        )
    }

    override fun invokeMainUiAction(actionId: String?, args: Bundle?) {
        error("Hosted actions unavailable; use the native Somewear screen")
    }

    private fun stateBundle() = Bundle().apply {
        val value = session.state
        putString("bleState", value.phase.name)
        putBoolean("messagingAvailable", false)
        putLong("receivedFrames", value.frames)
        value.firmware?.let { putString("firmware", it) }
        value.batteryPercent?.let { putInt("batteryPercent", it) }
    }

    private fun requireActive() {
        check(!disposed && !lifecycle.isShutdown()) { "Plugin binding is shut down" }
    }

    private fun transition(event: PluginLifecycleEvent) {
        val outcome = lifecycle.dispatch(event)
        if (outcome is PluginLifecycleTransition.Rejected) {
            error(outcome.reason)
            throw IllegalStateException(outcome.reason)
        }
        PluginHostNotifier.statusChanged(TAG, callback, getStatus())
    }

    private fun error(message: String) {
        PluginBinderErrorReporter.report(
            TAG, "Somewear", PluginErrorParcel(PluginErrorCodes.ILLEGAL_STATE, message, false), callback,
        )
        Log.w(TAG, message)
    }

    companion object { private const val TAG = "SomewearPlugin" }
}
