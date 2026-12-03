package com.allnetworktools.data.net

import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray

/** Who runs the speed test's servers. */
enum class SpeedProvider { Cloudflare, Ookla, LibreSpeed }

/**
 * One server the speed test can run against, over HTTPS:
 * - Cloudflare: speed.cloudflare.com's own `__down` / `__up`, with its TURN relay for packet loss;
 * - Ookla: a Speedtest.net server's HTTP interface (`/hello`, `/download?size=`, `/upload`), on port 8080;
 * - LibreSpeed: an open-source server's `garbage.php` (whole mebibytes, cut off at the size asked) and `empty.php`.
 */
data class SpeedServer(
    val provider: SpeedProvider,
    val host: String,
    val port: Int = 443,
    val name: String,
    val sponsor: String? = null,
    val country: String? = null,
    val lat: Double? = null,
    val lon: Double? = null,
    /** LibreSpeed: the backend's folder, with its trailing slash, and its three scripts. */
    val base: String = "/",
    val dl: String = "",
    val ul: String = "",
    val ping: String = "",
    /** The time to reach it, measured when the list was made (LibreSpeed), in milliseconds. */
    val pingMs: Int? = null,
) {
    val label: String get() = listOfNotNull(sponsor, name.takeIf { it != sponsor }).joinToString(" · ")

    val referer: String get() = when (provider) {
        SpeedProvider.Ookla -> "https://www.speedtest.net/"
        else -> "https://$host/"
    }

    val uploadType: String get() = if (provider == SpeedProvider.Cloudflare) "text/plain;charset=UTF-8" else "application/octet-stream"

    /** LibreSpeed servers refuse bodies past their web server's limit (8 MB answers 413 on some): bigger uploads go in parts. */
    val uploadChunk: Long get() = if (provider == SpeedProvider.LibreSpeed) 4_000_000 else Long.MAX_VALUE

    /** The request for [bytes] down ([down]) or up; 0 bytes down is a latency ping. */
    fun path(down: Boolean, bytes: Long, measId: String, during: String?): String = when (provider) {
        SpeedProvider.Cloudflare -> (if (down) "/__down" else "/__up") + "?measId=$measId&" + (during?.let { "during=$it&" } ?: "") + "bytes=$bytes"
        SpeedProvider.Ookla -> {
            val nocache = "nocache=${measId}${System.nanoTime()}"
            when {
                !down -> "/upload?$nocache"
                bytes == 0L -> "/hello?$nocache"
                else -> "/download?$nocache&size=$bytes"
            }
        }
        SpeedProvider.LibreSpeed -> {
            val r = "r=${System.nanoTime()}"
            when {
                !down -> "$base$ul${sep(ul)}$r"
                bytes == 0L -> "$base$ping${sep(ping)}$r"
                else -> "$base$dl${sep(dl)}ckSize=${((bytes + MIB - 1) / MIB).coerceIn(1, 1024)}&$r"
            }
        }
    }

    private fun sep(script: String) = if ('?' in script) "&" else "?"

    companion object {
        private const val MIB = 1_048_576L
        val Cloudflare = SpeedServer(SpeedProvider.Cloudflare, CfConfig.HOST, name = "Cloudflare")
    }
}

/** The server lists, fetched when asked and kept for the run of the app only. */
object SpeedServers {
    private const val OOKLA_LIST = "https://www.speedtest.net/api/js/servers?engine=js&limit=10&https_functional=true"
    private const val LIBRE_LIST = "https://librespeed.org/backend-servers/servers.php"

    /** Speedtest.net's ten servers nearest to where it places the phone, nearest first. */
    suspend fun ookla(): List<SpeedServer> = withContext(Dispatchers.IO) { parseOokla(get(OOKLA_LIST)) }

    /** LibreSpeed's public servers, each pinged once: the ten that answer fastest, fastest first. */
    suspend fun libreSpeed(): List<SpeedServer> = withContext(Dispatchers.IO) {
        val all = parseLibre(get(LIBRE_LIST))
        val gate = Semaphore(16)
        coroutineScope {
            all.map { s -> async { gate.withPermit { withTimeoutOrNull(3000) { pingOf(s) }?.let { s.copy(pingMs = it) } } } }.awaitAll()
        }.filterNotNull().sortedBy { it.pingMs }.take(10)
    }

    fun parseOokla(json: String): List<SpeedServer> {
        val a = JSONArray(json)
        return (0 until a.length()).mapNotNull { i ->
            val o = a.getJSONObject(i)
            val hostPort = o.optString("host").ifEmpty { return@mapNotNull null }
            val host = hostPort.substringBeforeLast(':')
            val port = hostPort.substringAfterLast(':', "").toIntOrNull() ?: 8080
            if (!validHost(host) || port !in 1..65535) return@mapNotNull null
            SpeedServer(
                SpeedProvider.Ookla, host, port,
                name = o.optString("name").ifEmpty { host },
                sponsor = o.optString("sponsor").ifEmpty { null },
                country = o.optString("country").ifEmpty { null },
                lat = o.optString("lat").toDoubleOrNull(),
                lon = o.optString("lon").toDoubleOrNull(),
            )
        }
    }

    fun parseLibre(json: String): List<SpeedServer> {
        val a = JSONArray(json)
        return (0 until a.length()).mapNotNull { i ->
            val o = a.getJSONObject(i)
            val raw = o.optString("server").let { if (it.startsWith("//")) "https:$it" else it }
            // Only HTTPS: the test never sends anything in the clear.
            val url = runCatching { URL(raw) }.getOrNull()?.takeIf { it.protocol == "https" } ?: return@mapNotNull null
            if (!validHost(url.host)) return@mapNotNull null
            val scripts = listOf("dlURL", "ulURL", "pingURL").map { o.optString(it) }
            if (scripts.any { it.isEmpty() || it.contains("://") || it.startsWith("/") }) return@mapNotNull null
            SpeedServer(
                SpeedProvider.LibreSpeed, url.host, if (url.port > 0) url.port else 443,
                name = o.optString("name").ifEmpty { url.host },
                sponsor = o.optString("sponsorName").ifEmpty { null },
                base = url.path.trimEnd('/') + "/",
                dl = scripts[0], ul = scripts[1], ping = scripts[2],
            )
        }
    }

    private fun validHost(h: String) = h.isNotEmpty() && Regex("""^[A-Za-z0-9.-]+$""").matches(h)

    private fun pingOf(s: SpeedServer): Int? = runCatching {
        val c = URL("https://${s.host}${if (s.port != 443) ":${s.port}" else ""}${s.path(true, 0, "", null)}").openConnection() as HttpURLConnection
        c.connectTimeout = 2500; c.readTimeout = 2500
        c.setRequestProperty("User-Agent", CfHttp.USER_AGENT)
        try {
            c.inputStream.use { it.readBytes() }
            if (c.responseCode !in 200..299) return null
            // The second request runs on the kept-alive connection: the round trip without the handshakes.
            val t0 = System.nanoTime()
            val again = URL(c.url.toString().replace(Regex("r=\\d+"), "r=${System.nanoTime()}")).openConnection() as HttpURLConnection
            again.connectTimeout = 2500; again.readTimeout = 2500
            again.setRequestProperty("User-Agent", CfHttp.USER_AGENT)
            again.inputStream.use { it.readBytes() }
            ((System.nanoTime() - t0) / 1_000_000).toInt()
        } finally { c.disconnect() }
    }.getOrNull()

    private fun get(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = 8000
        c.setRequestProperty("User-Agent", CfHttp.USER_AGENT)
        return try { c.inputStream.bufferedReader().readText() } finally { c.disconnect() }
    }
}
