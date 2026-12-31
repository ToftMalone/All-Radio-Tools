package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin

/**
 * Bluetooth Classic (BR) as it goes over the air (Core, Vol 2 Part B): 79 channels of 1 MHz, a new one for each packet. A
 * packet starts with a 64-bit sync word made from the lower half (LAP) of an address: that of the device leading the
 * link, of the device called, or one common to all for a search. Checked against the specification's sample data.
 */
object BtLink {
    /** The LAP of a general search ("inquiry"), and of a limited one. */
    const val GIAC = 0x9E8B33
    const val LIAC = 0x9E8B00

    private const val PN = 0x83848D96BBCC54FCuL
    /** x^34 + … + 1, 260534236651 in octal. */
    private const val G = 0x585713DA9L

    fun channelHz(ch: Int): Long = 2_402_000_000L + 1_000_000L * ch

    /** The sync word of [lap], first bit on the air highest. */
    fun syncWord(lap: Int): Long {
        val info = IntArray(30) { i ->
            when {
                i < 24 -> (lap ushr i) and 1
                // A Barker sequence with the LAP's last bit, so that the end of the word cannot be mistaken.
                (lap ushr 23) and 1 == 0 -> intArrayOf(0, 0, 1, 1, 0, 1)[i - 24]
                else -> intArrayOf(1, 1, 0, 0, 1, 0)[i - 24]
            }
        }
        val pn = LongArray(64) { ((PN shr it) and 1uL).toLong() }
        var v = 0uL
        val x = LongArray(30) { info[it].toLong() xor pn[34 + it] }
        for (i in 0 until 30) if (x[i] == 1L) v = v or (1uL shl (34 + i))
        for (i in 63 downTo 34) if ((v shr i) and 1uL == 1uL) v = v xor (G.toULong() shl (i - 34))
        var w = 0L
        for (i in 0 until 64) w = (w shl 1) or ((if (i < 34) ((v shr i) and 1uL).toLong() else x[i - 34]) xor pn[i])
        return w
    }

    private val base = syncWord(0)
    /** What each byte of the LAP, as it lies in the received word (first bit highest), changes in the sync word. */
    private val tables = Array(3) { b -> LongArray(256) { v -> syncWord(Integer.reverse(v shl (8 * b)) ushr 8) xor base } }

    /** The LAP in the last bits of a received [word], read as if it were a sync word. */
    fun lapOf(word: Long): Int = Integer.reverse(((word ushr 6) and 0xFFFFFF).toInt()) ushr 8

    /** How many bits [word] is away from the sync word its own LAP bits call for. */
    fun errors(word: Long): Int {
        val raw = ((word ushr 6) and 0xFFFFFF).toInt()
        val s = base xor tables[0][raw and 0xFF] xor tables[1][(raw ushr 8) and 0xFF] xor tables[2][raw ushr 16]
        return java.lang.Long.bitCount(word xor s)
    }

    /** The header's check over its ten bits, for the device part [uap]; its first bit on the air is the lowest. */
    fun hec(data: Int, uap: Int): Int {
        var r = uap
        for (i in 0 until 10) { val fb = ((r ushr 7) xor (data ushr i)) and 1; r = (r shl 1) and 0xFF; if (fb == 1) r = r xor 0xA7 }
        return Integer.reverse(r) ushr 24
    }

    /** The [uap] that makes [hec] right for [data]. */
    fun uapOf(data: Int, hec: Int): Int {
        // The register is linear in its start: run it backwards.
        var r = Integer.reverse(hec) ushr 24
        for (i in 9 downTo 0) {
            val fb = r and 1
            if (fb == 1) r = r xor 0xA7
            r = (r ushr 1) or (((fb xor (data ushr i)) and 1) shl 7)
        }
        return r
    }

    /** The payload's CRC over [n] bits, first bit on the air first; the result's first bit on the air is the highest. */
    fun crc(bits: ByteArray, n: Int, uap: Int): Int {
        var r = uap
        for (i in 0 until n) { val fb = ((r ushr 15) xor bits[i].toInt()) and 1; r = (r shl 1) and 0xFFFF; if (fb == 1) r = r xor 0x1021 }
        return r
    }

