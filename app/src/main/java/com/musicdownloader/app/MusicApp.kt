package com.musicdownloader.app

import android.app.Application
import com.musicdownloader.app.engine.Engine

class MusicApp : Application() {
    val engine: Engine by lazy { Engine(this) }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    companion object {
        lateinit var instance: MusicApp
            private set
    }
}
