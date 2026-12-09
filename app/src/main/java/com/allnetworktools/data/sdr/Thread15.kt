package com.allnetworktools.data.sdr

/**
 * Thread and WirelessHART, the two other networks on the 2.4 GHz O-QPSK PHY of IEEE 802.15.4, read as far as a
 * sniffer can without keys. Ported from OnAir (GPL-3).
 *
 * Thread: beacons (protocol id 3: network name, extended PAN ID, version) and, in frames sent without MAC security,
 * the 6LoWPAN headers (mesh, fragments, IPHC with the UDP ports) and what the port says (MLE 19788 with its command,
 * CoAP 5683, Thread management 61631, joiner 1000, Matter 5540).
 *
 * WirelessHART (IEC 62591): an 802.15.4 header of fixed shape (0x41, address specifier 0x88/0x8C/0xC8/0xCC), then the
 * DLPDU specifier (priority, key, packet type: ACK, Advertise, Keep-Alive, Disconnect, Data), a keyed MIC and the FCS.
 */
object Thread15 {
    private fun le16(d: ByteArray, o: Int) = (d[o].toInt() and 0xFF) or ((d[o + 1].toInt() and 0xFF) shl 8)
    private fun le64(d: ByteArray, o: Int): Long { var v = 0L; for (i in 7 downTo 0) v = (v shl 8) or (d[o + i].toLong() and 0xFF); return v }
    private fun u(d: ByteArray, i: Int) = d[i].toInt() and 0xFF
    private fun hex(d: ByteArray, from: Int, n: Int) = (from until from + n).joinToString("") { "%02X".format(u(d, it)) }

    /** A Thread beacon payload (the MAC payload of a beacon frame): its text, or null. */
    fun beacon(p: ByteArray, permit: Boolean?): String? {
        val pl = p.size
        if (pl < 26 || u(p, pl - 26) != 3) return null
        val q = pl - 26
        val name = (0 until 16).map { u(p, q + 2 + it) }.takeWhile { it != 0 }.joinToString("") { if (it in 32..126) it.toChar().toString() else "?" }
        return "Thread beacon, network \"$name\", ext PAN ${hex(p, q + 18, 8)}, version ${u(p, q + 1) shr 4}" + if (permit == true) ", joining open" else ""
    }

    private fun mleCommand(c: Int) = when (c) {
        0 -> "Link Request"; 1 -> "Link Accept"; 2 -> "Link Accept and Request"; 3 -> "Link Reject"; 4 -> "Advertisement"; 5 -> "Update"
        6 -> "Update Request"; 7 -> "Data Request"; 8 -> "Data Response"; 9 -> "Parent Request"; 10 -> "Parent Response"; 11 -> "Child ID Request"
        12 -> "Child ID Response"; 13 -> "Child Update Request"; 14 -> "Child Update Response"; 15 -> "Announce"; 16 -> "Discovery Request"
        17 -> "Discovery Response"; else -> "command $c"
    }

    private fun service(port: Int) = when (port) { 19788 -> "MLE"; 5683 -> "CoAP"; 61631 -> "Thread management"; 1000 -> "Thread joiner"; 5540 -> "Matter"; else -> null }