    /** The five check bits of ten bits of data (the shortened Hamming code of the 2/3 FEC), first bit on the air lowest. */
    fun fecParity(data: Int): Int {
        var r = 0
        for (i in 0 until 10) { val fb = ((r ushr 4) xor (data ushr i)) and 1; r = (r shl 1) and 31; if (fb == 1) r = r xor 0b10101 }
        return Integer.reverse(r) ushr 27
    }

    /** The bit to flip for each difference between the check bits received and expected: -1 none, -2 not mendable. */
    val fecFix = IntArray(32) { -2 }.also { t -> t[0] = -1; for (i in 0 until 10) t[fecParity(1 shl i)] = i; for (i in 0 until 5) t[1 shl i] = 10 + i }

    /** The whitening sequence from register [state] (position 0 lowest), x^7 + x^4 + 1. */
    fun whitening(state: Int, n: Int): ByteArray {
        var s = state
        return ByteArray(n) {
            val out = (s ushr 6) and 1
            s = ((s shl 1) and 0x7F) or out
            if (out == 1) s = s xor 0x10
            out.toByte()
        }
    }

    /** Peripheral, of the joystick or gamepad kind. */
    fun isController(deviceClass: Int): Boolean = deviceClass and 0x1F00 == 0x0500 && (deviceClass and 0x3C).let { it == 0x04 || it == 0x08 }
}

/**
 * What a device sends in the clear when it opens a link or answers a search: its whole [address] and its [deviceClass].
 * [calledLap] and [calledUap] name the device called, when it is not an answer to a search.
 */
class BtFhs(val address: Long, val deviceClass: Int, val calledLap: Int?, val calledUap: Int?)

/** A packet heard: the LAP of its sync word, and what an FHS packet carries when it was one. */
class BtHeard(val lap: Int, val channel: Int, val levelDb: Float, val fhs: BtFhs?)

/**
 * Bluetooth Classic over [width] neighbouring channels at once, at [width] MS/s (4, 10 or 20), tuned between the two
 * middle ones. A polyphase filter bank gives each channel at 2 MS/s; the phase turn over a bit gives the bits, and every
 * 64 of them are held against the sync word their own LAP calls for: no address needs to be known beforehand. The channels
 * are independent and share a small pool of threads, which looks at one block while the caller's thread splits the next; the
 * packets reach [onPacket] on the caller's thread.
 */
class BtReceiver(private val width: Int, threads: Int = 1, private val onPacket: (BtHeard) -> Unit) {
    private val pool: java.util.concurrent.ExecutorService? = if (threads < 2) null else
        java.util.concurrent.Executors.newFixedThreadPool(threads) { r -> Thread(r, "bt-dsp").apply { isDaemon = true } }

    /** The lowest channel heard. */
    @Volatile var firstChannel = 0

    private val decim = width / 2
    private val nTaps = TAPS_PER * width
    private val taps = FloatArray(nTaps).also { t ->
        val fc = 0.55 / width
        val v = DoubleArray(nTaps) { i ->
            val m = i - (nTaps - 1) / 2.0
            (if (m == 0.0) 2 * fc else sin(2 * PI * fc * m) / (PI * m)) * (0.54 - 0.46 * cos(2 * PI * i / (nTaps - 1)))
        }
        val s = v.sum()
        for (i in 0 until nTaps) t[i] = (v[i] / s).toFloat()
    }
    // The half-channel shift, taken off the samples as they come: the channels then lie on whole megahertz.
    private val shR = FloatArray(2 * width) { cos(PI * it / width).toFloat() }
    private val shI = FloatArray(2 * width) { -sin(PI * it / width).toFloat() }
    private var shP = 0
    private val hR = FloatArray(HIST)
    private val hI = FloatArray(HIST)
    private var hN = nTaps
    private var due = decim
    private val dc = DcMean()

