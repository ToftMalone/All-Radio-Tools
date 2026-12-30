package com.allnetworktools.data.sdr

import com.allnetworktools.data.remoteid.Drone
import com.allnetworktools.data.remoteid.IdType
import com.allnetworktools.data.remoteid.Status
import com.allnetworktools.data.remoteid.UaType
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.atan2
import kotlin.math.hypot

/** What a DroneID says, once read. */
sealed interface DroneIdPacket {
    /** A recent model, whose content is encrypted: nothing of it is known, nor sought. */
    data object Encrypted : DroneIdPacket

    /** A second kind of packet, with the serial number alone. */
    data class Serial(val serial: String) : DroneIdPacket

    data class Flight(
        val serial: String,
        /** DJI's number for the model; see [model]. */
        val product: Int,
        val lat: Double?, val lon: Double?,
        /** Above sea level, and above the place it took off from. */
        val altitudeM: Double?, val heightM: Double?,
        val northMs: Double, val eastMs: Double, val upMs: Double,
        val headingDeg: Double,
        val pilotLat: Double?, val pilotLon: Double?,
        val homeLat: Double?, val homeLon: Double?,
        val motorsOn: Boolean, val inAir: Boolean,
    ) : DroneIdPacket {
        val speedMs: Double get() = hypot(northMs, eastMs)
        val model: String? get() = MODELS[product]
    }

    companion object {
        /**
         * Reads the bytes of a burst whose CRC-24 was right. The layout is the one published by Ruhr-Universität Bochum
         * ("Drone Security and the Mysterious Case of DJI's DroneID", 2023) and Department 13; units and order checked
         * on frames they made public. Null for anything else.
         */
        fun parse(b: ByteArray): DroneIdPacket? {
            if (b.isEmpty()) return null
            val len = b[0].toInt() and 0xFF
            if (len < 20 || len + 3 > b.size || crc16(b, len + 3) != 0) return null
            val tag = String(b, 2, 4, Charsets.ISO_8859_1)
            if (tag == "CRYP" || tag == "INFP") return Encrypted
            val type = b[1].toInt()
            if (type == 0x11) return text(b, 2)?.let { Serial(it) }
            if (type != 0x10) return null
            val le = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
            val version = b[2].toInt()
            val v1 = version == 1
            if (version !in 1..3 || len < if (v1) 56 else 69) return null
            val serial = text(b, 7) ?: return null
            val state = le.getShort(5).toInt()
            fun place(latAt: Int, lonAt: Int): Pair<Double?, Double?> {
                val lat = Math.toDegrees(le.getInt(latAt) / 1e7)
                val lon = Math.toDegrees(le.getInt(lonAt) / 1e7)
                return if ((lat == 0.0 && lon == 0.0) || lat !in -90.0..90.0 || lon !in -180.0..180.0) null to null else lat to lon
            }
            val (lat, lon) = place(27, 23)
            val (pLat, pLon) = if (v1) null to null else place(51, 55)
            val (hLat, hLon) = if (v1) place(51, 47) else place(63, 59)
            return Flight(
                serial, b[if (v1) 55 else 67].toInt() and 0xFF, lat, lon,
                le.getShort(31).toDouble().takeIf { state and 0x80 != 0 }, (le.getShort(33) / 10.0).takeIf { state and 0x100 != 0 },
                le.getShort(35) / 100.0, le.getShort(37) / 100.0, le.getShort(39) / 100.0,
                (le.getShort(if (v1) 45 else 41) / 100.0 + 360) % 360,
                pLat, pLon, hLat, hLon, state and 0x10 != 0, state and 0x20 != 0,
            )
        }

        private fun text(b: ByteArray, at: Int): String? =
            String(b, at, 16, Charsets.ISO_8859_1).takeWhile { it != '\u0000' }.filter { it.code in 0x20..0x7E }.trim().ifEmpty { null }

        /** CRC-16 over the length and all it counts; 0 with the two bytes of the CRC. */
        internal fun crc16(b: ByteArray, n: Int): Int {
            var c = 0x3692
            for (i in 0 until n) { c = c xor (b[i].toInt() and 0xFF); repeat(8) { c = if (c and 1 != 0) (c ushr 1) xor 0x8408 else c ushr 1 } }
            return c
        }

        /** Only the numbers that independent sources agree on. */
        private val MODELS = mapOf(
            1 to "Inspire 1", 2 to "Phantom 3", 3 to "Phantom 3", 4 to "Phantom 3 Standard", 5 to "Matrice 100", 11 to "Phantom 4", 12 to "Agras MG-1",
            14 to "Matrice 600", 15 to "Phantom 3 4K", 16 to "Mavic Pro", 17 to "Inspire 2", 18 to "Phantom 4 Pro", 21 to "Spark", 23 to "Matrice 600 Pro",
            24 to "Mavic Air", 25 to "Matrice 200", 26 to "Phantom 4", 27 to "Phantom 4 Advanced", 28 to "Matrice 210", 30 to "Matrice 210 RTK",
            34 to "Agras MG-1A", 35 to "Phantom 4 RTK", 36 to "Phantom 4 Pro V2.0", 38 to "Agras MG-1P", 40 to "Agras MG-1P RTK", 41 to "Mavic 2",
            44 to "Matrice 200 V2", 51 to "Mavic 2 Enterprise", 53 to "Mavic Mini", 58 to "Mavic Air 2", 59 to "P4 Multispectral", 60 to "Matrice 300 RTK",
            61 to "DJI FPV", 63 to "Mini 2", 64 to "Agras T10", 65 to "Agras T30", 66 to "Air 2S", 67 to "Matrice 30", 68 to "Mavic 3",
            69 to "Mavic 2 Enterprise Advanced", 70 to "Mini SE", 73 to "Mini 3 Pro", 75 to "Avata", 82 to "Agras T25", 83 to "Agras T50", 87 to "Mini 3", 88 to "Mini 2 SE",
        )
    }
}

