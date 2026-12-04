package com.allnetworktools.data.net

import com.allnetworktools.util.readAtMost
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

enum class Severity { Critical, High, Medium, Low, Unknown }

/** Where an attacker must be (CVSS attack vector): anywhere on the network, the same link, logged in, or holding the device. */
enum class Vector { Network, Adjacent, Local, Physical, Unknown }

/**
 * A known vulnerability: [score] and [severity] from CVSS (the newest version the NVD gives), [kev] when the CISA lists
 * it as exploited in the wild, and [fixedIn], the first version without it, when the NVD says so.
 */
data class Cve(
    val id: String,
    val score: Double?,
    val severity: Severity,
    val kev: Boolean,
    val summary: String,
    val fixedIn: String?,
    val vector: Vector = Vector.Unknown,
) {
    val url: String get() = "https://nvd.nist.gov/vuln/detail/$id"
}

/** What the NVD knows about one product and version; [failed] when it could not be asked. */
data class ProductVulns(val product: Product, val cves: List<Cve>, val failed: Boolean = false) {
    val worst: Severity get() = cves.minByOrNull { it.severity.ordinal }?.severity ?: Severity.Unknown
    val exploited: Int get() = cves.count { it.kev }
    /** The newest version that some of these flaws need to be fixed: updating to it or later clears every one the NVD dates. */
    val fixedIn: String? get() = cves.mapNotNull { it.fixedIn }.maxWithOrNull { a, b -> Fingerprint.compareVersions(a.removePrefix("> "), b.removePrefix("> ")) }
}

/**
 * The National Vulnerability Database (NIST) CVE API 2.0. Only a CPE name (product and version) is sent; no address,
 * network or device. Without a key the NVD allows 5 requests in 30 seconds, so requests are spaced; answers are kept
 * in memory for the session only.
 */
object Nvd {
    private const val API = "https://services.nvd.nist.gov/rest/json/cves/2.0"
    private const val SPACING_MS = 6_500L
    private val gate = Mutex()
    private var lastRequest = 0L
    private val cache = HashMap<String, List<Cve>>()

    /** The CVEs of [p], from every CPE name it may be filed under; null when the NVD could not be reached. */
    suspend fun lookup(p: Product): List<Cve>? {
        if (p.cpes.isEmpty()) return emptyList()
        val all = LinkedHashMap<String, Cve>()
        for (cpe in p.cpes) {
            val list = cached(cpe) ?: return null
            list.forEach { all.putIfAbsent(it.id, it) }
        }
        return all.values.sortedWith(compareByDescending<Cve> { it.kev }.thenBy { it.severity.ordinal }.thenByDescending { it.score ?: 0.0 })
    }

    private suspend fun cached(cpe: Cpe): List<Cve>? {
        synchronized(cache) { cache[cpe.name] }?.let { return it }
        val r = fetch(cpe) ?: return null
        synchronized(cache) { cache[cpe.name] = r }
        return r
    }

    private suspend fun fetch(cpe: Cpe): List<Cve>? = gate.withLock {
        repeat(3) { attempt ->
            val wait = lastRequest + SPACING_MS - System.currentTimeMillis()
            if (wait > 0) delay(wait)
            lastRequest = System.currentTimeMillis()
            val (code, body) = withContext(Dispatchers.IO) {
                runCatching {
                    // A firmware of unknown version: every flaw filed for the product, any version.
                    val query = if (cpe.anyVersion) "virtualMatchString=${URLEncoder.encode(cpe.prefix, "UTF-8")}" else "cpeName=${URLEncoder.encode(cpe.name, "UTF-8")}"
                    val c = URL("$API?$query&noRejected").openConnection() as HttpURLConnection
                    c.connectTimeout = 15_000; c.readTimeout = 45_000
                    c.setRequestProperty("Accept", "application/json")
                    c.setRequestProperty("User-Agent", "AllRadioTools")
                    try {
                        val code = c.responseCode
                        code to if (code == 200) c.inputStream.use { it.readAtMost(16_000_000) }.toString(Charsets.UTF_8) else null
                    } finally {
                        c.disconnect()
                    }
                }.getOrElse { -1 to null }
            }
            when {
                code == 200 && body != null -> return@withLock runCatching { parse(body, cpe) }.getOrNull()
                // A CPE the NVD has never heard of: no known flaw.
                code == 404 -> return@withLock emptyList()
                // Rate limit or a busy server: wait and try again.
                code == 403 || code == 429 || code >= 500 || code == -1 -> if (attempt < 2) delay(12_000L)
                else -> return@withLock null
            }
        }
        null
    }

