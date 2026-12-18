package com.allnetworktools

import com.allnetworktools.data.sdr.Dab
import com.allnetworktools.data.sdr.DabAacFormat
import com.allnetworktools.data.sdr.DabEnsemble
import com.allnetworktools.data.sdr.DabListener
import com.allnetworktools.data.sdr.DabReceiver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** How far into the noise the DAB receiver still finds the ensemble and plays its programme. */
class DabSensitivityTest {
    private val eid = 0xF0A1
    private val sid = 0xF2C3
    private val subId = 3
    private val bitrate = 48
    private val start = 18
    private val size = 6 * (bitrate / 8)
    private val header = 0x40 or 0x20 or 0x08

    private fun fibs(): List<ByteArray> {
        val fig00 = DabTx.fig0(0, byteArrayOf((eid ushr 8).toByte(), eid.toByte(), 0x00, 0x00))
        val fig01 = DabTx.fig0(1, DabTx.subchannel(subId, start, size, 3, false))
        val fig02 = DabTx.fig0(2, DabTx.service(sid, subId))
        val list = listOf(
            DabTx.fib(fig00 + fig01 + fig02),
            DabTx.fib(DabTx.fig1Label(0, eid, "Test Ensemble")),
            DabTx.fib(DabTx.fig1Label(1, sid, "Radio Essai", 0xF800)),
        )
        return List(12) { list.getOrElse(it) { DabTx.fib(ByteArray(0)) } }
    }

    /** [frames] transmission frames: the FIC and the DAB+ programme (three AUs of numbered bytes a superframe). */
    private fun air(frames: Int): Pair<FloatArray, FloatArray> {
        val ficBits = ByteArray(Dab.FIC_SYMBOLS * Dab.BITS_PER_SYMBOL)
        val f = fibs()
        for (b in 0 until 4) DabTx.ficBlock(f.subList(b * 3, b * 3 + 3)).copyInto(ficBits, b * Dab.FIC_BLOCK)
        val il = DabTx.Interleaver(size * Dab.CU_BITS)
        val rnd = kotlin.random.Random(11)
        val mod = DabTx.Modulator()
        val queue = ArrayDeque<ByteArray>()
        var au = 0
        val frameBytes = 3 * bitrate
        val re = FloatArray(frames * Dab.FRAME)
        val im = FloatArray(frames * Dab.FRAME)
        repeat(frames) { fr ->
            val bits = ByteArray(75 * Dab.BITS_PER_SYMBOL) { rnd.nextInt(2).toByte() }
            ficBits.copyInto(bits, 0)
            for (c in 0 until 4) {
                if (queue.isEmpty()) {
                    val aus = List(3) { val a = au++; ByteArray(60) { j -> (a * 3 + j).toByte() } }
                    val sf = DabTx.superframe(frameBytes, header, aus)
                    for (k in 0 until 5) queue.addLast(sf.copyOfRange(k * frameBytes, (k + 1) * frameBytes))
                }
                val coded = il.next(DabTx.eepFrame(queue.removeFirst(), bitrate, 3, false))
                coded.copyInto(bits, ficBits.size + c * Dab.CIF_BITS + start * Dab.CU_BITS)
            }
            val (r, i) = mod.frame(bits)
            r.copyInto(re, fr * Dab.FRAME); i.copyInto(im, fr * Dab.FRAME)
        }
        return re to im
    }

    private val clean by lazy { air(FRAMES) }

    /** Frequency error, a late start and noise at [snrDb] over the 2.048 MHz (signal of unit power). */
    private fun channel(snrDb: Double, hz: Double, seed: Long, lead: Int = 31_337): Pair<FloatArray, FloatArray> {
        val (sr, si) = clean
        val g = java.util.Random(seed)
        val n = sr.size + lead
        val sigma = sqrt(0.5 / Math.pow(10.0, snrDb / 10))
        val oR = FloatArray(n)
        val oI = FloatArray(n)
        for (m in 0 until n) {
            val k = m - lead
            val r = if (k >= 0) sr[k].toDouble() else 0.0
            val q = if (k >= 0) si[k].toDouble() else 0.0
            val ph = 2 * PI * hz * m / Dab.SAMPLE_RATE
            val c = cos(ph); val s = sin(ph)
            oR[m] = (r * c - q * s + sigma * g.nextGaussian()).toFloat()
            oI[m] = (r * s + q * c + sigma * g.nextGaussian()).toFloat()
        }
        return oR to oI
    }

