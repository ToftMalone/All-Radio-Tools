// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Kristijonas Adomaitis and OnAir contributors
// Ported to Kotlin from OnAir SDR (https://on-air.dev) and changed for All Radio Tools, 2026.

package com.allnetworktools.data.sdr

import kotlin.math.abs

/** The RDS block code (IEC 62106): every 26-bit block is 16 information bits and a checkword plus the offset word of its place. */
object RdsCode {
    const val A = 0x0FC
    const val B = 0x198
    const val C = 0x168
    const val C2 = 0x350
    const val D = 0x1B4
    /** A, B, C, C', D. */
    private val offsets = intArrayOf(A, B, C, C2, D)

    /** The remainder of [v] ([nbits] long, bit i the coefficient of x^i) divided by x^10 + x^8 + x^7 + x^5 + x^4 + x^3 + 1. */
    fun rem(v: Int, nbits: Int): Int {
        var x = v
        for (i in nbits - 1 downTo 10) if ((x ushr i) and 1 != 0) x = x xor (0x5B9 shl (i - 10))
        return x
    }

    /** A 26-bit block: [info], then its checkword with [offset] added. */
    fun block(info: Int, offset: Int): Int = (info shl 10) or ((rem(info shl 10, 26) xor offset) and 0x3FF)

    /** The offset word of block place [pos]: 0 A, 1 B, 2 C, 3 D. */
    internal fun offsetOf(pos: Int) = offsets[if (pos == 3) 4 else pos]

    /** The place of an offset word, by its index in A, B, C, C', D. */
    internal fun posOf(index: Int) = when (index) { 3 -> 2; 4 -> 3; else -> index }

    internal fun matchOffset(syndrome: Int): Int {
        for (i in offsets.indices) if (syndrome == offsets[i]) return i
        return -1
    }

    // The bursts of one and two bits (one wrong symbol before the differential decoding), by syndrome: they all differ. The longer
    // bursts the code could also put right are left out: they would turn too many bad blocks into wrong ones.
    private val burstSyn = IntArray(51)
    private val burstPat = IntArray(51)

    init {
        var n = 0
        for (i in 0 until 26) { burstPat[n] = 1 shl i; burstSyn[n] = rem(burstPat[n], 26); n++ }
        for (i in 0 until 25) { burstPat[n] = 3 shl i; burstSyn[n] = rem(burstPat[n], 26); n++ }
    }

    /** The error pattern whose syndrome is [syndrome], or 0 when it is not a short burst. */
    internal fun burst(syndrome: Int): Int {
        for (i in burstSyn.indices) if (burstSyn[i] == syndrome) return burstPat[i]
        return 0
    }

    // The bits a wrong symbol flips: symbol j (-1 to 25) flips bits j and j + 1 of the block (bit 0 is the first, register bit 25).
    internal val symbolMask = IntArray(27) { k ->
        val j = k - 1
        (if (j >= 0) 1 shl (25 - j) else 0) or (if (j + 1 <= 25) 1 shl (24 - j) else 0)
    }
    internal val symbolSyn = IntArray(27) { rem(symbolMask[it], 26) }
}

