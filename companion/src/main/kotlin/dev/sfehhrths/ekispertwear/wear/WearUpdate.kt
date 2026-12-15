package dev.sfehhrths.ekispertwear.wear

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import dev.sfehhrths.ekispertwear.Logs
import dev.sfehhrths.ekispertwear.shared.UpdateLayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.io.File
import java.io.IOException

/**
 * Watch self-update, phone side. The build embeds the watch APK of the same version as
 * `assets/wear.apk` (see `EmbedWearApk` in build.gradle.kts). We advertise it in a data item;
 * a watch running an older version opens a channel and [WearUpdateService] sends the file.
 * Updating this app (e.g. with Obtainium) is therefore all it takes to update the watch too.
 */
object WearUpdate {
    private const val ASSET = "wear.apk"
    const val CACHE_DIR = "wear-update"

    data class Embedded(val versionCode: Long, val versionName: String, val size: Long)

    /** The watch APK inside this app, or null when the build did not embed one. */
    fun embedded(context: Context): Embedded? {
        val size = try {
            context.assets.openFd(ASSET).use { it.length }
        } catch (e: IOException) {
            return null
        }
        // Both APKs are built by one Gradle invocation, so the watch APK has our version.
        val self = context.packageManager.getPackageInfo(context.packageName, 0)
        return Embedded(self.longVersionCode, self.versionName ?: "", size)
    }

    /** Writes the offer data item. Identical offers are de-duplicated by the Data Layer. */
    suspend fun offer(context: Context) {
        val apk = embedded(context)
        if (apk == null) {
            Log.i(Logs.TAG, "wear update: no embedded watch APK, nothing to offer")
            return
        }
        val request = PutDataMapRequest.create(UpdateLayer.OFFER_PATH).apply {
            dataMap.putLong(UpdateLayer.KEY_VERSION_CODE, apk.versionCode)
            dataMap.putString(UpdateLayer.KEY_VERSION_NAME, apk.versionName)
            dataMap.putLong(UpdateLayer.KEY_SIZE, apk.size)
        }.asPutDataRequest().setUrgent()
        try {
            Wearable.getDataClient(context).putDataItem(request).await()
            Log.i(Logs.TAG, "wear update: offering ${apk.versionName} (${apk.versionCode}), ${apk.size} B")
        } catch (t: Throwable) {
            Log.w(Logs.TAG, "wear update: offer failed: $t")
        }
    }

    /** ChannelClient.sendFile() needs a real file, so the asset is copied to the cache first. */
    fun apkFile(context: Context): File? {
        val apk = embedded(context) ?: return null
        val dir = File(context.cacheDir, CACHE_DIR).apply { mkdirs() }
        val file = File(dir, "wear-${apk.versionCode}.apk")
        if (file.length() != apk.size) {
            dir.listFiles()?.forEach { it.delete() }
            context.assets.open(ASSET).use { input -> file.outputStream().use { input.copyTo(it) } }
        }
        return file
    }
}

/** Woken by Play services when the watch opens the APK channel. */
class WearUpdateService : WearableListenerService() {

    override fun onChannelOpened(channel: ChannelClient.Channel) {
        if (channel.path != UpdateLayer.APK_CHANNEL_PATH) return
        val client = Wearable.getChannelClient(this)
        try {
            val file = WearUpdate.apkFile(this)
            if (file == null) {
                Log.w(Logs.TAG, "wear update: channel opened but there is no embedded watch APK")
                client.close(channel)
                return
            }
            // Play services reads the file itself; this returns once the transfer is set up.
            Tasks.await(client.sendFile(channel, Uri.fromFile(file)))
            Log.i(Logs.TAG, "wear update: sending ${file.name} (${file.length()} B) to node ${channel.nodeId}")
        } catch (t: Throwable) {
            Log.w(Logs.TAG, "wear update: sendFile failed: $t")
            client.close(channel)
        }
    }

    override fun onOutputClosed(channel: ChannelClient.Channel, closeReason: Int, appSpecificErrorCode: Int) {
        if (channel.path != UpdateLayer.APK_CHANNEL_PATH) return
        Log.i(Logs.TAG, "wear update: transfer finished (closeReason=$closeReason, error=$appSpecificErrorCode)")
        // The copy was only needed for sendFile(); the asset stays for the next request.
        File(cacheDir, WearUpdate.CACHE_DIR).deleteRecursively()
    }
}

/**
 * Starts the process right after this app is updated, so the offer goes out without waiting for
 * the app to be used. Best effort: the system sometimes drops this broadcast, and then the offer
 * is published the next time anything starts the process (see CompanionApp).
 */
class PackageReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                WearUpdate.offer(context.applicationContext)
            } finally {
                pending.finish()
            }
        }
    }
}
