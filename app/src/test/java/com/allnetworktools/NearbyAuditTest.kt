package com.allnetworktools

import com.allnetworktools.data.CheckLevel
import com.allnetworktools.data.NearbyAudit
import com.allnetworktools.data.NearbyProtection
import com.allnetworktools.data.NearbyTag
import com.allnetworktools.data.RsnInfo
import com.allnetworktools.data.WifiAp
import com.allnetworktools.data.WifiIe
import com.allnetworktools.data.WpsInfo
import com.allnetworktools.data.net.Cve
import com.allnetworktools.data.net.ProductVulns
import com.allnetworktools.data.net.Severity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NearbyAuditTest {
    private fun hex(s: String) = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun tlv(type: Int, v: ByteArray) = byteArrayOf((type shr 8).toByte(), type.toByte(), (v.size shr 8).toByte(), v.size.toByte()) + v

    private fun ap(ssid: String, bssid: String, caps: String, rssi: Int = -60, standard: Int = 6, rsn: RsnInfo? = null, wps: WpsInfo? = null, hidden: Boolean = false) =
        WifiAp(ssid, bssid, rssi, 2437, 20, "", standard, 2437, caps, rsn, wps, hidden)

    @Test fun readsTheRsnElement() {
        // Version 1, group CCMP, 1 pairwise CCMP, 2 AKM (PSK, SAE), capabilities 0x0080 (MFPC).
        val r = WifiIe.rsn(hex("0100 000FAC04 0100 000FAC04 0200 000FAC02 000FAC08 8000"))!!
        assertEquals("CCMP", r.group)
        assertEquals(listOf("CCMP"), r.pairwise)
        assertEquals(listOf("PSK", "SAE"), r.akms)
        assertTrue(r.mfpCapable && !r.mfpRequired)
        assertNull(WifiIe.rsn(hex("0100")))
    }

    @Test fun readsTheWpsElementOverSeveralParts() {
        val body = tlv(0x104A, byteArrayOf(0x10)) + tlv(0x1044, byteArrayOf(2)) + tlv(0x1057, byteArrayOf(1)) +
            tlv(0x1021, "TP-Link".toByteArray()) + tlv(0x1023, "Archer C6".toByteArray()) + tlv(0x1024, "3.2".toByteArray()) +
            tlv(0x1042, "2214A8C00412".toByteArray()) + tlv(0x1011, "Archer_C6".toByteArray()) + tlv(0x1008, byteArrayOf(0x22, 0x88.toByte())) +
            tlv(0x1049, hex("00372A 00 01 20"))
        val head = hex("0050F204")
        // Split over two vendor elements, with an unrelated vendor element (WMM) in between.
        val w = WifiIe.wps(listOf(head + body.copyOfRange(0, 30), hex("0050F202 0101"), head + body.copyOfRange(30, body.size)))!!
        assertEquals(2, w.state)
        assertTrue(w.locked && w.version2)
        assertEquals("TP-Link", w.manufacturer)
        assertEquals("Archer C6 3.2", w.model)
        assertEquals("2214A8C00412", w.serial)
        // 0x2288: virtual push button and virtual display (a PIN).
        assertTrue(w.pin)
        assertNull(WifiIe.wps(listOf(hex("0050F202 0101"))))
    }

    @Test fun protectionFromCapabilities() {
        assertEquals(NearbyProtection.Open, NearbyAudit.protection(ap("Cafe", "a", "[ESS]")))
        assertEquals(NearbyProtection.Wep, NearbyAudit.protection(ap("Old", "a", "[WEP][ESS]")))
        assertEquals(NearbyProtection.Wpa1, NearbyAudit.protection(ap("Old", "a", "[WPA-PSK-TKIP][ESS]")))
        assertEquals(NearbyProtection.Wpa2, NearbyAudit.protection(ap("Box", "a", "[RSN-PSK-CCMP][ESS]")))
        assertEquals(NearbyProtection.Transition, NearbyAudit.protection(ap("Box", "a", "[RSN-PSK+SAE-CCMP][ESS]")))
        assertEquals(NearbyProtection.Wpa3, NearbyAudit.protection(ap("Box", "a", "[RSN-SAE-CCMP][MFPR][ESS]")))
        assertEquals(NearbyProtection.Owe, NearbyAudit.protection(ap("Box", "a", "[RSN-OWE-CCMP][MFPR][ESS]")))
        assertEquals(NearbyProtection.Enterprise, NearbyAudit.protection(ap("Corp", "a", "[RSN-EAP/SHA1-CCMP][ESS]")))
    }

    @Test fun auditsEachNetwork() {
        val wps1 = WpsInfo(false, 2, false, "TP-Link", "TL-WR841N", "v14", null, "21A1B2C3", 0x0088)
        val list = NearbyAudit.networks(
            listOf(
                ap("TP-Link_3A7F", "aa:00:00:00:00:01", "[WPA-PSK-TKIP+CCMP][WPA2-PSK-TKIP+CCMP][WPS][ESS]", standard = 4, wps = wps1),
                ap("TP-Link_3A7F", "aa:00:00:00:00:02", "[RSN-PSK-CCMP][ESS]"),
                ap("ESP_3A1B2C", "bb:00:00:00:00:01", "[ESS]"),
                ap("iPhone de Léa", "cc:00:00:00:00:01", "[RSN-PSK-CCMP][MFPC][ESS]"),
                ap("FreeWifi", "dd:00:00:00:00:01", "[ESS]"),
                ap("", "ee:00:00:00:00:01", "[RSN-SAE-CCMP][MFPR][ESS]", hidden = true),
            ),
            com.allnetworktools.data.net.FirmwareCpe.from("TP-Link", "TL-WR841N")!!.let { p ->
                mapOf(p.key to ProductVulns(p, listOf(Cve("CVE-2023-33538", 8.8, Severity.High, true, "Command injection", null))))
            },
        ).associateBy { it.ssid }
        val tp = list.getValue("TP-Link_3A7F")
        assertEquals(2, tp.aps.size)
        // WPA and WPA2 mixed: WPA2 shown, the old WPA flagged.
        assertEquals(NearbyProtection.Wpa2, tp.protection)
        assertTrue(tp.checks.any { it.level == CheckLevel.Bad && "WPA" in it.title && "WPS" !in it.title })
        assertEquals("WPA/WPA2", NearbyAudit.label(tp))
        assertTrue(tp.tags.containsAll(setOf(NearbyTag.Weak, NearbyTag.Wps, NearbyTag.Default, NearbyTag.NoPmf, NearbyTag.Flaws)))
        // WPS 1.0 with a PIN, the serial number broadcast, and a flaw exploited in the wild.
        assertTrue(tp.checks.any { it.title.contains("1.0") && it.level == CheckLevel.Bad })
        assertTrue(tp.checks.any { it.level == CheckLevel.Warn && "21A1B2C3" in it.detail })
        assertTrue(tp.checks.any { "CVE-2023-33538" in it.detail && it.level == CheckLevel.Bad })
        assertEquals(CheckLevel.Bad, tp.worst)

        val esp = list.getValue("ESP_3A1B2C")
        assertTrue(NearbyTag.Iot in esp.tags && NearbyTag.Open in esp.tags)
        assertTrue(esp.checks.count { it.level == CheckLevel.Bad } >= 2)

        val phone = list.getValue("iPhone de Léa")
        assertTrue(NearbyTag.Phone in phone.tags && NearbyTag.Personal in phone.tags)

        // An open public hotspot is a warning, not a risk of its own: everyone knows it is open.
        val free = list.getValue("FreeWifi")
        assertTrue(NearbyTag.Public in free.tags && NearbyTag.Open in free.tags)
        assertEquals(CheckLevel.Warn, free.worst)

        val hidden = list.getValue(null)
        assertTrue(NearbyTag.Hidden in hidden.tags)
        assertEquals(NearbyProtection.Wpa3, hidden.protection)

        val sum = NearbyAudit.summary(list.values.toList())
        assertEquals(5, sum.total)
        assertEquals(2, sum.count(NearbyTag.Open))
        assertEquals(40, sum.percent(NearbyTag.Open))
    }

    @Test fun namesAndHotspots() {
        assertTrue(NearbyAudit.iotSetup("shelly1-A4CF12"))
        assertTrue(NearbyAudit.iotSetup("Tapo_Plug_1234"))
        assertTrue(NearbyAudit.iotSetup("zhimi-airpurifier-m1_miap8F2A"))
        assertTrue(NearbyAudit.iotSetup("Camera Setup"))
        assertFalse(NearbyAudit.iotSetup("DIRECT-4B-HP OfficeJet"))
        assertFalse(NearbyAudit.iotSetup("Livebox-1A2B"))
        assertTrue(NearbyAudit.phoneHotspot("Galaxy S23 Ultra"))
        assertTrue(NearbyAudit.phoneHotspot("Tom's iPhone"))
        assertTrue(NearbyAudit.phoneHotspot("AndroidAP_4411"))
        assertFalse(NearbyAudit.phoneHotspot("Freebox-7A2C"))
        assertTrue(NearbyAudit.personal("Famille Martin"))
        assertTrue(NearbyAudit.personal("Appart 12"))
        assertTrue(NearbyAudit.personal("Tom's iPhone"))
        assertFalse(NearbyAudit.personal("Livebox-1A2B"))
        assertTrue(NearbyAudit.publicHotspot("_SNCF_WIFI_INOUI"))
        assertTrue(NearbyAudit.publicHotspot("FreeWifi_secure"))
        assertTrue(NearbyAudit.publicHotspot("Hotel Bellevue Guest"))
        assertFalse(NearbyAudit.publicHotspot("Fonzie"))
        assertNotNull(NearbyAudit.networks(emptyList()))
    }
}
