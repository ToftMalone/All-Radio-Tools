package com.allnetworktools

import com.allnetworktools.data.CellMeasure
import com.allnetworktools.data.CellState
import com.allnetworktools.data.CheckLevel
import com.allnetworktools.data.DiagnosticReport
import com.allnetworktools.data.RadioTech
import com.allnetworktools.data.ReportData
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
    private val conn = WifiConnection("Freebox-7A2C", "aa:bb:cc:dd:ee:01", -76, 2437, 72, 65, 4, "WPA2-PSK", "192.168.1.23", 24, "192.168.1.254", listOf("192.168.1.254"), null, null)
    private fun ap(ssid: String, bssid: String, rssi: Int, f: Int) = WifiAp(ssid, bssid, rssi, f, 20, "WPA2", 4, f)
    private val scan = listOf(ap("Freebox-7A2C", "aa:bb:cc:dd:ee:01", -76, 2437)) +
        (1..7).map { ap("Voisin$it", "11:22:33:44:55:0$it", -70 - it, 2437) } + listOf(ap("Livebox-5G", "66:77:88:99:00:11", -60, 5180))
    private val cell = CellState(
        "Orange F", 0, "4G", "LTE", "4G", false, true,
        CellMeasure(RadioTech.LTE, true, "B20", null, 6300, 12, null, 1234567L, null, null, "208", "01", -112, -14, 2, null, null, null, null, null),
        emptyList(), emptyList(), 1, true,
    )
    private val audit = listOf(SecCheck(CheckLevel.Bad, "WPS actif", "Le WPS permet de deviner le code."), SecCheck(CheckLevel.Good, "DNS", "Les réponses sont cohérentes."))
    private fun data(vararg off: String) = ReportData(0, "Pixel 9", "1.18", conn, scan, cell, audit, "Freebox-7A2C",
        includeWifi = "wifi" !in off, includeNeighbours = "around" !in off, includeCell = "cell" !in off, includeAudit = "audit" !in off)

    @Test fun sectionsJudgeEachMeasure() {
        val s = DiagnosticReport.sections(data())
        assertEquals(listOf("Connexion Wi-Fi", "Réseaux alentour (9)", "Réseau mobile", "Audit de sécurité · Freebox-7A2C"), s.map { it.title })
        val wifi = s[0]
        assertEquals(ReportVerdict.Poor, wifi.rows.first { it.label == "Signal" }.verdict)
        // Seven other networks on channel 6: crowded, and said so.
        assertEquals("7", wifi.rows.first { it.label == "Autres réseaux sur ce canal" }.value)
        assertEquals(ReportVerdict.Poor, wifi.rows.first { it.label == "Autres réseaux sur ce canal" }.verdict)
        assertTrue(wifi.notes.any { it.contains("faible") }); assertTrue(wifi.notes.any { it.startsWith("7 autres réseaux") })
        assertTrue(s[1].notes.any { it.contains("Canal le plus chargé : 6 (8 réseaux)") })
        assertTrue(s[1].notes.first().contains("2.4 GHz : 8"))
        assertEquals(ReportVerdict.Poor, s[2].rows.first { it.label == "RSRP" }.verdict)
        assertEquals(ReportVerdict.Fair, s[2].rows.first { it.label == "RSRQ" }.verdict)
        assertEquals("70 / 100", s[3].rows.first().value)
        // Risks first.
        assertEquals("WPS actif", s[3].rows[1].label)
    }

    @Test fun sectionsCanBeLeftOutOrMissing() {
        assertEquals(listOf("Réseau mobile"), DiagnosticReport.sections(data("wifi", "around", "audit")).map { it.title })
        val none = DiagnosticReport.sections(ReportData(0, "x", "1", null, emptyList(), null, null, null))
        assertEquals(3, none.size)
        assertTrue(none.all { it.rows.isEmpty() && it.notes.size == 1 })
    }

    @Test fun verdicts() {
        assertEquals(ReportVerdict.Good, DiagnosticReport.wifiVerdict(-55)); assertEquals(ReportVerdict.Fair, DiagnosticReport.wifiVerdict(-70)); assertEquals(ReportVerdict.Poor, DiagnosticReport.wifiVerdict(-80))
        assertEquals(ReportVerdict.Good, DiagnosticReport.rsrpVerdict(-90)); assertEquals(ReportVerdict.Fair, DiagnosticReport.rsrpVerdict(-100)); assertEquals(ReportVerdict.Poor, DiagnosticReport.rsrpVerdict(-115))
        assertEquals(7, DiagnosticReport.sameChannel(conn, scan))
    }

    /** The pages as drawn (into bitmaps here: Robolectric has no native PDF writer), saved to look at. */
    @Test fun pagesAreDrawn() {
        val pages = ArrayList<android.graphics.Bitmap>()
        var finished = false
        val long = data().copy(scan = scan + (1..30).map { ap("Bureau$it", "22:33:44:55:66:%02x".format(it), -60 - it, 2412) })
        DiagnosticReport.draw(long, { n ->
            assertEquals(pages.size + 1, n)
            val b = android.graphics.Bitmap.createBitmap(DiagnosticReport.PAGE_W, DiagnosticReport.PAGE_H, android.graphics.Bitmap.Config.ARGB_8888)
            b.eraseColor(android.graphics.Color.WHITE)
            pages += b
            android.graphics.Canvas(b)
        }) { finished = true }
        assertTrue(finished)
        assertTrue("${pages.size} pages", pages.size in 1..3)
        val dir = java.io.File("build/screenshots").apply { mkdirs() }
        pages.forEachIndexed { i, b -> java.io.File(dir, "X8_report_pdf_${i + 1}.png").outputStream().use { b.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) } }
    }
}
