package us.z1x.parale.capture

import java.nio.ByteBuffer

internal class RawPool(private val capacity: Int) {
    private val free = ArrayDeque<ByteBuffer>()
    private var leased = 0

    fun copy(source: ByteBuffer): ByteBuffer? {
        val size = source.remaining()
        val buffer = synchronized(this) {
            if (leased == capacity) return null
            val index = free.indexOfFirst { it.capacity() >= size }
            val slot = if (index >= 0) {
                free.removeAt(index)
            } else {
                if (free.size + leased == capacity) free.removeFirst()
                ByteBuffer.allocateDirect(size)
            }
            leased++
            slot
        }
        try {
            buffer.clear()
            buffer.put(source)
            buffer.flip()
            return buffer
        } catch (e: Exception) {
            release(buffer)
            throw e
        }
    }

    @Synchronized
    fun release(buffer: ByteBuffer) {
        leased--
        free.addLast(buffer)
    }
}
