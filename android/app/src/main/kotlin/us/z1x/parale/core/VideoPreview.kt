package us.z1x.parale.core

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import androidx.core.graphics.createBitmap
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
                var frame = runCatching { reader.getScaledFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, target, target) }.getOrNull()
                    ?: reader.getFrameAtIndex(0) ?: return null
                try {
                    frame = reader.upright(frame)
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

internal fun writeVideoStrip(video: File, out: File): Boolean {
    if (!video.isFile) return false
    return runCatching {
        VideoSource(video).use { source ->
            MediaMetadataRetriever().use { reader ->
                reader.setDataSource(source)
                val duration = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.takeIf { it > 0 } ?: return false
                val frames = mutableListOf<Bitmap>()
                try {
                    for (i in 0 until 4) {
                        runCatching { reader.getScaledFrameAtTime(duration * (2 * i + 1) * 125, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 256, 256) }
                            .getOrNull()?.let { frames += reader.upright(it) }
                    }
                    val w = frames.firstOrNull()?.width ?: return false
                    val h = frames[0].height
                    val strip = createBitmap(w * frames.size, h)
                    try {
                        val canvas = Canvas(strip)
                        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
                        frames.forEachIndexed { i, frame -> canvas.drawBitmap(frame, null, Rect(i * w, 0, i * w + w, h), paint) }
                        strip.writePreview(out)
                    } finally {
                        strip.recycle()
                    }
                } finally {
                    frames.forEach { it.recycle() }
                }
            }
        }
    }.isSuccess
}

private fun MediaMetadataRetriever.upright(frame: Bitmap): Bitmap {
    val rotation = extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
    val width = extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
    val height = extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
    if (rotation % 180 == 0 || width == height || (frame.width > frame.height) != (width > height)) return frame
    val matrix = Matrix().apply { setRotate(rotation.toFloat()) }
    return Bitmap.createBitmap(frame, 0, 0, frame.width, frame.height, matrix, true).also { frame.recycle() }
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