/** What a station sends as RDS, as far as it has come; read from any thread. */
data class RdsInfo(
    /** Programme identification, 0 before it has come. */
    val pi: Int = 0,
    /** The station's name once all four parts have come, else "". */
    val ps: String = "",
    /** The name being collected, '_' where a part has not come yet ("" when nothing has). */
    val psPartial: String = "",
    val radioText: String = "",
    val radioTextComplete: Boolean = false,
    /** Programme type, 0 to 31, -1 before it has come. */
    val pty: Int = -1,
    /** The station gives traffic information. */
    val tp: Boolean = false,
    /** A traffic announcement is on the air now. */
    val ta: Boolean = false,
    /** Alternative frequencies of the same programme, MHz, ascending. */
    val afMhz: List<Double> = emptyList(),
    /** The station's clock: seconds since 1970 UTC, 0 before it has come; with its local offset in minutes. */
    val clockUtcSec: Long = 0,
    val clockOffsetMin: Int = 0,
    /** When the clock came, in this phone's milliseconds. */
    val clockAtMs: Long = 0,
    /** Extended country code, -1 before it has come. */
    val ecc: Int = -1,
    val groups: Long = 0,
    val synced: Boolean = false,
    /** Share of the recent blocks received good or put right, in percent. */
    val okPct: Float = 0f,
) {
    /** The country of the station, as an ISO code, from the PI and the ECC (IEC 62106 Annex D, ITU region 1); null when not known. */
    val country: String? get() {
        val n = (pi ushr 12) and 0xF
        if (n == 0 || ecc !in 0xE0..0xE4) return null
        return COUNTRIES[ecc - 0xE0][n - 1].ifEmpty { null }
    }

    /** US call letters, which the RBDS puts in the PI. */
    val callSign: String? get() {
        if (pi < 0x1000 || pi >= 0x54A8 + 26 * 26 * 26) return null
        val w = pi >= 0x54A8
        var v = pi - if (w) 0x54A8 else 0x1000
        val s = CharArray(4)
        s[0] = if (w) 'W' else 'K'
        s[3] = 'A' + v % 26; v /= 26
        s[2] = 'A' + v % 26; v /= 26
        s[1] = 'A' + v % 26
        return String(s)
    }

    companion object {
        // ECC E0 to E4, country nibble 1 to F. Ported from OnAir (core/src/fm/fm_dx.cpp, GPL-3.0-or-later).
        private val COUNTRIES = arrayOf(
            arrayOf("DE", "DZ", "AD", "IL", "IT", "BE", "RU", "PS", "AL", "AT", "HU", "MT", "DE", "", "EG"),
            arrayOf("GR", "CY", "SM", "CH", "JO", "FI", "LU", "BG", "DK", "GI", "IQ", "GB", "LY", "RO", "FR"),
            arrayOf("MA", "CZ", "PL", "VA", "SK", "SY", "TN", "", "LI", "IS", "MC", "LT", "RS", "ES", "NO"),
            arrayOf("ME", "IE", "TR", "MK", "", "", "", "NL", "LV", "LB", "AZ", "HR", "KZ", "SE", "BY"),
            arrayOf("MD", "EE", "KG", "", "", "UA", "XK", "PT", "SI", "AM", "", "GE", "", "", "BA"),
        )
    }
}

/**
 * The RDS data layer (IEC 62106): the block boundaries found from the checkwords, one wrong symbol of the biphase signal put right
 * (a burst of one or two bits after the differential decoding), or two weak ones by their reliabilities, and the groups decoded:
 * PI, the name (0A/0B), PTY, TP/TA, alternative frequencies (0A), the country code (1A), RadioText A/B (2A/2B) and the clock
 * (4A). A group that needed a correction is used only when the same group came before, so a miscorrection never puts a wrong
 * character on screen. Ported from OnAir (core/src/fm/fm_rds.cpp, GPL-3.0-or-later).
 */
class RdsDecoder {
    @Volatile var info = RdsInfo()
        private set
    var synced = false
        private set

    private var reg = 0
    private var bitNo = 0L
    private val rel = FloatArray(32)
    private var cnt = 0
    private var expect = 0
    private var badRun = 0
    private var okPct = 0f
    private val hitBit = LongArray(8)
    private val hitPos = IntArray(8)
    private var nHits = 0
    private val blk = IntArray(4)
    private val err = intArrayOf(2, 2, 2, 2)
    private var rawHash = 0

    private var groups = 0L
    private var pi = 0
    private var piNext = 0
    private var tp = false
    private var ta = false
    private var pty = -1
    private val psBuf = IntArray(8) { 0x20 }
    private var psSeen = 0
    /** The parts of the last whole collection that no other characters have replaced since. */
    private var psHeld = 0
    // A name whose parts come 0, 1, 2, 3 with none lost in between, and the last one collected whole.
    private var psRun = 0
    private val psRunBuf = IntArray(8)
    private val psLast = IntArray(8) { -1 }
    private val psAnyBuf = IntArray(8) { 0x20 }
    private var psAnySeen = 0
    private var psSince = 0
    private var ps = ""
    private var psPartial = ""
    private val rtBuf = IntArray(64) { 0x20 }
    private var rtAb = -1
    private var rt2B = false
    private var rtSeen = 0
    private var rt = ""
    private var rtComplete = false
    private val af = ArrayList<Double>()
    private var ecc = -1
    private var clockUtc = 0L
    private var clockOff = 0
    private var clockAt = 0L

