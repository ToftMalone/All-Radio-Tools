package com.allnetworktools.data.net

import com.allnetworktools.data.CheckLevel
import com.allnetworktools.data.SecCheck
import java.net.InetAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** Everything the audit learnt about one device. [done] is false while its ports are still being checked. */
data class DeviceReport(
    val device: LanDevice,
    val services: List<ServiceResult> = emptyList(),
    val upnp: UpnpInfo? = null,
    /** Software named in its UPnP SERVER header (MiniUPnPd, libupnp…). */
    val upnpProducts: List<Product> = emptyList(),
    val done: Boolean = false,
    /** The router's UPnP forwards that lead here from the Internet. */
    val forwards: List<PortMapping> = emptyList(),
) {
    val ip: String get() = device.ip

    val products: List<Product> get() = (services.flatMap { it.products } + upnpProducts + listOfNotNull(FirmwareCpe.from(upnp?.manufacturer, upnp?.modelName))).distinctBy { it.key }

    val findings: List<SecCheck> get() = (
        services.flatMap { it.findings } + listOfNotNull(
            forwards.filter { it.enabled }.takeIf { it.isNotEmpty() }?.let { f ->
                SecCheck(
                    CheckLevel.Warn, com.allnetworktools.util.P(com.allnetworktools.R.plurals.p_da_upnp_forwards, f.size, f.size),
                    f.take(12).joinToString("\n") { it.label } + if (f.size > 12) "\n…" else "", com.allnetworktools.util.S(com.allnetworktools.R.string.da_upnp_forwards_fix),
                )
            },
        )
        ).sortedBy { it.level.ordinal }

    val openPorts: List<ServiceResult> get() = services.filter { it.port != 161 || it.findings.isNotEmpty() }.sortedBy { it.port }

    val maker: String? get() = upnp?.manufacturer

    val model: String? get() = upnp?.let { u -> listOfNotNull(u.modelName, u.modelNumber?.takeIf { n -> u.modelName?.contains(n) != true }).joinToString(" ").ifEmpty { null } }
        ?: services.firstNotNullOfOrNull { it.title }

    val system: String? get() = services.firstNotNullOfOrNull { it.system }

    /** What the handshakes learnt here, to sort the known vulnerabilities of its software. */
    val facts: DeviceFacts get() = DeviceFacts(
        ssh = services.firstNotNullOfOrNull { it.ssh },
        tls = services.mapNotNull { it.tls }.reduceOrNull { a, b -> TlsSupport(a.ssl3 || b.ssl3, a.tls10 || b.tls10, a.tls11 || b.tls11, a.tripleDes || b.tripleDes, a.rc4 || b.rc4, a.rsaExport || b.rsaExport, a.dheExport || b.dheExport, a.insecureReneg || b.insecureReneg) },
        distro = system in setOf("Ubuntu", "Debian", "Raspberry Pi OS"),
    )

    /** The known vulnerabilities that count on this device, per product. */
    fun counted(vulns: Map<String, ProductVulns>): List<Pair<Cve, Assessment>> {
        val f = facts
        return products.mapNotNull { vulns[it.key] }.flatMap { Applicability.counted(it, f) }
    }

    val name: String get() = upnp?.friendlyName?.takeIf { device.mdnsName == null && device.hostname == null && !device.isGateway } ?: device.name

    /** The worst of what was found: risky services, and the most severe known flaw of its software. */
    fun risk(vulns: Map<String, ProductVulns>): CheckLevel {
        // Only a confirmed flaw makes the device "at risk"; one to check counts at most as "to improve".
        val fromCves = counted(vulns).minOfOrNull { (cve, a) ->
            val level = when (cve.severity) {
                Severity.Critical, Severity.High -> CheckLevel.Bad
                Severity.Medium -> CheckLevel.Warn
                Severity.Low, Severity.Unknown -> CheckLevel.Info
            }
            val capped = if (a.verdict == CveVerdict.ToCheck) maxOf(level, CheckLevel.Warn) else level
            capped.ordinal
        }?.let { CheckLevel.entries[it] } ?: CheckLevel.Good
        val fromFindings = findings.filter { it.level != CheckLevel.Good }.minOfOrNull { it.level.ordinal }?.let { CheckLevel.entries[it] } ?: CheckLevel.Good
        return CheckLevel.entries[minOf(fromCves.ordinal, fromFindings.ordinal)]
    }

    fun cveCount(vulns: Map<String, ProductVulns>): Int = counted(vulns).size
}

/** Checks the ports of a device, then every open one, its SNMP, its DNS server and its UPnP description. */
object DeviceAuditor {
    private val portGate = Semaphore(64)

    suspend fun openPorts(ip: String, ports: List<Int> = ServiceProbes.AuditPorts): Set<Int> = coroutineScope {
        val addr = withContext(Dispatchers.IO) { InetAddress.getByName(ip) }
        ports.map { p -> async { portGate.withPermit { if (Net.tcp(addr, p, 700).state == Net.Tcp.Open) p else null } } }.awaitAll().filterNotNull().toSet()
    }

    suspend fun audit(device: LanDevice, ssdp: List<SsdpReply>, forwards: List<PortMapping> = emptyList()): DeviceReport = coroutineScope {
        val ports = openPorts(device.ip) + device.openPorts
        val probeGate = Semaphore(6)
        val tcp = ports.sorted().map { p -> async { probeGate.withPermit { ServiceProbes.probe(device.ip, p) } } }
        val snmp = async(Dispatchers.IO) { ServiceProbes.snmp(device.ip) }
        val dns = async(Dispatchers.IO) { if (53 in ports || device.isGateway) ServiceProbes.dnsVersion(device.ip) else null }
        val mine = ssdp.filter { it.ip == device.ip }
        val upnp = async(Dispatchers.IO) { mine.firstNotNullOfOrNull { r -> r.location?.let { ServiceProbes.upnp(device.ip, it) } } }
        val services = tcp.awaitAll().toMutableList()
        snmp.await()?.let { services += it }
        dns.await()?.let { d ->
            val i = services.indexOfFirst { it.port == 53 }
            if (i >= 0) services[i] = services[i].copy(banner = d.banner, products = d.products) else services += d
        }
        val upnpProducts = mine.flatMap { Fingerprint.web(it.server) }.distinctBy { it.key }
        DeviceReport(device, services.sortedBy { it.port }, upnp.await(), upnpProducts, done = true, forwards = forwards.filter { it.internalClient == device.ip })
    }
}
