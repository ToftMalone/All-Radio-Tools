package com.allnetworktools.data

/**
 * What a fake base station (IMSI catcher), a SIM swap or a jammer tends to give away, among what Android lets an app
 * see. None of these is proof on its own: Android does not expose whether ciphering is on, which is the real tell.
 */
enum class CellAnomalyKind(val severity: Int) {
    /** MCC 001 or 999: test networks, which is what off-the-shelf fake base stations broadcast by default. */
    TestNetwork(3),
    /** The same cell (identity, PCI and channel) heard with another tracking/location area code. */
    TacMismatch(3),
    /** Dropped from 4G/5G to 2G on the spot: the classic way to reach a 2G-only fake cell. */
    Downgrade2G(2),
    /** The area code changed while the phone stood still. */
    TacChangedStill(2),
    /** No site of this operator offers this technology nearby, according to the ANFR. */
    NotInAnfr(2),
    /** A serving cell that announces no neighbours, while cells around did. */
    NoNeighbours(1),
    /** A cell never heard before, received unusually strong. */
    StrongNewCell(1),
    /** A French network code that belongs to none of the four operators. */
    UnknownOperator(1),
    /** The network refused the SIM (IMSI unknown, illegal UE…): the number was moved to another card, or the line closed. */
    SimRejected(3),
    /** No service for minutes while the cells around are received well: the line was cut, as a SIM swap does. */
    LineCut(3),
    /** The SIM in use was taken out or disabled. */
    SimRemoved(2),
    /** A SIM this watch had not seen before. */
    SimAdded(2),
    /** The noise jumped while the cell kept its level: a jammer switched on close by. */
    Jamming(2),
    /** A cell announcing a closed subscriber group: a femtocell, a relay box at someone's home. */
    Femtocell(1),
    ;

    /** A sign about the line itself (SIM swap, SIM changed) rather than about the cells around. */
    val aboutSim: Boolean get() = this == SimRejected || this == LineCut || this == SimRemoved || this == SimAdded
}

data class CellAnomaly(val kind: CellAnomalyKind, val timeMs: Long, val cell: String, val detail: String)

/** Pure detection logic, fed with every cell update; kept free of Android so it can be tested. */
class CellWatch {
    private data class CellId(val tech: RadioTech, val cellId: Long, val pci: Int?, val arfcn: Int?)

    private val tacOf = HashMap<CellId, Int>()
    private val known = HashSet<CellId>()
    /** Cells already offered for the ANFR check: one first heard without a position waits for the next. */
    private val offered = HashSet<CellId>()
    private var lastTech: RadioTech? = null
    private var lastTac: Int? = null
    private var lastTacPos: Pair<Double, Double>? = null
    private var neighboursSeen = false
    private val lastRaised = HashMap<CellAnomalyKind, Long>()

    // SIM swap: the line worked at home, then the network stops taking it while its cells are still there.
    private var everInService = false
    private var atHome = false
    private var lostSince: Long? = null
    private var lineCutRaised = false
    private var rejectRaised = false
    private var sims: Set<Int>? = null
    /** Every SIM seen while watching: one taken out and put back is not new. */
    private val seenSims = HashSet<Int>()
    private var pendingSims: Set<Int>? = null
    private var pendingSince = 0L

    // Jamming: the serving cell's level and quality over the last two minutes, and the satellites' strength.
    private data class Sample(val t: Long, val level: Int?, val quality: Int?, val sinr: Int?)
    private val samples = ArrayDeque<Sample>()
    private var sampleKey: String? = null
    private val satellites = ArrayDeque<Pair<Long, Double>>()
    private val femtocells = HashSet<Int>()

    /** A serving cell not checked yet, to check against the ANFR sites around (done by the caller, online). */
    data class NewCell(val operator: FrOperator, val generation: String, val label: String, val lat: Double, val lon: Double)

    var newCell: NewCell? = null
        private set

    fun reset() {
        tacOf.clear(); known.clear(); offered.clear(); lastRaised.clear()
        lastTech = null; lastTac = null; lastTacPos = null; neighboursSeen = false
        everInService = false; atHome = false; lostSince = null; lineCutRaised = false; rejectRaised = false
        sims = null; pendingSims = null; seenSims.clear()
        samples.clear(); sampleKey = null; satellites.clear(); femtocells.clear()
    }

