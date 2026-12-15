package dev.sfehhrths.ekispertwear.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.core.content.IntentCompat
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.DataItem
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.Wearable
import dev.sfehhrths.ekispertwear.CountdownService
import dev.sfehhrths.ekispertwear.CourseStore
import dev.sfehhrths.ekispertwear.MainActivity
import dev.sfehhrths.ekispertwear.shared.UpdateLayer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Updates this app from the APK the phone companion carries.
 *
 * 1. The phone writes an offer data item (version + size). [saveOffer] remembers it.
 * 2. If the offer is newer than us, [poke] opens a channel to the phone and lets Play services
 *    receive the file in the background; [onInputClosed] checks and keeps it.
 * 3. Once the file is here and nothing is on screen, [poke] installs it over this app with a
 *    PackageInstaller session. With "install unknown apps" granted this needs no confirmation
 *    (Android 12+); until then [prompt] makes [MainActivity] offer a one-time interactive update.
 *
 * Installing kills the process, so it is deferred while the app or its countdown is in use.
 * The system refuses anything not signed with our key, a different package or a downgrade; the
 * checks here only avoid pointless attempts.
 *
 * [poke] is driven from several places (data layer events, leaving the app, the countdown
 * ending) and decides the next step from persisted state, so a missed trigger is harmless.
 */
object SelfUpdater {
    private const val TAG = CourseStore.TAG

    private const val PREFS = "selfupdate"
    private const val KEY_OFFER_NODE = "offerNode"
    private const val KEY_OFFER_CODE = "offerVersionCode"
    private const val KEY_OFFER_NAME = "offerVersionName"
    private const val KEY_OFFER_SIZE = "offerSize"
    private const val KEY_DOWNLOAD_CODE = "downloadVersionCode"
    private const val KEY_DOWNLOAD_AT = "downloadStartedAt"
    private const val KEY_DOWNLOAD_FAILURES = "downloadFailures"
    private const val KEY_ATTEMPTS = "installAttempts"
    private const val KEY_ATTEMPT_AT = "lastInstallAttemptAt"

    /** A transfer with no result after this long is considered lost and restarted. */
    private const val DOWNLOAD_TIMEOUT_MS = 20 * 60_000L

    /** The system throttles back-to-back silent updates; do not retry sooner than this. */
    private const val RETRY_INTERVAL_MS = 2 * 60_000L

    /**
     * A transfer takes minutes of Bluetooth. If what arrives keeps being unusable for one offer,
     * stop asking until the phone offers something else.
     */
    private const val MAX_DOWNLOAD_FAILURES = 3

    /** After this many silent attempts for one version, fall back to asking in the app. */
    private const val MAX_SILENT_ATTEMPTS = 5

    /** Upper bound for the wake lock held while the APK is copied into the install session. */
    private const val INSTALL_WAKE_LOCK_MS = 3 * 60_000L

    const val EXTRA_INTERACTIVE = "interactive"

    /** Non-null when an update is ready but has to be started by the user from the app. */
    data class Prompt(val versionName: String)

    private val _prompt = MutableStateFlow<Prompt?>(null)
    val prompt: StateFlow<Prompt?> = _prompt

    private val executor = Executors.newSingleThreadExecutor()

    /** Runs [poke] off the calling thread. Safe from the main thread. */
    fun pokeAsync(context: Context, onDone: (() -> Unit)? = null) {
        val app = context.applicationContext
        executor.execute {
            try {
                poke(app)
            } finally {
                onDone?.invoke()
            }
        }
    }

    /** Re-reads the offer from the Data Layer (covers a missed change), then [poke]s. */
    fun refreshAsync(context: Context) {
        val app = context.applicationContext
        executor.execute {
            try {
                val uri = Uri.Builder().scheme("wear").path(UpdateLayer.OFFER_PATH).build()
                val buffer = Tasks.await(Wearable.getDataClient(app).getDataItems(uri), 15, TimeUnit.SECONDS)
                try {
                    buffer.forEach { saveOffer(app, it) }
                } finally {
                    buffer.release()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "selfupdate: reading the offer failed: $t")
            }
            poke(app)
        }
    }

