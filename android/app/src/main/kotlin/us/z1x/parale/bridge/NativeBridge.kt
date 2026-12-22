package us.z1x.parale.bridge

import java.nio.ByteBuffer

interface ZipProgressCallback {
    fun onProgress(entryIndex: Int, totalEntries: Int, bytesWritten: Long, totalBytes: Long)
}

object NativeBridge {
    init {
        System.loadLibrary("parale")
    }

    external fun imuRecordBytes(): Int

    external fun envRecordBytes(): Int

    external fun startImuSession(imuOutPath: String, envOutPath: String, maxRateHz: Int, useDirectChannel: Boolean, recordMag: Boolean, recordBaro: Boolean): Long

    external fun stopImuSession(handle: Long): LongArray

    external fun pollMotionState(handle: Long, outFloats: FloatArray): Boolean

    external fun getImuBytesWritten(handle: Long): Long

    external fun writeCompressedDng(
        rawBuffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelFormat: Int,
        whiteLevel: Int,
        blackLevels: IntArray,
        cfaPattern: Int,
        colorMatrix1: FloatArray,
        neutralRgb: FloatArray,
        exposureNs: Long,
        iso: Int,
        focalLengthMm: Float,
        aperture: Float,
        orientation: Int,
        lossless: Boolean,
        outPath: String,
    ): Long

    external fun scoreSharpnessLuma(yPlane: ByteBuffer, width: Int, height: Int, rowStride: Int): Float

    external fun createTracker(): Long

    external fun freeTracker(handle: Long)

    external fun track(
        handle: Long,
        y: ByteBuffer,
        width: Int,
        height: Int,
        stride: Int,
        reset: Boolean,
        maxEdge: Int,
        maxPoints: Int,
        out: FloatArray,
    ): Int

    external fun packStoreZip(entries: Array<String>, srcPaths: Array<String>, outZipPath: String, progressCallback: ZipProgressCallback?): Long

    external fun compressFileGzip(srcPath: String, dstPath: String): Long

    external fun buildContactSheetRgba(pixels: ByteBuffer, tileW: Int, tileH: Int, cols: Int, rows: Int, ids: Array<String>): Boolean
}
