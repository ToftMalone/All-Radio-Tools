package com.allnetworktools.data.net

import com.allnetworktools.R
import com.allnetworktools.data.CheckLevel
import com.allnetworktools.data.SecCheck
import com.allnetworktools.util.S
import com.allnetworktools.util.readAtMost
import java.net.HttpURLConnection
import java.net.URL

/**
 * Home automation interfaces left open: Tasmota, Shelly, ESPHome, Node-RED, Home Assistant before its first account,
 * OctoPrint. Each is recognised from a page or a status read without logging in; nothing is switched, nothing saved.
 */
object IotPanels {
    /** A GET that only reads: status code and up to 32 kB of body, or null. */
    fun get(ip: String, port: Int, tls: Boolean, path: String): Pair<Int, String>? = runCatching {
        val c = URL(if (tls) "https://$ip:$port$path" else "http://$ip:$port$path").openConnection() as HttpURLConnection
        if (c is javax.net.ssl.HttpsURLConnection) {
            c.sslSocketFactory = ServiceProbes.trustAllFactory
            c.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true }
        }
        c.connectTimeout = 2500; c.readTimeout = 3000; c.instanceFollowRedirects = false
        c.setRequestProperty("User-Agent", "AllRadioTools")
        try {
            com.allnetworktools.util.Deadline.connect(c)
            val code = c.responseCode
            code to ((if (code < 400) c.inputStream else c.errorStream)?.use { it.readAtMost(32_768) }?.toString(Charsets.UTF_8) ?: "")
        } finally {
            c.disconnect()
        }
    }.getOrNull()

    private fun open(name: String) = SecCheck(CheckLevel.Bad, S(R.string.da_iot_open_title, name), S(R.string.da_iot_open_detail, name), S(R.string.da_iot_open_fix, name))

    /** What the page at "/" ([status], [page]) and a few read-only status addresses say. */
    fun check(ip: String, port: Int, tls: Boolean, status: String, page: String): List<SecCheck> = buildList {
        val ok = status.startsWith("200")
        val body = page.lowercase()
        // Tasmota asks for its web password with HTTP Basic: a 200 with its menu means none is set.
        if (ok && "tasmota" in body) add(open("Tasmota"))
        if (ok && ("esphome" in body || "esp-app" in body)) add(open("ESPHome"))
        if ("octoprint" in body) {
            get(ip, port, tls, "/api/version")?.let { (code, b) -> if (code == 200 && "\"server\"" in b) add(open("OctoPrint")) }
        }
        if (port == 80 || port == 8080) {
            // Shelly answers /shelly with its settings summary: gen 1 "auth":false, gen 2 "auth_en":false.
            get(ip, port, tls, "/shelly")?.let { (code, b) ->
                if (code == 200 && ("\"auth\":false" in b.replace(" ", "") || "\"auth_en\":false" in b.replace(" ", ""))) add(open("Shelly"))
            }
        }
        if ("node-red" in body) {
            // With adminAuth set, /auth/login names its login method; an empty answer means the editor is open.
            get(ip, port, tls, "/auth/login")?.let { (code, b) -> if (code == 200 && "\"type\"" !in b && b.trim().startsWith("{")) add(open("Node-RED")) }
        }
        if (port == 8123 || "home assistant" in body) {
            // Before its first account, Home Assistant lets whoever comes first create the owner.
            get(ip, port, tls, "/api/onboarding")?.let { (code, b) ->
                if (code == 200 && Regex(""""step"\s*:\s*"user"\s*,\s*"done"\s*:\s*false""").containsMatchIn(b)) add(open("Home Assistant"))
            }
        }
    }.distinctBy { it.title }
}
