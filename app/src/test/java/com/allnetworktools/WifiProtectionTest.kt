package com.allnetworktools

import android.net.wifi.WifiInfo
import com.allnetworktools.data.CheckLevel
import com.allnetworktools.data.EvilTwin
import com.allnetworktools.data.NearbyProtection
import com.allnetworktools.data.NetworkAudit
import com.allnetworktools.data.SsidReport
import com.allnetworktools.data.TwinRisk
import com.allnetworktools.data.WifiAp
import com.allnetworktools.data.WifiAudit
import com.allnetworktools.data.WifiAuditInput
import com.allnetworktools.data.WifiConnection
import com.allnetworktools.data.protectionOfType
import com.allnetworktools.data.shortSecurity
import com.allnetworktools.util.S
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The Wi-Fi security rules, run in several languages: none of them may depend on a translated label. */
abstract class WifiProtectionRules(private val openLabel: String) {
    private val open = "[ESS]"
    private val owe = "[RSN-OWE-CCMP][MFPR][ESS]"
    private val wpa2 = "[WPA2-PSK-CCMP][RSN-PSK-CCMP][ESS]"
    private val mixed = "[RSN-PSK+SAE-CCMP][MFPC][ESS]"
    private val wpa3 = "[RSN-SAE-CCMP][MFPR][ESS]"

    private fun ap(n: Int, freq: Int, caps: String, label: String = "") =
        WifiAp("Box", "a4:3e:51:00:00:0$n", -60, freq, 80, label, 6, freq, caps)

    private fun conn(p: NearbyProtection?, label: String?) =
        WifiConnection("Box", "a4:3e:51:00:00:01", -50, 5180, null, null, 6, label, null, null, null, emptyList(), null, null, p)

    private fun SsidReport.titles() = findings.map { it.title }

    @Test fun theTestRunsInItsLanguage() = assertEquals(openLabel, S(R.string.open))

    @Test fun readsTheProtectionOfAnAccessPoint() {
        assertEquals(NearbyProtection.Open, ap(1, 5180, open, S(R.string.open)).protection)
        assertEquals(NearbyProtection.Owe, ap(1, 5180, owe, "OWE").protection)
        assertEquals(NearbyProtection.Wpa3, ap(1, 5180, wpa3, "WPA3").protection)
        assertNull(ap(1, 5180, "[WAPI-WAPI-CERT-SMS4][ESS]", "WAPI").protection)
    }

    @Test fun readsTheProtectionOfTheConnection() {
        assertEquals(NearbyProtection.Open, protectionOfType(WifiInfo.SECURITY_TYPE_OPEN))
        assertEquals(NearbyProtection.Owe, protectionOfType(WifiInfo.SECURITY_TYPE_OWE))
        assertEquals(NearbyProtection.Wpa2, protectionOfType(WifiInfo.SECURITY_TYPE_PSK))
        assertEquals(NearbyProtection.Wpa3, protectionOfType(WifiInfo.SECURITY_TYPE_SAE))
        assertEquals(NearbyProtection.Enterprise192, protectionOfType(WifiInfo.SECURITY_TYPE_EAP_WPA3_ENTERPRISE_192_BIT))
        assertNull(protectionOfType(WifiInfo.SECURITY_TYPE_UNKNOWN))
    }

    @Test fun anOpenConnectionIsARisk() {
        val c = conn(NearbyProtection.Open, S(R.string.open))
        val check = NetworkAudit.encryption(c, null).first()
        assertEquals(CheckLevel.Bad, check.level)
        assertEquals(S(R.string.open_network), check.title)
        assertEquals(openLabel, shortSecurity(c))
        val audit = WifiAudit.encryption(WifiAuditInput(c, listOf(ap(1, 5180, open)), null, null, null, null, null, null))
        assertNotNull(audit.first { it.title == S(R.string.open_network) }.fix)
    }

    @Test fun enhancedOpenIsNotOpen() {
        val check = NetworkAudit.encryption(conn(NearbyProtection.Owe, "Enhanced Open (OWE)"), null).first()
        assertEquals(CheckLevel.Warn, check.level)
        assertEquals("Enhanced Open (OWE)", check.title)
        // An Enhanced Open network next to its open version: no password is missing.
        val r = EvilTwin.analyze(listOf(ap(1, 5180, owe), ap(2, 5180, open))).single()
        assertFalse(S(R.string.same_name_no_password) in r.titles())
    }

    @Test fun anUnknownSecurityIsSaidInTheUsersLanguage() {
        assertEquals(S(R.string.wifi_security_unknown), NetworkAudit.encryption(conn(null, null), null).first().title)
        assertEquals(S(R.string.security, "WAPI"), NetworkAudit.encryption(conn(null, "WAPI"), null).first().title)
    }

    @Test fun anOpenCopyIsHighRisk() {
        val r = EvilTwin.analyze(listOf(ap(1, 5180, wpa2, "WPA2"), ap(2, 5180, open, S(R.string.open)))).single()
        assertEquals(TwinRisk.High, r.risk)
        assertTrue(S(R.string.same_name_no_password) in r.titles())
        assertEquals(setOf("a4:3e:51:00:00:02"), r.flagged)
    }

    @Test fun aThreeBandBoxIsNotADowngrade() {
        listOf(wpa2, mixed).forEach { low ->
            val r = EvilTwin.analyze(listOf(ap(1, 2437, low), ap(2, 5180, low), ap(3, 5975, wpa3))).single()
            assertEquals(low, TwinRisk.None, r.risk)
        }
    }

    @Test fun aWeakCopyOnTheOtherOldBandIsSeen() {
        val r = EvilTwin.analyze(listOf(ap(1, 5180, wpa3), ap(2, 2437, wpa2))).single()
        assertEquals(TwinRisk.Medium, r.risk)
        assertEquals(setOf("a4:3e:51:00:00:02"), r.flagged)
    }

    @Test fun aDowngradeOnTheSameBandIsStillSeen() {
        listOf(2437, 5180).forEach { freq ->
            val r = EvilTwin.analyze(listOf(ap(1, freq, wpa3), ap(2, freq, wpa2), ap(3, 5975, wpa3))).single()
            assertEquals(TwinRisk.Medium, r.risk)
            assertEquals(listOf(S(R.string.security_downgraded)), r.titles())
            assertEquals(setOf("a4:3e:51:00:00:02"), r.flagged)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en")
class WifiProtectionEnglishTest : WifiProtectionRules("Open")

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "fr")
class WifiProtectionFrenchTest : WifiProtectionRules("Ouvert")
