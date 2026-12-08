package com.allnetworktools.data

/**
 * The RSN element (ID 48) of an access point: its ciphers, its key management (PSK, SAE, 802.1X, OWE…) and whether it
 * protects management frames (802.11w).
 */
data class RsnInfo(
    val group: String,
    val pairwise: List<String>,
    val akms: List<String>,
    val mfpRequired: Boolean,
    val mfpCapable: Boolean,
)

/**
 * What an access point says in its WPS element (Wi-Fi Simple Configuration, vendor element 00:50:F2 type 4). Beacons
 * carry the state; probe responses, which Android's scans collect, add the maker, model, name and serial number.
 */
data class WpsInfo(
    /** WPS 2.0 (the Version2 attribute): it requires the PIN to lock after failed attempts. */
    val version2: Boolean,
    /** State: 1 not configured, 2 configured; null when not sent. */
    val state: Int?,
    /** "AP Setup Locked": the PIN is locked after too many failed attempts. */
    val locked: Boolean,
    val manufacturer: String?,
    val modelName: String?,
    val modelNumber: String?,
    val deviceName: String?,
    val serial: String?,
    /** Config methods (0x1008, or 0x1053 when a registrar is selected). */
    val methods: Int?,
) {
    /** The PIN is offered: label, display or keypad. */
    val pin: Boolean get() = methods?.let { it and (0x0004 or 0x0008 or 0x0100) != 0 } ?: true
    val unconfigured: Boolean get() = state == 1
    /** The model as shown: "TP-Link Archer C6 (v3.2)". */
    val model: String? get() = listOfNotNull(modelName, modelNumber?.takeIf { it != modelName }).joinToString(" ").takeIf { it.isNotBlank() }
}

/** Reads the information elements Android passes with each scan result. */
object WifiIe {
    const val RSN = 48
    const val VENDOR = 221

    private fun u16le(b: ByteArray, i: Int) = (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)
    private fun u16be(b: ByteArray, i: Int) = ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)

    private fun cipher(t: Int) = when (t) {
        1 -> "WEP-40"; 2 -> "TKIP"; 4 -> "CCMP"; 5 -> "WEP-104"; 6 -> "BIP"; 8 -> "GCMP"; 9 -> "GCMP-256"; 10 -> "CCMP-256"
        else -> "?$t"
    }

    private fun akm(t: Int) = when (t) {
        1 -> "802.1X"; 2 -> "PSK"; 3 -> "FT-802.1X"; 4 -> "FT-PSK"; 5 -> "802.1X-SHA256"; 6 -> "PSK-SHA256"; 8 -> "SAE"; 9 -> "FT-SAE"
        11 -> "802.1X-SuiteB"; 12 -> "802.1X-SuiteB-192"; 18 -> "OWE"; 24 -> "SAE-EXT"; 25 -> "FT-SAE-EXT"
        else -> "?$t"
    }

    /** The RSN element's body (after ID and length); null when it is too short to read. */
    fun rsn(b: ByteArray): RsnInfo? = runCatching {
        if (b.size < 8) return null
        var i = 2
        val group = cipher(b[i + 3].toInt() and 0xFF); i += 4
        val np = u16le(b, i); i += 2
        val pairwise = (0 until np).map { k -> cipher(b[i + 4 * k + 3].toInt() and 0xFF) }; i += 4 * np
        val na = if (i + 2 <= b.size) u16le(b, i) else 0; i += 2
        val akms = (0 until na).map { k -> akm(b[i + 4 * k + 3].toInt() and 0xFF) }; i += 4 * na
        val caps = if (i + 2 <= b.size) u16le(b, i) else 0
        RsnInfo(group, pairwise, akms, caps and 0x40 != 0, caps and 0x80 != 0)
    }.getOrNull()

    /** The WPS attributes from every WPS vendor element of one access point (the body may be split over several). */
    fun wps(vendorBodies: List<ByteArray>): WpsInfo? {
        val parts = vendorBodies.filter { it.size >= 4 && it[0] == 0x00.toByte() && it[1] == 0x50.toByte() && it[2] == 0xF2.toByte() && it[3] == 0x04.toByte() }
        if (parts.isEmpty()) return null
        val b = parts.fold(ByteArray(0)) { acc, p -> acc + p.copyOfRange(4, p.size) }
        var state: Int? = null
        var locked = false
        var v2 = false
        var maker: String? = null
        var name: String? = null
        var number: String? = null
        var device: String? = null
        var serial: String? = null
        var methods: Int? = null
        var selMethods: Int? = null
        var i = 0
        fun text(v: ByteArray) = String(v, Charsets.UTF_8).filter { !it.isISOControl() }.trim().takeIf { it.isNotEmpty() && it.any(Char::isLetterOrDigit) }
        while (i + 4 <= b.size) {
            val type = u16be(b, i)
            val len = u16be(b, i + 2)
            if (i + 4 + len > b.size) break
            val v = b.copyOfRange(i + 4, i + 4 + len)
            when (type) {
                0x1044 -> state = v.firstOrNull()?.toInt()?.and(0xFF)
                0x1057 -> locked = v.firstOrNull()?.toInt() == 1
                0x1021 -> maker = text(v)
                0x1023 -> name = text(v)
                0x1024 -> number = text(v)
                0x1011 -> device = text(v)
                0x1042 -> serial = text(v)?.takeIf { s -> s.any { it != '0' && it.isLetterOrDigit() } && s.lowercase() !in setOf("123456789", "1234", "none", "n/a", "serial") }
                0x1008 -> if (len >= 2) methods = u16be(v, 0)
                0x1053 -> if (len >= 2) selMethods = u16be(v, 0)
                // WFA vendor extension: subelement 0 is Version2.
                0x1049 -> if (len >= 6 && v[0] == 0x00.toByte() && v[1] == 0x37.toByte() && v[2] == 0x2A.toByte() && v[3] == 0x00.toByte()) v2 = true
            }
            i += 4 + len
        }
        return WpsInfo(v2, state, locked, maker, name, number, device, serial, methods ?: selMethods)
    }
}