    class Result(val locked: Boolean, val label: String?, val ficGood: Int, val ficBad: Int, val ausOk: Int, val ausBad: Int)

    private fun run(sig: Pair<FloatArray, FloatArray>, play: Boolean): Result {
        var ens: DabEnsemble? = null
        var aus = 0
        val rx = DabReceiver(object : DabListener {
            override fun ensemble(e: DabEnsemble) { ens = e }
            override fun au(data: ByteArray, off: Int, len: Int, format: DabAacFormat) { aus++ }
        })
        if (play) rx.play(sid)
        val (r, i) = sig
        var p = 0
        while (p < r.size) {
            val n = minOf(65_536, r.size - p)
            rx.feed(r.copyOfRange(p, p + n), i.copyOfRange(p, p + n), n)
            p += n
        }
        val st = rx.stats()
        val (good, bad) = ficOf(rx)
        return Result(st.locked, ens?.label, good, bad, aus, st.ausBad)
    }

    private fun ficOf(rx: DabReceiver): Pair<Int, Int> {
        val field = DabReceiver::class.java.getDeclaredField("fic").also { it.isAccessible = true }
        val fic = field.get(rx) as com.allnetworktools.data.sdr.DabFic
        return fic.good to fic.bad
    }

    /**
     * At 1 dB the FIC still gets a FIB in five through, enough to name the ensemble and its programme. The null symbol
     * is then only 3.5 dB below the signal: the receiver used to want it 4 dB down and never locked.
     */
    @Test
    fun findsTheEnsembleAtOneDb() {
        for (seed in 1L..2L) {
            val r = run(channel(1.0, 3_210.0, seed), play = false)
            assertTrue("seed $seed locked", r.locked)
            assertEquals("seed $seed", "Test Ensemble", r.label)
            assertTrue("seed $seed fic ${r.ficGood}/${r.ficGood + r.ficBad}", r.ficGood > 0)
        }
    }

    /** Noise alone, Gaussian or as an 8-bit stick hands it over, never locks. */
    @Test
    fun noiseAloneNeverLocks() {
        val g = java.util.Random(77)
        val n = 6 * Dab.FRAME
        val r = run(FloatArray(n) { g.nextGaussian().toFloat() * 0.5f } to FloatArray(n) { g.nextGaussian().toFloat() * 0.5f }, play = true)
        assertFalse(r.locked)
        assertEquals(0, r.ficGood + r.ficBad)
        val rx = DabReceiver(object : DabListener {})
        val buf = ByteArray(131_072)
        repeat(n * 2 / buf.size) {
            for (k in buf.indices) buf[k] = (g.nextGaussian() * 20).toInt().coerceIn(-127, 127).toByte()
            rx.feed(buf, buf.size)
            assertFalse(rx.locked)
        }
    }

    /**
     * The soft bits out of the OFDM demodulator carry as much as differential detection of π/4-DQPSK can in white
     * noise (0.456 bit at 3 dB a carrier, 0.643 at 5 dB, from a simulation of the detector alone): nothing is lost
     * to synchronisation, the frequency error or the normalisation.
     */
    @Test
    fun softBitsAreAsGoodAsDifferentialDetectionAllows() {
        val ficBits = ByteArray(Dab.FIC_SYMBOLS * Dab.BITS_PER_SYMBOL)
        val f = fibs()
        for (b in 0 until 4) DabTx.ficBlock(f.subList(b * 3, b * 3 + 3)).copyInto(ficBits, b * Dab.FIC_BLOCK)
        for ((snr, bound) in listOf(1.75 to 0.456, 3.75 to 0.643)) {
            val all = ArrayList<Float>()
            val ofdm = com.allnetworktools.data.sdr.DabOfdm { fr -> for (i in fr.fic.indices) all += if (ficBits[i].toInt() == 0) fr.fic[i] else -fr.fic[i] }
            ofdm.wantMsc = false
            val (r, i) = channel(snr, 3_210.0, 5)
            var p = 0
            while (p < r.size) { val n = minOf(65_536, r.size - p); ofdm.feed(r.copyOfRange(p, p + n), i.copyOfRange(p, p + n), n); p += n }
            var best = 0.0
            for (a in 1..80) {
                val sc = a * 0.05
                var acc = 0.0
                for (v in all) acc += Math.log1p(Math.exp(-sc * v)) / Math.log(2.0)
                best = maxOf(best, 1 - acc / all.size)
            }
            assertTrue("SNR $snr: $best bit of ${all.size}", best > bound - 0.01)
        }
    }

    companion object {
        const val FRAMES = 16
    }
}