/** A DJI drone that names itself: its last word, and how it was received. */
data class DjiFlight(
    val serial: String, val last: DroneIdPacket.Flight?, val centreMhz: Double, val levels: List<Double>, val messages: Int,
    val firstSeenMs: Long, val lastSeenMs: Long, val track: List<Pair<Double, Double>> = emptyList(),
) {
    val name: String get() = last?.model?.let { if (it.startsWith("DJI")) it else "DJI $it" } ?: "DJI"

    /** As the Remote ID tool shows drones, for its map. */
    fun asDrone(): Drone = Drone(
        key = serial, id = serial, idType = IdType.Serial, uaType = UaType.Multirotor,
        status = if (last?.inAir == true) Status.Airborne else Status.Ground,
        lat = last?.lat, lon = last?.lon, altGeoM = last?.altitudeM, heightM = last?.heightM, speedMs = last?.speedMs, verticalMs = last?.upMs,
        directionDeg = last?.headingDeg?.toInt(), operatorLat = last?.pilotLat, operatorLon = last?.pilotLon,
        firstSeen = firstSeenMs, lastSeen = lastSeenMs, messages = messages, track = track,
    )
}

/** Keeps the drones that name themselves, by serial number, for a few minutes after their last word. */
class DjiFlightTracker {
    private val flights = LinkedHashMap<String, DjiFlight>()

    fun add(p: DroneIdPacket, centreMhz: Double, levelDb: Double, nowMs: Long) {
        val serial = when (p) { is DroneIdPacket.Flight -> p.serial; is DroneIdPacket.Serial -> p.serial; else -> return }
        val old = flights[serial] ?: DjiFlight(serial, null, centreMhz, emptyList(), 0, nowMs, nowMs)
        val f = p as? DroneIdPacket.Flight
        val spot = f?.lat?.let { it to f.lon!! }
        flights[serial] = old.copy(
            last = f ?: old.last, centreMhz = centreMhz, levels = (old.levels + levelDb).takeLast(30), messages = old.messages + 1, lastSeenMs = nowMs,
            track = if (spot != null && spot != old.track.lastOrNull()) (old.track + spot).takeLast(300) else old.track,
        )
        if (flights.size > 50) flights.remove(flights.values.minBy { it.lastSeenMs }.serial)
    }

    fun list(nowMs: Long): List<DjiFlight> {
        flights.values.removeAll { nowMs - it.lastSeenMs > 5 * 60_000L }
        return flights.values.sortedByDescending { it.lastSeenMs }
    }

    fun clear() = flights.clear()
}
