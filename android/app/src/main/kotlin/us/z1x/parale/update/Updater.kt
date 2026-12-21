package us.z1x.parale.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import androidx.core.content.edit
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import us.z1x.parale.BuildConfig
import us.z1x.parale.core.UpdateState

private const val HOUR = 3_600_000L
private const val FEEDBACK = 2_500L

private class Release(
    val etag: String,
    val url: String?,
    val sha256: String?,
    val key: String,
)

object Updater {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val latest = "https://api.github.com/repos/${BuildConfig.GITHUB_REPO}/releases/latest"
    private val mutable = MutableStateFlow<UpdateState>(UpdateState.Idle)

    val state: StateFlow<UpdateState> = mutable.asStateFlow()

    @Volatile private var visible = false

    @Volatile private var feedback: Job? = null

    fun opened(context: Context, automatic: Boolean) {
        visible = true
        if (automatic) check(context.applicationContext, false)
    }

    fun now(context: Context) = check(context.applicationContext, true)

    fun closed(context: Context) {
        visible = false
        installStaged(context)
    }

    private fun installStaged(context: Context) {
        val app = context.applicationContext
        scope.launch {
            if (visible || mutable.value != UpdateState.Staged) return@launch
            if (!mutable.compareAndSet(UpdateState.Staged, UpdateState.Downloading)) return@launch
            try {
                install(app, File(app.cacheDir, "update.apk"))
            } catch (_: Exception) {
                settle(UpdateState.Failed)
            }
        }
    }

    private fun settle(result: UpdateState) {
        mutable.value = result
        if (result == UpdateState.UpToDate || result == UpdateState.Failed) {
            feedback =
                scope.launch {
                    delay(FEEDBACK)
                    mutable.compareAndSet(result, UpdateState.Idle)
                }
        }
    }

    private fun skip(context: Context) {
        File(context.cacheDir, "update.apk").delete()
        val prefs = prefs(context)
        prefs.edit { putString("skip", prefs.getString("key", "")) }
    }

    private fun check(app: Context, asked: Boolean) {
        val current = mutable.value
        if (current == UpdateState.Checking || current == UpdateState.Downloading || current is UpdateState.Installing) return
        if (!mutable.compareAndSet(current, UpdateState.Checking)) return
        feedback?.cancel()
        scope.launch {
            try {
                if (asked) prefs(app).edit { remove("checked").remove("skip").remove("asked").remove("etag") }
                val result = fetch(app, asked)
                if (result != null) {
                    settle(if (!asked && result == UpdateState.UpToDate) UpdateState.Idle else result)
                    if (result == UpdateState.Staged && !visible) installStaged(app)
                }
            } catch (_: Exception) {
                settle(if (asked) UpdateState.Failed else UpdateState.Idle)
            }
        }
    }

    private fun fetch(
        context: Context,
        asked: Boolean,
    ): UpdateState? {
        val file = File(context.cacheDir, "update.apk")
        val prefs = prefs(context)
        val now = System.currentTimeMillis()
        if (asked || !newer(context, file)) {
            file.delete()
            if (now - prefs.getLong("checked", 0) < HOUR) return UpdateState.UpToDate
            prefs.edit { putLong("checked", now) }
            val release = release(prefs) ?: return UpdateState.UpToDate
            if (release.url == null || release.key == prefs.getString("skip", "") || (release.sha256 != null && release.sha256 == sha256(File(context.applicationInfo.sourceDir)))) {
                prefs.edit { putString("etag", release.etag) }
                return UpdateState.UpToDate
            }
            mutable.compareAndSet(UpdateState.Checking, UpdateState.Downloading)
            val part = File(context.cacheDir, "update.apk.part")
            download(part, release.url, release.sha256)
            if (!part.renameTo(file)) {
                part.delete()
                throw IOException()
            }
            prefs.edit { putString("etag", release.etag).putString("key", release.key) }
            if (!newer(context, file)) {
                skip(context)
                return UpdateState.UpToDate
            }
        } else if (visible && now - prefs.getLong("asked", 0) < HOUR) {
            return UpdateState.Idle
        }
        if (visible && !asked && silent(context)) return UpdateState.Staged
        if (visible) prefs.edit { putLong("asked", now) }
        mutable.compareAndSet(UpdateState.Checking, UpdateState.Downloading)
        install(context, file)
        return null
    }

