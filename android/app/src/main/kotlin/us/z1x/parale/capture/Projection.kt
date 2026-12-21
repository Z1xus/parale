package us.z1x.parale.capture

import us.z1x.parale.core.ShotRecord

internal fun previewToShot(shot: ShotRecord, width: Int, height: Int, orientation: Int): DoubleArray {
    val swap = orientation == 90 || orientation == 270
    val scale = minOf(
        shot.width.toDouble() / (if (swap) height else width),
        shot.height.toDouble() / (if (swap) width else height),
    )
    val cx = (shot.width - 1) * 0.5
    val cy = (shot.height - 1) * 0.5
    val x = (width - 1) * 0.5 * scale
    val y = (height - 1) * 0.5 * scale
    return when (orientation) {
        0 -> doubleArrayOf(scale, 0.0, cx - x, 0.0, scale, cy - y)
        90 -> doubleArrayOf(0.0, scale, cx - y, -scale, 0.0, cy + x)
        180 -> doubleArrayOf(-scale, 0.0, cx + x, 0.0, -scale, cy + y)
        270 -> doubleArrayOf(0.0, -scale, cx + y, scale, 0.0, cy - x)
        else -> error("Invalid shot orientation")
    }
}
