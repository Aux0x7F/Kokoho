package org.tucsoncommunity.kokoho.util

import java.io.IOException
import java.io.InputStream

/** Wraps an [InputStream] and aborts if more than [limit] bytes are read. */
class LimitedInputStream(private val inner: InputStream, private val limit: Long) : InputStream() {
    private var count = 0L

    override fun read(): Int {
        val b = inner.read()
        if (b >= 0 && ++count > limit) throw IOException("Stream exceeded $limit byte limit")
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val r = inner.read(b, off, len)
        if (r > 0) {
            count += r
            if (count > limit) throw IOException("Stream exceeded $limit byte limit")
        }
        return r
    }

    override fun close() = inner.close()
}
