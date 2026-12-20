package us.z1x.parale.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import us.z1x.parale.BuildConfig
import us.z1x.parale.core.UpdateState

private const val HOUR = 3_600_000L

private class Release(
    val etag: String,
    val url: String?,
    val sha256: String?,
    val key: String,
)

object Updater {
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val latest = "https://api.github.com/repos/${BuildConfig.GITHUB_REPO}/releases/latest"
    internal val mutable = MutableStateFlow(UpdateState.IDLE)

    val state: StateFlow<UpdateState> = mutable.asStateFlow()
    val visible = MutableStateFlow(false)

    fun check(context: Context) {
        val app = context.applicationContext
        if (app.getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean("autoUpdates", true)) scope.launch { run(app, false) }
    }

    fun now(
        context: Context,
        asked: Boolean = true,
    ) {
        val app = context.applicationContext
        prefs(app).edit().remove("checked").remove("skip").remove("asked").remove("etag").apply()
        if (asked) mutable.value = UpdateState.CHECKING
        scope.launch { run(app, asked) }
    }

    fun closed(context: Context) {
        val app = context.applicationContext
        scope.launch {
            try {
                synchronized(lock) {
                    val file = File(app.cacheDir, "update.apk")
                    if (!visible.value && silent(app) && newer(app, file)) install(app, file)
                }
            } catch (_: Exception) {
            }
        }
    }

    fun skip(context: Context) {
        File(context.cacheDir, "update.apk").delete()
        val prefs = prefs(context)
        prefs.edit().putString("skip", prefs.getString("key", "")).apply()
    }

    private fun run(
        context: Context,
        asked: Boolean,
    ) {
        if (asked) mutable.value = UpdateState.CHECKING
        val result =
            try {
                synchronized(lock) { fetch(context, asked) }
            } catch (_: Exception) {
                UpdateState.FAILED
            }
        if (asked) mutable.value = result
    }

    private fun fetch(
        context: Context,
        asked: Boolean,
    ): UpdateState {
        val file = File(context.cacheDir, "update.apk")
        val prefs = prefs(context)
        val now = System.currentTimeMillis()
        val visible = visible.value
        if (!newer(context, file)) {
            file.delete()
            if (now - prefs.getLong("checked", 0) < HOUR) return UpdateState.UP_TO_DATE
            prefs.edit().putLong("checked", now).apply()
            val release = release(prefs) ?: return UpdateState.UP_TO_DATE
            if (release.url == null || release.key == prefs.getString("skip", "") || (release.sha256 != null && release.sha256 == sha256(File(context.applicationInfo.sourceDir)))) {
                prefs.edit().putString("etag", release.etag).apply()
                return UpdateState.UP_TO_DATE
            }
            mutable.compareAndSet(UpdateState.CHECKING, UpdateState.DOWNLOADING)
            download(file, release.url, release.sha256)
            prefs.edit().putString("etag", release.etag).putString("key", release.key).apply()
            if (!newer(context, file)) {
                skip(context)
                return UpdateState.UP_TO_DATE
            }
        } else if (visible && now - prefs.getLong("asked", 0) < HOUR) {
            return UpdateState.IDLE
        }
        if (visible && !asked && silent(context)) return UpdateState.IDLE
        if (visible) prefs.edit().putLong("asked", now).apply()
        mutable.compareAndSet(UpdateState.CHECKING, UpdateState.DOWNLOADING)
        install(context, file)
        return UpdateState.DOWNLOADING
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
                session.commit(PendingIntent.getBroadcast(context, id, done, PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT).intentSender)
            }
        } catch (e: Exception) {
            installer.abandonSession(id)
            throw e
        }
    }
}

class UpdateInstalledReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_SUCCESS -> Unit
            PackageInstaller.STATUS_FAILURE_ABORTED -> Updater.mutable.compareAndSet(UpdateState.DOWNLOADING, UpdateState.IDLE)
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                if (!Updater.visible.value) {
                    Updater.mutable.compareAndSet(UpdateState.DOWNLOADING, UpdateState.IDLE)
                    return context.packageManager.packageInstaller.abandonSession(intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1))
                }
                val confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                if (confirm == null) {
                    Updater.mutable.value = UpdateState.IDLE
                    return
                }
                context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            else -> {
                Updater.mutable.compareAndSet(UpdateState.DOWNLOADING, UpdateState.FAILED)
                Updater.skip(context)
            }
        }
    }
}

class UpdateReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) File(context.cacheDir, "update.apk").delete()
    }
}
