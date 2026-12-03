package com.allnetworktools.data.net

import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray

/**
 * One Speedtest.net (Ookla) server, reached over HTTPS on its own port (8080 mostly): `/hello` answers the latency
 * pings, `/download?size=` sends that many bytes, `/upload` takes a body of any size.
 */
data class SpeedServer(
    val host: String,
    val port: Int = 8080,
    val name: String,
    val sponsor: String? = null,
    val country: String? = null,
    val lat: Double? = null,
    val lon: Double? = null,
) {
    val label: String get() = listOfNotNull(sponsor, name.takeIf { it != sponsor }).joinToString(" · ")

    /** The request for [bytes] down ([down]) or up; 0 bytes down is a latency ping. */
    fun path(down: Boolean, bytes: Long, measId: String): String {
        val nocache = "nocache=$measId${System.nanoTime()}"
        return when {
            !down -> "/upload?$nocache"
            bytes == 0L -> "/hello?$nocache"
            else -> "/download?$nocache&size=$bytes"
        }
    }
}

/** Where Speedtest.net places the phone: its public address, its operator and its estimated position. */
data class SpeedClient(val ip: String?, val isp: String?, val country: String?, val lat: Double?, val lon: Double?)

/** Speedtest.net's server list and client details, fetched when the page opens and kept while the app runs only. */
object SpeedServers {
    private const val LIST = "https://www.speedtest.net/api/js/servers?engine=js&limit=10&https_functional=true"
    private const val CONFIG = "https://www.speedtest.net/speedtest-config.php"
    const val USER_AGENT = "Mozilla/5.0 (Linux; Android) AllRadioTools"

    /** The ten servers nearest to where Speedtest.net places the phone, nearest first. */
    suspend fun nearest(): List<SpeedServer> = withContext(Dispatchers.IO) { parse(get(LIST)) }

    suspend fun client(): SpeedClient? = withContext(Dispatchers.IO) { runCatching { parseClient(get(CONFIG)) }.getOrNull() }

    fun parse(json: String): List<SpeedServer> {
        val a = JSONArray(json)
        return (0 until a.length()).mapNotNull { i ->
            val o = a.getJSONObject(i)
            val hostPort = o.optString("host").ifEmpty { return@mapNotNull null }
            val host = hostPort.substringBeforeLast(':')
            val port = hostPort.substringAfterLast(':', "").toIntOrNull() ?: 8080
            if (!Regex("""^[A-Za-z0-9.-]+$""").matches(host) || port !in 1..65535) return@mapNotNull null
            SpeedServer(
                host, port,
                name = o.optString("name").ifEmpty { host },
                sponsor = o.optString("sponsor").ifEmpty { null },
                country = o.optString("country").ifEmpty { null },
                lat = o.optString("lat").toDoubleOrNull(),
                lon = o.optString("lon").toDoubleOrNull(),
            )
        }
    }

    /** The `<client ip=… lat=… lon=… isp=… country=…/>` element of the settings. */
    fun parseClient(xml: String): SpeedClient? {
        val tag = Regex("""<client\s([^>]*)/?>""").find(xml)?.groupValues?.get(1) ?: return null
        val attrs = Regex("""(\w+)="([^"]*)"""").findAll(tag).associate { it.groupValues[1] to unescape(it.groupValues[2]) }
        fun s(k: String) = attrs[k]?.ifEmpty { null }
        return SpeedClient(s("ip"), s("isp"), s("country"), s("lat")?.toDoubleOrNull(), s("lon")?.toDoubleOrNull())
    }

    private fun unescape(v: String) = v.replace("&quot;", "\"").replace("&apos;", "'").replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")

    private fun get(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = 8000
        c.setRequestProperty("User-Agent", USER_AGENT)
        return try { c.inputStream.bufferedReader().readText() } finally { c.disconnect() }
    }
}