    /** The 6LoWPAN headers of an unsecured data frame's MAC payload: Thread's text, or null when it is not 6LoWPAN. */
    fun lowpan(p: ByteArray): String? {
        val pl = p.size
        var i = 0
        val what = StringBuilder()
        var any = false
        while (i < pl) {
            val d0 = u(p, i)
            if (d0 shr 6 == 2) {
                val v = (d0 shr 5) and 1; val f = (d0 shr 4) and 1
                var k = 1
                var hops = d0 and 15
                if (hops == 15) { if (pl < i + 2) return null; hops = u(p, i + 1); k = 2 }
                val a1 = if (v == 1) 2 else 8; val a2 = if (f == 1) 2 else 8
                if (pl < i + k + a1 + a2) return null
                i += k + a1 + a2; any = true
                what.append("mesh ($hops hops), ")
                continue
            }
            if (d0 shr 3 == 0x18 || d0 shr 3 == 0x1C) {
                val first = d0 shr 3 == 0x18
                if (pl < i + if (first) 4 else 5) return null
                val size = ((d0 and 7) shl 8) or u(p, i + 1)
                any = true
                what.append("fragment $size bytes${if (first) ", first" else ""}, ")
                if (!first) return "Thread 6LoWPAN " + what.toString().trimEnd(',', ' ')
                i += 4
                continue
            }
            break
        }
        if (i < pl && u(p, i) shr 5 == 3 && pl >= i + 2) {
            val b0 = u(p, i); val b1 = u(p, i + 1)
            i += 2
            val tf = (b0 shr 3) and 3; val nh = (b0 shr 2) and 1; val hlim = b0 and 3
            val cid = (b1 shr 7) and 1; val sac = (b1 shr 6) and 1; val sam = (b1 shr 4) and 3; val m = (b1 shr 3) and 1; val dac = (b1 shr 2) and 1; val dam = b1 and 3
            if (cid == 1) i++
            i += when (tf) { 0 -> 4; 1 -> 3; 2 -> 1; else -> 0 }
            var next = -1
            if (nh == 0) { if (i < pl) next = u(p, i); i++ }
            if (hlim == 0) i++
            i += if (sac == 1) (when (sam) { 1 -> 8; 2 -> 2; else -> 0 }) else (when (sam) { 0 -> 16; 1 -> 8; 2 -> 2; else -> 0 })
            i += if (m == 0) (if (dac == 1) when (dam) { 1 -> 8; 2 -> 2; else -> 0 } else when (dam) { 0 -> 16; 1 -> 8; 2 -> 2; else -> 0 })
                 else (if (dac == 1) (if (dam == 0) 6 else 0) else when (dam) { 0 -> 16; 1 -> 6; 2 -> 4; else -> 1 })
            if (i > pl) return "Thread 6LoWPAN IPHC (cut short)"
            what.append("IPHC")
            var sp = -1; var dp = -1
            if (nh == 1 && i < pl && u(p, i) and 0xF8 == 0xF0) {
                val c = (u(p, i) shr 2) and 1; val pp = u(p, i) and 3
                i++
                when {
                    pp == 0 && i + 4 <= pl -> { sp = (u(p, i) shl 8) or u(p, i + 1); dp = (u(p, i + 2) shl 8) or u(p, i + 3); i += 4 }
                    pp == 1 && i + 3 <= pl -> { sp = (u(p, i) shl 8) or u(p, i + 1); dp = 0xF000 or u(p, i + 2); i += 3 }
                    pp == 2 && i + 3 <= pl -> { sp = 0xF000 or u(p, i); dp = (u(p, i + 1) shl 8) or u(p, i + 2); i += 3 }
                    pp == 3 && i + 1 <= pl -> { sp = 0xF0B0 or (u(p, i) shr 4); dp = 0xF0B0 or (u(p, i) and 15); i += 1 }
                }
                if (c == 0) i += 2
            } else if (nh == 0 && next == 17 && i + 8 <= pl) { sp = (u(p, i) shl 8) or u(p, i + 1); dp = (u(p, i + 2) shl 8) or u(p, i + 3); i += 8 }
            if (sp >= 0) {
                val svc = service(dp) ?: service(sp)
                what.append(", UDP $sp > $dp").append(svc?.let { " $it" } ?: "")
                if ((sp == 19788 || dp == 19788) && i < pl) {
                    when {
                        u(p, i) == 0xFF && i + 1 < pl -> what.append(", ${mleCommand(u(p, i + 1))} (not secured)")
                        u(p, i) == 0 -> what.append(", secured")
                    }
                }
            }
            return "Thread 6LoWPAN " + what
        }
        return if (any) "Thread 6LoWPAN " + what.toString().trimEnd(',', ' ') else null
    }

    private fun priority(p: Int) = when (p) { 3 -> "command"; 2 -> "process data"; 1 -> "normal"; else -> "alarm" }

    /** A WirelessHART DLPDU (the whole PSDU, FCS included): its text, or null when it is not one. */
    fun whart(d: ByteArray): String? {
        val n = d.size
        if (n < 16 || u(d, 0) != 0x41) return null
        val asp = u(d, 1)
        if (asp != 0x88 && asp != 0x8C && asp != 0xC8 && asp != 0xCC) return null
        val dLong = asp and 0x04 != 0; val sLong = asp and 0x40 != 0
        val dl = if (dLong) 8 else 2; val sl = if (sLong) 8 else 2
        val hdr = 5 + dl + sl
        if (n < hdr + 1 + 4 + 2) return null
        val seq = u(d, 2); val net = le16(d, 3)
        val dst = if (dLong) "%016X".format(le64(d, 5)) else le16(d, 5).let { if (it == 0xFFFF) "broadcast" else "0x%04X".format(it) }
        val src = if (sLong) "%016X".format(le64(d, 5 + dl)) else "0x%04X".format(le16(d, 5 + dl))
        val spec = u(d, hdr)
        if (spec and 0xC0 != 0) return null
        val prio = (spec shr 4) and 3; val joinKey = spec and 8 == 0; val type = spec and 7
        val at = hdr + 1
        val len = n - 2 - 4 - at
        val text = when (type) {
            0 -> if (len > 4) return null else "ACK to $dst"
            2 -> if (len != 0) return null else "Keep-Alive $src > $dst"
            3 -> if (len != 0) return null else "Disconnect from $src"
            1 -> {
                if (dst != "broadcast" || len < 8) return null
                var asn = 0L
                for (k in 4 downTo 0) asn = (asn shl 8) or u(d, at + k).toLong()
                val mapBits = u(d, at + 6); val mapBytes = (mapBits + 7) / 8
                if (mapBits !in 1..16 || len < 7 + mapBytes) return null
                val map = if (mapBytes == 1) u(d, at + 7) else le16(d, at + 7)
                val diff = ((asn - seq) and 0xFF).toInt()
                if (!(diff == 0 || diff == 1 || diff == 0xFF) || asn shr 36 != 0L || map == 0 || map and 0x8000 != 0) return null
                "Advertise: ASN $asn, ${Integer.bitCount(map)} channels, from $src"
            }
            7 -> "Data (${priority(prio)}) $src > $dst, encrypted"
            else -> return null
        }
        return "WirelessHART net 0x%04X: %s%s".format(net, text, if (joinKey) ", join key" else "")
    }
}
