package com.allnetworktools

import com.allnetworktools.data.AuditReport
import com.allnetworktools.data.CellAnomaly
import com.allnetworktools.data.CellAnomalyKind
import com.allnetworktools.data.CellAudit
import com.allnetworktools.data.CellAuditInput
import com.allnetworktools.data.CellMeasure
import com.allnetworktools.data.CellState
import com.allnetworktools.data.CheckLevel
import com.allnetworktools.data.DnsVerdict
import com.allnetworktools.data.RadioTech
import com.allnetworktools.data.TlsVerdict
import com.allnetworktools.data.net.CarrierCheck
import com.allnetworktools.data.net.CarrierResult
import com.allnetworktools.util.P
import com.allnetworktools.util.S
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The mobile network audit: the connection's protection, the watch, and what the carrier does to traffic. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "fr")
class MobileSecurityTest {
    private fun measure(tech: RadioTech, csg: Int?) = CellMeasure(
        tech = tech, registered = true, band = null, arfcnLabel = null, arfcn = 6300, pci = 10, tac = 100, cellId = 1L, nodeId = null,
        sector = null, mcc = "208", mnc = "01", rsrp = -90, rsrq = -9, sinr = 15, rssi = null, cqi = null, timingAdvance = null,
        bandwidthKhz = null, downlinkMhz = null, csg = csg,
    )

    private fun state(label: String, tech: RadioTech = RadioTech.LTE, roaming: Boolean = false, service: Boolean = true, csg: Int? = null) =
        CellState("Orange F", 1, label, label, label, roaming, true, measure(tech, csg), emptyList(), emptyList(), 3, service)

    private fun input(s: CellState?, watching: Boolean = false, anomalies: List<CellAnomaly> = emptyList(), carrier: CarrierResult? = null, permitted: Boolean = true) =
        CellAuditInput(s, permitted, watching, anomalies, carrier)

    @Test fun theConnectionSaysHowWellThePhoneIsProtected() {
        val g2 = CellAudit.link(input(state("2G", RadioTech.GSM)))
        assertEquals(S(R.string.ca_2g_title), g2.first().title)
        assertEquals(CheckLevel.Bad, g2.first().level)
        assertEquals(S(R.string.ca_2g_fix), g2.first().fix)
        assertTrue(g2.none { it.title == S(R.string.ca_2g_allowed_title) })
        val sa = CellAudit.link(input(state("5G SA", RadioTech.NR)))
        assertEquals(CheckLevel.Good, sa.first { it.title == S(R.string.ca_5gsa_title) }.level)
        // Android does not say whether 2G is blocked: a reminder, not a risk.
        assertEquals(CheckLevel.Info, sa.first { it.title == S(R.string.ca_2g_allowed_title) }.level)
        assertTrue(CellAudit.link(input(state("4G+"))).any { it.title == S(R.string.ca_4g_title, "4G+") && it.level == CheckLevel.Good })
        assertEquals(CheckLevel.Info, CellAudit.link(input(state("3G", RadioTech.WCDMA))).first().level)
        // The watch saw the phone fall to 2G.
        val fell = CellAudit.link(input(state("4G"), anomalies = listOf(CellAnomaly(CellAnomalyKind.Downgrade2G, 0, "LTE", "LTE → 2G"))))
        assertEquals(CheckLevel.Warn, fell.single { it.title == S(R.string.ca_2g_seen_title) }.level)
        assertTrue(fell.none { it.title == S(R.string.ca_2g_allowed_title) })
        val away = CellAudit.link(input(state("4G", roaming = true, csg = 7)))
        assertTrue(away.any { it.title == S(R.string.ca_roaming_title, "Orange F") })
        assertEquals(S(R.string.ca_femto_fix), away.single { it.title == S(R.string.ca_femto_title) }.fix)
        assertEquals(S(R.string.ca_noservice_title), CellAudit.link(input(state("4G", service = false))).single().title)
        // Without the cells (permission refused), nothing is claimed about the connection.
        assertTrue(CellAudit.link(input(null, permitted = false)).isEmpty())
    }

    @Test fun theWatchAndWhatItSaw() {
        assertEquals(CheckLevel.Info, CellAudit.watch(input(null)).single().level)
        val seen = CellAudit.watch(
            input(null, watching = true, anomalies = listOf(CellAnomaly(CellAnomalyKind.LineCut, 0, "LTE", "-95 dBm"), CellAnomaly(CellAnomalyKind.NoNeighbours, 0, "LTE", "LTE"))),
        )
        assertEquals(S(R.string.ca_watch_on_title), seen.first().title)
        val alerts = seen.single { it.level == CheckLevel.Bad }
        assertEquals(P(R.plurals.p_ca_alerts, 1, 1), alerts.title)
        assertTrue(alerts.detail.contains(S(R.string.anomaly_line_cut)))
        assertEquals(CheckLevel.Warn, CellAudit.watch(input(null, true, listOf(CellAnomaly(CellAnomalyKind.Jamming, 0, "LTE", "RSRQ")))).last().level)
    }

