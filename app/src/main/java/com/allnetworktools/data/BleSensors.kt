package com.allnetworktools.data

/** What a BLE sensor tells in its advertisements, without connecting. Null fields: not sent by this sensor. */
data class SensorReading(
    /** Brand and model, or the format name when the model is not told ("BTHome"). */
    val model: String,
    val tempC: Double? = null,
    val humidity: Double? = null,
    val pressureHpa: Double? = null,
    val batteryPct: Int? = null,
    val batteryMv: Int? = null,
    /** Other measures, already in words ("CO₂" to "612 ppm"). */
    val extra: List<Pair<String, String>> = emptyList(),
    /** The sensor encrypts its readings (a key is needed to read them). */
    val encrypted: Boolean = false,
)

/**
 * The thermometers, hygrometers and weather sensors that broadcast their readings: the formats in wide use, read from
 * the advertising data alone (as Theengs, ESPHome and Home Assistant's BLE integrations do). Layouts from each
 * format's public description: pvvx / ATC1441 custom firmware (service 0x181A), BTHome v2 (0xFCD2), Xiaomi MiBeacon
 * (0xFE95, when not encrypted), RuuviTag RAWv2 / RAWv1 (company 0x0499), Govee H5075 family (company 0xEC88),
 * SwitchBot meters (0xFD3D / 0x0D00), Qingping (0xFDCD) and Inkbird IBS-TH (no company id).
 */
object BleSensors {
    /** [deviceName]: the name the scan gave (often from the scan response), when the advertising data has none. */
    fun parse(ads: List<AdStructure>, deviceName: String? = null): SensorReading? {
        val name = Ad.name(ads) ?: deviceName
        val sd = Ad.serviceData(ads)
        val mfr = Ad.manufacturer(ads)
        sd[0x181A]?.let { d -> pvvxOrAtc(d)?.let { return it } }
        sd[0xFCD2]?.let { d -> btHome(d)?.let { return it } }
        sd[0xFE95]?.let { d -> miBeacon(d)?.let { return it } }
        mfr[0x0499]?.let { d -> ruuvi(d)?.let { return it } }
        mfr[0xEC88]?.let { d -> govee(d, name)?.let { return it } }
        (sd[0xFD3D] ?: sd[0x0D00])?.let { d -> switchBot(d)?.let { return it } }
        sd[0xFDCD]?.let { d -> qingping(d)?.let { return it } }
        inkbird(ads, name)?.let { return it }
        return null
    }

    private fun s16le(d: ByteArray, i: Int) = d.u16le(i).toShort().toInt()
    private fun s16be(d: ByteArray, i: Int) = d.u16be(i).toShort().toInt()

    /** pvvx custom (15 bytes, little-endian) or ATC1441 (13 bytes, big-endian) firmware on Xiaomi LYWSD03MMC and kin. */
    private fun pvvxOrAtc(d: ByteArray): SensorReading? = when (d.size) {
        15, 16 -> SensorReading(
            "Xiaomi (pvvx)", tempC = s16le(d, 6) / 100.0, humidity = d.u16le(8) / 100.0,
            batteryMv = d.u16le(10), batteryPct = d.u8(12),
        )
        13 -> SensorReading(
            "Xiaomi (ATC)", tempC = s16be(d, 6) / 10.0, humidity = d.u8(8).toDouble(),
            batteryPct = d.u8(9), batteryMv = d.u16be(10),
        )
        else -> null
    }

    /** BTHome v2: a device byte, then objects (id, value) in increasing id order. */
    private fun btHome(d: ByteArray): SensorReading? {
        if (d.isEmpty()) return null
        val info = d.u8(0)
        if ((info shr 5) != 2) return null
        if (info and 0x01 != 0) return SensorReading("BTHome", encrypted = true)
        var t: Double? = null; var h: Double? = null; var p: Double? = null; var b: Int? = null; var mv: Int? = null
        val extra = ArrayList<Pair<String, String>>()
        var i = 1
        while (i < d.size) {
            val id = d.u8(i)
            val len = BTHOME_SIZES[id] ?: break
            if (i + 1 + len > d.size) break
            val v = i + 1
            fun u(n: Int): Long { var x = 0L; for (k in 0 until n) x = x or (d.u8(v + k).toLong() shl (8 * k)); return x }
            fun s(n: Int): Long { val x = u(n); val bits = 8 * n; return if (x and (1L shl (bits - 1)) != 0L) x - (1L shl bits) else x }
            when (id) {
                0x01 -> b = u(1).toInt()
                0x02 -> t = s(2) / 100.0
                0x03 -> h = u(2) / 100.0
                0x04 -> p = u(3) / 100.0
                0x05 -> extra += "lux" to "%.0f lx".format(java.util.Locale.US, u(3) / 100.0)
                0x08 -> extra += "dew" to "%.1f °C".format(java.util.Locale.US, s(2) / 100.0)
                0x0C -> mv = u(2).toInt()
                0x0D -> extra += "PM2.5" to "${u(2)} µg/m³"
                0x0E -> extra += "PM10" to "${u(2)} µg/m³"
                0x12 -> extra += "CO₂" to "${u(2)} ppm"
                0x13 -> extra += "TVOC" to "${u(2)} µg/m³"
                0x14 -> extra += "moisture" to "%.0f %%".format(java.util.Locale.US, u(2) / 100.0)
                0x2E -> h = u(1).toDouble()
                0x2F -> extra += "moisture" to "${u(1)} %"
                0x45 -> t = s(2) / 10.0
                0x46 -> extra += "UV" to "%.1f".format(java.util.Locale.US, u(1) / 10.0)
                0x57 -> t = s(1).toDouble()
            }
            i += 1 + len
        }
        if (t == null && h == null && p == null && b == null && extra.isEmpty()) return null
        return SensorReading("BTHome", tempC = t, humidity = h, pressureHpa = p, batteryPct = b, batteryMv = mv, extra = extra)
    }