    /**
     * [gnss]: when the satellites were last heard and the mean strength (C/N0, dB-Hz) of the strongest four, 0 when
     * none is received; [simIds]: the subscriptions in use, null when they cannot be read.
     */
    fun observe(s: CellState?, pos: Pair<Double, Double>?, now: Long, gnss: Pair<Long, Double>? = null, simIds: Set<Int>? = null): List<CellAnomaly> {
        val out = ArrayList<CellAnomaly>()
        fun emit(k: CellAnomalyKind, cell: String, detail: String, always: Boolean = false) {
            // Once per kind every 10 minutes: a steady condition should not flood the list.
            if (!always && now - (lastRaised[k] ?: -1_000_000L) < 600_000L) return
            lastRaised[k] = now
            out += CellAnomaly(k, now, cell, detail)
        }
        if (gnss != null && now - gnss.first <= GnssFreshMs && satellites.lastOrNull()?.first != gnss.first) {
            satellites.addLast(gnss)
            while (satellites.isNotEmpty() && now - satellites.first().first > WindowMs) satellites.removeFirst()
        }
        if (s?.radioOff != true) simChanges(simIds, now) { k, d -> emit(k, "SIM", d, always = true) }
        if (s != null) line(s, now) { k, cell, d -> emit(k, cell, d, always = true) }

        val c = s?.serving ?: return out
        val label = label(c)
        fun raise(k: CellAnomalyKind, detail: String) = emit(k, label, detail)

        val mcc = c.mcc
        if (mcc == "001" || mcc == "999") raise(CellAnomalyKind.TestNetwork, "${c.mcc}-${c.mnc}")
        if (mcc == "208" && c.mnc != null && FrOperator.ofPlmn("208${c.mnc}") == null) raise(CellAnomalyKind.UnknownOperator, "208-${c.mnc}")

        val prev = lastTech
        if (c.tech == RadioTech.GSM && (prev == RadioTech.LTE || prev == RadioTech.NR) && !s.roaming) {
            raise(CellAnomalyKind.Downgrade2G, "${prev.short} → 2G")
        }
        lastTech = c.tech

        val id = c.cellId?.let { CellId(c.tech, it, c.pci, c.arfcn) }
        val tac = c.tac
        if (id != null && tac != null) {
            val before = tacOf[id]
            if (before != null && before != tac) raise(CellAnomalyKind.TacMismatch, "$before → $tac")
            tacOf[id] = tac
        }
        if (tac != null) {
            val lt = lastTac
            val lp = lastTacPos
            if (lt != null && lt != tac && pos != null && lp != null && TrackerDetect.distanceM(lp.first, lp.second, pos.first, pos.second) < 150) {
                raise(CellAnomalyKind.TacChangedStill, "$lt → $tac")
            }
            if (lt != tac || lp == null) { lastTac = tac; lastTacPos = pos }
        }

        if (s.neighbors.isNotEmpty()) neighboursSeen = true
        else if (neighboursSeen && c.tech != RadioTech.NR) raise(CellAnomalyKind.NoNeighbours, label)

        val fresh = id != null && known.add(id)
        val level = c.level
        if (fresh && level != null && known.size > 1 && level > strong(c.tech)) raise(CellAnomalyKind.StrongNewCell, "$level dBm")

        if (s.hasService) jamming(c, now)?.let { raise(CellAnomalyKind.Jamming, it) } else samples.clear()
        c.csg?.let { id -> if (femtocells.add(id)) emit(CellAnomalyKind.Femtocell, label, listOfNotNull("CSG $id", c.csgName).joinToString(" · "), always = true) }

        newCell = null
        if (id != null && pos != null && mcc == "208" && offered.add(id)) {
            val op = FrOperator.ofPlmn("208${c.mnc}")
            val gen = when (c.tech) { RadioTech.GSM -> "2G"; RadioTech.WCDMA -> "3G"; RadioTech.LTE -> "4G"; RadioTech.NR -> "5G" }
            if (op != null) newCell = NewCell(op, gen, label, pos.first, pos.second)
        }
        return out
    }

    /** A SIM taken out or a new one, once the change has held for a few seconds. */
    private fun simChanges(ids: Set<Int>?, now: Long, raise: (CellAnomalyKind, String) -> Unit) {
        if (ids == null) return
        val before = sims
        if (before == null) {
            if (ids.isNotEmpty()) { sims = ids; seenSims += ids }
            return
        }
        if (ids == before) { pendingSims = null; return }
        if (ids != pendingSims) { pendingSims = ids; pendingSince = now; return }
        if (now - pendingSince < SimSettleMs) return
        val detail = "${before.size} → ${ids.size}"
        if ((before - ids).isNotEmpty()) raise(CellAnomalyKind.SimRemoved, detail)
        if ((ids - before).any { it !in seenSims }) raise(CellAnomalyKind.SimAdded, detail)
        seenSims += ids
        sims = ids; pendingSims = null
    }

    /**
     * The line cut while the network is there: the network gave a refusal cause that means it no longer knows the SIM,
     * or the phone stayed without service for minutes at home while it still receives cells well.
     */
    private fun line(s: CellState, now: Long, raise: (CellAnomalyKind, String, String) -> Unit) {
        if (s.radioOff) { lostSince = null; return }
        if (s.hasService) {
            everInService = true; atHome = !s.roaming
            lostSince = null; lineCutRaised = false; rejectRaised = false
            return
        }
        val cells = listOfNotNull(s.serving) + s.neighbors
        // The network said why: no need to wait, nor for the SIM to look ready.
        val cause = s.rejectCause
        if (cause != null && cause in RefusedSim && !rejectRaised) {
            rejectRaised = true
            raise(CellAnomalyKind.SimRejected, cells.firstOrNull()?.let(::label) ?: "SIM", "#$cause")
        }
        if (!s.simReady) { lostSince = null; return }
        val since = lostSince ?: now.also { lostSince = it }
        val best = cells.filter(::usable).maxByOrNull { it.level ?: -200 } ?: return
        if (!lineCutRaised && !rejectRaised && everInService && atHome && now - since >= LineCutMs) {
            lineCutRaised = true
            raise(CellAnomalyKind.LineCut, label(best), "${best.level} dBm · ${(now - since) / 60_000} min")
        }
    }

