package com.weartak.plugin.somewearlabs

import android.app.Application

class SomewearApplication : Application() {
    val session by lazy { SomewearSession(this) }
}
