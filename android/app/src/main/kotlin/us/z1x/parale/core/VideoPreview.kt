package us.z1x.parale.core

import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import androidx.core.graphics.scale
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.math.roundToInt

private class VideoSource(video: File) : MediaDataSource() {
    private val source = RandomAccessFile(video, "r")

    override fun getSize() = source.length()

    @Synchronized
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        source.seek(position)
        return source.read(buffer, offset, size)
    }

    override fun close() = source.close()
}

internal fun writeVideoPreview(video: File, target: Int, out: File): File? {
    if (target <= 0 || !video.isFile) return null
    return runCatching {
        VideoSource(video).use { source ->
            MediaMetadataRetriever().use { reader ->
                reader.setDataSource(source)
                val rotation = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                val width = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                val height = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                var frame = runCatching { reader.getScaledFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, target, target) }.getOrNull()
                    ?: reader.getFrameAtIndex(0) ?: return null
                try {
                    if (rotation % 180 != 0 && width != height && (frame.width > frame.height) == (width > height)) {
                        val matrix = Matrix().apply { setRotate(rotation.toFloat()) }
                        frame = Bitmap.createBitmap(frame, 0, 0, frame.width, frame.height, matrix, true).also { frame.recycle() }
                    }
                    val scale = target.toFloat() / maxOf(frame.width, frame.height)
                    if (scale < 1f) {
                        frame = frame.scale((frame.width * scale).roundToInt(), (frame.height * scale).roundToInt()).also { frame.recycle() }
                    }
                    frame.writePreview(out)
                    out
                } finally {
                    frame.recycle()
                }
            }
        }
    }.getOrNull()
}

internal fun Bitmap.writePreview(out: File) {
    out.parentFile?.mkdirs()
    val tmp = File(out.path + ".tmp")
    try {
        tmp.outputStream().use { if (!compress(Bitmap.CompressFormat.WEBP_LOSSY, 90, it)) throw IOException() }
        Files.move(tmp.toPath(), out.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        tmp.delete()
    }
}
