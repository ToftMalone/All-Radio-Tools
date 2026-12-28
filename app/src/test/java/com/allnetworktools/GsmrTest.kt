package com.allnetworktools

import com.allnetworktools.data.sdr.Gsmr
import com.allnetworktools.data.sdr.GsmrCell
import com.allnetworktools.data.sdr.GsmrReceiver
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

class GsmrTest {
    private val lai = Gsmr.Lai(208, 14, 2, 0x1234)

    @Test
    fun codingRoundTrips() {
        val si3 = Gsmr.encodeSi3(4321, lai)
        val c = Gsmr.xcchEncode(si3)
        val llr = FloatArray(456) { if (c[it] == 0) 4f else -4f }
        llr[17] = -llr[17]; llr[300] = -llr[300]
        assertArrayEquals(si3, Gsmr.xcchDecode(llr))
        val s = Gsmr.schEncode(37, 51_001)
        val (bsic, fn) = Gsmr.schDecode(FloatArray(78) { if (s[it] == 0) 4f else -4f })!!
        assertEquals(37, bsic); assertEquals(51_001L, fn)
        val p = Gsmr.parse(si3)!!
        assertEquals(lai, p.lai); assertEquals(4321, p.cellId)
        assertEquals(listOf(961, 968, 972), Gsmr.parse(Gsmr.encodeSi2(listOf(968, 961, 972)))!!.arfcns)
        assertEquals(listOf(3, 40, 124), Gsmr.parse(Gsmr.encodeSi2(listOf(40, 3, 124)))!!.arfcns)
        assertEquals(968, Gsmr.hzToArfcn(923.8e6)); assertEquals(923.8e6, Gsmr.arfcnHz(968), 1.0)
    }

    /** TS0 of a BCCH carrier: FCCH, SCH and System Information 3 / 2, at 16 samples a symbol. */
    internal fun carrier(bsic: Int, fn0: Long, frames: Int, cellId: Int, total: Int): Pair<FloatArray, FloatArray> {
        val re = FloatArray(total); val im = FloatArray(total)
        val sps = 16
        val si3 = Gsmr.encodeSi3(cellId, lai); val si2 = Gsmr.encodeSi2(listOf(961, 968, 972))
        val (dr, di) = Gsmr.gmskBurst(Gsmr.DUMMY, sps)
        fun put(r: FloatArray, q: FloatArray, at: Int) { for (i in r.indices) { val j = at + i; if (j in 0 until total) { re[j] += r[i]; im[j] += q[i] } } }
        for (k in 0 until frames) {
            // slots 1–7 (156.25 symbols apart) carry dummy bursts: the carrier never stops
            for (ts in 1 until 8) put(dr, di, k * 1250 * sps + ts * 2500 - 2 * sps)
            val fn = fn0 + k
            val t51 = (fn % 51).toInt()
            val bits: IntArray = when {
                t51 % 10 == 0 && t51 < 50 -> Gsmr.fcchBurst()
                t51 % 10 == 1 && t51 < 50 -> Gsmr.syncBurst(Gsmr.schEncode(bsic, fn))
                t51 in 2..5 -> {
                    val msg = if ((fn / 51) % 2 == 0L) si3 else si2
                    val c = Gsmr.xcchEncode(msg)
                    val d = IntArray(114)
                    for (j in 0 until 456) if (j % 4 == t51 - 2) d[Gsmr.interleavePos(j)] = c[j]
                    Gsmr.normalBurst(d, bsic and 7)
                }
                else -> Gsmr.DUMMY
            }
            val (r, q) = Gsmr.gmskBurst(bits, sps)
            put(r, q, k * 1250 * sps - 2 * sps)
        }
        return re to im
    }

    @Test
    fun receiverFindsTwoCells() {
        val fs = GsmrReceiver.SAMPLE_RATE.toDouble()
        val total = GsmrReceiver.CAPTURE
        val frames = total / 20000 + 1
        val a = carrier(21, 51L * 100 + 40, frames, 4321, total)
        val b = carrier(13, 51L * 777 + 7, frames, 999, total)
        val rnd = Random(4)
        val buf = ByteArray(2 * total)
        for (i in 0 until total) {
            val pa = 2 * PI * (800_000.0 + 1_300.0) * i / fs; val pb = 2 * PI * (-600_000.0) * i / fs
            val r = 0.5 * (a.first[i] * cos(pa) - a.second[i] * sin(pa)) + 0.3 * (b.first[i] * cos(pb) - b.second[i] * sin(pb)) + rnd.nextGaussian(0.02)
            val q = 0.5 * (a.first[i] * sin(pa) + a.second[i] * cos(pa)) + 0.3 * (b.first[i] * sin(pb) + b.second[i] * cos(pb)) + rnd.nextGaussian(0.02)
            buf[2 * i] = (r * 127).toInt().coerceIn(-127, 127).toByte(); buf[2 * i + 1] = (q * 127).toInt().coerceIn(-127, 127).toByte()
        }
        var cells: List<GsmrCell> = emptyList()
        val rx = GsmrReceiver(GsmrReceiver.CENTER_HZ, { cells = it }, background = false)
        rx.feed(buf, buf.size)
        val c1 = cells.firstOrNull { it.bsic == 21 }
        assertNotNull(cells.toString(), c1)
        assertEquals(968, c1!!.arfcn)
        assertEquals(lai, c1.lai); assertEquals(4321, c1.cellId)
        assertTrue(c1.si.toString(), "SI2" in c1.si)
        assertEquals(listOf(961, 968, 972), c1.neighbours)
        val c2 = cells.firstOrNull { it.bsic == 13 }
        assertNotNull(cells.toString(), c2); assertEquals(961, c2!!.arfcn)
    }

    private fun Random.nextGaussian(s: Double): Double {
        var u = 0.0; repeat(12) { u += nextDouble() }; return (u - 6) * s
    }
}