    private val fR = FloatArray(width)
    private val fI = FloatArray(width)
    private val oR = FloatArray(width)
    private val oI = FloatArray(width)
    private val dft = SmallDft(width)
    /** The channels' samples not looked at yet, and the block being looked at. */
    private var cR = Array(width) { FloatArray(BLOCK) }
    private var cI = Array(width) { FloatArray(BLOCK) }
    private var cN = 0
    private var wR = Array(width) { FloatArray(BLOCK) }
    private var wI = Array(width) { FloatArray(BLOCK) }
    private var wN = 0
    private var working: List<java.util.concurrent.Future<*>> = emptyList()
    private val chans = Array(width) { Chan(it) }
    private val jobs = threads.coerceIn(1, width).let { t -> List(t) { j -> Runnable { for (c in j until width step t) chans[c].run(wN) } } }
    /** Samples at 2 MS/s so far, at the start of the block. */
    private var k0 = 0L

    /** Sync words found. */
    var syncs = 0
        private set
    private val found = ArrayList<Found>()

    /** The sync words looked for by name, with many more wrong bits allowed than for one never heard. */
    @Volatile private var known = longArrayOf(BtLink.syncWord(BtLink.GIAC))

    /** The LAPs worth hearing from afar, beside that of a search: controllers and consoles already met. */
    fun lookFor(laps: List<Int>) { known = longArrayOf(BtLink.syncWord(BtLink.GIAC)) + laps.take(MAX_KNOWN).map(BtLink::syncWord) }

    private class Found(val end: Long, val lap: Int, val channel: Int, val level: Float, val fhs: BtFhs?)

    fun reset() { finish(); hR.fill(0f); hI.fill(0f); hN = nTaps; due = decim; k0 = 0; cN = 0; found.clear(); chans.forEach { it.reset() }; dc.reset() }

    fun close() { pool?.shutdown() }

    /** [len] bytes of signed 8-bit IQ pairs, as the radio gives them, the first at [from]. */
    fun feed(buf: ByteArray, len: Int, from: Int = 0) {
        val n = len / 2
        if (n == 0) return
        dc.feed(buf, from, n)
        val zr = dc.re
        val zi = dc.im
        for (i in 0 until n) push((buf[from + 2 * i] - zr) / 128f, (buf[from + 2 * i + 1] - zi) / 128f)
        flush()
    }

    fun feed(re: FloatArray, im: FloatArray, n: Int) { for (i in 0 until n) push(re[i], im[i]); flush() }

    private fun push(xr: Float, xi: Float) {
        // Tuned half-way between two channels: half a megahertz off puts each on a bin.
        val c = shR[shP]; val s = shI[shP]
        if (++shP == 2 * width) shP = 0
        if (hN == HIST) { System.arraycopy(hR, HIST - nTaps, hR, 0, nTaps); System.arraycopy(hI, HIST - nTaps, hI, 0, nTaps); hN = nTaps }
        hR[hN] = xr * c - xi * s; hI[hN] = xr * s + xi * c
        hN++
        if (--due == 0) { due = decim; bank() }
    }

    private fun bank() {
        val at = hN - nTaps
        fR.fill(0f); fI.fill(0f)
        var j = 0
        while (j < nTaps) {
            for (b in 0 until width) { val h = taps[j + b]; fR[b] += h * hR[at + j + b]; fI[b] += h * hI[at + j + b] }
            j += width
        }
        dft.run(fR, fI, oR, oI)
        for (c in 0 until width) { cR[c][cN] = oR[c]; cI[c][cN] = oI[c] }
        if (++cN == BLOCK) flush()
    }

    private fun flush() {
        if (cN == 0) return
        finish()
        val r = wR; wR = cR; cR = r
        val i = wI; wI = cI; cI = i
        wN = cN; cN = 0
        val p = pool
        if (p == null) { jobs.forEach { it.run() }; finish() } else working = jobs.map { p.submit(it) }
    }