    /**
     * Remembers the phone's offer. It mirrors the data item as is, also when the version goes
     * down (a dev build on the phone replaced by a release): keeping the higher one would make
     * us chase an APK the phone no longer has.
     */
    @Synchronized
    fun saveOffer(context: Context, item: DataItem) {
        val node = item.uri.host ?: return
        val map = DataMapItem.fromDataItem(item).dataMap
        val code = map.getLong(UpdateLayer.KEY_VERSION_CODE, -1)
        val size = map.getLong(UpdateLayer.KEY_SIZE, -1)
        if (code < 0 || size <= 0) return
        val prefs = prefs(context)
        val known = prefs.getLong(KEY_OFFER_CODE, -1)
        if (code == known && node == prefs.getString(KEY_OFFER_NODE, null) && size == prefs.getLong(KEY_OFFER_SIZE, -1)) return
        Log.i(TAG, "selfupdate: phone offers ${map.getString(UpdateLayer.KEY_VERSION_NAME)} ($code), $size B; we are ${ownVersionCode(context)}")
        prefs.edit()
            .putString(KEY_OFFER_NODE, node)
            .putLong(KEY_OFFER_CODE, code)
            .putString(KEY_OFFER_NAME, map.getString(UpdateLayer.KEY_VERSION_NAME) ?: "")
            .putLong(KEY_OFFER_SIZE, size)
            .remove(KEY_DOWNLOAD_CODE)
            .remove(KEY_DOWNLOAD_AT)
            .remove(KEY_DOWNLOAD_FAILURES)
            .remove(KEY_ATTEMPTS)
            .remove(KEY_ATTEMPT_AT)
            .apply()
    }

    /** Takes the next step, if any. Blocks on Play services, so never call it on the main thread. */
    @Synchronized
    fun poke(context: Context) {
        try {
            step(context.applicationContext)
        } catch (t: Throwable) {
            Log.w(TAG, "selfupdate: step failed", t)
        }
    }

    private fun step(context: Context) {
        val prefs = prefs(context)
        val offerCode = prefs.getLong(KEY_OFFER_CODE, -1)
        if (offerCode <= ownVersionCode(context)) {
            // Up to date (or freshly updated): drop whatever the last update left behind.
            _prompt.value = null
            if (dir(context).exists()) {
                dir(context).deleteRecursively()
                prefs.edit().remove(KEY_DOWNLOAD_CODE).remove(KEY_DOWNLOAD_AT).remove(KEY_ATTEMPTS).remove(KEY_ATTEMPT_AT).apply()
                Log.i(TAG, "selfupdate: up to date (${ownVersionCode(context)}), cleaned up")
            }
            return
        }

        val apk = apkFile(context, offerCode)
        if (!apk.exists()) {
            _prompt.value = null
            startDownload(context, prefs, offerCode)
            return
        }

        val silentPossible = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            context.packageManager.canRequestPackageInstalls() &&
            prefs.getInt(KEY_ATTEMPTS, 0) < MAX_SILENT_ATTEMPTS
        if (!silentPossible) {
            _prompt.value = Prompt(prefs.getString(KEY_OFFER_NAME, null).orEmpty())
            return
        }
        _prompt.value = null
        if (MainActivity.isOnScreen || CountdownService.isRunning) return
        val now = System.currentTimeMillis()
        if (now - prefs.getLong(KEY_ATTEMPT_AT, 0) in 0 until RETRY_INTERVAL_MS) return
        prefs.edit().putInt(KEY_ATTEMPTS, prefs.getInt(KEY_ATTEMPTS, 0) + 1).putLong(KEY_ATTEMPT_AT, now).apply()
        install(context, apk, interactive = false)
    }

    private fun startDownload(context: Context, prefs: SharedPreferences, offerCode: Long) {
        val now = System.currentTimeMillis()
        if (prefs.getLong(KEY_DOWNLOAD_CODE, -1) == offerCode &&
            now - prefs.getLong(KEY_DOWNLOAD_AT, 0) in 0 until DOWNLOAD_TIMEOUT_MS
        ) {
            return // already on its way
        }
        if (prefs.getInt(KEY_DOWNLOAD_FAILURES, 0) >= MAX_DOWNLOAD_FAILURES) return
        val node = prefs.getString(KEY_OFFER_NODE, null) ?: return
        val dir = dir(context)
        dir.deleteRecursively()
        dir.mkdirs()
        val part = partFile(context, offerCode)
        val client = Wearable.getChannelClient(context)
        try {
            val channel = Tasks.await(client.openChannel(node, UpdateLayer.APK_CHANNEL_PATH), 30, TimeUnit.SECONDS)
            // Play services writes the file in the background; the result arrives in
            // CourseListenerService.onInputClosed even if this process is gone by then.
            Tasks.await(client.receiveFile(channel, Uri.fromFile(part), false), 30, TimeUnit.SECONDS)
        } catch (t: Throwable) {
            // Phone out of reach, most likely. The next poke tries again.
            Log.w(TAG, "selfupdate: could not start the download: $t")
            return
        }
        prefs.edit().putLong(KEY_DOWNLOAD_CODE, offerCode).putLong(KEY_DOWNLOAD_AT, now).apply()
        Log.i(TAG, "selfupdate: downloading version $offerCode from node $node")
    }

