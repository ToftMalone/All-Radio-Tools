package com.allnetworktools.data.net

/** How sure the audit is that a known vulnerability affects this device. */
enum class CveVerdict {
    /** A harmless handshake showed the weakness on the device itself. */
    Confirmed,
    /** The version is affected, but it cannot be proven without attacking: the reason says why it may not apply. */
    ToCheck,
    /** A handshake ruled it out, or it needs local access, or it lies in a client tool rather than the exposed service. */
    NotApplicable,
    ;

    val counts: Boolean get() = this != NotApplicable
}

enum class Reason { CheckedVulnerable, CheckedSafe, Version, Distro, Local, Client, Configuration, Firmware }

data class Assessment(val verdict: CveVerdict, val reason: Reason)

/** What the handshakes learnt on one device, and the system its banners name. */
data class DeviceFacts(val ssh: SshAlgos? = null, val tls: TlsSupport? = null, val distro: Boolean = false)

/** Sorts each known vulnerability of a device: checked on it, probable, or probably not applicable, and why. */
object Applicability {
    /** Vulnerabilities a handshake can settle: true when the device shows the weakness. */
    private val checks: Map<String, (DeviceFacts) -> Boolean?> = mapOf(
        "CVE-2023-48795" to { f -> f.ssh?.terrapin },
        "CVE-2008-5161" to { f -> f.ssh?.let { it.cbc.isNotEmpty() } },
        "CVE-2014-3566" to { f -> f.tls?.ssl3 },
        "CVE-2016-2183" to { f -> f.tls?.tripleDes },
        "CVE-2016-6329" to { f -> f.tls?.tripleDes },
        "CVE-2013-2566" to { f -> f.tls?.rc4 },
        "CVE-2015-2808" to { f -> f.tls?.rc4 },
        "CVE-2015-0204" to { f -> f.tls?.rsaExport },
        "CVE-2015-4000" to { f -> f.tls?.dheExport },
        "CVE-2009-3555" to { f -> f.tls?.insecureReneg },
    )

    private val clientTools = listOf(
        "scp ", "scp.c", "scp(1)", "ssh-agent", "ssh-keygen", "ssh-add", "ssh-keyscan", "ssh-pkcs11", "sftp client", "the client",
        "client side", "client-side", "ssh client", "in ssh in openssh", "ssh(1)", "a client", "malicious server", "rogue server", "server can",
    )
    private val serverSide = listOf("sshd", "remote attackers", "unauthenticated", "the server ", "daemon")
    private val configuration = Regex(
        """non-default|not (?:enabled )?by default|certain (?:non-default )?configurations?|specific configurations?|unusual configuration|option is enabled|is configured to|when configured|if configured|uncommon configuration""",
        RegexOption.IGNORE_CASE,
    )

    fun assess(cve: Cve, product: Product, facts: DeviceFacts): Assessment {
        checks[cve.id]?.invoke(facts)?.let { vulnerable ->
            return if (vulnerable) Assessment(CveVerdict.Confirmed, Reason.CheckedVulnerable) else Assessment(CveVerdict.NotApplicable, Reason.CheckedSafe)
        }
        if (cve.vector == Vector.Local || cve.vector == Vector.Physical) return Assessment(CveVerdict.NotApplicable, Reason.Local)
        val text = cve.summary.lowercase()
        if (clientTools.any { it in text } && serverSide.none { it in text }) return Assessment(CveVerdict.NotApplicable, Reason.Client)
        if (configuration.containsMatchIn(text)) return Assessment(CveVerdict.ToCheck, Reason.Configuration)
        if (product.firmware && product.version == null) return Assessment(CveVerdict.ToCheck, Reason.Firmware)
        if (facts.distro && !product.embedded) return Assessment(CveVerdict.ToCheck, Reason.Distro)
        return Assessment(CveVerdict.ToCheck, Reason.Version)
    }

    /** The vulnerabilities that count, worst first: confirmed, then to check, by exploitation and score. */
    fun counted(v: ProductVulns, facts: DeviceFacts): List<Pair<Cve, Assessment>> =
        v.cves.map { it to assess(it, v.product, facts) }.filter { it.second.verdict.counts }
            .sortedWith(compareBy<Pair<Cve, Assessment>> { it.second.verdict.ordinal }.thenByDescending { it.first.kev }.thenBy { it.first.severity.ordinal }.thenByDescending { it.first.score ?: 0.0 })

    fun ignored(v: ProductVulns, facts: DeviceFacts): List<Pair<Cve, Assessment>> =
        v.cves.map { it to assess(it, v.product, facts) }.filter { !it.second.verdict.counts }

    /** The newest version some of the [counted] flaws need: updating to it or later clears all of them. */
    fun fixedIn(counted: List<Cve>): String? =
        counted.mapNotNull { it.fixedIn }.maxWithOrNull { a, b -> Fingerprint.compareVersions(a.removePrefix("> "), b.removePrefix("> ")) }
}