    /** Waits for the block being looked at, and hands on what it held. */
    private fun finish() {
        if (wN == 0) return
        working.forEach { it.get() }
        working = emptyList()
        k0 += wN; wN = 0
        for (c in chans) { found += c.out; c.out.clear() }
        if (found.isEmpty()) return
        // The same packet shows on both half-bits, and spills over the next channels: it counts once, the best heard.
        found.sortBy { it.end }
        while (found.isNotEmpty() && found[0].end + 2 * BODY + 80 < k0) {
            val f = found[0]
            val same = found.filter { it.lap == f.lap && it.end - f.end <= 4 }
            found.removeAll(same)
            val best = same.maxByOrNull { it.level + if (it.fhs != null) 100 else 0 } ?: f
            syncs++
            if (best.fhs != null) SdrHealth.good()
            onPacket(BtHeard(f.lap, firstChannel + best.channel, best.level, best.fhs))
        }
    }

    private inner class Chan(private val bin: Int) {
        /** Channel index above [firstChannel]: the bins run from the middle up, then from the bottom. */
        private val index = if (bin < width / 2) bin + width / 2 else bin - width / 2
        /** From one sample to the next, the bank's hop turns the odd channels by half a cycle. */
        private val sign = if (bin and 1 == 0) 1f else -1f
        val out = ArrayList<Found>()
        private var k = 0L
        private var pr = 0f
        private var pi = 0f
        private var pp = 0f
        private var last = 0f
        private val d = FloatArray(RING)
        private val w = FloatArray(RING)
        private val q = FloatArray(RING)
        private var sumW = 0.0
        private var sumQ = 0.0
        private var reg0 = 0L
        private var reg1 = 0L
        private val waiting = ArrayList<LongArray>()
        private val soft = FloatArray(BODY)
        private val reader = FhsReader()

        fun reset() { k = 0; pr = 0f; pi = 0f; pp = 0f; last = 0f; d.fill(0f); w.fill(0f); q.fill(0f); sumW = 0.0; sumQ = 0.0; reg0 = 0; reg1 = 0; waiting.clear(); out.clear() }

        fun run(n: Int) {
            val xs = wR[bin]
            val ys = wI[bin]
            val names = known
            for (i in 0 until n) {
                k++
                val xr = xs[i]
                val xi = ys[i]
                val p = xr * xr + xi * xi
                val cross = sign * (xi * pr - xr * pi)
                val v = (cross / ((p + pp) * 0.5f + 1e-12f)).coerceIn(-1f, 1f)
                pr = xr; pi = xi; pp = p
                val r = (k and MASK).toInt()
                d[r] = v + last; last = v
                val old = ((k - WINDOW) and MASK).toInt()
                sumW += cross - w[old]; sumQ += p - q[old]
                w[r] = cross; q[r] = p
                // Against the carrier offset as the last 64 bits show it.
                val bit = if (d[r] * sumQ > 2 * sumW) 1L else 0L
                val word: Long
                if (k and 1L == 0L) { reg0 = (reg0 shl 1) or bit; word = reg0 } else { reg1 = (reg1 shl 1) or bit; word = reg1 }
                val tail = (word and 0x7F).toInt()
                var lap = -1
                if (tail == 0x0D || tail == 0x72) { val better = slice(k); if (BtLink.errors(better) <= MAX_ERRORS) lap = BtLink.lapOf(better) }
                if (lap < 0) for (s in names) if (java.lang.Long.bitCount(word xor s) <= KNOWN_ERRORS) { lap = BtLink.lapOf(s); break }
                if (lap >= 0 && waiting.size < 8) waiting.add(longArrayOf(k + 2 * BODY + 2, k, lap.toLong()))
                if (waiting.isNotEmpty() && waiting[0][0] <= k) body(waiting.removeAt(0))
            }
        }

        /** The 64 bits that end at [end], decided half-way between their ones and their zeros: a word is seldom balanced. */
        private fun slice(end: Long): Long {
            var mid = 0f
            for (j in 0 until 64) mid += d[((end - 2 * j) and MASK).toInt()]
            mid /= 64
            var word = 0L
            for (pass in 0 until 3) {
                word = 0L
                var one = 0f
                var zero = 0f
                for (j in 63 downTo 0) {
                    val x = d[((end - 2 * j) and MASK).toInt()]
                    if (x > mid) { word = (word shl 1) or 1L; one += x } else { word = word shl 1; zero += x }
                }
                val n = java.lang.Long.bitCount(word)
                if (n == 0 || n == 64) break
                mid = (one / n + zero / (64 - n)) / 2
            }
            return word
        }

        /** What follows the sync word that ended at sample w[1]: an FHS packet, or anything else. */
        private fun body(x: LongArray) {
            val end = x[1]
            val lap = x[2].toInt()
            // The sync word is known: it gives the carrier offset and the deviation.
            val s = BtLink.syncWord(lap)
            var one = 0f
            var zero = 0f
            var ones = 0
            var level = 0f
            for (j in 0 until 64) {
                val r = ((end - 2 * j) and MASK).toInt()
                if ((s ushr j) and 1L == 1L) { one += d[r]; ones++ } else zero += d[r]
                level += q[r]
            }
            val mid = (one / maxOf(1, ones) + zero / maxOf(1, 64 - ones)) / 2
            for (n in 0 until BODY) soft[n] = d[((end + 2 * (n + 1)) and MASK).toInt()] - mid
            out += Found(end, lap, index, 10 * log10(maxOf(level / 64, 1e-12f)), reader.read(lap, soft))
        }
    }

