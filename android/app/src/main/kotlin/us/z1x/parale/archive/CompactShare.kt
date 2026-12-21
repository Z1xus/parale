package us.z1x.parale.archive

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject

internal fun compactShare(source: File, cache: File): File {
    val folder = File(cache, "shares").apply { mkdirs() }
    val output = File(folder, "${source.nameWithoutExtension}_compact.zip")
    val temp = File(folder, "${output.name}.tmp")
    folder.listFiles()?.filter { it.lastModified() < System.currentTimeMillis() - 86_400_000 }?.forEach { it.delete() }
    try {
        ZipFile(source).use { zip ->
            val manifest = JSONObject(zip.getInputStream(zip.getEntry("manifest.json")).bufferedReader().use { it.readText() })
            val shots = manifest.getJSONArray("shots")
            val videos = manifest.getJSONArray("videos")
            val entries = zip.entries().asSequence().filterNot { it.isDirectory }.associateBy { it.name }
            val excluded = entries.keys.filterTo(mutableSetOf()) {
                it.startsWith("raw/") || it.startsWith("stills/") || it.startsWith("previews/") ||
                    it.endsWith(".mp4") || it.startsWith("depth/") && it.endsWith(".jpg")
            }
            var budget = 45L * 1024 * 1024 - entries.values.sumOf { if (it.name in excluded) 0L else it.size }
            fun include(item: JSONObject, field: String): Boolean {
                val path = item.optString(field)
                val entry = entries[path] ?: return false
                if (entry.size > budget || !excluded.remove(path)) return false
                budget -= entry.size
                return true
            }
            val ranked = rankedShots(shots)
            for (shot in ranked) include(shot, "preview_path")
            for (i in 0 until videos.length()) include(videos.getJSONObject(i), "preview_path")
            val chosen = mutableListOf<String>()
            for (shot in ranked) {
                if (include(shot, "raw_path") || include(shot, "heic_path")) chosen += shot.getString("id")
            }
            val depth = manifest.optJSONObject("depth")?.optJSONArray("frames")
            if (depth != null) {
                for (i in 0 until depth.length()) {
                    val frame = depth.getJSONObject(i)
                    if (!include(frame, "color_path")) frame.put("color_path", JSONObject.NULL)
                }
            }
            if (excluded.isEmpty()) return source
            check(chosen.isNotEmpty() || depth != null || entries.keys.any { it !in excluded && (it.startsWith("previews/") || it.endsWith(".strip.webp")) })
            val omitted = JSONArray()
            for (name in excluded) {
                val entry = entries.getValue(name)
                omitted.put(JSONObject().put("path", name).put("bytes", entry.size).put("crc32", entry.crc))
            }
            for (shot in ranked) {
                for (key in listOf("raw_path", "heic_path", "preview_path")) {
                    if (shot.optString(key) in excluded) shot.put(key, JSONObject.NULL)
                }
            }
            for (i in 0 until videos.length()) {
                val video = videos.getJSONObject(i).put("video_path", JSONObject.NULL)
                if (video.optString("preview_path") in excluded) video.put("preview_path", JSONObject.NULL)
            }
            manifest.put("share", JSONObject().put("original_shots", JSONArray(chosen)).put("omitted", omitted))
            if (chosen.isNotEmpty()) manifest.optJSONObject("analysis")?.put("recommended_shots", JSONArray(chosen))
            ZipOutputStream(temp.outputStream().buffered(262144)).use { out ->
                for ((name, value) in listOf("AGENTS.md" to archiveGuide(manifest), "manifest.json" to manifest.toString(2))) {
                    out.putNextEntry(ZipEntry(name))
                    out.write(value.toByteArray())
                    out.closeEntry()
                }
                for ((name, entry) in entries) {
                    if (name in excluded || name == "manifest.json" || name == "AGENTS.md") continue
                    out.putNextEntry(ZipEntry(name).apply {
                        method = ZipEntry.STORED
                        size = entry.size
                        crc = entry.crc
                    })
                    zip.getInputStream(entry).use { it.copyTo(out, 65536) }
                    out.closeEntry()
                }
            }
        }
        Files.move(temp.toPath(), output.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        return output
    } finally {
        temp.delete()
    }
}
