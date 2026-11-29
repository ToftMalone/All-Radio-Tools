package com.allnetworktools

import com.allnetworktools.data.CellMeasure
import com.allnetworktools.data.CellState
import com.allnetworktools.data.CheckLevel
import com.allnetworktools.data.DiagnosticReport
import com.allnetworktools.data.RadioTech
import com.allnetworktools.data.ReportData
import com.allnetworktools.data.ReportPart
import com.allnetworktools.data.ReportScope
import com.allnetworktools.data.ReportSection
import com.allnetworktools.data.SimInfo
import com.allnetworktools.data.SpeedResult
import com.allnetworktools.data.net.LanDevice
import com.allnetworktools.data.SecCheck
import com.allnetworktools.data.ReportVerdict
import com.allnetworktools.data.WifiAp
import com.allnetworktools.data.WifiConnection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "fr")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DiagnosticReportTest {
    private val conn = WifiConnection("Freebox-7A2C", "aa:bb:cc:dd:ee:01", -76, 2437, 72, 65, 4, "WPA2-PSK", "192.168.1.23", 24, "192.168.1.254", listOf("192.168.1.254", "1.1.1.1"), null, 1_000L)
    private fun ap(ssid: String, bssid: String, rssi: Int, f: Int, caps: String = "[WPA2-PSK-CCMP][ESS]") = WifiAp(ssid, bssid, rssi, f, 20, "WPA2", 4, f, caps)
    private val scan = listOf(ap("Freebox-7A2C", "aa:bb:cc:dd:ee:01", -76, 2437, "[WPA2-PSK-CCMP+TKIP][WPS][ESS]")) +
        (1..7).map { ap("Voisin$it", "11:22:33:44:55:0$it", -70 - it, 2437) } + listOf(ap("Livebox-5G", "66:77:88:99:00:11", -60, 5180), ap("Freebox-7A2C", "aa:bb:cc:dd:ee:02", -55, 2462))
    private val cell = CellState(
        "Orange F", 0, "4G", "LTE", "4G", false, true,
        CellMeasure(RadioTech.LTE, true, "B20", "EARFCN", 6300, 12, 18001, 1234567L, 4822L, 7, "208", "01", -112, -14, 2, -80, 6, 3, 10_000, 806.0),
        listOf(CellMeasure(RadioTech.LTE, false, "B3", "EARFCN", 1650, 301, null, null, null, null, null, null, -104, -11, null, null, null, null, null, null)),
        listOf(10_000, 20_000), 1, true,
    )
    private val audit = listOf(SecCheck(CheckLevel.Bad, "WPS actif", "Le WPS permet de deviner le code."), SecCheck(CheckLevel.Good, "DNS", "Les réponses sont cohérentes."))
    private val speed = SpeedResult(120e6, 18e6, 14.0, 2.5, 160.0, 40.0, 0.0, "Free SAS (AS12322)", "CDG · Paris", 0)
    private fun wifi(vararg off: ReportPart) = ReportData(
        0, "Pixel 9", "1.18", ReportScope.Wifi, conn, scan, wifiHistory = listOf(-70f, -74f, -78f, -80f, -76f), audit = audit, auditSsid = "Freebox-7A2C",
        lan = listOf(LanDevice("192.168.1.254", isGateway = true, openPorts = setOf(80, 443)), LanDevice("192.168.1.23", isSelf = true)),
        cell = cell, speed = speed, nowElapsedMs = 1_000L + 2 * 3_600_000L + 5 * 60_000L,
        vendor = { if (it.startsWith("aa:bb")) "Freebox SAS" else null }, parts = ReportPart.entries.toSet() - off.toSet(),
    )
    private fun mobile(vararg off: ReportPart) = ReportData(
        0, "Pixel 9", "1.18", ReportScope.Mobile, conn, scan, cell = cell, cellHistory = listOf(-110f, -112f, -114f), audit = audit,
        sims = listOf(SimInfo(0, 1, "Orange F", listOf("Appels"), false, "4G", 1, true)), speed = speed, parts = ReportPart.entries.toSet() - off.toSet(),
    )
    private fun all(s: List<ReportSection>) = s.joinToString("\n") { x -> x.title + "\n" + x.rows.joinToString("\n") { "${it.label}=${it.value}" } + "\n" + x.notes.joinToString("\n") }

    @Test fun wifiReportHasOnlyWifi() {
        val s = DiagnosticReport.sections(wifi())
        assertEquals(
            listOf("Synthèse", "Connexion Wi-Fi", "Stabilité du signal", "Adressage et DNS", "Point d'accès", "Autres points d'accès de ce réseau (1)",
                "Analyse des canaux", "Réseaux alentour (10)", "Débit", "Appareils du réseau (2)", "Audit de sécurité · Freebox-7A2C", "Lexique"),
            s.map { it.title },
        )
        val text = all(s)
        // Nothing of the mobile network, although it was there.
        listOf("RSRP", "Orange", "EARFCN", "PCI", "SIM").forEach { assertTrue("$it leaked", it !in text) }
        val link = s[1]
        assertEquals(ReportVerdict.Poor, link.rows.first { it.label == "Signal" }.verdict)
        assertEquals("AA:BB:CC:DD:EE:01 · Freebox SAS", link.rows.first { it.label == "Point d'accès" }.value)
        assertEquals("2 h 05", link.rows.first { it.label == "Connecté depuis" }.value)
        assertEquals("7", link.rows.first { it.label == "Autres réseaux sur ce canal" }.value)
        assertTrue(s[3].rows.any { it.value == "1.1.1.1 · Cloudflare" }); assertTrue(s[3].rows.any { it.value == "192.168.1.254 · la box" })
        assertEquals("255.255.255.0", s[3].rows.first { it.label == "Masque de sous-réseau" }.value)
        assertEquals(ReportVerdict.Poor, s[4].rows.first { it.label == "WPS" }.verdict)
        assertEquals(ReportVerdict.Poor, s[4].rows.first { it.label == "TKIP" }.verdict)
        // The other access point is 21 dB stronger: the phone is stuck on the far one.
        assertTrue(s[0].notes.any { "21 dB" in it })
        // Advice is said once, in the summary.
        assertTrue(s.drop(1).none { x -> x.notes.any { "21 dB" in it } })
        assertEquals("1", s[6].rows.first { it.label == "Canal le plus calme 2.4 GHz" }.value)
        assertTrue(s[8].rows.any { it.label == "Latence sous charge" && it.value == "+146 ms" && it.verdict == ReportVerdict.Poor })
        // The summary gathers the advice, and scores.
        val sum = s[0]
        // Scored on the key measures only: the 10 networks around do not weigh in.
        assertEquals("Bon : 5 · Moyen : 5 · Faible : 12", sum.rows[1].value)
        assertTrue(sum.notes.any { it.startsWith("Le WPS est activé") }); assertTrue(sum.notes.any { it.contains("SQM") })
        assertTrue(sum.notes.none { it.startsWith("\u2192") })
    }

    @Test fun mobileReportHasOnlyMobile() {
        val s = DiagnosticReport.sections(mobile())
        assertEquals(listOf("Synthèse", "Cartes SIM", "Cellule de service", "Qualité du signal", "Stabilité du signal", "Cellules voisines (1)", "Débit", "Lexique"), s.map { it.title })
        val text = all(s)
        listOf("Freebox", "SSID", "BSSID", "WPS", "Wi-Fi", "2.4 GHz", "dns").forEach { assertTrue("$it leaked", it !in text) }
        val c = s[2]
        assertEquals("18001", c.rows.first { it.label == "TAC" }.value)
        assertEquals("4822 · secteur 7", c.rows.first { it.label == "eNB" }.value)
        assertEquals("2 porteuses · 30 MHz au total", c.rows.first { it.label == "Agrégation de porteuses" }.value)
        assertEquals("3 · environ 234 m de l'antenne", c.rows.first { it.label == "Avance temporelle" }.value)
        assertTrue(c.notes.any { it.startsWith("Bande basse") })
        val q = s[3]
        assertEquals(ReportVerdict.Poor, q.rows.first { it.label == "RSRP" }.verdict)
        assertEquals(ReportVerdict.Fair, q.rows.first { it.label == "RSRQ" }.verdict)
        assertEquals(ReportVerdict.Poor, q.rows.first { it.label == "SINR" }.verdict)
        // The neighbour is 8 dB stronger than the serving cell.
        assertEquals("+8 dB", s[5].rows.first().value)
        assertTrue(s[0].notes.any { "8 dB plus forte" in it })
        assertTrue(s[0].notes.none { "box" in it })
    }

    @Test fun partsCanBeLeftOutOrMissing() {
        assertEquals(listOf("Synthèse", "Débit", "Appareils du réseau (2)"), DiagnosticReport.sections(wifi(ReportPart.Link, ReportPart.Channels, ReportPart.Audit, ReportPart.Glossary)).map { it.title })
        val none = DiagnosticReport.sections(ReportData(0, "x", "1", ReportScope.Wifi, parts = setOf(ReportPart.Link, ReportPart.Audit, ReportPart.Speed)))
        assertEquals(listOf("Synthèse", "Connexion Wi-Fi", "Débit", "Réseau local", "Audit de sécurité"), none.map { it.title })
        assertTrue(none.drop(1).all { it.rows.isEmpty() && it.notes.size == 1 })
        val noCell = DiagnosticReport.sections(ReportData(0, "x", "1", ReportScope.Mobile, parts = setOf(ReportPart.Cell)))
        assertEquals(listOf("Synthèse", "Réseau mobile"), noCell.map { it.title })
    }

    @Test fun verdicts() {
        assertEquals(ReportVerdict.Good, DiagnosticReport.wifiVerdict(-55)); assertEquals(ReportVerdict.Fair, DiagnosticReport.wifiVerdict(-70)); assertEquals(ReportVerdict.Poor, DiagnosticReport.wifiVerdict(-80))
        assertEquals(ReportVerdict.Good, DiagnosticReport.rsrpVerdict(-90)); assertEquals(ReportVerdict.Fair, DiagnosticReport.rsrpVerdict(-100)); assertEquals(ReportVerdict.Poor, DiagnosticReport.rsrpVerdict(-115))
        assertEquals(7, DiagnosticReport.sameChannel(conn, scan))
        assertEquals(6, DiagnosticReport.best24(listOf(ap("a", "1", -50, 2412), ap("b", "2", -50, 2462))))
        val st = DiagnosticReport.stats(listOf(-60f, -70f))!!
        assertEquals(-65f, st.mean, 0.01f); assertEquals(5f, st.sd, 0.01f)
    }

    /** The pages as drawn (into bitmaps here: Robolectric has no native PDF writer), saved to look at. */
    @Test fun pagesAreDrawn() {
        drawPages("wifi", wifi().copy(scan = scan + (1..30).map { ap("Bureau$it", "22:33:44:55:66:%02x".format(it), -60 - it, 2412) }), 2..6)
        drawPages("mobile", mobile(), 1..3)
    }

    private fun drawPages(name: String, d: ReportData, expected: IntRange) {
        val pages = ArrayList<android.graphics.Bitmap>()
        var finished = false
        DiagnosticReport.draw(d, { n ->
            assertEquals(pages.size + 1, n)
            val b = android.graphics.Bitmap.createBitmap(DiagnosticReport.PAGE_W, DiagnosticReport.PAGE_H, android.graphics.Bitmap.Config.ARGB_8888)
            b.eraseColor(android.graphics.Color.WHITE)
            pages += b
            android.graphics.Canvas(b)
        }) { finished = true }
        assertTrue(finished)
        assertTrue("${pages.size} pages", pages.size in expected)
        val dir = java.io.File("build/screenshots").apply { mkdirs() }
        pages.forEachIndexed { i, b -> java.io.File(dir, "X8_report_${name}_pdf_${i + 1}.png").outputStream().use { b.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) } }
    }
}
