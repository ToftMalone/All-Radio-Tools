package com.allnetworktools.data.sdr

/** The band, as its first digits (24, 51, 58), of a frequency in MHz. */
fun droneBand(mhz: Double): Int = if (mhz < 3000) 24 else if (mhz < 5500) 51 else 58

/**
 * One DJI drone as far as can be told: the [flight] it announces, the video [links] of one generation, and the DroneID
 * bursts that could not be read ([id]). Two drones of a same generation that say nothing of themselves make one.
 */
data class DjiDrone(val flight: DjiFlight?, val links: List<DjiLink>, val id: DjiDetection?) {
    private val seen: List<Pair<Long, Long>> =
        listOfNotNull(flight?.let { it.firstSeenMs to it.lastSeenMs }, id?.let { it.firstSeenMs to it.lastSeenMs }) + links.map { it.firstSeenMs to it.lastSeenMs }
    val firstSeenMs: Long = seen.minOf { it.first }
    val lastSeenMs: Long = seen.maxOf { it.second }
    val lastLink: DjiLink? = links.maxByOrNull { it.lastSeenMs }
    val key: String = flight?.serial ?: "dji-${lastLink?.last?.spacingKHz ?: "id"}"
    val spacingKHz: Int? = lastLink?.last?.spacingKHz

    /** Frequency last heard on, of the video link if there is one. */
    val lastMhz: Double = lastLink?.last?.centreMhz ?: flight?.centreMhz ?: id!!.lastCentreMhz
    val snrDb: Double = lastLink?.last?.snrDb ?: flight?.levels?.last() ?: id!!.lastLevelDb
    val levels: List<Double> = lastLink?.levels ?: flight?.levels ?: id!!.levels
    val bands: List<Int> = (links.map { droneBand(it.last.centreMhz) } + listOfNotNull(flight?.centreMhz, id?.lastCentreMhz).map { droneBand(it) }).distinct().sorted()

    /** It has a DroneID that does not say who it is. */
    val encrypted: Boolean = id?.encrypted == true
}

/**
 * Puts together what was heard of DJI drones. Those that announce themselves are older than O4: a video link of their
 * generation is theirs when there is but one of them, and an unread burst of theirs is not another drone.
 */
fun djiDrones(flights: List<DjiFlight>, links: List<DjiLink>, id: DjiDetection?): List<DjiDrone> {
    val old = links.filter { it.last.spacingKHz == 15 }
    val new = links.filter { it.last.spacingKHz != 15 }
    val unread = id?.takeIf { it.confirmed && (it.encrypted || flights.isEmpty()) }
    val out = ArrayList<DjiDrone>()
    flights.forEach { out += DjiDrone(it, if (flights.size == 1) old else emptyList(), null) }
    val toNew = unread != null && new.isNotEmpty() && (unread.encrypted || old.isEmpty())
    if (new.isNotEmpty()) out += DjiDrone(null, new, unread.takeIf { toNew })
    val rest = if (flights.isEmpty()) old else emptyList()
    if (rest.isNotEmpty() || (unread != null && !toNew)) out += DjiDrone(null, rest, unread.takeIf { !toNew })
    return out.sortedByDescending { it.lastSeenMs }
}

/**
 * Keeps on the screen what a tracker has let go of, for [KEEP_MS] after it was last heard: a sweep of every band takes
 * longer than some of them wait. [same] tells that a new entry is an old one come back, which [merge] then joins.
 */
class Held<T>(private val lastMs: (T) -> Long, private val same: (T, T) -> Boolean, private val merge: (T, T) -> T) {
    private var items = emptyList<T>()

    fun update(now: List<T>, nowMs: Long): List<T> {
        val before = items.toMutableList()
        val fresh = now.map { n ->
            val i = before.indexOfFirst { same(it, n) }
            if (i < 0) n else merge(before.removeAt(i), n)
        }
        items = (fresh + before.filter { nowMs - lastMs(it) <= KEEP_MS }).sortedByDescending(lastMs)
        return items
    }

    fun clear() { items = emptyList() }

    companion object { const val KEEP_MS = 180_000L }
}
