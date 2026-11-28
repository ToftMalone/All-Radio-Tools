package com.allnetworktools

import com.allnetworktools.data.Ad
import com.allnetworktools.data.Auracast
import com.allnetworktools.data.BleSensors
import com.allnetworktools.data.SkimmerReason
import com.allnetworktools.data.SkimmerRisk
import com.allnetworktools.data.Skimmers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BtRadioExtrasTest {
    private fun ads(hex: String) = Ad.parseHex(hex)
    private fun near(expected: Double, actual: Double?, eps: Double = 0.01) = assertEquals(expected, actual!!, eps)

    // ---- Sensors: one frame per format, as the devices send them (length, type, data) ----

    @Test fun ruuviRawV2OfficialVector() {
        // The format 5 test vector of Ruuvi's documentation: 24.3 °C, 53.49 %, 100044 Pa, battery 2977 mV.
        val r = BleSensors.parse(ads("1BFF9904" + "0512FC5394C37C0004FFFC040CAC364200CDCBB8334C884F"))!!
        assertEquals("RuuviTag", r.model)
        near(24.3, r.tempC); near(53.49, r.humidity); near(1000.44, r.pressureHpa)
        assertEquals(2977, r.batteryMv)
    }

    @Test fun pvvxAndAtcFirmware() {
        // pvvx custom: MAC (little-endian), 21.50 °C, 48.20 %, 2950 mV, 85 %, counter, flags.
        val p = BleSensors.parse(ads("1216" + "1A18" + "112233C138A4" + "6608" + "D412" + "860B" + "55" + "07" + "04"))!!
        assertEquals("Xiaomi (pvvx)", p.model)
        near(21.5, p.tempC); near(48.2, p.humidity); assertEquals(2950, p.batteryMv); assertEquals(85, p.batteryPct)
        // ATC1441: MAC (big-endian), 23.5 °C, 58 %, 92 %, 2971 mV, counter.
        val a = BleSensors.parse(ads("1016" + "1A18" + "A4C138332211" + "00EB" + "3A" + "5C" + "0B9B" + "87"))!!
        assertEquals("Xiaomi (ATC)", a.model)
        near(23.5, a.tempC); near(58.0, a.humidity); assertEquals(92, a.batteryPct); assertEquals(2971, a.batteryMv)
        // Below zero.
        val cold = BleSensors.parse(ads("1016" + "1A18" + "A4C138332211" + "FFCE" + "3A" + "5C" + "0B9B" + "87"))!!
        near(-5.0, cold.tempC)
    }

    @Test fun btHomeExampleAndEncrypted() {
        // BTHome v2 example: temperature 25.06 °C, humidity 50.55 %, then battery 93 %.
        val r = BleSensors.parse(ads("0C16" + "D2FC" + "40" + "015D" + "02CA09" + "03BF13"))!!
        assertEquals("BTHome", r.model)
        assertEquals(93, r.batteryPct); near(25.06, r.tempC); near(50.55, r.humidity)
        val enc = BleSensors.parse(ads("0816" + "D2FC" + "41" + "AABBCCDD"))!!
        assertTrue(enc.encrypted)
        // Version 1 (bits 5-7 = 1) is not BTHome v2.
        assertNull(BleSensors.parse(ads("0716" + "D2FC" + "20" + "02CA09")))
    }

    @Test fun xiaomiMiBeacon() {
        // LYWSDCGQ (0x01AA), MAC included, object 0x100D: 22.0 °C and 50.1 %.
        val r = BleSensors.parse(ads("1516" + "95FE" + "5020" + "AA01" + "0B" + "112233445566" + "0D10" + "04" + "DC00" + "F501"))!!
        assertEquals("Xiaomi LYWSDCGQ", r.model)
        near(22.0, r.tempC); near(50.1, r.humidity)
        // Encrypted (bit 3): said, not decoded.
        val enc = BleSensors.parse(ads("0D16" + "95FE" + "5858" + "5B05" + "0B" + "AABBCCDDEE"))!!
        assertTrue(enc.encrypted); assertEquals("Xiaomi LYWSD03MMC", enc.model)
    }

    @Test fun goveeSwitchBotQingpingInkbird() {
        // Govee H5075: 0x03365F = 210527 -> 21.0 °C, 52.7 %, battery 100.
        val g = BleSensors.parse(ads("0809" + "47564835303735" + "08FF" + "88EC" + "0003365F64"))!!
        // The name from the scan response, not in the advertising data.
        assertEquals("Govee H5075", BleSensors.parse(ads("08FF" + "88EC" + "0003365F64"), "GVH5075_4F02")!!.model)
        near(21.0, g.tempC); near(52.7, g.humidity); assertEquals(100, g.batteryPct)
        assertEquals("Govee H5075", g.model)
        // Below zero: top bit set, 0x00BB80 = 48000 -> 4.8 °C, so -4.8 °C.
        val gc = BleSensors.parse(ads("08FF" + "88EC" + "0080BB8050"))!!
        near(-4.8, gc.tempC)
        // SwitchBot Meter: battery 100, 22.5 °C, 45 %.
        val s = BleSensors.parse(ads("0916" + "3DFD" + "540064" + "05" + "96" + "2D"))!!
        assertEquals("SwitchBot Meter", s.model); near(22.5, s.tempC); near(45.0, s.humidity); assertEquals(100, s.batteryPct)
        // Qingping: flags, product, MAC, then temperature/humidity and battery records.
        val q = BleSensors.parse(ads("1416" + "CDFD" + "8807" + "112233445566" + "0104" + "F700" + "C101" + "0201" + "5A"))!!
        near(24.7, q.tempC); near(44.9, q.humidity); assertEquals(90, q.batteryPct)
        // Inkbird IBS-TH1 ("sps"): 23.45 °C, 56.78 %, battery 77.
        val k = BleSensors.parse(ads("0409" + "737073" + "0AFF" + "2909" + "2E16" + "00" + "1234" + "4D" + "00"))!!
        assertEquals("Inkbird IBS-TH1", k.model); near(23.45, k.tempC); near(56.78, k.humidity); assertEquals(77, k.batteryPct)
    }

    @Test fun notASensor() {
        // An iBeacon, a phone name, garbage: nothing.
        assertNull(BleSensors.parse(ads("1AFF4C000215" + "00".repeat(21))))
        assertNull(BleSensors.parse(ads("0809" + "50686F6E65")))
        assertNull(BleSensors.parse(ads("0316" + "1A18")))
    }

    // ---- Skimmers ----

    @Test fun skimmerVerdicts() {
        // HC-05 with an HC address block and no class: high.
        val hc = Skimmers.assess("HC-05", "98:D3:31:F5:2A:10", 0x1F00, ble = false)!!
        assertEquals(SkimmerRisk.High, hc.risk)
        assertTrue(SkimmerReason.ModuleName in hc.reasons && SkimmerReason.ModuleMaker in hc.reasons)
        // RN-42 name alone, with an uncategorised class: high; with a real class (a phone): medium.
        assertEquals(SkimmerRisk.High, Skimmers.assess("RNBT-4F2A", "11:22:33:44:55:66", 0, ble = false)!!.risk)
        assertEquals(SkimmerRisk.Medium, Skimmers.assess("HC-06", "11:22:33:44:55:66", 0x5A020C, ble = false)!!.risk)
        // Only the maker's block, no name: medium without class, low with a class.
        assertEquals(SkimmerRisk.Medium, Skimmers.assess(null, "98:D3:32:00:11:22", null, ble = false)!!.risk)
        // BLE module (HM-10).
        assertEquals(SkimmerRisk.Medium, Skimmers.assess("HMSoft", "AA:BB:CC:DD:EE:FF", null, ble = true)!!.risk)
        // A phone, headphones: nothing.
        assertNull(Skimmers.assess("Pixel 9", "11:22:33:44:55:66", 0x5A020C, ble = false))
        assertNull(Skimmers.assess("JBL Flip 6", "11:22:33:44:55:66", 0x240414, ble = false))
        assertNull(Skimmers.assess("HC-05", "11:22:33:44:55:66", null, ble = true))
    }

    // ---- Auracast ----

    @Test fun auracastBroadcast() {
        // Broadcast_ID 0x123456, name "Gate 12", Public Broadcast Announcement: encrypted + high quality, program "Boarding", language "fra".
        val name = "Gate 12".toByteArray().joinToString("") { "%02X".format(it) }
        val program = "Boarding".toByteArray().joinToString("") { "%02X".format(it) }
        val meta = "09" + "03" + program + "04" + "04" + "667261"
        val pba = "%02X".format(1 + 2 + 1 + 1 + meta.length / 2) + "16" + "5618" + "05" + "%02X".format(meta.length / 2) + meta
        val hex = "0616" + "5218" + "563412" + "%02X".format(1 + name.length / 2) + "30" + name + pba
        val b = Auracast.parse(ads(hex))!!
        assertEquals("123456", b.idHex)
        assertEquals("Gate 12", b.name)
        assertTrue(b.encrypted); assertTrue(b.highQuality); assertFalse(b.standardQuality)
        assertEquals("Boarding", b.program); assertEquals("fra", b.language); assertTrue(b.auracast)
        // A plain LE Audio broadcast (no public announcement), and something else.
        val raw = Auracast.parse(ads("0616" + "5218" + "010000"))!!
        assertFalse(raw.auracast); assertNull(raw.name)
        assertNull(Auracast.parse(ads("0316" + "0D18")))
    }
}