    companion object {
        private const val TAPS_PER = 6
        private const val HIST = 8192
        private const val BLOCK = 8192
        private const val RING = 1024
        private const val MASK = RING - 1L
        /** The samples the carrier offset is averaged over: 64 bits. */
        private const val WINDOW = 128
        /** Wrong bits allowed in a sync word made from its own LAP: noise passes about once a second. */
        private const val MAX_ERRORS = 4
        private const val KNOWN_ERRORS = 8
        private const val MAX_KNOWN = 6
        /** The bits after the sync word an FHS packet takes: trailer, header, payload. */
        internal const val BODY = 4 + 54 + 240
    }
}

/** Reads an FHS packet, the one a device gives its whole address in, from the soft bits after a sync word. */
private class FhsReader {
    private val bits = ByteArray(160)
    private val clear = ByteArray(160)
    private val low = FloatArray(256)
    private val high = FloatArray(128)

    /** [soft]: the bits after the sync word of [lap], positive for a 1. */
    fun read(lap: Int, soft: FloatArray): BtFhs? {
        // How the payload's own correction holds: half of its words would fail on anything but such a packet.
        var bad = 0
        for (c in 0 until 16) {
            var v = 0
            for (i in 0 until 15) if (soft[58 + 15 * c + i] > 0) v = v or (1 shl i)
            if (BtLink.fecFix[BtLink.fecParity(v and 0x3FF) xor (v ushr 10)] == -2) bad++
        }
        if (bad > 5) return null
        // Each word then goes to the most likely of its 1024 values.
        for (c in 0 until 16) {
            val o = 58 + 15 * c
            for (v in 1 until 256) low[v] = low[v and (v - 1)] + soft[o + Integer.numberOfTrailingZeros(v)]
            for (v in 1 until 128) high[v] = high[v and (v - 1)] + soft[o + 8 + Integer.numberOfTrailingZeros(v)]
            var best = 0
            var most = Float.NEGATIVE_INFINITY
            for (v in 0 until 1024) { val w = WORDS[v]; val s = low[w and 0xFF] + high[w ushr 8]; if (s > most) { most = s; best = v } }
            for (i in 0 until 10) bits[10 * c + i] = ((best ushr i) and 1).toByte()
        }
        var header = 0
        for (i in 0 until 18) if (soft[4 + 3 * i] + soft[5 + 3 * i] + soft[6 + 3 * i] > 0) header = header or (1 shl i)
        // The whitening depends on a clock not known: all its states are tried, the CRC tells.
        for (state in 1..127) {
            val white = WHITE[state]
            var h = header
            for (i in 0 until 18) h = h xor (white[i].toInt() shl i)
            if ((h ushr 3) and 15 != FHS) continue
            val uap = BtLink.uapOf(h and 0x3FF, h ushr 10)
            for (i in 0 until 160) clear[i] = (bits[i].toInt() xor white[18 + i].toInt()).toByte()
            if (BtLink.crc(clear, 144, uap) != (144 until 160).fold(0) { a, i -> (a shl 1) or clear[i].toInt() }) continue
            val own = field(34, 24)
            // It starts with the check bits of its sender's own sync word.
            val word = BtLink.syncWord(own)
            if ((0 until 34).any { clear[it].toLong() != (word ushr (63 - it)) and 1L }) continue
            val address = (field(72, 16).toLong() shl 32) or (field(64, 8).toLong() shl 24) or own.toLong()
            val search = lap == BtLink.GIAC || lap == BtLink.LIAC
            return BtFhs(address, field(88, 24), if (search) null else lap, if (search) null else uap)
        }
        return null
    }