    private fun release(prefs: SharedPreferences): Release? {
        val connection = URL(latest).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 10_000
            connection.readTimeout = 30_000
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            connection.setRequestProperty("User-Agent", "parale/${BuildConfig.VERSION_NAME}")
            prefs.getString("etag", null)?.takeIf { it.isNotEmpty() }?.let { connection.setRequestProperty("If-None-Match", it) }
            val code = connection.responseCode
            if (code == HttpURLConnection.HTTP_NOT_MODIFIED || code == HttpURLConnection.HTTP_NOT_FOUND) return null
            if (code != HttpURLConnection.HTTP_OK) throw IOException()
            val json = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            val assets = json.optJSONArray("assets")
            val apk = assets?.let { a -> (0 until a.length()).map { a.getJSONObject(it) }.firstOrNull { it.optString("name").endsWith(".apk") } }
            val digest = apk?.optString("digest")?.takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:")?.lowercase()
            return Release(
                etag = connection.getHeaderField("ETag").orEmpty(),
                url = apk?.optString("browser_download_url")?.takeIf { it.startsWith("https://") },
                sha256 = digest,
                key = digest ?: "${apk?.optLong("id")}:${apk?.optString("updated_at")}",
            )
        } finally {
            connection.disconnect()
        }
    }

    private fun download(
        file: File,
        url: String,
        sha256: String?,
    ) {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 10_000
            connection.readTimeout = 30_000
            connection.setRequestProperty("Accept", "application/octet-stream")
            connection.setRequestProperty("User-Agent", "parale/${BuildConfig.VERSION_NAME}")
            if (connection.responseCode != HttpURLConnection.HTTP_OK) throw IOException()
            file.outputStream().use { out -> connection.inputStream.use { it.copyTo(out, 65_536) } }
            if (sha256 != null && sha256(file) != sha256) throw IOException()
        } catch (e: Exception) {
            file.delete()
            throw e
        } finally {
            connection.disconnect()
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(65_536)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun prefs(context: Context) = context.getSharedPreferences("update", Context.MODE_PRIVATE)

    private fun silent(context: Context) = context.packageManager.getInstallSourceInfo(context.packageName).installingPackageName == context.packageName

    private fun newer(
        context: Context,
        file: File,
    ): Boolean {
        if (!file.exists()) return false
        val flags = PackageManager.PackageInfoFlags.of(0)
        val archive = context.packageManager.getPackageArchiveInfo(file.path, flags) ?: return false
        val current = context.packageManager.getPackageInfo(context.packageName, flags)
        return archive.packageName == context.packageName && archive.longVersionCode > current.longVersionCode
    }

    private fun install(
        context: Context,
        file: File,
    ) {
        val installer = context.packageManager.packageInstaller
        val params =
            PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(context.packageName)
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { session ->
                session.openWrite("base.apk", 0, file.length()).use { out ->
                    file.inputStream().use { it.copyTo(out) }
                    session.fsync(out)
                }
                val done = Intent(context, UpdateInstalledReceiver::class.java)
                mutable.value = UpdateState.Installing(id)
                session.commit(PendingIntent.getBroadcast(context, id, done, PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT).intentSender)
            }
        } catch (e: Exception) {
            installer.abandonSession(id)
            throw e
        }
    }

    fun received(context: Context, intent: Intent) {
        val id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        if (id < 0) return
        val current = mutable.value
        if (current != UpdateState.Idle && current != UpdateState.Installing(id)) return
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_SUCCESS, PackageInstaller.STATUS_FAILURE_ABORTED -> mutable.value = UpdateState.Idle

            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                if (visible && confirm != null && runCatching { context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) return
                runCatching { context.packageManager.packageInstaller.abandonSession(id) }
                mutable.value = UpdateState.Idle
            }

            else -> {
                skip(context)
                settle(UpdateState.Failed)
            }
        }
    }
}

class UpdateInstalledReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Updater.received(context, intent)
}

class UpdateReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) File(context.cacheDir, "update.apk").delete()
    }
}
