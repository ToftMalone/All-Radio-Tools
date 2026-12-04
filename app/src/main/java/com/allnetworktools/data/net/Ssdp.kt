package com.allnetworktools.data.net

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

/** One answer to a UPnP search: who answered, its SERVER header ("Linux/3.4 UPnP/1.0 MiniUPnPd/2.1") and its description URL. */
data class SsdpReply(val ip: String, val server: String?, val location: String?, val st: String?, val usn: String?)

/** UPnP discovery (SSDP): a multicast search, then the unicast answers of the devices for a short while. */
object Ssdp {
    const val ALL = "ssdp:all"
    val Igd = listOf("urn:schemas-upnp-org:device:InternetGatewayDevice:1", "urn:schemas-upnp-org:device:InternetGatewayDevice:2")

    fun request(st: String) = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: $st\r\nUSER-AGENT: Android UPnP/1.1 AllRadioTools/1\r\n\r\n"

    /** Parses one answer; null when it is not an HTTP 200 SSDP answer. */
    fun parse(ip: String, text: String): SsdpReply? {
        val lines = text.split("\r\n", "\n")
        if (lines.firstOrNull()?.startsWith("HTTP/1.1 200") != true && lines.firstOrNull()?.startsWith("HTTP/1.0 200") != true) return null
        fun h(name: String) = lines.firstOrNull { it.startsWith("$name:", true) }?.substringAfter(':')?.trim()?.ifEmpty { null }
        return SsdpReply(ip, h("SERVER"), h("LOCATION"), h("ST"), h("USN"))
    }

    suspend fun search(targets: List<String>, waitMs: Int = 2500): List<SsdpReply> = runInterruptible(Dispatchers.IO) {
        val out = LinkedHashMap<String, SsdpReply>()
        runCatching {
            DatagramSocket().use { s ->
                val group = InetAddress.getByName("239.255.255.250")
                repeat(2) { targets.forEach { st -> request(st).toByteArray().let { s.send(DatagramPacket(it, it.size, group, 1900)) } } }
                val end = System.currentTimeMillis() + waitMs
                val buf = ByteArray(2048)
                while (true) {
                    val left = end - System.currentTimeMillis()
                    if (left <= 0) break
                    s.soTimeout = left.toInt().coerceAtLeast(1)
                    val p = DatagramPacket(buf, buf.size)
                    try {
                        s.receive(p)
                    } catch (_: SocketTimeoutException) {
                        break
                    }
                    val ip = p.address.hostAddress ?: continue
                    val r = parse(ip, String(p.data, 0, p.length, Charsets.ISO_8859_1)) ?: continue
                    out.putIfAbsent("$ip ${r.st} ${r.location}", r)
                }
            }
        }
        out.values.toList()
    }
}