    /** Fixed sizes of the BTHome v2 objects read or stepped over (an unknown id ends the reading). */
    private val BTHOME_SIZES: Map<Int, Int> = buildMap {
        put(0x00, 1); put(0x01, 1); put(0x02, 2); put(0x03, 2); put(0x04, 3); put(0x05, 3); put(0x06, 2); put(0x07, 2)
        put(0x08, 2); put(0x09, 1); put(0x0A, 3); put(0x0B, 3); put(0x0C, 2); put(0x0D, 2); put(0x0E, 2); put(0x0F, 1)
        put(0x10, 1); put(0x11, 1); put(0x12, 2); put(0x13, 2); put(0x14, 2)
        for (k in 0x15..0x2D) put(k, 1)
        put(0x2E, 1); put(0x2F, 1); put(0x3A, 1); put(0x3C, 2); put(0x3D, 2); put(0x3E, 4); put(0x3F, 2)
        put(0x40, 2); put(0x41, 2); put(0x42, 3); put(0x43, 2); put(0x44, 2); put(0x45, 2); put(0x46, 1); put(0x47, 2)
        put(0x48, 2); put(0x49, 2); put(0x4A, 2); put(0x4B, 3); put(0x4C, 4); put(0x4D, 4); put(0x4E, 4); put(0x4F, 4)
        put(0x50, 4); put(0x51, 2); put(0x52, 2); put(0x55, 4); put(0x56, 2); put(0x57, 1); put(0x58, 1); put(0x59, 1)
        put(0x5A, 2); put(0x5B, 4); put(0x5C, 4); put(0x5D, 2); put(0x5E, 2); put(0x5F, 2); put(0x60, 1)
        put(0xF0, 2); put(0xF1, 4); put(0xF2, 3)
    }

    /** Xiaomi MiBeacon: frame control, product id, counter, [MAC], [capability], one object (type, length, value). */
    private fun miBeacon(d: ByteArray): SensorReading? {
        if (d.size < 5) return null
        val fc = d.u16le(0)
        val product = d.u16le(2)
        val model = MI_PRODUCTS[product] ?: "Xiaomi 0x%04X".format(product)
        if (fc and 0x08 != 0) return SensorReading(model, encrypted = true)
        if (fc and 0x40 == 0) return null
        var i = 5
        if (fc and 0x10 != 0) i += 6
        if (fc and 0x20 != 0) i += 1
        if (i + 3 > d.size) return null
        val type = d.u16le(i)
        val len = d.u8(i + 2)
        val v = i + 3
        if (v + len > d.size) return null
        return when (type) {
            0x1004 -> SensorReading(model, tempC = s16le(d, v) / 10.0)
            0x1006 -> SensorReading(model, humidity = d.u16le(v) / 10.0)
            0x100A -> SensorReading(model, batteryPct = d.u8(v))
            0x100D -> if (len >= 4) SensorReading(model, tempC = s16le(d, v) / 10.0, humidity = d.u16le(v + 2) / 10.0) else null
            else -> null
        }
    }

    private val MI_PRODUCTS = mapOf(
        0x01AA to "Xiaomi LYWSDCGQ", 0x045B to "Xiaomi LYWSD02", 0x055B to "Xiaomi LYWSD03MMC", 0x0347 to "Qingping CGG1",
        0x0576 to "Qingping CGD1", 0x03BC to "Xiaomi Mi Flora", 0x098B to "Xiaomi MHO-C401", 0x06D3 to "Xiaomi MHO-C303",
    )

