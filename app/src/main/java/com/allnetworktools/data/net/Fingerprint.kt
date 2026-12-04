package com.allnetworktools.data.net

/** A CPE 2.3 name for an application, as the NVD files it: vendor, product, version and its "update" part (OpenSSH's "p1"). */
data class Cpe(val vendor: String, val product: String, val version: String, val update: String = "*", val part: String = "a") {
    val name: String get() = "cpe:2.3:$part:$vendor:$product:$version:$update:*:*:*:*:*:*"
    /** Every version of the product, for a firmware whose version cannot be read. */
    val anyVersion: Boolean get() = version == "*"
    val prefix: String get() = "cpe:2.3:$part:$vendor:$product"
}

/**
 * A piece of software recognised behind a port: [label] and [version] to show, the CPE names the NVD may file it under,
 * and [embedded] for the parts that come with a device's firmware (dnsmasq, Dropbear, MiniUPnPd…), which the owner can
 * only update through the maker's firmware.
 */
data class Product(
    val label: String,
    val version: String?,
    val cpes: List<Cpe> = emptyList(),
    val embedded: Boolean = false,
    /** The device's own firmware, found from its maker and model; its version is usually unknown. */
    val firmware: Boolean = false,
) {
    /** Whether the NVD can be asked about it: a version, or a firmware looked up for all its versions. */
    val lookable: Boolean get() = cpes.isNotEmpty() && (version != null || firmware)

    val display: String get() = listOfNotNull(label, version).joinToString(" ")
    /** One key per product and version, to ask the NVD once for all the devices running it. */
    val key: String get() = cpes.firstOrNull()?.let { "${it.vendor}:${it.product}:${it.version}:${it.update}" } ?: display
}

/** Recognises software and its version in what services say about themselves. */
object Fingerprint {
    private class Known(val label: String, val ids: List<Pair<String, String>>, val embedded: Boolean = false)

    /** Names in HTTP Server, X-Powered-By and UPnP SERVER headers ("Apache/2.4.41", "MiniUPnPd/2.1"), lowercase. */
    private val webTokens = mapOf(
        "apache" to Known("Apache httpd", listOf("apache" to "http_server")),
        "nginx" to Known("nginx", listOf("f5" to "nginx", "nginx" to "nginx")),
        "lighttpd" to Known("lighttpd", listOf("lighttpd" to "lighttpd"), embedded = true),
        "microsoft-iis" to Known("Microsoft IIS", listOf("microsoft" to "internet_information_services")),
        "boa" to Known("Boa", listOf("boa" to "boa"), embedded = true),
        "goahead-webs" to Known("GoAhead", listOf("embedthis" to "goahead"), embedded = true),
        "goahead" to Known("GoAhead", listOf("embedthis" to "goahead"), embedded = true),
        "allegro-software-rompager" to Known("RomPager", listOf("allegrosoft" to "rompager"), embedded = true),
        "rompager" to Known("RomPager", listOf("allegrosoft" to "rompager"), embedded = true),
        "mini_httpd" to Known("mini_httpd", listOf("acme" to "mini_httpd"), embedded = true),
        "thttpd" to Known("thttpd", listOf("acme" to "thttpd"), embedded = true),
        "miniupnpd" to Known("MiniUPnPd", listOf("miniupnp_project" to "miniupnpd"), embedded = true),
        "jetty" to Known("Jetty", listOf("eclipse" to "jetty")),
        "werkzeug" to Known("Werkzeug", listOf("palletsprojects" to "werkzeug")),
        "openresty" to Known("OpenResty", listOf("openresty" to "openresty")),
        "squid" to Known("Squid", listOf("squid-cache" to "squid")),
        "cups" to Known("CUPS", listOf("openprinting" to "cups", "apple" to "cups")),
        "miniserv" to Known("Webmin", listOf("webmin" to "webmin")),
        "openssl" to Known("OpenSSL", listOf("openssl" to "openssl")),
        "php" to Known("PHP", listOf("php" to "php")),
        "python" to Known("Python", listOf("python" to "python")),
        "twistedweb" to Known("Twisted", listOf("twistedmatrix" to "twisted")),
        "lwip" to Known("lwIP", emptyList(), embedded = true),
        "uhttpd" to Known("uhttpd", emptyList(), embedded = true),
    )

    private val token = Regex("""([A-Za-z][A-Za-z0-9_.!-]*)/v?([0-9][0-9A-Za-z.\-_]*)""")

