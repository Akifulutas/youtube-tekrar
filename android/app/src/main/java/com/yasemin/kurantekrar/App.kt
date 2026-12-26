package com.yasemin.kurantekrar

import android.app.Application

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        // Engine initialization runs lazily off the main thread when first needed
    }
}
