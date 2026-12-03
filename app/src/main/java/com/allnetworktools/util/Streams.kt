package com.allnetworktools.util

import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Up to [max] bytes, fewer when the stream ends first. InputStream.readNBytes(int) does the same, but only from
 * Android 13 (API 33): on Android 12 it does not exist.
 */
fun InputStream.readAtMost(max: Int): ByteArray {
    val out = ByteArrayOutputStream(minOf(max, 8192))
    val buf = ByteArray(8192)
    while (out.size() < max) {
        val n = read(buf, 0, minOf(buf.size, max - out.size()))
        if (n < 0) break
        out.write(buf, 0, n)
    }
    return out.toByteArray()
}
