package com.allnetworktools

import android.location.Location
import android.location.LocationManager
import com.allnetworktools.data.CellMeasure
import com.allnetworktools.data.CellState
import com.allnetworktools.data.DriveQualities
import com.allnetworktools.data.DriveTest
import com.allnetworktools.data.PositionSet
import com.allnetworktools.data.RadioTech
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A source that went silent keeps its last position: it must not place anything. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = FakeApp::class)
class PositionFreshnessTest {
    private val second = 1_000_000_000L
    /** An hour after the phone started. */
    private val now = 3_600 * second

    private fun fix(provider: String, ageS: Long, at: Long = now, lat: Double = 48.85, acc: Float = 5f) = Location(provider).apply {
        latitude = lat; longitude = 2.35; accuracy = acc
        elapsedRealtimeNanos = at - ageS * second
    }

    private fun gps(ageS: Long, at: Long = now, lat: Double = 48.85, acc: Float = 5f) = fix(LocationManager.GPS_PROVIDER, ageS, at, lat, acc)
    private fun fused(ageS: Long, at: Long = now, lat: Double = 48.85, acc: Float = 5f) = fix(LocationManager.FUSED_PROVIDER, ageS, at, lat, acc)

    private fun state(id: Long) = CellState(
        "Orange F", 1, "4G", "4G", "4G", false, true,
        CellMeasure(RadioTech.LTE, true, "B3", "EARFCN", 1850, 10, 1, id, null, null, "208", "01", -95, -10, 5, -70, null, null, null, null),
        emptyList(), emptyList(), 3, true,
    )

    @Before fun empty() = DriveTest.setForTest(emptyList())
    @After fun clean() = DriveTest.setForTest(emptyList())

    @Test fun theLimitFollowsTheRefresh() {
        val p = PositionSet(gps(16), fused(8), gps(2))
        // Asked every 15 s (cell watch), 16 s is normal; every 5 s (handover log), 8 s is; every 2 s, neither.
        assertNotNull(p.fresh(15_000, now).gnss)
        assertNull(p.fresh(5_000, now).gnss)
        assertNotNull(p.fresh(5_000, now).network)
        assertNull(p.fresh(2_000, now).network)
        assertNotNull(p.fresh(2_000, now).fused)
        assertNull(PositionSet(gps(60)).fresh(15_000, now).gnss)
    }

    @Test fun aSilentGpsGivesWayToAFreshFusedPosition() {
        val fused = fused(1)
        val gps = gps(1)
        assertSame(gps, DriveTest.place(PositionSet(gps, null, fused), now))
        assertSame(fused, DriveTest.place(PositionSet(gps(60), null, fused), now))
        // A vague GPS fix too.
        assertSame(fused, DriveTest.place(PositionSet(gps(1, acc = 400f), null, fused), now))
        assertNull(DriveTest.place(PositionSet(gps(60), null, fused(60)), now))
        assertNull(DriveTest.place(PositionSet(gps(60), null, fused(1, acc = 400f)), now))
    }

    @Test fun startedIndoorsWithAnOldFixRecordsNothing() {
        val old = PositionSet(gps(3_000), null, fused(3_000))
        assertNull(DriveTest.observe(state(1), DriveTest.place(old, now), 1_000))
        assertEquals(0, DriveTest.points.value.size)
    }

    @Test fun aTunnelLeavesAGap() {
        val entrance = PositionSet(gps(0))
        assertNotNull(DriveTest.observe(state(1), DriveTest.place(entrance, now), 0))
        // Two minutes inside, on another cell every 20 s: the position no longer comes.
        for (s in 10L..120L step 2) assertNull(DriveTest.observe(state(1 + s / 20), DriveTest.place(entrance, now + s * second), s * 1000))
        // Out, 1.1 km further.
        val exit = now + 122 * second
        assertNotNull(DriveTest.observe(state(9), DriveTest.place(PositionSet(gps(0, exit, lat = 48.86)), exit), 122_000))
        assertNotNull(DriveTest.observe(state(9), DriveTest.place(PositionSet(gps(0, exit, lat = 48.861)), exit), 124_000))
        val points = DriveTest.points.value
        assertEquals(3, points.size)
        // The tunnel is neither drawn nor counted: only the 111 m after it.
        assertEquals(0.111, DriveQualities.summary(points).distanceKm, 0.005)
        val kml = DriveQualities.kml(points, "Trip")
        assertEquals(1, Regex("<LineString>").findAll(kml).count())
        assertEquals(false, "48.850000" in kml)
    }
}
