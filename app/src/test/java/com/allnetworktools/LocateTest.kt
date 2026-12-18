package com.allnetworktools

import com.allnetworktools.data.sdr.Locate
import com.allnetworktools.data.sdr.LocateBearing
import com.allnetworktools.data.sdr.LocateEstimate
import com.allnetworktools.data.sdr.LocateLevel
import com.allnetworktools.data.sdr.LocateMeter
import com.allnetworktools.data.sdr.LocateSample
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocateTest {
    private val lat0 = 45.1885
    private val lon0 = 5.7245

    private fun at(x: Double, y: Double) = Locate.lat(lat0, y) to Locate.lon(lat0, lon0, x)

    private fun Random.gauss(): Double = sqrt(-2 * ln(nextDouble().coerceAtLeast(1e-12))) * cos(2 * PI * nextDouble())

    /** Readings along a walk: the level falls as 10·n·log10(d) with shadowing of [sigma] dB. */
    private fun walk(tx: Pair<Double, Double>, path: List<Pair<Double, Double>>, n: Double = 2.6, sigma: Double = 4.0, seed: Int = 1): List<LocateSample> {
        val rnd = Random(seed)
        return path.mapIndexed { i, (x, y) ->
            val d = sqrt((x - tx.first) * (x - tx.first) + (y - tx.second) * (y - tx.second) + 4.0)
            val level = -20 - 10 * n * log10(d) + sigma * rnd.gauss()
            val (la, lo) = at(x, y)
            LocateSample(i * 1000L, la, lo, 5f, level.toFloat(), -95f)
        }
    }

    /** A walk along streets: an L-shaped route with a detour, every 3 m. */
    private fun streets(): List<Pair<Double, Double>> {
        val out = ArrayList<Pair<Double, Double>>()
        for (k in 0..80) out += (-120.0 + 3 * k) to -60.0
        for (k in 0..60) out += 120.0 to (-60.0 + 3 * k)
        for (k in 0..40) out += (120.0 - 3 * k) to 120.0
        return out
    }

    @Test
    fun pathLossFitFindsTheTransmitter() {
        val tx = 40.0 to 35.0
        val e = Locate.fit(walk(tx, streets()))
        assertNotNull(e)
        e!!
        assertEquals(LocateEstimate.Method.PathLoss, e.method)
        val (la, lo) = at(tx.first, tx.second)
        val err = Locate.distanceM(e.lat, e.lon, la, lo)
        assertTrue("error $err m", err < 30)
        assertTrue("radius ${e.radiusM} vs error $err", e.radiusM >= err)
        assertEquals(2.6, e.exponent!!, 0.6)
        assertTrue(!e.beyond)
    }

    @Test
    fun aTransmitterBeyondTheWalkIsSaidToBeFurther() {
        // Walking a straight street towards it, without passing it.
        val path = (0..60).map { (-200.0 + 3 * it) to 0.0 }
        val e = Locate.fit(walk(400.0 to 0.0, path, sigma = 2.0))
        assertNotNull(e)
        val far = Locate.distanceM(e!!.lat, e.lon, at(0.0, 0.0).first, at(0.0, 0.0).second)
        assertTrue("beyond ${e.beyond} far $far radius ${e.radiusM} n ${e.exponent}", e.beyond || far > 150)
    }

    @Test
    fun tooFewReadingsGiveTheCentroidOnly() {
        val few = walk(10.0 to 10.0, listOf(0.0 to 0.0, 5.0 to 0.0, 10.0 to 0.0, 15.0 to 2.0))
        assertNull(Locate.fit(few))
        val c = Locate.centroid(few)
        assertNotNull(c)
        assertEquals(LocateEstimate.Method.Centroid, c!!.method)
        // Unheard readings never count.
        assertNull(Locate.centroid(few.map { it.copy(levelDb = -96f) }))
    }

    @Test
    fun bearingFromATurnWithADirectionalAntenna() {
        val rnd = Random(7)
        val target = 237.0
        // A Yagi-like pattern: 20 dB front to back, readings every 4° with 1.5 dB of noise.
        val readings = (0 until 90).map { k ->
            val az = (k * 4.0 + 13) % 360
            val off = Math.toRadians(Locate.turn(target, az))
            val gain = 10 * log10(0.01 + 0.99 * ((1 + cos(off)) / 2).let { it * it * it })
            az to (-60 + gain + 1.5 * rnd.gauss()).toFloat()
        }
        val b = Locate.bearing(readings)
        assertNotNull(b)
        assertEquals(target, b!!.first, 6.0)
        assertTrue(b.second < 40)
        // Half a turn is not enough.
        assertNull(Locate.bearing(readings.filter { it.first < 180 }))
    }

    @Test
    fun bearingsCrossOnTheTransmitter() {
        val tx = 300.0 to 420.0
        fun bearingFrom(x: Double, y: Double, err: Double): LocateBearing {
            val (la, lo) = at(x, y)
            val (tla, tlo) = at(tx.first, tx.second)
            return LocateBearing(la, lo, Locate.azimuthDeg(la, lo, tla, tlo) + err, 8.0, 0)
        }
        val e = Locate.triangulate(listOf(bearingFrom(0.0, 0.0, 2.0), bearingFrom(500.0, 0.0, -2.0), bearingFrom(0.0, 600.0, 1.0)))
        assertNotNull(e)
        val (la, lo) = at(tx.first, tx.second)
        val err = Locate.distanceM(e!!.lat, e.lon, la, lo)
        assertTrue("error $err", err < 40)
        assertEquals(LocateEstimate.Method.Bearings, e.method)
        // Two lines almost parallel cross too far away to trust.
        assertNull(Locate.triangulate(listOf(bearingFrom(0.0, 0.0, 0.0), bearingFrom(5.0, 0.0, 0.0))))
        // A crossing behind the bearings is not taken.
        val (a1, o1) = at(0.0, 0.0)
        val (a2, o2) = at(100.0, 0.0)
        assertNull(Locate.triangulate(listOf(LocateBearing(a1, o1, 225.0, 5.0, 0), LocateBearing(a2, o2, 135.0, 5.0, 0))))
    }

    @Test
    fun compassPointsAndTurns() {
        assertEquals(0, Locate.compassPoint(355.0))
        assertEquals(1, Locate.compassPoint(40.0))
        assertEquals(6, Locate.compassPoint(270.0))
        assertEquals(-20.0, Locate.turn(10.0, 350.0), 1e-9)
        assertEquals(90.0, Locate.distanceM(lat0, lon0, at(90.0, 0.0).first, at(90.0, 0.0).second), 0.5)
        assertEquals(90.0, Locate.azimuthDeg(lat0, lon0, at(90.0, 0.0).first, at(90.0, 0.0).second), 0.5)
    }

    /** I/Q bytes: noise of [noise] (0-127 scale) and a tone at [hz] of [amp], present when [on] says so. */
    private fun iq(n: Int, hz: Double, amp: Double, noise: Double, on: (Int) -> Boolean, seed: Int = 3): ByteArray {
        val rnd = Random(seed)
        val b = ByteArray(2 * n)
        for (i in 0 until n) {
            val a = if (on(i)) amp else 0.0
            val p = 2 * PI * hz * i / 2_000_000
            b[2 * i] = (a * cos(p) + noise * rnd.gauss()).roundToInt().coerceIn(-127, 127).toByte()
            b[2 * i + 1] = (a * sin(p) + noise * rnd.gauss()).roundToInt().coerceIn(-127, 127).toByte()
        }
        return b
    }

    @Test
    fun meterReadsTheChannelOverTheNoise() {
        val out = ArrayList<LocateLevel>()
        val m = LocateMeter(2_000_000, 400_000, 25_000) { out += it }
        m.feed(iq(700_000, 401_000.0, 20.0, 4.0, { true }), 1_400_000)
        assertEquals(3, out.size)
        val l = out.last()
        // A tone of 20 over noise of 4 per component: 20²/(2·4²·29k/2M) is 29 dB over the channel's mean noise, a couple
        // of dB less over the peak an empty channel reads.
        assertEquals("peak ${l.peakDb} mean ${l.meanDb} noise ${l.noiseDb}", 27f, l.peakDb - l.noiseDb, 3f)
        assertTrue(!l.clipped)
        val quiet = ArrayList<LocateLevel>()
        val m2 = LocateMeter(2_000_000, 400_000, 25_000) { quiet += it }
        m2.feed(iq(400_000, -300_000.0, 20.0, 4.0, { true }), 800_000)
        assertEquals(2, quiet.size)
        // Off the channel, nothing: an empty channel reads its own noise.
        assertEquals(0f, quiet.last().peakDb - quiet.last().noiseDb, 1.5f)
    }

    @Test
    fun meterCatchesAShortBurst() {
        val out = ArrayList<LocateLevel>()
        val m = LocateMeter(2_000_000, 400_000, 25_000) { out += it }
        // 15 ms of key-fob burst in each tenth of a second.
        m.feed(iq(600_000, 400_000.0, 30.0, 4.0, { it % 200_000 in 50_000 until 80_000 }), 1_200_000)
        val l = out.last()
        assertTrue("peak over noise ${l.peakDb - l.noiseDb}", l.peakDb - l.noiseDb > 25)
        // The mean, over the whole tenth of a second, is well under the peak.
        assertTrue(l.meanDb < l.peakDb - 5)
    }

    /** Ten reports of a steady tone [snrDb] over the noise of a [bw] channel (noise of 4 per component, seed 7). */
    private fun steady(bw: Int, snrDb: Double): List<LocateLevel> {
        val rnd = java.util.Random(7)
        val noise = 4.0
        val amp = if (snrDb.isNaN()) 0.0 else sqrt(2 * noise * noise * (bw + 2 * 1953.0) / 2e6 * Math.pow(10.0, snrDb / 10))
        val out = ArrayList<LocateLevel>()
        val m = LocateMeter(2_000_000, 400_000, bw) { out += it }
        val b = ByteArray(4_000_000)
        for (i in 0 until 2_000_000) {
            val p = 2 * PI * 401_000.0 * i / 2e6
            b[2 * i] = (amp * cos(p) + noise * rnd.nextGaussian()).roundToInt().coerceIn(-127, 127).toByte()
            b[2 * i + 1] = (amp * sin(p) + noise * rnd.nextGaussian()).roundToInt().coerceIn(-127, 127).toByte()
        }
        m.feed(b, b.size)
        return out
    }

    @Test
    fun aSteadyCarrierIsHeardByItsMean() {
        // 2 dB over the noise of a 5 kHz channel: by the peak alone (as before) half the reports reach the 3 dB of
        // "heard", by the mean all of them (measured: some 1.5 dB gained at 5 kHz, 1 dB at 25 and 200 kHz).
        val l = steady(5_000, 2.0)
        assertEquals(10, l.size)
        assertTrue("by peak ${l.count { it.peakDb - it.noiseDb >= 3f }}", l.count { it.peakDb - it.noiseDb >= 3f } <= 6)
        assertEquals(10, l.count { it.overDb >= 3f })
        // The level kept is the mean's noise floor plus that: for a steady carrier, its own mean, never above its peak.
        l.forEach {
            assertEquals(it.meanNoiseDb + it.overDb, it.levelDb, 1e-4f)
            assertEquals(it.overDb, it.levelDb - it.floorDb, 1e-4f)
            assertTrue("level ${it.levelDb} over peak ${it.peakDb}", it.levelDb <= it.peakDb + 1e-4f)
        }
        steady(5_000, 30.0).forEach { assertTrue("level ${it.levelDb} over peak ${it.peakDb}", it.levelDb <= it.peakDb + 1e-4f) }
        assertTrue(steady(25_000, 0.0).count { it.overDb >= 3f } > steady(25_000, 0.0).count { it.peakDb - it.noiseDb >= 3f })
    }

    @Test
    fun noiseAloneIsNotHeardByItsMean() {
        for (bw in listOf(5_000, 25_000, 200_000)) {
            val l = steady(bw, Double.NaN)
            l.forEach { assertEquals("bw $bw", 0f, it.meanDb - it.meanNoiseDb, 0.8f); assertTrue(it.overDb < 3f) }
        }
    }
}