    @Test fun whatTheCarrierAddsToRequests() {
        val sent = CarrierCheck.Sent
        // The echo service adds its own trace id: not the carrier's doing.
        val clean = sent + ("X-Amzn-Trace-Id" to "Root=1-abc")
        assertTrue(CarrierCheck.added(sent, clean).isEmpty())
        val added = CarrierCheck.added(sent, clean + ("X-MSISDN" to "33612345678") + ("Via" to "1.1 proxy"))
        assertEquals(listOf("X-MSISDN", "Via"), added.map { it.first })
        // A header sent but received changed was rewritten on the way.
        assertEquals(listOf("User-Agent"), CarrierCheck.added(sent, sent + ("User-Agent" to "Opera Mini")).map { it.first })
        assertTrue(CarrierCheck.isIdentity("X-UIDH", "OTgxNTk2NDk0ADJVquRu5NS5+rSbBANlrp+13QL7CXLGsFHpMi4LsUHw"))
        assertTrue(CarrierCheck.isIdentity("X-Network-Id", "+33612345678"))
        assertFalse(CarrierCheck.isIdentity("Via", "1.1 proxy"))
        assertEquals(listOf("Via: 1.1 wap"), CarrierCheck.proxy(mapOf(null to listOf("HTTP/1.1 200 OK"), "Via" to listOf("1.1 wap"), "Server" to listOf("gunicorn"))))
        assertTrue(CarrierCheck.shared("100.71.3.4"))
        assertTrue(CarrierCheck.shared("192.0.0.4"))
        assertFalse(CarrierCheck.shared("92.184.1.2"))
    }

    @Test fun nosyCarrierChecks() {
        val number = CellAudit.carrier(CarrierResult(true, listOf("X-MSISDN" to "33612345678", "Via" to "1.1 wap"), exitIp = "92.184.1.2", localIp = "10.12.0.3"))
        val leak = number.first()
        assertEquals(CheckLevel.Bad, leak.level)
        assertEquals(S(R.string.ca_number_title), leak.title)
        assertTrue(leak.detail.contains("X-MSISDN: 33612345678"))
        assertFalse(leak.detail.contains("Via"))
        assertEquals(S(R.string.ca_ip_shared_detail, "92.184.1.2"), number.single { it.title == S(R.string.ca_ip_title) }.detail)

        val nosy = CellAudit.carrier(
            CarrierResult(true, listOf("Via" to "1.1 wap"), proxy = listOf("Via: 1.1 wap"), contentChanged = true, dns = DnsVerdict("92.242.1.1", emptyList()), tls = TlsVerdict(null), privateDns = false),
        )
        assertEquals(CheckLevel.Warn, nosy.single { it.title == S(R.string.ca_headers_title) }.level)
        assertEquals(CheckLevel.Warn, nosy.single { it.title == S(R.string.ca_proxy_title) }.level)
        assertEquals(CheckLevel.Warn, nosy.single { it.title == S(R.string.ca_content_title) }.level)
        // Private DNS is off: its own check gives the fix, once.
        assertEquals(null, nosy.single { it.title == S(R.string.wa_dns_nx_title) }.fix)
        assertEquals(S(R.string.ca_dns_fix), CellAudit.carrier(CarrierResult(true, null, dns = DnsVerdict("92.242.1.1", emptyList()))).single().fix)
        assertEquals(CheckLevel.Good, nosy.single { it.title == S(R.string.wa_tls_ok_title) }.level)
        assertEquals(CheckLevel.Warn, nosy.single { it.title == S(R.string.plain_text_dns) }.level)

        val fine = CellAudit.carrier(
            CarrierResult(true, emptyList(), contentChanged = false, dns = DnsVerdict(null, emptyList()), tls = TlsVerdict(null), privateDns = true, privateDnsServer = "dns.google", localIp = "1.2.3.4", exitIp = "1.2.3.4"),
        )
        assertTrue(fine.all { it.level == CheckLevel.Good || it.level == CheckLevel.Info })
        assertEquals(S(R.string.ca_ip_public_detail, "1.2.3.4"), fine.single { it.title == S(R.string.ca_ip_title) }.detail)
        assertEquals(S(R.string.ca_nodata_title), CellAudit.carrier(CarrierResult(false, null)).single().title)
        assertTrue(CellAudit.carrier(null).isEmpty())
    }

    @Test fun scoreAndReport() {
        val groups = CellAudit.groups(input(state("2G", RadioTech.GSM), carrier = CarrierResult(true, listOf("X-MSISDN" to "33612345678"))))
        assertEquals(40, CellAudit.score(groups))
        val report = AuditReport.text(AuditReport.cell(groups, "Orange F · 2G", 0))
        assertTrue(report.contains(S(R.string.ca_number_title)))
        assertTrue(report.contains(S(R.string.ca_group_carrier)))
    }
}