    // The groups seen (a station's whole cycle), to confirm one that needed a correction: blocks B, C and D, whether C was
    // there, and a hash of what was received before the correction (0 for a clean group).
    private val sigB = IntArray(SIGS)
    private val sigC = IntArray(SIGS)
    private val sigD = IntArray(SIGS)
    private val sigCOk = BooleanArray(SIGS)
    private val sigRaw = IntArray(SIGS)
    private var nSig = 0
    private var sigPos = 0

    // What a weak station repeats, added up over the groups; and the last symbol, for the differential decoding.
    private val sum = RdsSum()
    private var lastSym = 0

    fun reset() {
        reg = 0; bitNo = 0; rel.fill(0f); cnt = 0; expect = 0; badRun = 0; okPct = 0f; nHits = 0
        err.fill(2); rawHash = 0; synced = false
        groups = 0; pi = 0; piNext = 0; tp = false; ta = false; pty = -1
        psBuf.fill(0x20); psSeen = 0; psHeld = 0; psRun = 0; psLast.fill(-1)
        psAnyBuf.fill(0x20); psAnySeen = 0; psSince = 0; ps = ""; psPartial = ""
        rtBuf.fill(0x20); rtAb = -1; rt2B = false; rtSeen = 0; rt = ""; rtComplete = false
        af.clear(); ecc = -1; clockUtc = 0; clockOff = 0; clockAt = 0
        nSig = 0; sigPos = 0
        sum.reset(); lastSym = 0
        info = RdsInfo()
    }

    /** One biphase symbol after the matched filter: [re] the data's axis, [im] the quadrature, where there is only noise. */
    fun pushSymbol(re: Float, im: Float) {
        val sym = if (re >= 0) 1 else 0
        pushBit(sym xor lastSym, abs(re))
        lastSym = sym
        val piWas = sum.pi
        val nameWas = sum.name
        sum.push(re, im)
        if (sum.pi == piWas && sum.name == nameWas) return
        // The name shown is the last one made whole, here or from the blocks.
        if (sum.name != nameWas && sum.name.isNotEmpty()) showName(sum.name)
        publish()
    }

    private fun showName(name: String) { ps = name; psPartial = name; psAnySeen = 0; psSince = 0 }

    /**
     * A PI is taken once it has come twice running: a clean checkword alone lets one wrong block in a thousand through, and every
     * weak station showed the PI of others for an instant.
     */
    private fun sawPi(v: Int) {
        if (v == pi) { piNext = 0; return }
        if (v == piNext) { pi = v; piNext = 0 } else piNext = v
    }

    /** One bit after the differential decoding, with its reliability (any positive scale: only their order within a block counts). */
    fun pushBit(bit: Int, reliability: Float = 1f) {
        reg = ((reg shl 1) or (bit and 1)) and 0x3FFFFFF
        rel[(bitNo and 31).toInt()] = reliability
        bitNo++
        if (synced) {
            if (++cnt < 26) return
            cnt = 0
            val syn = RdsCode.rem(reg, 26)
            var w = reg
            var e = 2
            if (syn == RdsCode.offsetOf(expect) || (expect == 2 && syn == RdsCode.C2)) e = 0
            else {
                val fixed = correct(reg, syn, expect)
                if (fixed >= 0) { w = fixed; e = 1 }
            }
            okPct += ((if (e < 2) 100f else 0f) - okPct) * 0.05f
            badRun = when (e) { 0 -> 0; 1 -> badRun; else -> badRun + 1 }
            block(w, e, expect, reg)
            expect = (expect + 1) and 3
            if (badRun >= 24) { synced = false; psRun = 0; okPct = 0f; nHits = 0; publish() }
            return
        }
        // Looking for the blocks: a checkword that fits an offset word marks the end of a block; two of them a whole number of
        // blocks apart (up to six) with their offsets in order (A B C D) fix the boundaries.
        val m = RdsCode.matchOffset(RdsCode.rem(reg, 26))
        if (m < 0) return
        val p = RdsCode.posOf(m)
        for (i in 0 until nHits) {
            val d = bitNo - hitBit[i]
            if (d == 0L || d % 26 != 0L || d / 26 > 6) continue
            if (((hitPos[i] + (d / 26).toInt()) and 3) != p) continue
            synced = true; cnt = 0; badRun = 0; okPct = 50f; nHits = 0
            err.fill(2)
            block(reg, 0, p, reg)
            expect = (p + 1) and 3
            return
        }
        // The hits of the last six blocks are kept.
        var k = 0
        for (i in 0 until nHits) if (bitNo - hitBit[i] <= 6 * 26) { hitBit[k] = hitBit[i]; hitPos[k] = hitPos[i]; k++ }
        nHits = k
        if (nHits == hitBit.size) {
            System.arraycopy(hitBit, 1, hitBit, 0, nHits - 1); System.arraycopy(hitPos, 1, hitPos, 0, nHits - 1); nHits--
        }
        hitBit[nHits] = bitNo; hitPos[nHits] = p; nHits++
    }

