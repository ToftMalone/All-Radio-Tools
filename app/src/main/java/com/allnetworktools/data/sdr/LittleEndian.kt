package com.allnetworktools.data.sdr

/** Little-endian fields of the 802.15.4 frames (Zigbee, Thread, Wi-SUN). */
internal fun le16(d: ByteArray, o: Int) = (d[o].toInt() and 0xFF) or ((d[o + 1].toInt() and 0xFF) shl 8)
internal fun le64(d: ByteArray, o: Int): Long { var v = 0L; for (i in 7 downTo 0) v = (v shl 8) or (d[o + i].toLong() and 0xFF); return v }
