package com.allnetworktools

import com.allnetworktools.data.CellAnomalyKind
import com.allnetworktools.data.CellMeasure
import com.allnetworktools.data.CellState
import com.allnetworktools.data.CellWatch
import com.allnetworktools.data.FrOperator
import com.allnetworktools.data.RadioTech
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CellWatchTest {
    private fun cell(tech: RadioTech, id: Long, tac: Int, mcc: String = "208", mnc: String = "01", level: Int = -95, pci: Int = 10, arfcn: Int = 6300) = CellMeasure(
        tech = tech, registered = true, band = null, arfcnLabel = null, arfcn = arfcn, pci = pci, tac = tac, cellId = id, nodeId = null, sector = null,
        mcc = mcc, mnc = mnc, rsrp = if (tech == RadioTech.LTE || tech == RadioTech.NR) level else null, rsrq = null, sinr = null,
        rssi = if (tech == RadioTech.GSM) level else null, cqi = null, timingAdvance = null, bandwidthKhz = null, downlinkMhz = null,
    )

    private fun state(
        c: CellMeasure?, neighbours: Int = 3, roaming: Boolean = false, service: Boolean = true,
        radioOff: Boolean = false, reject: Int? = null, sim: Boolean = true,
    ) = CellState(
        "Orange", 0, c?.tech?.short ?: "—", c?.tech?.short ?: "—", c?.tech?.short ?: "—", roaming, true, c,
        if (c == null) emptyList() else List(neighbours) { c.copy(registered = false, cellId = 900L + it, pci = 100 + it) }, emptyList(), 3, service,
        radioOff = radioOff, rejectCause = reject, simReady = sim,
    )

    /** An LTE serving cell with its quality and SINR. */
    private fun lte(rsrp: Int, rsrq: Int, sinr: Int?, csg: Int? = null) = cell(RadioTech.LTE, 1, 100, level = rsrp).copy(rsrq = rsrq, sinr = sinr, csg = csg)

    private val here = 48.85 to 2.35

    @Test fun quietNetworkRaisesNothing() {
        val w = CellWatch()
        var t = 0L
        repeat(5) { assertTrue(w.observe(state(cell(RadioTech.LTE, 1, 100)), here, t).isEmpty()); t += 3_000 }
        assertTrue(w.observe(state(cell(RadioTech.LTE, 2, 100)), 48.86 to 2.36, t).isEmpty())
    }

    @Test fun downgradeTo2gIsFlagged() {
        val w = CellWatch()
        w.observe(state(cell(RadioTech.LTE, 1, 100)), here, 0)
        val a = w.observe(state(cell(RadioTech.GSM, 5, 200, arfcn = 60)), here, 3_000)
        assertTrue(a.any { it.kind == CellAnomalyKind.Downgrade2G })
    }

    @Test fun roamingDowngradeIsNotFlagged() {
        val w = CellWatch()
        w.observe(state(cell(RadioTech.LTE, 1, 100)), here, 0)
        assertTrue(w.observe(state(cell(RadioTech.GSM, 5, 200, arfcn = 60), roaming = true), here, 3_000).none { it.kind == CellAnomalyKind.Downgrade2G })
    }

    @Test fun sameCellWithAnotherAreaCode() {
        val w = CellWatch()
        w.observe(state(cell(RadioTech.LTE, 1, 100)), here, 0)
        w.observe(state(cell(RadioTech.LTE, 2, 100)), here, 3_000)
        val a = w.observe(state(cell(RadioTech.LTE, 1, 777)), here, 6_000)
        assertTrue(a.any { it.kind == CellAnomalyKind.TacMismatch })
        assertTrue(a.any { it.kind == CellAnomalyKind.TacChangedStill })
    }

    @Test fun areaChangeWhileMovingIsNormal() {
        val w = CellWatch()
        w.observe(state(cell(RadioTech.LTE, 1, 100)), here, 0)
        assertTrue(w.observe(state(cell(RadioTech.LTE, 2, 101)), 48.90 to 2.40, 60_000).isEmpty())
    }

    @Test fun testNetworkAndUnknownOperator() {
        val w = CellWatch()
        assertTrue(w.observe(state(cell(RadioTech.GSM, 1, 1, mcc = "001", mnc = "01")), here, 0).any { it.kind == CellAnomalyKind.TestNetwork })
        assertTrue(CellWatch().observe(state(cell(RadioTech.LTE, 1, 1, mnc = "77")), here, 0).any { it.kind == CellAnomalyKind.UnknownOperator })
    }

    @Test fun lonelyAndStrongNewCell() {
        val w = CellWatch()
        w.observe(state(cell(RadioTech.LTE, 1, 100)), here, 0)
        val a = w.observe(state(cell(RadioTech.LTE, 9, 100, level = -48, pci = 300), neighbours = 0), here, 3_000)
        assertTrue(a.any { it.kind == CellAnomalyKind.NoNeighbours })
        assertTrue(a.any { it.kind == CellAnomalyKind.StrongNewCell })
    }

    @Test fun repeatedSignsAreRateLimited() {
        val w = CellWatch()
        w.observe(state(cell(RadioTech.LTE, 1, 100)), here, 0)
        assertEquals(1, w.observe(state(cell(RadioTech.GSM, 5, 200, arfcn = 60)), here, 1_000).count { it.kind == CellAnomalyKind.Downgrade2G })
        w.observe(state(cell(RadioTech.LTE, 1, 100)), here, 2_000)
        assertEquals(0, w.observe(state(cell(RadioTech.GSM, 5, 200, arfcn = 60)), here, 3_000).count { it.kind == CellAnomalyKind.Downgrade2G })
    }

    @Test fun aCellHeardWithoutAPositionIsCheckedOnceOneComes() {
        val w = CellWatch()
        val s = state(cell(RadioTech.LTE, 1, 100))
        w.observe(s, null, 0)
        assertEquals(null, w.newCell)
        w.observe(s, here, 3_000)
        assertEquals(here.first, w.newCell!!.lat, 0.0)
        w.observe(s, here, 6_000)
        assertEquals("only once", null, w.newCell)
    }

    @Test fun newCellIsOfferedForTheAnfrCheck() {
        val w = CellWatch()
        w.observe(state(cell(RadioTech.LTE, 1, 100)), here, 0)
        val n = w.newCell
        assertNotNull(n)
        assertEquals(FrOperator.Orange, n!!.operator)
        assertEquals("4G", n.generation)
        assertEquals(CellAnomalyKind.NotInAnfr, w.anfrMissing(n, 1_000)!!.kind)
    }

    // ---- SIM swap ---------------------------------------------------------------------------------

    @Test fun refusedSimIsFlaggedAtOnce() {
        val w = CellWatch()
        w.observe(state(cell(RadioTech.LTE, 1, 100)), here, 0)
        val a = w.observe(state(cell(RadioTech.LTE, 1, 100), service = false, reject = 3), here, 3_000)
        assertEquals(CellAnomalyKind.SimRejected, a.single().kind)
        assertEquals("#3", a.single().detail)
        // Once per loss of service; a roaming refusal (PLMN not allowed, #11) is not a SIM swap.
        assertTrue(w.observe(state(cell(RadioTech.LTE, 1, 100), service = false, reject = 3), here, 6_000).isEmpty())
        assertTrue(CellWatch().observe(state(cell(RadioTech.LTE, 1, 100), service = false, reject = 11), here, 0).isEmpty())
    }

    @Test fun lineCutWhileTheCellsAreStillThere() {
        val w = CellWatch()
        w.observe(state(cell(RadioTech.LTE, 1, 100)), here, 0)
        val lost = state(cell(RadioTech.LTE, 1, 100, level = -95), service = false)
        var t = 3_000L
        while (t < 3_000 + CellWatch.LineCutMs) { assertTrue(w.observe(lost, here, t).isEmpty()); t += 30_000 }
        val a = w.observe(lost, here, 3_000 + CellWatch.LineCutMs)
        assertEquals(CellAnomalyKind.LineCut, a.single().kind)
        assertTrue(a.single().detail.startsWith("-95 dBm"))
        assertTrue(w.observe(lost, here, 3_000 + CellWatch.LineCutMs + 30_000).isEmpty())
    }

    @Test fun noLineCutInAirplaneModeAbroadOrWithoutCells() {
        fun cut(first: CellState, lost: CellState): Boolean {
            val w = CellWatch()
            w.observe(first, here, 0)
            return (1..8).flatMap { w.observe(lost, here, it * 30_000L) }.any { it.kind == CellAnomalyKind.LineCut }
        }
        val home = state(cell(RadioTech.LTE, 1, 100))
        assertTrue(cut(home, state(cell(RadioTech.LTE, 1, 100), service = false)))
        assertFalse(cut(home, state(cell(RadioTech.LTE, 1, 100), service = false, radioOff = true)))
        assertFalse(cut(state(cell(RadioTech.LTE, 1, 100), roaming = true), state(cell(RadioTech.LTE, 1, 100), service = false)))
        assertFalse(cut(home, state(null, service = false)))
        assertFalse(cut(home, state(cell(RadioTech.LTE, 1, 100, level = -121), service = false, neighbours = 0)))
        assertFalse(cut(home, state(cell(RadioTech.LTE, 1, 100), service = false, sim = false)))
    }

    @Test fun simTakenOutThenAnotherOne() {
        val w = CellWatch()
        val s = state(cell(RadioTech.LTE, 1, 100))
        assertTrue(w.observe(s, here, 0, simIds = setOf(1)).isEmpty())
        // A blip is not a change: it must hold a few seconds.
        assertTrue(w.observe(s, here, 3_000, simIds = emptySet()).isEmpty())
        assertTrue(w.observe(s, here, 6_000, simIds = setOf(1)).isEmpty())
        w.observe(s, here, 9_000, simIds = emptySet())
        assertEquals(CellAnomalyKind.SimRemoved, w.observe(s, here, 20_000, simIds = emptySet()).single().kind)
        // The same SIM put back is not new; another one is.
        w.observe(s, here, 30_000, simIds = setOf(1))
        assertTrue(w.observe(s, here, 40_000, simIds = setOf(1)).isEmpty())
        w.observe(s, here, 50_000, simIds = setOf(1, 4))
        assertEquals(CellAnomalyKind.SimAdded, w.observe(s, here, 60_000, simIds = setOf(1, 4)).single().kind)
    }

    // ---- Jammers and femtocells ----------------------------------------------------------------------

    @Test fun jammerRaisesTheNoiseNotTheCell() {
        val w = CellWatch()
        var t = 0L
        repeat(12) { assertTrue(w.observe(state(lte(-90, -9, 15)), here, t, gnss = t to 38.0).none { it.kind == CellAnomalyKind.Jamming }); t += 3_000 }
        w.observe(state(lte(-91, -19, -4)), here, t, gnss = t to 22.0)
        val a = w.observe(state(lte(-90, -19, -5)), here, t + 3_000, gnss = t + 3_000 to 21.0)
        val jam = a.single { it.kind == CellAnomalyKind.Jamming }
        assertTrue(jam.detail, jam.detail.startsWith("RSRQ -9 → -19 dB · SINR 15 → -4 dB"))
        assertTrue(jam.detail, jam.detail.endsWith("GNSS"))
    }

    @Test fun walkingAwayOrABusyCellIsNotAJammer() {
        fun jammed(after: CellMeasure): Boolean {
            val w = CellWatch()
            var t = 0L
            repeat(12) { w.observe(state(lte(-90, -9, 15)), here, t); t += 3_000 }
            return (0..2).flatMap { w.observe(state(after), here, t + it * 3_000L) }.any { it.kind == CellAnomalyKind.Jamming }
        }
        assertTrue(jammed(lte(-90, -19, -4)))
        // The level fell with the quality: farther from the mast.
        assertFalse(jammed(lte(-104, -19, -4)))
        // A loaded cell: the quality drops a little.
        assertFalse(jammed(lte(-90, -13, 6)))
        // Quality down, SINR still good: not noise.
        assertFalse(jammed(lte(-90, -18, 9)))
    }

    @Test fun femtocellIsListedOnce() {
        val w = CellWatch()
        val a = w.observe(state(lte(-80, -8, 20, csg = 4242)), here, 0)
        assertEquals("CSG 4242", a.single { it.kind == CellAnomalyKind.Femtocell }.detail)
        assertEquals(1, CellAnomalyKind.Femtocell.severity)
        assertTrue(w.observe(state(lte(-80, -8, 20, csg = 4242)), here, 700_000).none { it.kind == CellAnomalyKind.Femtocell })
    }
}
