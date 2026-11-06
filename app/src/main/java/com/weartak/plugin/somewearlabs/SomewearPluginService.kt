package com.weartak.plugin.somewearlabs

import android.app.Service
import android.content.Intent
import android.os.IBinder
import com.weartak.plugin.sdk.WearTakPluginContract
import com.weartak.plugin.sdk.lifecycle.PluginLifecycleEvent
import com.weartak.plugin.sdk.lifecycle.PluginLifecycleMachine

class SomewearPluginService : Service() {
    private var binder: SomewearPluginBinder? = null

    override fun onBind(intent: Intent?): IBinder? {
        if (intent?.action != WearTakPluginContract.ACTION_PLUGIN_SERVICE) return null
        return binder ?: SomewearPluginBinder(this, PluginLifecycleMachine().apply {
            dispatch(PluginLifecycleEvent.BIND_ATTACHED)
        }).also { binder = it }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        binder?.dispose()
        binder = null
        return false
    }

    override fun onDestroy() {
        binder?.dispose()
        binder = null
        super.onDestroy()
    }
}