    /** Reads the NVD's answer for [cpe]: severity, exploitation, English summary, and the version that fixes each one. */
    fun parse(json: String, cpe: Cpe): List<Cve> {
        val root = JSONObject(json)
        val vulns = root.optJSONArray("vulnerabilities") ?: return emptyList()
        return (0 until vulns.length()).mapNotNull { i ->
            val c = vulns.getJSONObject(i).optJSONObject("cve") ?: return@mapNotNull null
            if (c.optString("vulnStatus") == "Rejected") return@mapNotNull null
            val metrics = c.optJSONObject("metrics")
            var score: Double? = null
            var sev = Severity.Unknown
            var vector = Vector.Unknown
            for (k in listOf("cvssMetricV40", "cvssMetricV31", "cvssMetricV30", "cvssMetricV2")) {
                val arr = metrics?.optJSONArray(k) ?: continue
                if (arr.length() == 0) continue
                val m = arr.getJSONObject(0)
                val data = m.optJSONObject("cvssData")
                score = data?.optDouble("baseScore")?.takeIf { !it.isNaN() }
                vector = when (data?.optString("attackVector").orEmpty().ifEmpty { data?.optString("accessVector").orEmpty() }.uppercase()) {
                    "NETWORK" -> Vector.Network
                    "ADJACENT_NETWORK", "ADJACENT" -> Vector.Adjacent
                    "LOCAL" -> Vector.Local
                    "PHYSICAL" -> Vector.Physical
                    else -> Vector.Unknown
                }
                val s = data?.optString("baseSeverity").orEmpty().ifEmpty { m.optString("baseSeverity") }
                sev = when (s.uppercase()) {
                    "CRITICAL" -> Severity.Critical
                    "HIGH" -> Severity.High
                    "MEDIUM" -> Severity.Medium
                    "LOW" -> Severity.Low
                    else -> severityOf(score)
                }
                break
            }
            val descs = c.optJSONArray("descriptions")
            val summary = (0 until (descs?.length() ?: 0)).map { descs!!.getJSONObject(it) }
                .firstOrNull { it.optString("lang") == "en" }?.optString("value").orEmpty()
            Cve(c.optString("id"), score, sev, c.has("cisaExploitAdd"), summary, fixedIn(c, cpe), vector)
        }
    }

    private fun severityOf(score: Double?): Severity = when {
        score == null -> Severity.Unknown
        score >= 9.0 -> Severity.Critical
        score >= 7.0 -> Severity.High
        score >= 4.0 -> Severity.Medium
        else -> Severity.Low
    }

    /**
     * The first version without the flaw: the end of the vulnerable range that holds [cpe]'s version, "> x" when the
     * range ends on an included version; null when the NVD only lists exact versions.
     */
    private fun fixedIn(c: JSONObject, cpe: Cpe): String? {
        val prefix = cpe.prefix + ":"
        val mine = cpe.version + if (cpe.update != "*") cpe.update else ""
        var best: String? = null
        val configs = c.optJSONArray("configurations") ?: return null
        for (i in 0 until configs.length()) {
            val nodes = configs.getJSONObject(i).optJSONArray("nodes") ?: continue
            for (j in 0 until nodes.length()) {
                val matches = nodes.getJSONObject(j).optJSONArray("cpeMatch") ?: continue
                for (k in 0 until matches.length()) {
                    val m = matches.getJSONObject(k)
                    if (!m.optBoolean("vulnerable") || !m.optString("criteria").startsWith(prefix)) continue
                    val excl = m.optString("versionEndExcluding").ifEmpty { null }
                    val incl = m.optString("versionEndIncluding").ifEmpty { null }
                    val end = excl ?: incl?.let { "> $it" } ?: continue
                    val endVersion = end.removePrefix("> ")
                    val c1 = Fingerprint.compareVersions(mine, endVersion)
                    if (excl != null && c1 >= 0) continue
                    if (incl != null && c1 > 0) continue
                    if (best == null || Fingerprint.compareVersions(endVersion, best.removePrefix("> ")) > 0) best = end
                }
            }
        }
        return best
    }
}