    /** [word] with one wrong symbol, or two weak ones, put right; -1 when neither fits. */
    private fun correct(word: Int, syn: Int, pos: Int): Int {
        val o1 = RdsCode.offsetOf(pos)
        val o2 = if (pos == 2) RdsCode.C2 else o1
        RdsCode.burst(syn xor o1).let { if (it != 0) return word xor it }
        if (o2 != o1) RdsCode.burst(syn xor o2).let { if (it != 0) return word xor it }
        // Two wrong symbols: the pairs among the six weakest of the block's 27 (the one before its first bit flips only that bit).
        // The reliability of symbol j came with bit j.
        val weak = IntArray(6) { -1 }
        val weakR = FloatArray(6) { Float.MAX_VALUE }
        for (k in 0 until 27) {
            val r = rel[((bitNo - 27 + k) and 31).toInt()]
            if (r >= weakR[5]) continue
            var i = 5
            while (i > 0 && weakR[i - 1] > r) { weakR[i] = weakR[i - 1]; weak[i] = weak[i - 1]; i-- }
            weakR[i] = r; weak[i] = k
        }
        var best = -1
        var bestR = Float.MAX_VALUE
        for (a in 0 until 6) for (b in a + 1 until 6) {
            if (weak[a] < 0 || weak[b] < 0) continue
            val ps = RdsCode.symbolSyn[weak[a]] xor RdsCode.symbolSyn[weak[b]] xor syn
            if ((ps == o1 || ps == o2) && weakR[a] + weakR[b] < bestR) {
                bestR = weakR[a] + weakR[b]
                best = RdsCode.symbolMask[weak[a]] xor RdsCode.symbolMask[weak[b]]
            }
        }
        return if (best < 0) -1 else word xor best
    }

    private fun block(w: Int, e: Int, pos: Int, raw: Int) {
        if (pos == 0) { err.fill(2); rawHash = 0 }
        blk[pos] = w ushr 10
        err[pos] = e
        // What was received, before the correction.
        if (e == 1) rawHash = ((rawHash * GOLDEN) xor (raw + pos * 0x4000001)) or 1
        if (pos == 3) decodeGroup(blk, err, System.currentTimeMillis(), rawHash)
    }

    private fun seenBefore(b: IntArray, e: IntArray, raw: Int): Boolean {
        val cOk = e[2] < 2
        val c = if (cOk) b[2] else 0
        // The same B and D, and the same C when both have one; two corrected copies confirm each other only when what was
        // received differs (the same damage twice, from interference that repeats, would give the same wrong correction twice).
        for (i in 0 until nSig) {
            if (sigB[i] != b[1] || sigD[i] != b[3] || (sigCOk[i] && cOk && sigC[i] != c)) continue
            if (e[2] == 1 && !sigCOk[i]) continue
            if (sigRaw[i] != 0 && sigRaw[i] == raw) return false
            if (cOk && !sigCOk[i]) { sigC[i] = c; sigCOk[i] = true; sigRaw[i] = raw }
            if (raw == 0) sigRaw[i] = 0
            return true
        }
        sigB[sigPos] = b[1]; sigC[sigPos] = c; sigD[sigPos] = b[3]; sigCOk[sigPos] = cOk; sigRaw[sigPos] = raw
        sigPos = (sigPos + 1) % SIGS
        nSig = minOf(SIGS, nSig + 1)
        return false
    }