    /** A cell received well enough to register on, with a normal quality (a jammed one is not). */
    private fun usable(c: CellMeasure): Boolean {
        val level = c.level ?: return false
        return when (c.tech) {
            RadioTech.LTE, RadioTech.NR -> level >= -110 && (c.rsrq ?: 0) >= -15
            RadioTech.WCDMA -> level >= -100
            RadioTech.GSM -> level >= -95
        }
    }

    /**
     * A jammer raises the noise, not the cell: the quality (RSRQ, Ec/No for 3G) and the SINR collapse while the level
     * stays where it was. Walking away or a busy cell lower the level, or the quality only a little. Returns the detail.
     */
    private fun jamming(c: CellMeasure, now: Long): String? {
        if (c.tech == RadioTech.GSM) { samples.clear(); return null }
        if (c.key != sampleKey) { samples.clear(); sampleKey = c.key }
        samples.addLast(Sample(now, c.level, c.rsrq, c.sinr))
        while (samples.isNotEmpty() && now - samples.first().t > WindowMs) samples.removeFirst()
        val base = samples.filter { now - it.t >= 20_000 }
        val recent = samples.filter { now - it.t <= 7_000 }
        if (base.size < 5 || recent.size < 2) return null
        val bl = median(base.mapNotNull { it.level }) ?: return null
        val rl = median(recent.mapNotNull { it.level }) ?: return null
        val bq = median(base.mapNotNull { it.quality }) ?: return null
        val rq = median(recent.mapNotNull { it.quality }) ?: return null
        if (kotlin.math.abs(rl - bl) > 6 || bq - rq < 7 || rq > if (c.tech == RadioTech.WCDMA) -16 else -15) return null
        val bs = median(base.mapNotNull { it.sinr })
        val rs = median(recent.mapNotNull { it.sinr })
        if (bs != null && rs != null && (bs - rs < 10 || rs > 0)) return null
        samples.clear()
        val quality = if (c.tech == RadioTech.WCDMA) "Ec/No" else "RSRQ"
        return buildString {
            append("$quality $bq → $rq dB")
            if (bs != null && rs != null) append(" · SINR $bs → $rs dB")
            if (satellitesFaded(now)) append(" · GNSS")
        }
    }

    /** The satellites faded at the same time (8 dB-Hz down on the minute before): GNSS jammed too. */
    private fun satellitesFaded(now: Long): Boolean {
        val before = satellites.filter { now - it.first in 20_000..WindowMs }.map { it.second }
        val latest = satellites.lastOrNull()?.takeIf { now - it.first <= GnssFreshMs }?.second ?: return false
        val base = before.sorted().getOrNull(before.size / 2) ?: return false
        return base - latest >= 8
    }

    private fun median(v: List<Int>): Int? = v.sorted().getOrNull(v.size / 2)

    /** The ANFR answer for [newCell]: no site of that operator with that technology within a few km. */
    fun anfrMissing(cell: NewCell, now: Long): CellAnomaly? {
        if (now - (lastRaised[CellAnomalyKind.NotInAnfr] ?: -1_000_000L) < 600_000L) return null
        lastRaised[CellAnomalyKind.NotInAnfr] = now
        return CellAnomaly(CellAnomalyKind.NotInAnfr, now, cell.label, "${cell.operator.label} ${cell.generation}")
    }

    /** Above this, a cell is closer than any real mast usually is (dBm, RSRP for LTE/NR, RSSI for 2G/3G). */
    private fun strong(t: RadioTech) = when (t) { RadioTech.LTE, RadioTech.NR -> -55; else -> -45 }

    companion object {
        /** 3GPP refusal causes meaning the network no longer accepts the SIM: IMSI unknown, illegal UE or ME, services not allowed. */
        val RefusedSim = setOf(2, 3, 6, 7, 8)
        /** Without service this long, cells around received well: the line was cut. */
        const val LineCutMs = 180_000L
        private const val SimSettleMs = 8_000L
        private const val WindowMs = 120_000L
        private const val GnssFreshMs = 20_000L

        fun label(c: CellMeasure) = listOfNotNull(c.tech.short, c.mcc?.let { "$it-${c.mnc}" }, c.tac?.let { "TAC $it" }, c.cellId?.let { "ID $it" }).joinToString(" · ")
    }
}
