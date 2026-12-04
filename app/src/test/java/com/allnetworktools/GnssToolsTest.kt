package com.allnetworktools

import com.allnetworktools.data.AltitudeCheck
import com.allnetworktools.data.CompassCheck
import com.allnetworktools.data.Constellation
import com.allnetworktools.data.GnssIntegrity
import com.allnetworktools.data.GnssRaw
import com.allnetworktools.data.IntegritySample
import com.allnetworktools.data.RawAgc
import com.allnetworktools.data.RawClock
import com.allnetworktools.data.RawEpoch
import com.allnetworktools.data.RawMeasurement
import com.allnetworktools.data.SatGeo
import com.allnetworktools.data.Satellite
import com.allnetworktools.data.SkyMask
import com.allnetworktools.data.Verdict
import com.allnetworktools.ui.pages.gnss.GlobeProjection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin

/** Raw epochs built backwards from known ranges, for tests and screenshots. */
object GnssFake {
    /** 2026-10-20 10:15:12 GPS time, as nanoseconds since the GPS epoch. */
    val gpsNs: Long = (1_792_491_312_000L - GnssRaw.GPS_EPOCH_MS + 18_000) * 1_000_000L
    const val TIME_NANOS = 123_456_789_000L

    fun clock() = RawClock(TIME_NANOS, fullBiasNanos = TIME_NANOS - gpsNs, biasNanos = 0.0, biasUncertaintyNanos = 21.0, driftNanosPerSecond = 412.0, leapSecond = 18, elapsedRealtimeNanos = 9_000_000_000L)

    /** A measurement whose pseudorange is [rangeM] at the clock's epoch. */
    fun meas(c: Constellation, svid: Int, rangeM: Double, carrierHz: Double = 1575.42e6, cn0: Double = 40.0): RawMeasurement {
        val travel = (rangeM / GnssRaw.C * 1e9).toLong()
        val tx = when (c) {
            Constellation.Glonass -> Math.floorMod(gpsNs - 18_000_000_000L + 3 * 3_600_000_000_000L, GnssRaw.DAY_NS) - travel
            Constellation.BeiDou -> Math.floorMod(gpsNs - 14_000_000_000L, GnssRaw.WEEK_NS) - travel
            else -> Math.floorMod(gpsNs, GnssRaw.WEEK_NS) - travel
        }
        val state = if (c == Constellation.Glonass) GnssRaw.STATE_GLO_TOD_DECODED else GnssRaw.STATE_TOW_DECODED
        return RawMeasurement(c, svid, carrierHz, cn0, state or GnssRaw.STATE_CODE_LOCK, tx, adrState = 1, adrMeters = 1234.5, pseudorangeRateMps = -380.0)
    }

    fun epoch(sats: List<Satellite>): RawEpoch {
        val ms = sats.filter { it.cn0 > 20 }.flatMap { s ->
            val range = 20_200_000.0 + (90 - s.elevation) * 60_000.0
            listOfNotNull(
                meas(s.constellation, s.svid, range, cn0 = s.cn0.toDouble()),
                if (s.constellation in setOf(Constellation.GPS, Constellation.Galileo) && s.cn0 > 30) meas(s.constellation, s.svid, range + 2.1, 1176.45e6, s.cn0 - 4.0) else null,
            )
        }
        return RawEpoch(clock(), ms, listOf(RawAgc(Constellation.GPS, 1575.42e6, 4.2)), 1_792_491_294_000L, 9_000_000_000L)
    }
}

class GnssToolsTest {
    @Test fun utcFromTheGnssClock() {
        assertEquals(1_792_491_312_000.0, GnssRaw.utcMillis(GnssFake.clock())!!, 0.001)
    }