    /** One group: blocks A to D, each with 0 good, 1 corrected or 2 bad. */
    fun decodeGroup(b: IntArray, e: IntArray, nowMs: Long = System.currentTimeMillis(), raw: Int = 0) {
        if (e[1] >= 2) { psRun = 0; publish(); return }
        val type = b[1] ushr 12
        val verB = (b[1] ushr 11) and 1 == 1
        var cOk = e[2] < 2
        val dOk = e[3] < 2
        val corrected = e[1] == 1 || (cOk && e[2] == 1) || (dOk && e[3] == 1)
        // The PI: from block A, or from C' in a version B group.
        if (e[0] == 0) sawPi(b[0])
        if (verB && e[2] == 0) sawPi(b[2])
        if (!dOk) { if (type == 0) psRun = 0; publish(); return }
        val repeat = seenBefore(b, e, if (corrected) (if (raw != 0) raw else 1) else 0)
        if (corrected && !repeat) {
            if (e[1] == 1 || e[3] == 1) { psRun = 0; publish(); return }
            // Only C put right: the group is used without it.
            cOk = false
        }
        if (e[0] == 1 && repeat) sawPi(b[0])
        groups++
        tp = (b[1] ushr 10) and 1 == 1
        pty = (b[1] ushr 5) and 31
        val low = b[1] and 31
        when (type) {
            0 -> {
                ta = (low ushr 4) and 1 == 1
                val seg = low and 3
                val c0 = rdsByte(b[3] ushr 8)
                val c1 = rdsByte(b[3] and 0xFF)
                // A part that comes again with other characters means the name is changing: the collection starts over from it,
                // so two versions of the name are never mixed.
                if (((psSeen or psHeld) ushr seg) and 1 == 1 && (psBuf[seg * 2] != c0 || psBuf[seg * 2 + 1] != c1)) { psSeen = 0; psHeld = 0; psRun = 0 }
                psBuf[seg * 2] = c0; psBuf[seg * 2 + 1] = c1
                psSeen = psSeen or (1 shl seg)
                psAnyBuf[seg * 2] = c0; psAnyBuf[seg * 2 + 1] = c1
                psAnySeen = psAnySeen or (1 shl seg)
                psSince++
                if (seg == 0) psRun = 0
                if (seg == psRun) { psRunBuf[seg * 2] = c0; psRunBuf[seg * 2 + 1] = c1; psRun++ } else psRun = 0
                // Blocks lost while the name changes leave parts of two names in one collection: it is shown when its parts came
                // in order with none lost, or when the next collection gives the same.
                val whole = psRun == 4
                if (whole || psSeen == 15) {
                    if (whole) { psRunBuf.copyInto(psBuf); psRun = 0 }
                    if (whole || psBuf.contentEquals(psLast)) showName(rdsText(psBuf, 0, 8))
                    psBuf.copyInto(psLast)
                    psSeen = 0; psHeld = 15
                } else if (psAnySeen == 15 && psSince >= 40 && okPct > 95) {
                    // A name that scrolls changes between its parts, so the collection above never completes: after about 40
                    // groups the latest parts are shown as one name, as a scrolling display would (with few blocks lost, or
                    // they would be parts of any names).
                    showName(rdsText(psAnyBuf, 0, 8)); psSeen = 0
                } else if (ps.isEmpty() && psHeld == 0) {
                    val p = IntArray(8) { '_'.code }
                    for (s in 0 until 4) if ((psSeen ushr s) and 1 == 1) { p[s * 2] = psBuf[s * 2]; p[s * 2 + 1] = psBuf[s * 2 + 1] }
                    psPartial = rdsText(p, 0, 8)
                }
                if (!verB && cOk) {
                    val a1 = b[2] ushr 8
                    val a2 = b[2] and 0xFF
                    addAf(a1)
                    // 250: the next code is a long or medium wave frequency, not an FM one.
                    if (a1 != 250) addAf(a2)
                }
            }
            1 -> if (!verB && cOk && (b[2] ushr 12) and 7 == 0) ecc = b[2] and 0xFF
            2 -> {
                val ab = (low ushr 4) and 1
                val seg = low and 15
                if (ab != rtAb || verB != rt2B) { rtBuf.fill(0x20); rtAb = ab; rt2B = verB; rt = ""; rtSeen = 0 }
                if (!verB && cOk) {
                    rtBuf[seg * 4] = rdsByte(b[2] ushr 8); rtBuf[seg * 4 + 1] = rdsByte(b[2] and 0xFF)
                    rtBuf[seg * 4 + 2] = rdsByte(b[3] ushr 8); rtBuf[seg * 4 + 3] = rdsByte(b[3] and 0xFF)
                    rtSeen = rtSeen or (1 shl seg)
                } else if (verB) {
                    rtBuf[seg * 2] = rdsByte(b[3] ushr 8); rtBuf[seg * 2 + 1] = rdsByte(b[3] and 0xFF)
                    rtSeen = rtSeen or (1 shl seg)
                }
                // Complete: the parts up to the one holding the carriage return (2A: 4 characters each, 2B: 2), or all 16.
                val per = if (verB) 2 else 4
                val len = 16 * per
                var end = len
                for (i in 0 until len) if (rtBuf[i] == 0x0D) { end = i; break }
                val last = if (end < len) end / per else 15
                val need = (2 shl last) - 1
                rtComplete = (rtSeen and need) == need
                rt = rdsText(rtBuf, 0, end).trimEnd()
            }
            4 -> if (!verB && cOk && !corrected) {
                // The time changes every minute: a corrected one could never be confirmed.
                val mjd = ((b[1] and 3) shl 15) or (b[2] ushr 1)
                val hour = ((b[2] and 1) shl 4) or (b[3] ushr 12)
                val minute = (b[3] ushr 6) and 63
                val off = (b[3] and 31) * 30 * (if ((b[3] ushr 5) and 1 == 1) -1 else 1)
                if (hour < 24 && minute < 60 && mjd in 50_001..79_999 && abs(off) <= 15 * 60) {
                    clockUtc = (mjd - 40_587L) * 86_400 + hour * 3_600 + minute * 60
                    clockOff = off
                    clockAt = nowMs
                }
            }
        }
        publish()
    }

