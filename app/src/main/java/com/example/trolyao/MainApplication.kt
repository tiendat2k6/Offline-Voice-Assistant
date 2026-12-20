package com.example.trolyao

import android.app.Application

class MainApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        CommandBus.ensureSubscribed(this)
    }
}