    /** RuuviTag: RAWv2 (format 5, 24 bytes) or RAWv1 (format 3). */
    private fun ruuvi(d: ByteArray): SensorReading? {
        if (d.isEmpty()) return null
        return when (d.u8(0)) {
            0x05 -> if (d.size < 24) null else {
                val t = s16be(d, 1); val h = d.u16be(3); val p = d.u16be(5); val power = d.u16be(13)
                SensorReading(
                    "RuuviTag",
                    tempC = if (t == -32768) null else t * 0.005,
                    humidity = if (h == 0xFFFF) null else h * 0.0025,
                    pressureHpa = if (p == 0xFFFF) null else (p + 50_000) / 100.0,
                    batteryMv = if (power shr 5 == 0x7FF) null else (power shr 5) + 1600,
                    extra = listOf("acc" to "%.2f / %.2f / %.2f g".format(java.util.Locale.getDefault(), s16be(d, 7) / 1000.0, s16be(d, 9) / 1000.0, s16be(d, 11) / 1000.0)),
                )
            }
            0x03 -> if (d.size < 14) null else {
                val ti = d.u8(2); val sign = if (ti and 0x80 != 0) -1 else 1
                SensorReading(
                    "RuuviTag", humidity = d.u8(1) / 2.0, tempC = sign * ((ti and 0x7F) + d.u8(3) / 100.0),
                    pressureHpa = (d.u16be(4) + 50_000) / 100.0, batteryMv = d.u16be(12),
                )
            }
            else -> null
        }
    }

    /** Govee H5075 family: a 24-bit value (temperature × 10000 + humidity × 10, top bit for below zero), then the battery. */
    private fun govee(d: ByteArray, name: String?): SensorReading? {
        if (d.size < 5) return null
        val raw = (d.u8(1) shl 16) or (d.u8(2) shl 8) or d.u8(3)
        val neg = raw and 0x800000 != 0
        val v = raw and 0x7FFFFF
        val model = name?.takeIf { it.startsWith("GVH") || it.startsWith("Govee") }?.let { "Govee " + it.removePrefix("GVH").take(4).let { m -> "H$m" } } ?: "Govee"
        return SensorReading(model, tempC = (if (neg) -1 else 1) * (v / 1000) / 10.0, humidity = (v % 1000) / 10.0, batteryPct = d.u8(4).coerceAtMost(100))
    }

    /** SwitchBot Meter, Meter Plus and Outdoor: device type, then battery, temperature (tenths apart) and humidity. */
    private fun switchBot(d: ByteArray): SensorReading? {
        if (d.size < 6) return null
        val model = when (d.u8(0) and 0x7F) { 0x54 -> "SwitchBot Meter"; 0x69 -> "SwitchBot Meter Plus"; 0x77 -> "SwitchBot Outdoor"; else -> return null }
        val t = (d.u8(4) and 0x7F) + (d.u8(3) and 0x0F) / 10.0
        return SensorReading(model, tempC = if (d.u8(4) and 0x80 != 0) t else -t, humidity = (d.u8(5) and 0x7F).toDouble(), batteryPct = d.u8(2) and 0x7F)
    }

    /** Qingping: flags, product, MAC, then (id, length, value) records. */
    private fun qingping(d: ByteArray): SensorReading? {
        if (d.size < 8) return null
        var t: Double? = null; var h: Double? = null; var p: Double? = null; var b: Int? = null
        var i = 8
        while (i + 2 <= d.size) {
            val id = d.u8(i); val len = d.u8(i + 1); val v = i + 2
            if (v + len > d.size) break
            when (id) {
                0x01 -> if (len >= 4) { t = s16le(d, v) / 10.0; h = d.u16le(v + 2) / 10.0 }
                0x02 -> if (len >= 1) b = d.u8(v)
                0x07 -> if (len >= 2) p = d.u16le(v).toDouble() // tenths of kPa, so hPa
            }
            i = v + len
        }
        if (t == null && h == null && b == null) return null
        return SensorReading("Qingping", tempC = t, humidity = h, pressureHpa = p, batteryPct = b)
    }

    /** Inkbird IBS-TH1 / TH2: named "sps" or "tps", the temperature where a company id would be. */
    private fun inkbird(ads: List<AdStructure>, name: String?): SensorReading? {
        if (name == null) return null
        if (name != "sps" && name != "tps") return null
        val m = ads.firstOrNull { it.type == Ad.MANUFACTURER && it.data.size >= 9 }?.data ?: return null
        return SensorReading(
            if (name == "tps") "Inkbird IBS-TH2" else "Inkbird IBS-TH1",
            tempC = s16le(m, 0) / 100.0, humidity = (m.u16le(2) / 100.0).takeIf { name == "sps" }, batteryPct = m.u8(7),
        )
    }
}
