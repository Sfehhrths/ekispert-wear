package dev.sfehhrths.ekispertwear

import android.app.Application
import dev.sfehhrths.ekispertwear.wear.WearUpdate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class CompanionApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Tell the watch which watch APK we carry every time the process starts, whatever started
        // it (a broadcast from 駅すぱあと, the watch, the launcher). MY_PACKAGE_REPLACED alone is not
        // enough: the system drops it when it races with the old process being cleaned up
        // ("FAILURE ... onApplicationCleanupLocked" in dumpsys activity broadcasts). An unchanged
        // offer is de-duplicated by the Data Layer, so repeating it costs nothing on the watch.
        CoroutineScope(Dispatchers.IO).launch { WearUpdate.offer(this@CompanionApp) }
    }
}
