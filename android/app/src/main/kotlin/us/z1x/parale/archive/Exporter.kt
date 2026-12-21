package us.z1x.parale.archive

import android.app.Activity
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import java.io.File
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import us.z1x.parale.core.ExportProgress
import us.z1x.parale.core.SessionSummary
import us.z1x.parale.core.SettingsStore

class Exporter(private val context: Context, private val scope: CoroutineScope, private val settings: SettingsStore) {
    private val mutable = MutableStateFlow<ExportProgress>(ExportProgress.Idle)
    val progress = mutable.asStateFlow()

    internal fun begin(): Boolean {
        val current = mutable.value
        return current !is ExportProgress.Writing && mutable.compareAndSet(current, ExportProgress.Writing(0, 0))
    }

    internal fun write(zip: File, exportTreeUri: String): String? {
        val total = zip.length()
        mutable.value = ExportProgress.Writing(0, total)
        val resolver = context.contentResolver
        val tree = exportTreeUri.isNotBlank()
        var target: Uri? = null
        try {
            check(total > 0)
            val (folder, uri) =
                if (tree) {
                    val treeUri = exportTreeUri.toUri()
                    val parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))
                    (displayName(parent) ?: "Files") to (DocumentsContract.createDocument(resolver, parent, "application/zip", zip.name) ?: throw IOException())
                } else {
                    val values =
                        ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, zip.name)
                            put(MediaStore.Downloads.MIME_TYPE, "application/zip")
                            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/parale")
                            put(MediaStore.Downloads.IS_PENDING, 1)
                        }
                    "Downloads/parale" to (resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IOException())
                }
            target = uri
            (resolver.openOutputStream(uri, "w") ?: throw IOException()).use { out ->
                zip.inputStream().use { input ->
                    val buffer = ByteArray(262_144)
                    var done = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        done += n
                        if (done == total || done % 2097152L < n) mutable.value = ExportProgress.Writing(done, total)
                    }
                    check(done == total)
                }
            }
            if (!tree) check(resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null) > 0)
            val label = "$folder/${displayName(uri) ?: zip.name}"
            mutable.value = ExportProgress.Saved(label)
            return uri.toString()
        } catch (e: Exception) {
            target?.let { uri ->
                runCatching { if (tree) DocumentsContract.deleteDocument(resolver, uri) else resolver.delete(uri, null, null) }
            }
            mutable.value = ExportProgress.Failed("Couldn't save the scan. Check free space and try again.")
            if (e is CancellationException) throw e
            return null
        }
    }

    fun shareSession(
        activityContext: Context,
        summary: SessionSummary,
    ) {
        val source = File(summary.zipPath ?: return)
        if (!settings.state.value.compactShare) return share(activityContext, source)
        if (!begin()) return
        scope.launch {
            try {
                val file = withContext(Dispatchers.IO) { compactShare(source, context.cacheDir) }
                mutable.value = ExportProgress.Idle
                share(activityContext, file)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                mutable.value = ExportProgress.Failed("Could not prepare the compact copy")
            }
        }
    }

    private fun share(activityContext: Context, file: File) {
        val uri = FileProvider.getUriForFile(activityContext, "${activityContext.packageName}.fileprovider", file)
        val send =
            Intent(Intent.ACTION_SEND)
                .setType("application/zip")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .apply { clipData = ClipData.newRawUri(file.name, uri) }
        val chooser = Intent.createChooser(send, null)
        if (activityContext !is Activity) chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        activityContext.startActivity(chooser)
    }

    fun resetProgress() {
        val current = mutable.value
        if (current !is ExportProgress.Writing) mutable.compareAndSet(current, ExportProgress.Idle)
    }

    private fun displayName(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull()
}