    /** Every product named with a version in an HTTP Server or X-Powered-By header, or a UPnP SERVER header. */
    fun web(header: String?): List<Product> {
        if (header.isNullOrBlank()) return emptyList()
        val out = mutableListOf<Product>()
        Regex("""Portable SDK for UPnP devices/([0-9.]+)""", RegexOption.IGNORE_CASE).find(header)?.let {
            out += product("libupnp", it.groupValues[1], listOf("libupnp_project" to "libupnp"), embedded = true)
        }
        Regex("""Jetty\(([0-9][0-9.]*)""").find(header)?.let { out += make(webTokens.getValue("jetty"), it.groupValues[1]) }
        token.findAll(header).forEach { m ->
            val k = webTokens[m.groupValues[1].lowercase()] ?: return@forEach
            if (out.none { it.label == k.label }) out += make(k, m.groupValues[2])
        }
        // A bare name with no version still says what runs there ("Boa", "GoAhead-Webs").
        if (out.isEmpty()) {
            val first = header.trim().substringBefore(' ').substringBefore('/').lowercase()
            webTokens[first]?.let { out += Product(it.label, null, emptyList(), it.embedded) }
        }
        return out
    }

    private fun make(k: Known, raw: String): Product = product(k.label, raw, k.ids, k.embedded)

    /** Trims build suffixes ("2.4.41-ubuntu", "9.4.31.v20200723") down to the version the NVD knows ("1.0.2k", "0.94.14rc21" kept). */
    fun cleanVersion(raw: String): String {
        val v = raw.trim().trimEnd('.', '-', '_')
        val m = Regex("""^\d+(?:\.\d+)*(?:rc\d+|[a-z]\d*(?![a-z]))?""").find(v)
        return m?.value ?: v
    }

    private fun product(label: String, raw: String, ids: List<Pair<String, String>>, embedded: Boolean): Product {
        val v = cleanVersion(raw)
        return Product(label, v, ids.map { (vendor, p) -> Cpe(vendor, p, v) }, embedded)
    }

    /** SSH identification string: "SSH-2.0-OpenSSH_8.2p1 Ubuntu-4ubuntu0.5", "SSH-2.0-dropbear_2019.78". */
    fun ssh(banner: String?): Product? {
        val b = banner?.trim() ?: return null
        if (!b.startsWith("SSH-")) return null
        val soft = b.substringAfter('-').substringAfter('-').substringBefore(' ')
        Regex("""^OpenSSH_(\d+\.\d+)(p\d+)?""").find(soft)?.let { m ->
            val v = m.groupValues[1]; val p = m.groupValues[2]
            return Product("OpenSSH", v + p, listOf(Cpe("openbsd", "openssh", v, p.ifEmpty { "*" })))
        }
        Regex("""^dropbear_([\d.]+)""", RegexOption.IGNORE_CASE).find(soft)?.let {
            return product("Dropbear", it.groupValues[1], listOf("dropbear_ssh_project" to "dropbear_ssh"), embedded = true)
        }
        Regex("""^libssh[_-]([\d.]+)""").find(soft)?.let { return product("libssh", it.groupValues[1], listOf("libssh" to "libssh"), embedded = false) }
        return Product(soft.substringBefore('_').ifEmpty { "SSH" }, null)
    }

    /** The comment of an SSH banner often names the system: "Ubuntu-4ubuntu0.5", "Debian-5+deb11u1", "Raspbian-…". */
    fun sshSystem(banner: String?): String? {
        val c = banner?.substringAfter(' ', "")?.lowercase() ?: return null
        return listOf("ubuntu" to "Ubuntu", "raspbian" to "Raspberry Pi OS", "debian" to "Debian", "freebsd" to "FreeBSD").firstOrNull { it.first in c }?.second
    }

    /** FTP welcome line: "220 (vsFTPd 3.0.3)", "220 ProFTPD 1.3.5e Server", "220-FileZilla Server 0.9.60 beta". */
    fun ftp(banner: String?): Product? {
        val b = banner ?: return null
        Regex("""vsFTPd ([\d.]+)""", RegexOption.IGNORE_CASE).find(b)?.let { return product("vsftpd", it.groupValues[1], listOf("vsftpd_project" to "vsftpd", "beasts" to "vsftpd"), false) }
        Regex("""ProFTPD ([\d.]+)([a-z]\d*)?""").find(b)?.let { m ->
            val v = m.groupValues[1]; val u = m.groupValues[2]
            return Product("ProFTPD", v + u, listOf(Cpe("proftpd", "proftpd", v, u.ifEmpty { "*" })))
        }
        Regex("""FileZilla Server(?: version)? ([\d.]+)""", RegexOption.IGNORE_CASE).find(b)?.let { return product("FileZilla Server", it.groupValues[1], listOf("filezilla-project" to "filezilla_server"), false) }
        Regex("""Pure-FTPd""", RegexOption.IGNORE_CASE).find(b)?.let { return Product("Pure-FTPd", null) }
        return null
    }

    /** SMTP welcome line: "220 mail.example ESMTP Exim 4.92 …". */
    fun smtp(banner: String?): Product? {
        val b = banner ?: return null
        Regex("""Exim ([\d.]+)""").find(b)?.let { return product("Exim", it.groupValues[1], listOf("exim" to "exim"), false) }
        if ("Postfix" in b) return Product("Postfix", null)
        return null
    }