    @Test fun satellitesSeenFromFranceFlyOverTheFaceOfTheEarthTurnedToIt() {
        // 20,000 km up, a GPS satellite clears the horizon up to ~76° of arc (~8,460 km) away, a GEO one up to ~81°.
        assertEquals(76.1, SatGeo.horizonAngle(20_180.0), 0.1)
        assertEquals(81.3, SatGeo.horizonAngle(35_786.0), 0.1)
        // On the horizon due west of Paris, a GPS satellite flies over the far shore of the Atlantic.
        val (lat, lon) = SatGeo.subPoint(48.85, 2.35, 270.0, 0.0, 20_180.0)
        assertEquals(8_464.0, SatGeo.distanceKm(48.85, 2.35, lat, lon), 20.0)
        assertTrue(lat in 5.0..15.0 && lon in -85.0..-70.0)
        // Australia is out of reach: no satellite above it can be seen from France.
        assertTrue(SatGeo.distanceKm(48.85, 2.35, -33.87, 151.21) > 16_000)

        // The globe above Paris: the observer in the middle, north up, east right, the antipode hidden.
        val globe = GlobeProjection(48.85, 2.35)
        val xy = FloatArray(2)
        assertTrue(globe.project(48.85, 2.35, xy))
        assertEquals(0f, xy[0], 1e-6f)
        assertEquals(0f, xy[1], 1e-6f)
        assertTrue(globe.project(60.0, 2.35, xy) && xy[1] > 0 && abs(xy[0]) < 1e-6f)
        assertTrue(globe.project(48.85, 20.0, xy) && xy[0] > 0)
        assertFalse(globe.project(-48.85, -177.65, xy))
        // The edge of the visible zone is a circle around the observer: sin(76.1°) from the centre whichever way.
        for (az in 0 until 360 step 45) {
            val (la, lo) = SatGeo.destination(48.85, 2.35, az.toDouble(), 76.1)
            assertTrue(globe.project(la, lo, xy))
            assertEquals(sin(Math.toRadians(76.1)).toFloat(), hypot(xy[0], xy[1]), 1e-4f)
        }
    }

    @Test fun barometricFormula() {
        assertEquals(0.0, AltitudeCheck.altitude(1013.25, 1013.25), 1e-9)
        // Standard atmosphere: 898.75 hPa at 1,000 m.
        assertEquals(1000.0, AltitudeCheck.altitude(1013.25, 898.75), 1.0)
        assertEquals(540.0, AltitudeCheck.altitude(AltitudeCheck.seaLevel(950.0, 540.0), 950.0), 1e-6)
    }

    @Test fun barometerPinnedToTheSatellites() {
        // Ten minutes walking up 30 m on a stormy day (1,000 hPa at sea level); GNSS wanders ±5 m around the truth.
        val seaLevel = 1000.0
        val k = AltitudeCheck()
        for (i in 0..600) {
            val t = 50_000L + i * 1000L
            val h = 150.0 + 30.0 * i / 600
            k.pressure(t, seaLevel * (1 - h / 44_330.0).pow(5.255))
            k.fix(t, h + 5 * sin(i * 1.7) + 2 * cos(i * 0.37), 6.0)
        }
        assertEquals(seaLevel, k.seaLevelHpa!!, 0.3)
        assertEquals(180.0, k.baroAltitude()!!, 2.5)
        // The standard 1,013.25 hPa would put the walker 110 m too high.
        assertEquals(290.0, AltitudeCheck.altitude(AltitudeCheck.StandardHpa, k.pressureHpa!!), 5.0)
        assertEquals(30.0, k.ascentM, AltitudeCheck.StepM)
        assertEquals(0.0, k.descentM, 1e-9)
        val (_, spread) = k.gap()!!
        assertTrue("GNSS spread $spread", spread in 3.0..5.0)
        // An older fix arriving late changes nothing.
        val n = k.history.size
        k.fix(10_000L, 0.0, 1.0)
        assertEquals(n, k.history.size)
        k.reset()
        assertNull(k.seaLevelHpa)
        assertEquals(0.0, k.ascentM, 0.0)
    }

