package com.allnetworktools.data.net

import com.allnetworktools.util.readAtMost
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray

/** One ionosonde's latest measurement (GIRO, through prop.kc2g.com). */
data class Ionosonde(
    val code: String,
    val name: String,
    val lat: Double,
    val lon: Double,
    val atMs: Long,
    /** Critical frequency of the F2 layer, MHz: the highest frequency sent straight up that comes back. */
    val foF2: Double?,
    /** Highest frequency that comes back over 3000 km, MHz. */
    val muf: Double?,
    /** Height of the F2 layer's peak, km. */
    val hmF2: Double?,
    /** Confidence of the automatic scaling, 0–100. */
    val confidence: Double?,
)

/** How an HF band does from one place: long hops open, short hops (NVIS) open, or closed. */
enum class BandState { Open, Short, Closed }

data class HfBand(val name: String, val mhz: Double)

data class PropagationReport(
    val stations: List<Ionosonde>,
    /** Planetary K index (0–9) of the last three hours, and when. */
    val kp: Double?,
    val kpAtMs: Long?,
    /** Solar flux at 10.7 cm, solar flux units. */
    val flux: Double?,
    val fetchedMs: Long,
)

/**
 * HF propagation from real measurements: the world's ionosondes (GIRO, gathered by prop.kc2g.com), the planetary K
 * index and the 10.7 cm solar flux (NOAA SWPC). Plain GET requests; nothing about the phone is sent.
 */
object Propagation {
    const val STATIONS_URL = "https://prop.kc2g.com/api/stations.json"
    const val KP_URL = "https://services.swpc.noaa.gov/products/noaa-planetary-k-index.json"
    const val FLUX_URL = "https://services.swpc.noaa.gov/json/f107_cm_flux.json"
    /** A measurement older than this says nothing about now. */
    const val FRESH_MS = 3 * 3600_000L

    val BANDS = listOf(
        HfBand("80 m", 3.6), HfBand("60 m", 5.35), HfBand("40 m", 7.1), HfBand("30 m", 10.1), HfBand("20 m", 14.2),
        HfBand("17 m", 18.1), HfBand("15 m", 21.2), HfBand("12 m", 24.9), HfBand("10 m", 28.5), HfBand("6 m", 50.1),
    )

    private fun utcMs(s: String): Long? = runCatching { LocalDateTime.parse(s.removeSuffix("Z")).toInstant(ZoneOffset.UTC).toEpochMilli() }.getOrNull()
    private fun JSONArray.objects() = (0 until length()).mapNotNull { optJSONObject(it) }
    private fun org.json.JSONObject.num(k: String): Double? = if (isNull(k) || !has(k)) null else optString(k).toDoubleOrNull()

    fun parseStations(json: String): List<Ionosonde> = JSONArray(json).objects().mapNotNull { o ->
        val st = o.optJSONObject("station") ?: return@mapNotNull null
        val lat = st.optString("latitude").toDoubleOrNull() ?: return@mapNotNull null
        var lon = st.optString("longitude").toDoubleOrNull() ?: return@mapNotNull null
        if (lon > 180) lon -= 360
        Ionosonde(
            code = st.optString("code"), name = st.optString("name"), lat = lat, lon = lon,
            atMs = utcMs(o.optString("time")) ?: return@mapNotNull null,
            foF2 = o.num("fof2"), muf = o.num("mufd"), hmF2 = o.num("hmf2"), confidence = o.num("cs"),
        )
    }

    /** The newest Kp and its time. */
    fun parseKp(json: String): Pair<Double, Long>? {
        val a = JSONArray(json)
        for (i in a.length() - 1 downTo 0) {
            // two layouts: objects {"time_tag", "Kp"} or rows ["time_tag", "Kp", ...] after a header row
            val o = a.optJSONObject(i)
            if (o != null) { val kp = o.num("Kp") ?: continue; return kp to (utcMs(o.optString("time_tag")) ?: continue) }
            val r = a.optJSONArray(i) ?: continue
            val kp = r.optString(1).toDoubleOrNull() ?: continue
            return kp to (utcMs(r.optString(0).replace(' ', 'T').substringBefore('.')) ?: continue)
        }
        return null
    }

    /** The newest 10.7 cm flux. */
    fun parseFlux(json: String): Double? = JSONArray(json).objects()
        .mapNotNull { o -> val t = utcMs(o.optString("time_tag")) ?: return@mapNotNull null; val f = o.num("flux") ?: return@mapNotNull null; t to f }
        .maxByOrNull { it.first }?.second

    /** Great-circle distance, km. */
    fun distanceKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = Math.toRadians(1.0)
        val a = sin((lat2 - lat1) * r / 2).pow(2) + cos(lat1 * r) * cos(lat2 * r) * sin((lon2 - lon1) * r / 2).pow(2)
        return 2 * 6371 * asin(sqrt(a.coerceIn(0.0, 1.0)))
    }

    /** The fresh stations nearest to a place first (or the freshest first without one). */
    fun nearest(stations: List<Ionosonde>, lat: Double?, lon: Double?, nowMs: Long): List<Ionosonde> {
        val fresh = stations.filter { nowMs - it.atMs in 0..FRESH_MS && (it.muf != null || it.foF2 != null) }
        return if (lat == null || lon == null) fresh.sortedByDescending { it.atMs } else fresh.sortedBy { distanceKm(lat, lon, it.lat, it.lon) }
    }

    /** A band from one station: open up to 3000 km under the MUF, short hops only under foF2 (NVIS). */
    fun state(band: HfBand, s: Ionosonde): BandState = when {
        s.muf != null && band.mhz <= s.muf -> BandState.Open
        s.foF2 != null && band.mhz <= s.foF2 -> BandState.Short
        else -> BandState.Closed
    }

    /** The geomagnetic field from Kp: 0 quiet (< 4), 1 unsettled or active (4), 2 storm (5 and over, G1–G5). */
    fun kpLevel(kp: Double): Int = when { kp >= 5 -> 2; kp >= 4 -> 1; else -> 0 }
    /** The NOAA G scale of a storm (1–5), 0 below. */
    fun gScale(kp: Double): Int = if (kp < 5) 0 else minOf(5, (kp - 4).toInt())

    private fun get(url: String): String? = runCatching {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000; c.readTimeout = 15_000
        c.setRequestProperty("User-Agent", "AllRadioTools")
        try { if (c.responseCode != 200) null else c.inputStream.readAtMost(8 shl 20).decodeToString() } finally { c.disconnect() }
    }.getOrNull()

    /** Everything at once; null when the ionosonde list could not be had. */
    suspend fun fetch(): PropagationReport? = withContext(Dispatchers.IO) {
        coroutineScope {
            val st = async { get(STATIONS_URL)?.let { runCatching { parseStations(it) }.getOrNull() } }
            val kp = async { get(KP_URL)?.let { runCatching { parseKp(it) }.getOrNull() } }
            val fx = async { get(FLUX_URL)?.let { runCatching { parseFlux(it) }.getOrNull() } }
            val stations = st.await() ?: return@coroutineScope null
            val k = kp.await()
            PropagationReport(stations, k?.first, k?.second, fx.await(), Instant.now().toEpochMilli())
        }
    }
}
