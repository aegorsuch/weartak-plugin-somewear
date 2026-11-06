package com.weartak.plugin.somewearlabs

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {
    private lateinit var session: SomewearSession
    private lateinit var status: TextView
    private lateinit var telemetry: TextView
    private lateinit var devices: LinearLayout
    private lateinit var allow: Button
    private lateinit var scan: Button
    private lateinit var read: Button
    private lateinit var disconnect: Button
    private var displayedDevices: List<SomewearSession.Device>? = null
    private val listener: (SomewearSession.State) -> Unit = { render(it) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        session = SomewearSession.get(this)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28), dp(32), dp(28), dp(32))
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(column)
            setOnApplyWindowInsetsListener { view, insets ->
                view.setPadding(0, insets.systemWindowInsetTop, 0, insets.systemWindowInsetBottom)
                insets
            }
        }
        setContentView(scroll)
        text(column, R.string.heading, 24f)
        text(column, R.string.development, 14f)
        status = text(column, null, 18f).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        telemetry = text(column, null, 16f)
        allow = button(column, getString(R.string.permission)) { requestPermissions(session.permissions(), PERMISSIONS) }
        scan = button(column, getString(R.string.scan)) { session.scan() }
        button(column, getString(R.string.settings)) {
            try { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
            catch (ex: ActivityNotFoundException) { session.userError(getString(R.string.settings_unavailable)) }
        }
        devices = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            column.addView(this, LinearLayout.LayoutParams(-1, -2))
        }
        read = button(column, getString(R.string.refresh)) { session.readInformation() }
        disconnect = button(column, getString(R.string.disconnect)) { session.disconnect() }
        text(column, R.string.limits, 14f)
        render(session.state)
    }

    override fun onStart() {
        super.onStart()
        session.observe(listener)
        render(session.state)
    }

    override fun onStop() {
        session.removeObserver(listener)
        if (!session.hostRunning) session.disconnect()
        super.onStop()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode == PERMISSIONS) {
            if (results.isEmpty() || results.any { it != PackageManager.PERMISSION_GRANTED }) {
                session.userError(getString(R.string.permission_denied))
            }
            render(session.state)
        }
    }

    private fun render(state: SomewearSession.State) {
        status.text = state.message
        telemetry.text = getString(
            R.string.telemetry, state.firmware ?: getString(R.string.unknown),
            state.batteryPercent?.let { "$it%" } ?: getString(R.string.unknown), state.frames,
        )
        val permitted = session.hasPermissions()
        val linked = state.phase == SomewearSession.Phase.LINK_READY
        allow.visibility = if (permitted) View.GONE else View.VISIBLE
        scan.isEnabled = permitted && state.phase != SomewearSession.Phase.SCANNING &&
            state.phase != SomewearSession.Phase.CONNECTING && !linked
        read.isEnabled = permitted && linked && !state.readPending
        disconnect.isEnabled = state.phase == SomewearSession.Phase.SCANNING ||
            state.phase == SomewearSession.Phase.CONNECTING || linked
        if (displayedDevices != state.devices) {
            displayedDevices = state.devices
            devices.removeAllViews()
            if (state.devices.isEmpty()) text(devices, R.string.no_devices, 14f)
            state.devices.forEach { device ->
                val label = getString(if (device.bonded) R.string.connect else R.string.pair_first, device.name)
                button(devices, label) { session.connect(device.address) }.tag = device
            }
        }
        for (index in 0 until devices.childCount) {
            val view = devices.getChildAt(index)
            val device = view.tag as? SomewearSession.Device ?: continue
            view.isEnabled = device.bonded && permitted && !linked && state.phase != SomewearSession.Phase.CONNECTING
        }
    }

    private fun text(parent: LinearLayout, resource: Int?, size: Float): TextView =
        TextView(this).apply {
            resource?.let { setText(it) }
            textSize = size
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(8))
            parent.addView(this, LinearLayout.LayoutParams(-1, -2))
        }

    private fun button(parent: LinearLayout, label: String, action: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            minHeight = dp(48)
            setOnClickListener { action() }
            parent.addView(this, LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(8)
            })
        }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    companion object { private const val PERMISSIONS = 143 }
}