    @Test fun vagueFixesOrNoBarometerLeaveTheBarometerUnset() {
        val k = AltitudeCheck()
        k.pressure(0, 990.0)
        repeat(10) { k.fix(1000L + it * 1000, 200.0, 60.0) }
        assertNull(k.seaLevelHpa)
        assertNull(k.baroAltitude())
        assertNull(k.gap())
        val noBaro = AltitudeCheck()
        repeat(10) { noBaro.fix(1000L + it * 1000, 200.0 + it, 5.0) }
        assertNull(noBaro.pressureHpa)
        assertNull(noBaro.gap())
        assertEquals(10, noBaro.history.size)
    }

    private fun sky(cn0: (Int, Float) -> Float) = (0 until 10).map { i ->
        val el = 15f + i * 7f
        Satellite(Constellation.GPS, i + 1, cn0(i, el), el, i * 36f, true, null)
    }

    private fun sample(sats: List<Satellite>, agc: Double = 5.0, lat: Double = 48.85, netLat: Double = 48.851, t: Long = 0) =
        IntegritySample(t, sats, listOf(RawAgc(Constellation.GPS, 1575.42e6, agc)), lat, 2.35, 40.0, t, false, 120.0, netLat, 2.35, 30f)

    @Test fun quietSkyRaisesNothing() {
        val g = GnssIntegrity()
        var r = g.feed(sample(sky { _, el -> 28f + el / 4 }))
        repeat(20) { r = g.feed(sample(sky { _, el -> 28f + el / 4 }, t = it * 1000L)) }
        assertEquals(Verdict.Ok, r.jamming)
        assertEquals(Verdict.Ok, r.spoofing)
    }

    @Test fun detectsJamming() {
        val g = GnssIntegrity()
        repeat(30) { g.feed(sample(sky { _, el -> 28f + el / 4 }, t = it * 1000L)) }
        // A jammer: AGC falls 10 dB, every signal drops ~14 dB, half the sky lost.
        val r = g.feed(sample(sky { i, el -> if (i % 2 == 0) 0f else 14f + el / 4 }, agc = -5.0, t = 31_000))
        assertEquals(Verdict.Alert, r.jamming)
    }

    @Test fun detectsSpoofing() {
        val g = GnssIntegrity()
        repeat(10) { g.feed(sample(sky { _, el -> 28f + el / 4 }, t = it * 1000L)) }
        // All signals equally strong, unrelated to elevation, and the fix 30 km from the network position.
        val r = g.feed(sample(sky { i, _ -> 44f + (i % 3) * 0.3f }, lat = 49.12, t = 11_000))
        assertEquals(Verdict.Alert, r.spoofing)
        assertTrue(r.checks.first { it.title == "Sauts de position" }.verdict == Verdict.Alert)
    }

    @Test fun compassOffset() {
        assertEquals(-170f, CompassCheck.wrap(190f), 1e-4f)
        val c = CompassCheck()
        assertNull(c.feed(90f, 0.5f, 5f, 100f)) // standing still: no course
        repeat(10) { c.feed(358f + it * 0.2f, 1.6f, 5f, 8f + it * 0.2f) }
        assertEquals(10f, c.offset()!!.first, 0.01f)
    }

    @Test fun skyMaskFindsTheBuilding() {
        val m = SkyMask()
        repeat(5) {
            m.feed(
                listOf(
                    Satellite(Constellation.GPS, 1, 0f, 20f, 5f, false, null), // north, low: behind the building
                    Satellite(Constellation.GPS, 2, 0f, 40f, 10f, false, null),
                    Satellite(Constellation.GPS, 3, 42f, 25f, 185f, true, null), // south: clear
                    Satellite(Constellation.GPS, 4, 47f, 45f, 190f, true, null),
                    Satellite(Constellation.GPS, 5, 48f, 70f, 200f, true, null),
                ),
            )
        }
        assertEquals(1f, m.blockedShare(0, 0)!!, 0f)
        assertEquals(0f, m.blockedShare(0, 6)!!, 0f)
        assertNull(m.blockedShare(0, 3))
        assertTrue(6 in m.clearDirections() && 0 !in m.clearDirections())
        assertTrue(m.openSky()!! in 0.3f..0.8f)
    }
}
