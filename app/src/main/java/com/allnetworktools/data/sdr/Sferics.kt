package com.allnetworktools.data.sdr

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToLong

/** One lightning strike: when (signal seconds and wall clock), how strong over the floor, how long, which flash. */
data class SfericsStrike(val timeSec: Double, val wallMs: Long, val peakDb: Float, val widthUs: Float, val flash: Int)

enum class StormPhase { None, Distant, Approaching, Overhead, Receding, Steady }

/**
 * Is the storm coming or going, from one station: strike rate and median strength over the last five minutes against
 * the five before. A trend, not a position. Port of OnAir (GPL-3).
 */
class StormTrend {
    private class E(val t: Double, val db: Float)
    private val s = ArrayDeque<E>()
    private var best = 0f
    var rateNow = 0.0; private set
    var dbChange = 0f; private set

    fun add(t: Double, db: Float) { s.addLast(E(t, db)); best = max(best, db) }

    fun update(now: Double): StormPhase {
        while (s.isNotEmpty() && s.first().t < now - 600.0) s.removeFirst()
        val a = ArrayList<Float>(); val b = ArrayList<Float>()
        for (e in s) (if (e.t < now - 300.0) a else b).add(e.db)
        rateNow = b.size / 5.0
        val ratePrev = a.size / 5.0
        val medNow = med(b); val medPrev = med(a)
        dbChange = if (a.size >= 4 && b.size >= 4) medNow - medPrev else 0f
        if (s.size < 5) return StormPhase.None
        if (rateNow >= 12 && best - medNow <= 6f) return StormPhase.Overhead
        if (a.size >= 4 && b.size >= 4) {
            val stronger = dbChange >= 2.5f; val weaker = dbChange <= -2.5f
            val more = rateNow >= ratePrev * 1.4; val fewer = rateNow <= ratePrev * 0.6
            if ((stronger && !fewer) || (more && !weaker && dbChange >= 0.5f)) return StormPhase.Approaching
            if ((weaker && !more) || (fewer && dbChange <= -0.5f)) return StormPhase.Receding
            return StormPhase.Steady
        }
        return if (rateNow < 3) StormPhase.Distant else StormPhase.Steady
    }

    private fun med(v: List<Float>): Float = if (v.isEmpty()) 0f else v.sorted()[v.size / 2]
}

/**
 * Sferics, the radio crashes of lightning: wideband impulses over the noise floor. The smoothed power (25 µs) is
 * compared with a floor (the median of 1 ms block means over the last 4 s); each crossing of the threshold is an
 * impulse (start, peak, width). Pulses closer than the merge time are one strike; strikes closer than 0.5 s one flash.
 * A train repeating at the mains half period (100 / 120 Hz) is interference and is left out (each impulse waits
 * 0.5 s so the train can be seen); an impulse longer than 5 ms is not lightning. Port of OnAir (GPL-3).
 */
class SfericsDetector(private val rate: Double, var thresholdDb: Double = 10.0, private val nowMs: () -> Long = System::currentTimeMillis) {
    private val w = max(16, (rate * 25e-6).roundToLong().toInt())
    private val blockLen = max(1, (rate * 1e-3).roundToLong().toInt())
    private val hold = max(1, (rate * 100e-6).roundToLong().toInt())
    private val win = FloatArray(w)
    private var wpos = 0
    private var wsum = 0.0
    private var blockSum = 0.0
    private var blockN = 0
    private val blocks = ArrayDeque<Float>()
    private var sinceMedian = 0
    private var floorLin = 0.0
    private var floorValid = false
    private var n = 0L
    private var active = false
    private var startN = 0L
    private var peak = 0.0
    private var below = 0
    private val startWall = nowMs()

    private class Ev(var t: Double, var endT: Double, var peakDb: Double, var hit: Boolean)
    private val pending = ArrayDeque<Ev>()
    private val lastTimes = ArrayDeque<Double>()
    private val hits = ArrayDeque<Boolean>()
    private var mainsOn = false
    private var gridP = 0.0
    private var gridT0 = 0.0
    private var lastStrikeT = -1.0
    private var flashNo = 0
    val storm = StormTrend()
    var strikes = 0L; private set
    var flashes = 0L; private set
    var mains = 0L; private set
    var tooLong = 0L; private set
    val mainsActive get() = mainsOn
    val floorDb get() = if (floorValid) 10 * log10(floorLin) else -200.0
    val timeSec get() = n / rate
    private val perMinute = HashMap<Long, Int>()
    val recent = ArrayDeque<SfericsStrike>()

