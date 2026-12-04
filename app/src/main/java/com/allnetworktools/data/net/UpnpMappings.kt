package com.allnetworktools.data.net

import com.allnetworktools.util.readAtMost
import java.net.HttpURLConnection
import java.net.URL

/** A port the router forwards from the Internet to a device of the network, opened by UPnP. */
data class PortMapping(
    val protocol: String,
    val externalPort: Int,
    val internalClient: String,
    val internalPort: Int,
    val description: String?,
    val enabled: Boolean,
    /** Seconds left, 0 for a permanent one. */
    val leaseSeconds: Int,
) {
    val label: String get() = "$protocol $externalPort → $internalClient:$internalPort" + (description?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: "")
}

/**
 * Reads the router's UPnP port forwards (GetGenericPortMappingEntry, one index at a time): the doors devices opened to the
 * Internet on their own. Only read, never added nor removed.
 */
object UpnpMappings {
    private val services = listOf(
        "urn:schemas-upnp-org:service:WANIPConnection:2",
        "urn:schemas-upnp-org:service:WANIPConnection:1",
        "urn:schemas-upnp-org:service:WANPPPConnection:1",
    )

    /** The control URL and service type of the router's WAN connection, from its description at [location]. */
    fun control(location: String, gateway: String): Pair<String, String>? = runCatching {
        val url = URL(location)
        if (url.protocol != "http" || url.host != gateway) return null
        val xml = get(url) ?: return null
        val base = Regex("<URLBase>\\s*([^<]+?)\\s*</URLBase>").find(xml)?.groupValues?.get(1)?.let { URL(it) } ?: url
        for (type in services) {
            val i = xml.indexOf("<serviceType>$type</serviceType>")
            if (i < 0) continue
            val block = xml.substring(i, xml.indexOf("</service>", i).takeIf { it > 0 } ?: xml.length)
            val path = Regex("<controlURL>\\s*([^<]+?)\\s*</controlURL>").find(block)?.groupValues?.get(1) ?: continue
            val ctl = URL(base, path)
            if (ctl.host != gateway) return null
            return ctl.toString() to type
        }
        null
    }.getOrNull()

    private fun get(url: URL): String? {
        val c = url.openConnection() as HttpURLConnection
        c.connectTimeout = 2500; c.readTimeout = 3000
        return try {
            if (c.responseCode != 200) null else c.inputStream.use { it.readAtMost(131_072) }.toString(Charsets.UTF_8)
        } finally {
            c.disconnect()
        }
    }

    fun envelope(type: String, index: Int) =
        """<?xml version="1.0"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:GetGenericPortMappingEntry xmlns:u="$type"><NewPortMappingIndex>$index</NewPortMappingIndex></u:GetGenericPortMappingEntry></s:Body></s:Envelope>"""

    /** One forward from a SOAP answer; null for a fault (past the last index) or anything else. */
    fun parse(xml: String): PortMapping? {
        fun tag(t: String) = Regex("<$t>\\s*([^<]*?)\\s*</$t>").find(xml)?.groupValues?.get(1)
        val ext = tag("NewExternalPort")?.toIntOrNull() ?: return null
        val client = tag("NewInternalClient")?.takeIf { it.isNotEmpty() } ?: return null
        return PortMapping(
            protocol = tag("NewProtocol").orEmpty().uppercase(),
            externalPort = ext,
            internalClient = client,
            internalPort = tag("NewInternalPort")?.toIntOrNull() ?: ext,
            description = tag("NewPortMappingDescription"),
            enabled = tag("NewEnabled") != "0",
            leaseSeconds = tag("NewLeaseDuration")?.toIntOrNull() ?: 0,
        )
    }

    /** Every forward the router lists, at most 128; null when it has no UPnP gateway service or refuses. */
    fun list(gateway: String, replies: List<SsdpReply>): List<PortMapping>? {
        val (ctl, type) = replies.filter { it.ip == gateway }.mapNotNull { it.location }.distinct()
            .firstNotNullOfOrNull { control(it, gateway) } ?: return null
        val out = mutableListOf<PortMapping>()
        for (i in 0 until 128) {
            val answer = runCatching {
                val c = URL(ctl).openConnection() as HttpURLConnection
                c.connectTimeout = 2500; c.readTimeout = 3000
                c.requestMethod = "POST"; c.doOutput = true
                c.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
                c.setRequestProperty("SOAPAction", "\"$type#GetGenericPortMappingEntry\"")
                try {
                    c.outputStream.use { it.write(envelope(type, i).toByteArray()) }
                    val code = c.responseCode
                    code to ((if (code == 200) c.inputStream else c.errorStream)?.use { it.readAtMost(16_384) }?.toString(Charsets.UTF_8).orEmpty())
                } finally {
                    c.disconnect()
                }
            }.getOrNull()
            val m = answer?.takeIf { it.first == 200 }?.let { parse(it.second) }
            if (m == null) {
                // Past the last entry the router answers fault 713; anything else at the first one means it would not say.
                val end = answer != null && ("713" in answer.second || "SpecifiedArrayIndexInvalid" in answer.second)
                return if (i == 0 && !end) null else out
            }
            out += m
        }
        return out
    }
}
