package com.weartak.plugin.somewearlabs

import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MainActivityTest {
    private fun descendants(view: View): List<View> =
        listOf(view) + if (view is ViewGroup) (0 until view.childCount).flatMap {
            descendants(view.getChildAt(it))
        } else emptyList()

    @Test fun screenShowsUnsupportedScopeAndDisablesReadBeforeConnection() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val views = descendants(activity.window.decorView)
        assertTrue(views.filterIsInstance<TextView>().any {
            it.text.toString().contains("Messaging, CoT, SOS, PTT")
        })
        val read = views.filterIsInstance<Button>().single {
            it.text == activity.getString(R.string.refresh)
        }
        assertFalse(read.isEnabled)
        views.filterIsInstance<Button>().forEach {
            assertTrue(it.minHeight >= (48 * activity.resources.displayMetrics.density).toInt())
        }
        controller.pause().stop().destroy()
        ShadowLooper.idleMainLooper()
    }

    @Test fun permissionsButtonIsPresentWhenPermissionsAreMissing() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val app = activity.application as SomewearApplication
        shadowOf(app).denyPermissions(*app.session.permissions())
        controller.pause().stop().start().resume()
        ShadowLooper.idleMainLooper()
        val allow = descendants(activity.window.decorView).filterIsInstance<Button>().single {
            it.text == activity.getString(R.string.permission)
        }
        assertEquals(View.VISIBLE, allow.visibility)
        controller.pause().stop().destroy()
        ShadowLooper.idleMainLooper()
    }
}