    fun feed(re: FloatArray, im: FloatArray, cnt: Int) {
        var thr = floorLin * 10.0.pow(thresholdDb / 10)
        var endThr = floorLin * 10.0.pow((thresholdDb - 3) / 10)
        for (i in 0 until cnt) {
            val pw = re[i] * re[i] + im[i] * im[i]
            wsum += pw - win[wpos]; win[wpos] = pw; wpos = (wpos + 1) % w
            n++
            val sp = max(0.0, wsum) / w
            blockSum += sp
            if (++blockN >= blockLen) {
                blocks.addLast((blockSum / blockN).toFloat())
                if (blocks.size > 4000) blocks.removeFirst()
                blockSum = 0.0; blockN = 0
                if (++sinceMedian >= 100 || !floorValid) {
                    if (blocks.size >= 20 || floorValid) {
                        floorLin = max(1e-14, blocks.sorted()[blocks.size / 2].toDouble())
                        floorValid = blocks.size >= 500
                        sinceMedian = 0
                    }
                    thr = floorLin * 10.0.pow(thresholdDb / 10)
                    endThr = floorLin * 10.0.pow((thresholdDb - 3) / 10)
                }
            }
            if (!floorValid) continue
            if (!active) {
                if (sp > thr) { active = true; startN = n; peak = sp; below = 0 }
            } else {
                if (sp > peak) peak = sp
                if (sp < endThr) { if (++below >= hold) finish(n - below + 1) } else below = 0
            }
        }
        commit(n / rate)
    }

    private fun finish(endN: Long) {
        active = false
        val wd = (endN - startN) / rate
        if (wd > 0.005) { tooLong++; return }
        addEvent(startN / rate, endN / rate, 10 * log10(max(1e-30, peak / floorLin)))
    }

    private fun matchesMains(dt: Double): Boolean {
        if (dt <= 0 || dt > 0.05) return false
        for (t in doubleArrayOf(0.010, 1.0 / 120.0)) for (k in 1..5) { val e = k * t; if (abs(dt - e) <= max(0.0003, 0.04 * e)) return true }
        return false
    }

    private fun addEvent(tStart: Double, tEnd: Double, peakDb: Double) {
        pending.lastOrNull()?.let { e ->
            if (tStart - e.endT < MERGE_S) { e.peakDb = max(e.peakDb, peakDb); e.endT = tEnd; return }
        }
        var hit = lastTimes.any { matchesMains(tStart - it) }
        var nominal = 0.0
        lastTimes.lastOrNull()?.let { lt -> val dt = tStart - lt; for (t in doubleArrayOf(0.010, 1.0 / 120.0)) if (abs(dt - t) <= max(0.0003, 0.04 * t)) nominal = t }
        if (mainsOn && gridP > 0) {
            val k = Math.round((tStart - gridT0) / gridP)
            hit = k >= 1 && abs(tStart - gridT0 - k * gridP) <= 0.0005
        }
        if (hit) gridT0 = tStart
        if (nominal > 0 && hit) gridP = nominal
        lastTimes.addLast(tStart); if (lastTimes.size > 4) lastTimes.removeFirst()
        hits.addLast(hit); if (hits.size > 32) hits.removeFirst()
        if (hits.size >= 32) {
            val h = hits.count { it }
            if (!mainsOn && h >= 24) mainsOn = true else if (mainsOn && h < 12) { mainsOn = false; gridP = 0.0 }
        }
        pending.addLast(Ev(tStart, tEnd, peakDb, hit))
    }

    private fun commit(now: Double) {
        while (pending.isNotEmpty() && pending.first().t < now - 0.5) {
            val e = pending.removeFirst()
            if (mainsOn && e.hit) { mains++; continue }
            strikes++
            if (lastStrikeT < 0 || e.t - lastStrikeT > 0.5) { flashes++; flashNo++ }
            lastStrikeT = e.t
            perMinute.merge(floor(e.t / 60).toLong(), 1, Int::plus)
            recent.addLast(SfericsStrike(e.t, startWall + (e.t * 1000).roundToLong(), e.peakDb.toFloat(), ((e.endT - e.t) * 1e6).toFloat(), flashNo))
            if (recent.size > 200) recent.removeFirst()
            storm.add(e.t, e.peakDb.toFloat())
        }
    }

    /** Strikes in each of the last [minutes] minutes, oldest first. */
    fun histogram(minutes: Int = 60): IntArray {
        val cur = floor(n / rate / 60).toLong()
        perMinute.keys.removeAll { cur - it >= minutes }
        return IntArray(minutes) { perMinute[cur - (minutes - 1 - it)] ?: 0 }
    }

    /** Strikes in the last minute. */
    fun perMinuteNow(): Int { val now = n / rate; return recent.count { it.timeSec >= now - 60 } }

    private companion object { const val MERGE_S = 0.0005 }
}

/** The capture for sferics: 2.4 MS/s brought down to 600 kS/s, a slice wide enough for the impulses' fast edges. */
class SfericsReceiver(thresholdDb: Double = 10.0) {
    private val dec = Decimator(4, 240_000.0 / SAMPLE_RATE, 32)
    private val re = FloatArray(1 shl 16)
    private val im = FloatArray(1 shl 16)
    val detector = SfericsDetector(RATE.toDouble(), thresholdDb)

    fun feed(buf: ByteArray, len: Int) {
        var off = 0
        while (off < len) {
            val m = minOf(4 * re.size * 2, len - off)
            val k = dec.process(if (off == 0 && m == len) buf else buf.copyOfRange(off, off + m), m, re, im, 0)
            detector.feed(re, im, k)
            off += m
        }
    }

    companion object {
        const val SAMPLE_RATE = 2_400_000
        const val RATE = 600_000
    }
}
