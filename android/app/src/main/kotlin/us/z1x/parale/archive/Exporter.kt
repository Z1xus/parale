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
import java.io.File
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import us.z1x.parale.core.ExportProgress
import us.z1x.parale.core.SessionSummary

class Exporter(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutable = MutableStateFlow(ExportProgress())

    val progress: StateFlow<ExportProgress> = mutable.asStateFlow()

    fun exportToFiles(
        summary: SessionSummary,
        exportTreeUri: String,
        keepLocal: Boolean,
        onDone: (savedUri: String) -> Unit,
    ) {
        val zip = File(summary.zipPath ?: return)
        if (mutable.value.active) return
        val total = zip.length()
        mutable.value = ExportProgress(active = true, bytesTotal = total)
        scope.launch {
            val resolver = context.contentResolver
            val tree = exportTreeUri.isNotBlank()
            var target: Uri? = null
            try {
                val (folder, uri) =
                    if (tree) {
                        val treeUri = Uri.parse(exportTreeUri)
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
                            mutable.value = ExportProgress(active = true, bytesDone = done, bytesTotal = total)
                        }
                    }
                }
                if (!tree) resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
                val label = "$folder/${displayName(uri) ?: zip.name}"
                if (!keepLocal) {
                    zip.delete()
                    File(zip.parentFile, "parale_${summary.id}.meta.json").delete()
                    File(context.filesDir, "thumbs/${summary.id}").deleteRecursively()
                }
                mutable.value = ExportProgress(bytesDone = total, bytesTotal = total, done = true, savedLabel = label)
                withContext(Dispatchers.Main) { onDone(uri.toString()) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                target?.let { uri ->
                    runCatching { if (tree) DocumentsContract.deleteDocument(resolver, uri) else resolver.delete(uri, null, null) }
                }
                mutable.value = ExportProgress(bytesTotal = total, error = "Couldn't save the scan. Check free space and try again.")
            }
        }
    }

    fun shareSession(
        activityContext: Context,
        summary: SessionSummary,
    ) {
        val file = File(summary.zipPath ?: return)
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
        mutable.value = ExportProgress()
    }

    private fun displayName(uri: Uri): String? =
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull()
}
