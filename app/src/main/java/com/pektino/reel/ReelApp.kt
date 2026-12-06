package com.pektino.reel

import android.app.Application
import com.pektino.reel.playback.PlayerPool

class ReelApp : Application() {
    override fun onCreate() {
        super.onCreate()
        PlayerPool.init(this)
    }
}
