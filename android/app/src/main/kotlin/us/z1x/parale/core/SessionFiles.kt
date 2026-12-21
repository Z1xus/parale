package us.z1x.parale.core

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

class SessionFiles(val root: File, val id: String) {
    val dir = File(root, "work_$id")
    val archive = File(root, "parale_$id.zip")
    val meta = File(root, "parale_$id.meta.json")
    val thumbs = File(root.parentFile, "thumbs/$id")
    val state = File(dir, "state.json")
    val imu = File(dir, "imu.bin")
    val env = File(dir, "env.bin")
    val tracks = File(dir, "tracks.bin")
    val calibration = File(dir, "calibration.json")
    val planes = File(dir, "depth/planes.json")

    fun raw(name: String) = File(dir, "raw/$name.dng")
    fun still(name: String, ext: String) = File(dir, "stills/$name.$ext")
    fun preview(name: String) = File(dir, "previews/$name.webp")
    fun metadata(name: String) = File(dir, "meta/$name.json")
    fun video(name: String) = File(dir, "video/$name.mp4")
    fun frames(name: String) = File(dir, "video/$name.frames.bin")
    fun depth(name: String) = File(dir, "depth/$name.depth16.gz")
    fun confidence(name: String) = File(dir, "depth/$name.conf8.gz")
}

const val FRAME_BYTES = 3 * Long.SIZE_BYTES + Float.SIZE_BYTES + Int.SIZE_BYTES

internal fun writeAtomic(
    file: File,
    text: String,
) {
    val tmp = File(file.path + ".tmp")
    tmp.outputStream().use {
        it.write(text.toByteArray())
        it.fd.sync()
    }
    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
}
