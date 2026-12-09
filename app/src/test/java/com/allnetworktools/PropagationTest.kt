package com.allnetworktools

import com.allnetworktools.data.net.BandState
import com.allnetworktools.data.net.HfBand
import com.allnetworktools.data.net.Propagation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class PropagationTest {
    private val stations = """[{"yf1": null, "scalef2": 40.367, "id": 1, "md": "3.505", "tec": null, "foes": null, "fof2": 7.55, "foe": 2.8, "cs": 90.0,
        "station": {"name": "Roquetes, Spain", "code": "EB040", "latitude": "40.8", "id": 3, "longitude": "0.5"}, "time": "2026-12-09T12:45:01", "mufd": 26.462, "hmf2": 223.788, "source": "giro"},
        {"fof2": 8.6, "cs": 100.0, "station": {"name": "Austin, TX, USA", "code": "AU930", "latitude": "30.4", "id": 1, "longitude": "262.3"}, "time": "2026-03-19T22:10:05", "mufd": 28.827, "hmf2": null},
        {"fof2": 6.1, "cs": 80.0, "station": {"name": "Dourbes, Belgium", "code": "DB049", "latitude": "50.1", "id": 9, "longitude": "4.6"}, "time": "2026-12-09T12:30:00", "mufd": 19.0, "hmf2": 250}]"""

    @Test
    fun parsesAndPicksTheNearestFresh() {
        val s = Propagation.parseStations(stations)
        assertEquals(3, s.size)
        assertEquals(-97.7, s[1].lon, 0.01)
        assertNull(s[1].hmF2)
        val now = s[0].atMs + 10 * 60_000L
        // from Paris: Dourbes (Belgium) is nearer than Roquetes; Austin is months old
        val near = Propagation.nearest(s, 48.86, 2.35, now)
        assertEquals(listOf("DB049", "EB040"), near.map { it.code })
        val d = near.first()
        assertEquals(BandState.Open, Propagation.state(HfBand("20 m", 14.2), d))
        assertEquals(BandState.Short, Propagation.state(HfBand("40 m", 5.35), d.copy(muf = 5.0)))
        assertEquals(BandState.Closed, Propagation.state(HfBand("10 m", 28.5), d))
        assertEquals(213.0, Propagation.distanceKm(48.86, 2.35, 50.1, 4.6), 5.0)
    }

    @Test
    fun kpAndFlux() {
        val kp = """[{"time_tag":"2026-12-02T00:00:00","Kp":0.67,"a_running":3},{"time_tag":"2026-12-02T03:00:00","Kp":5.33,"a_running":7}]"""
        val (k, _) = Propagation.parseKp(kp)!!
        assertEquals(5.33, k, 1e-9)
        assertEquals(2, Propagation.kpLevel(k)); assertEquals(1, Propagation.gScale(k)); assertEquals(0, Propagation.gScale(3.0))
        val old = """[["time_tag","Kp","a_running","station_count"],["2026-12-02 00:00:00.000","1.67","6","8"]]"""
        assertEquals(1.67, Propagation.parseKp(old)!!.first, 1e-9)
        val fx = """[{"time_tag":"2026-12-08T20:00:00","flux":1.21e+002},{"time_tag":"2026-12-08T22:00:00","flux":1.2e+002}]"""
        assertEquals(120.0, Propagation.parseFlux(fx)!!, 1e-9)
    }
}