    /** MySQL / MariaDB greeting version: "5.7.33-0ubuntu0.18.04.1", "5.5.5-10.5.12-MariaDB-1:10.5.12+maria~focal". */
    fun mysql(version: String?): Product? {
        val v = version ?: return null
        Regex("""(\d+\.\d+\.\d+)-MariaDB""").findAll(v).lastOrNull()?.let { return product("MariaDB", it.groupValues[1], listOf("mariadb" to "mariadb"), false) }
        Regex("""^(\d+\.\d+\.\d+)""").find(v)?.let { return product("MySQL", it.groupValues[1], listOf("oracle" to "mysql"), false) }
        return null
    }

    fun redis(version: String?): Product? = version?.let { product("Redis", it, listOf("redis" to "redis"), false) }

    fun memcached(version: String?): Product? = version?.let { product("Memcached", it, listOf("memcached" to "memcached"), false) }

    /** The answer to a DNS "version.bind" query: "dnsmasq-2.80", "9.16.1-Ubuntu" (BIND), "unbound 1.13.1". */
    fun dns(version: String?): Product? {
        val v = version?.trim() ?: return null
        Regex("""dnsmasq-([\d.]+)""").find(v)?.let { return product("dnsmasq", it.groupValues[1], listOf("thekelleys" to "dnsmasq"), embedded = true) }
        Regex("""unbound ([\d.]+)""", RegexOption.IGNORE_CASE).find(v)?.let { return product("Unbound", it.groupValues[1], listOf("nlnetlabs" to "unbound"), false) }
        Regex("""^(9\.\d+\.\d+)""").find(v)?.let { return product("BIND", it.groupValues[1], listOf("isc" to "bind"), false) }
        return null
    }

    /**
     * Orders versions as their makers count them: numbers by value, letters after ("8.2p1" < "8.9" < "9.3p2",
     * "1.3.5" < "1.3.5e"). Negative when [a] comes first.
     */
    fun compareVersions(a: String, b: String): Int {
        val ta = Regex("""\d+|[A-Za-z]+""").findAll(a).map { it.value }.toList()
        val tb = Regex("""\d+|[A-Za-z]+""").findAll(b).map { it.value }.toList()
        for (i in 0 until maxOf(ta.size, tb.size)) {
            val x = ta.getOrNull(i); val y = tb.getOrNull(i)
            if (x == null) return -1
            if (y == null) return 1
            val c = when {
                x.first().isDigit() && y.first().isDigit() -> x.toBigInteger().compareTo(y.toBigInteger())
                x.first().isDigit() -> 1
                y.first().isDigit() -> -1
                else -> x.lowercase().compareTo(y.lowercase())
            }
            if (c != 0) return c
        }
        return 0
    }
}

/** The NVD's name for a device's firmware, from the maker and model its UPnP description gives ("TP-Link", "Archer C7"). */
object FirmwareCpe {
    private val vendors = listOf(
        "tp-link" to "tp-link", "tplink" to "tp-link", "netgear" to "netgear", "d-link" to "dlink", "dlink" to "dlink", "asus" to "asus",
        "linksys" to "linksys", "zyxel" to "zyxel", "tenda" to "tenda", "totolink" to "totolink", "huawei" to "huawei", "zte" to "zte",
        "hikvision" to "hikvision", "dahua" to "dahuasecurity", "ubiquiti" to "ui", "xiaomi" to "mi", "belkin" to "belkin",
        "edimax" to "edimax", "trendnet" to "trendnet", "buffalo" to "buffalo", "sagemcom" to "sagemcom", "technicolor" to "technicolor",
        "arris" to "arris", "draytek" to "draytek", "reolink" to "reolink", "foscam" to "foscam", "wavlink" to "wavlink",
        "mercusys" to "mercusys", "cudy" to "cudy", "tp link" to "tp-link", "western digital" to "western_digital", "axis" to "axis",
    )

    fun from(manufacturer: String?, model: String?): Product? {
        val maker = manufacturer?.lowercase()?.trim() ?: return null
        // Whole words only: "Aztech" is not ZTE, "Maxis" is not Axis.
        val vendor = vendors.firstOrNull { (k, _) -> Regex("(?<![a-z0-9])" + Regex.escape(k) + "(?![a-z0-9])").containsMatchIn(maker) }?.second ?: return null
        val m = model?.trim()?.takeIf { it.any(Char::isDigit) && it.length in 2..40 } ?: return null
        val product = m.lowercase().replace(' ', '_').filter { it.isLetterOrDigit() || it == '_' || it == '-' || it == '.' }.trim('_', '-', '.')
        if (product.isEmpty()) return null
        return Product(
            "${manufacturer.trim()} $m", null, listOf(Cpe(vendor, "${product}_firmware", "*", part = "o")),
            embedded = true, firmware = true,
        )
    }
}