    private fun field(from: Int, n: Int): Int { var v = 0; for (i in 0 until n) v = v or (clear[from + i].toInt() shl i); return v }

    private companion object {
        const val FHS = 2
        val WORDS = IntArray(1024) { it or (BtLink.fecParity(it) shl 10) }
        val WHITE = Array(128) { BtLink.whitening(it, 178) }
    }
}

/** A discrete Fourier transform of a handful of points; ten go through two of five, twenty through four. */
private class SmallDft(private val n: Int) {
    private val c = FloatArray(n) { cos(2 * PI * it / n).toFloat() }
    private val s = FloatArray(n) { -sin(2 * PI * it / n).toFloat() }
    private val tR = FloatArray(20)
    private val tI = FloatArray(20)

    fun run(xr: FloatArray, xi: FloatArray, yr: FloatArray, yi: FloatArray) {
        if (n == 20) { twenty(xr, xi, yr, yi); return }
        if (n != 10) {
            for (f in 0 until n) {
                var a = 0f
                var b = 0f
                for (i in 0 until n) { val t = f * i % n; a += xr[i] * c[t] - xi[i] * s[t]; b += xr[i] * s[t] + xi[i] * c[t] }
                yr[f] = a; yi[f] = b
            }
            return
        }
        five(xr, xi, 0, 2); five(xr, xi, 1, 2)
        for (f in 0 until 5) {
            val a = tR[5 + f] * c[f] - tI[5 + f] * s[f]
            val b = tR[5 + f] * s[f] + tI[5 + f] * c[f]
            yr[f] = tR[f] + a; yi[f] = tI[f] + b
            yr[f + 5] = tR[f] - a; yi[f + 5] = tI[f] - b
        }
    }

    private fun twenty(xr: FloatArray, xi: FloatArray, yr: FloatArray, yi: FloatArray) {
        for (o in 0 until 4) five(xr, xi, o, 4)
        for (f in 0 until 5) {
            val c1 = c[f]; val s1 = s[f]; val c2 = c[2 * f]; val s2 = s[2 * f]; val c3 = c[3 * f]; val s3 = s[3 * f]
            val br = tR[5 + f] * c1 - tI[5 + f] * s1; val bi = tR[5 + f] * s1 + tI[5 + f] * c1
            val dr = tR[10 + f] * c2 - tI[10 + f] * s2; val di = tR[10 + f] * s2 + tI[10 + f] * c2
            val er = tR[15 + f] * c3 - tI[15 + f] * s3; val ei = tR[15 + f] * s3 + tI[15 + f] * c3
            val pr = tR[f] + dr; val pi = tI[f] + di; val mr = tR[f] - dr; val mi = tI[f] - di
            val qr = br + er; val qi = bi + ei; val nr = br - er; val ni = bi - ei
            yr[f] = pr + qr; yi[f] = pi + qi
            yr[f + 5] = mr + ni; yi[f + 5] = mi - nr
            yr[f + 10] = pr - qr; yi[f + 10] = pi - qi
            yr[f + 15] = mr - ni; yi[f + 15] = mi + nr
        }
    }