    /** The phone finished (or gave up) sending. Called by CourseListenerService. */
    @Synchronized
    fun onInputClosed(context: Context, channel: ChannelClient.Channel, closeReason: Int) {
        runCatching { Wearable.getChannelClient(context).close(channel) }
        val prefs = prefs(context)
        val code = prefs.getLong(KEY_DOWNLOAD_CODE, -1)
        if (code < 0) return
        prefs.edit().remove(KEY_DOWNLOAD_CODE).remove(KEY_DOWNLOAD_AT).apply()

        val part = partFile(context, code)
        val expected = prefs.getLong(KEY_OFFER_SIZE, -1)
        // Play services may still be flushing the last bytes when the callback fires.
        var waited = 0
        while (part.length() < expected && waited < 5_000) {
            Thread.sleep(250)
            waited += 250
        }
        val problem = when {
            closeReason != ChannelClient.ChannelCallback.CLOSE_REASON_NORMAL -> "channel closed with reason $closeReason"
            code != prefs.getLong(KEY_OFFER_CODE, -1) -> "the offer changed during the download"
            part.length() != expected -> "size ${part.length()} != $expected"
            else -> archiveProblem(context, part, code)
        }
        if (problem != null) {
            val failures = prefs.getInt(KEY_DOWNLOAD_FAILURES, 0) + 1
            prefs.edit().putInt(KEY_DOWNLOAD_FAILURES, failures).apply()
            Log.w(TAG, "selfupdate: download of version $code discarded ($failures/$MAX_DOWNLOAD_FAILURES): $problem")
            part.delete()
            return
        }
        if (!part.renameTo(apkFile(context, code))) {
            Log.w(TAG, "selfupdate: could not keep the downloaded file")
            part.delete()
            return
        }
        Log.i(TAG, "selfupdate: version $code downloaded (${expected} B)")
        poke(context)
    }

    private fun archiveProblem(context: Context, file: File, expectedCode: Long): String? {
        val info = context.packageManager.getPackageArchiveInfo(file.path, 0) ?: return "not a readable APK"
        return when {
            info.packageName != context.packageName -> "package ${info.packageName}"
            info.longVersionCode != expectedCode -> "versionCode ${info.longVersionCode} != $expectedCode"
            else -> null
        }
    }

    /** Started from the in-app prompt: shows the system's confirmation (and permission) screens. */
    fun installInteractive(context: Context) {
        val app = context.applicationContext
        executor.execute {
            synchronized(this) {
                try {
                    val apk = apkFile(app, prefs(app).getLong(KEY_OFFER_CODE, -1))
                    if (apk.exists()) install(app, apk, interactive = true)
                } catch (t: Throwable) {
                    Log.w(TAG, "selfupdate: interactive install failed", t)
                }
            }
        }
    }

    private fun install(context: Context, apk: File, interactive: Boolean) {
        // Copying the APK into the session takes several seconds; without a wake lock the watch
        // may doze off in the middle and stretch it to minutes.
        val wakeLock = context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ekispertwear:selfupdate")
        wakeLock.acquire(INSTALL_WAKE_LOCK_MS)
        try {
            commitSession(context, apk, interactive)
        } finally {
            if (wakeLock.isHeld) wakeLock.release()
        }
    }

    private fun commitSession(context: Context, apk: File, interactive: Boolean) {
        val installer = context.packageManager.packageInstaller
        // Leftovers of earlier attempts (e.g. a confirmation nobody answered).
        installer.mySessions.forEach { runCatching { installer.abandonSession(it.sessionId) } }
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apk.length())
            if (!interactive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }
        val sessionId = installer.createSession(params)
        installer.openSession(sessionId).use { session ->
            session.openWrite("base.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            val callback = PendingIntent.getBroadcast(
                context,
                sessionId,
                Intent(context, UpdateStatusReceiver::class.java).putExtra(EXTRA_INTERACTIVE, interactive),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            session.commit(callback.intentSender)
        }
        Log.i(TAG, "selfupdate: install of ${apk.name} committed (session $sessionId, interactive=$interactive)")
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun ownVersionCode(context: Context): Long =
        context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode

    private fun dir(context: Context) = File(context.filesDir, "update")
    private fun apkFile(context: Context, code: Long) = File(dir(context), "wear-$code.apk")
    private fun partFile(context: Context, code: Long) = File(dir(context), "wear-$code.apk.part")
}

/** Result of a PackageInstaller session started by [SelfUpdater]. */
class UpdateStatusReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, Int.MIN_VALUE)
        val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        val interactive = intent.getBooleanExtra(SelfUpdater.EXTRA_INTERACTIVE, false)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        Log.i(CourseStore.TAG, "selfupdate: session $sessionId status=$status message=$message")
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                if (interactive && confirm != null) {
                    // The app is on screen (the user tapped the prompt), so this is allowed.
                    runCatching { context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        .onFailure { Log.w(CourseStore.TAG, "selfupdate: cannot show the confirmation: $it") }
                } else {
                    // A background update must never pop up a dialog; try again later.
                    runCatching { context.packageManager.packageInstaller.abandonSession(sessionId) }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                // Delivered to the updated app: clean up the downloaded file.
                val pending = goAsync()
                SelfUpdater.pokeAsync(context) { pending.finish() }
            }
        }
    }
}
