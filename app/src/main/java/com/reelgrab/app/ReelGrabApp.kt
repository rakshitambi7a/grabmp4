package com.reelgrab.app

import android.app.Application
import android.os.StrictMode
import com.reelgrab.app.di.AppContainer

class ReelGrabApp : Application() {
    /**
     * Lazily initialized on first background job execution so cold-start entry
     * in ShareReceiverActivity pays zero reflection, I/O, or OkHttp init cost.
     */
    val container: AppContainer by lazy(LazyThreadSafetyMode.PUBLICATION) {
        AppContainer(applicationContext)
    }

    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.DEBUG) {
            StrictMode.setThreadPolicy(
                StrictMode.ThreadPolicy.Builder()
                    .detectAll()
                    .penaltyLog()
                    .build()
            )
            StrictMode.setVmPolicy(
                StrictMode.VmPolicy.Builder()
                    .detectLeakedClosableObjects()
                    .detectActivityLeaks()
                    .penaltyLog()
                    .build()
            )
        }
    }
}