    /** The five points at [o], [o] + [step] and so on, into the [o]th five results. */
    private fun five(xr: FloatArray, xi: FloatArray, o: Int, step: Int) {
        val r0 = xr[o]; val i0 = xi[o]
        val ar = xr[o + step] + xr[o + 4 * step]; val ai = xi[o + step] + xi[o + 4 * step]
        val br = xr[o + 2 * step] + xr[o + 3 * step]; val bi = xi[o + 2 * step] + xi[o + 3 * step]
        val cr = xr[o + step] - xr[o + 4 * step]; val ci = xi[o + step] - xi[o + 4 * step]
        val dr = xr[o + 2 * step] - xr[o + 3 * step]; val di = xi[o + 2 * step] - xi[o + 3 * step]
        val t = 5 * o
        tR[t] = r0 + ar + br; tI[t] = i0 + ai + bi
        val e1r = r0 + C1 * ar + C2 * br; val e1i = i0 + C1 * ai + C2 * bi
        val e2r = r0 + C2 * ar + C1 * br; val e2i = i0 + C2 * ai + C1 * bi
        val o1r = S1 * cr + S2 * dr; val o1i = S1 * ci + S2 * di
        val o2r = S2 * cr - S1 * dr; val o2i = S2 * ci - S1 * di
        tR[t + 1] = e1r + o1i; tI[t + 1] = e1i - o1r
        tR[t + 4] = e1r - o1i; tI[t + 4] = e1i + o1r
        tR[t + 2] = e2r + o2i; tI[t + 2] = e2i - o2r
        tR[t + 3] = e2r - o2i; tI[t + 3] = e2i + o2r
    }

    private companion object {
        const val C1 = 0.309017f
        const val C2 = -0.809017f
        const val S1 = 0.9510565f
        const val S2 = 0.58778525f
    }
}

/** A device that gave its whole address: a controller when its class says so. */
data class BtDevice(
    val address: Long, val deviceClass: Int,
    /** The device it called (its console), as the part of an address that can be known: LAP and UAP. */
    val called: Int?,
    val levelDb: Float, val lastMs: Long,
    /** When packets of its link were last heard, 0 for never. */
    val linkMs: Long,
) {
    val isController get() = BtLink.isController(deviceClass)
}

/** Keeps the devices and links heard by [BtReceiver]. */
class BtWatch {
    private class Net(val lap: Int) { var packets = 0; var lastMs = 0L }

    private val devices = LinkedHashMap<Long, BtDevice>()
    private val nets = LinkedHashMap<Int, Net>()

    @Synchronized fun packet(p: BtHeard, nowMs: Long) {
        p.fhs?.let { f ->
            val old = devices[f.address]
            if (old != null || devices.size < MAX) devices[f.address] = BtDevice(f.address, f.deviceClass, f.calledLap ?: old?.called, p.levelDb, nowMs, old?.linkMs ?: 0)
        }
        if (p.lap == BtLink.GIAC || p.lap == BtLink.LIAC) return
        if (nets.size >= MAX && p.lap !in nets) nets.values.filter { it.packets < SURE }.forEach { nets.remove(it.lap) }
        if (nets.size >= MAX && p.lap !in nets) return
        val n = nets.getOrPut(p.lap) { Net(p.lap) }
        n.packets++
        n.lastMs = nowMs
    }

    /** The devices that said what they are. A link counts once heard often enough to be real: noise makes up a sync word now and then. */
    @Synchronized fun devices(nowMs: Long): List<BtDevice> {
        nets.values.removeAll { nowMs - it.lastMs > if (it.packets < SURE) 10_000 else 120_000 }
        return devices.values.map { d ->
            val link = listOfNotNull(nets[(d.address and 0xFFFFFF).toInt()], d.called?.let { nets[it] }).filter { it.packets >= SURE }.maxOfOrNull { it.lastMs } ?: 0
            if (link > d.linkMs) devices[d.address] = d.copy(linkMs = link)
            devices.getValue(d.address)
        }
    }

    private companion object { const val MAX = 300; const val SURE = 3 }
}