    private fun addAf(code: Int) {
        if (code < 1 || code > 204) return
        val mhz = (875 + code) / 10.0
        if (af.none { abs(it - mhz) < 0.01 } && af.size < 32) { af += mhz; af.sort() }
    }

    private fun publish() {
        info = RdsInfo(
            if (pi != 0) pi else sum.pi, ps, psPartial, rt, rtComplete, if (groups > 0) pty else -1, tp, ta, af.toList(),
            clockUtc, clockOff, clockAt, ecc, groups, synced, okPct,
        )
    }

    companion object {
        private const val SIGS = 64
        private val GOLDEN = 0x9E3779B1L.toInt()

        // IEC 62106 Annex E, 0x80 to 0xFF; 0x20 to 0x7E are taken as ASCII, which every station uses.
        private const val HIGH =
            "áàéèíìóòúùÑÇŞß¡Ĳâäêëîïôöûüñçşğıĳªα©‰Ğěňőπ€£\$←↑→↓º¹²³±İńűµ¿÷°¼½¾§" +
                "ÁÀÉÈÍÌÓÒÚÙŘČŠŽÐĿÂÄÊËÎÏÔÖÛÜřčšžđŀÃÅÆŒŷÝÕØÞŊŔĆŚŹŦðãåæœŵýõøþŋŕćśźŧ "

        /** A received byte as kept: printable ones and the carriage return as they are, the other control codes as '?'. */
        internal fun rdsByte(c: Int): Int = if (c == 0x0D || (c >= 0x20 && c != 0x7F)) c else '?'.code

        internal fun rdsText(bytes: IntArray, from: Int, to: Int): String {
            val sb = StringBuilder(to - from)
            for (i in from until to) {
                val c = bytes[i]
                sb.append(if (c < 0x80) c.toChar() else HIGH[c - 0x80])
            }
            return sb.toString()
        }
    }
}
