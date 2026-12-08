package com.allnetworktools

import com.allnetworktools.data.BtCoexistenceAdvisor
import com.allnetworktools.data.ChannelMove
import com.allnetworktools.data.WeakSecurity
import com.allnetworktools.data.WifiAdvisor
import com.allnetworktools.data.WifiAp
import com.allnetworktools.data.WifiTip
import com.allnetworktools.data.net.MtuProbe
import com.allnetworktools.data.net.Net
import com.allnetworktools.data.net.PathAdvisor
import com.allnetworktools.data.net.PathTip
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkTipsTest {
    private val wpa2Pmf = "[RSN-PSK-CCMP][MFPC][ESS]"

    private fun ap24(ssid: String, bssid: String, rssi: Int, ch: Int, width: Int = 20, caps: String = wpa2Pmf, centre: Int = 2407 + 5 * ch) =
        WifiAp(ssid, bssid, rssi, 2407 + 5 * ch, width, "WPA2", 4, centre, caps)

    private fun ap5(ssid: String, bssid: String, rssi: Int, ch: Int, caps: String = wpa2Pmf) =
        WifiAp(ssid, bssid, rssi, 5000 + 5 * ch, 80, "WPA2", 6, 5000 + 5 * ch, caps)

    private fun tips(aps: List<WifiAp>, bssid: String, rssi: Int = -55, move: ChannelMove? = null, now: Long = 1_000_000L): List<WifiTip> {
        val own = aps.first { it.bssid == bssid }
        return WifiAdvisor.advise(aps, own.ssid, bssid, own.frequency, rssi, move, now)
    }

    @Test fun securityFromCapabilities() {
        assertEquals(WeakSecurity.Open, WifiAdvisor.weakness("[ESS]"))
        assertEquals(WeakSecurity.Open, WifiAdvisor.weakness("[ESS][WPS]"))
        assertEquals(WeakSecurity.Wep, WifiAdvisor.weakness("[WEP][ESS]"))
        assertEquals(WeakSecurity.Wpa1, WifiAdvisor.weakness("[WPA-PSK-TKIP+CCMP][WPA2-PSK-TKIP+CCMP][ESS]"))
        assertEquals(WeakSecurity.Tkip, WifiAdvisor.weakness("[RSN-PSK-TKIP+CCMP][ESS]"))
        assertNull(WifiAdvisor.weakness(wpa2Pmf))
        assertNull(WifiAdvisor.weakness("[RSN-SAE-CCMP][MFPR][ESS]"))
        assertNull(WifiAdvisor.weakness("[RSN-OWE-CCMP][MFPR][ESS]"))
        assertNull(WifiAdvisor.weakness("[RSN-EAP/SHA1-CCMP][ESS]"))
    }

    @Test fun openWepWpsAndPmf() {
        assertTrue(WifiTip.Weak(WeakSecurity.Open) in tips(listOf(ap5("Cafe", "aa:bb:cc:00:00:01", -50, 36, "[ESS]")), "aa:bb:cc:00:00:01"))
        val wep = tips(listOf(ap5("Old", "aa:bb:cc:00:00:01", -50, 36, "[WEP][ESS][WPS]")), "aa:bb:cc:00:00:01")
        assertEquals(listOf(WifiTip.Weak(WeakSecurity.Wep), WifiTip.Wps), wep)
        // WPA2-PSK without [MFPC]: forged disconnections possible. WPA3 and a weak network do not get it.
        assertEquals(listOf<WifiTip>(WifiTip.NoPmf), tips(listOf(ap5("Home", "aa:bb:cc:00:00:01", -50, 36, "[RSN-PSK-CCMP][ESS]")), "aa:bb:cc:00:00:01"))
        assertEquals(emptyList<WifiTip>(), tips(listOf(ap5("Home", "aa:bb:cc:00:00:01", -50, 36, "[RSN-SAE-CCMP][MFPR][ESS]")), "aa:bb:cc:00:00:01"))
        assertEquals(emptyList<WifiTip>(), tips(listOf(ap5("Home", "aa:bb:cc:00:00:01", -50, 36)), "aa:bb:cc:00:00:01"))
    }

    @Test fun fiveGigahertzOfTheSameBox() {
        val own = ap24("Livebox-1A2B", "aa:bb:cc:11:22:30", -48, 6)
        // The same name on 5 GHz.
        val same = tips(listOf(own, ap5("Livebox-1A2B", "aa:bb:cc:11:22:31", -60, 36)), own.bssid)
        assertEquals(WifiTip.Use5Ghz("Livebox-1A2B", true, -60), same.single())
        // A name with a band mark.
        val marked = tips(listOf(own, ap5("Livebox-1A2B_5GHz", "02:bb:cc:11:22:31", -62, 44)), own.bssid)
        assertEquals(WifiTip.Use5Ghz("Livebox-1A2B_5GHz", false, -62), marked.single())
        // Another name, but the BSSID of the same box.
        val box = tips(listOf(own, ap5("SFR_HOME", "aa:bb:cc:11:22:38", -58, 100)), own.bssid)
        assertTrue(box.any { it is WifiTip.Use5Ghz && it.ssid == "SFR_HOME" })
        // Too weak, a neighbour's 5 GHz, or the box's guest network: nothing.
        assertTrue(tips(listOf(own, ap5("Livebox-1A2B", "aa:bb:cc:11:22:31", -78, 36)), own.bssid).isEmpty())
        assertTrue(tips(listOf(own, ap5("Neighbour", "11:22:33:44:55:66", -50, 36)), own.bssid).isEmpty())
        assertTrue(tips(listOf(own, ap5("Livebox-Guest", "aa:bb:cc:11:22:39", -50, 36)), own.bssid).isEmpty())
        assertEquals(WifiAdvisor.baseName("Box 1234"), WifiAdvisor.baseName("box-1234-5G"))
    }

    @Test fun nearerAccessPoint() {
        val own = ap5("Mesh", "aa:00:00:00:00:01", -78, 36)
        val near = ap5("Mesh", "bb:11:22:33:44:02", -55, 44)
        assertEquals(WifiTip.Roam("bb:11:22:33:44:02", -55, -78, com.allnetworktools.data.WifiBand.B5, 44), tips(listOf(own, near), own.bssid, rssi = -78).single())
        // Signal still fine, or the other one not that much louder.
        assertTrue(tips(listOf(own, near), own.bssid, rssi = -60).none { it is WifiTip.Roam })
        assertTrue(tips(listOf(own, near.copy(rssi = -72)), own.bssid, rssi = -78).none { it is WifiTip.Roam })
    }

    @Test fun overlappingChannelAndWidth() {
        val own = ap24("Home", "aa:00:00:00:00:01", -45, 3)
        val nb = listOf(ap24("A", "11:00:00:00:00:01", -60, 1), ap24("B", "12:00:00:00:00:01", -65, 6), ap24("C", "13:00:00:00:00:01", -70, 1))
        val o = tips(listOf(own) + nb, own.bssid).filterIsInstance<WifiTip.Overlap24>().single()
        assertEquals(3, o.channel)
        assertEquals(11, o.best)
        // On 1, 6 or 11, or alone around: nothing.
        assertTrue(tips(listOf(own.copy(frequency = 2437, centerFrequency = 2437)) + nb, own.bssid).none { it is WifiTip.Overlap24 })
        assertTrue(tips(listOf(own), own.bssid).none { it is WifiTip.Overlap24 })
        // 40 MHz on 2.4 GHz with neighbours in its stretch.
        val wide = ap24("Home", "aa:00:00:00:00:01", -45, 1, width = 40, centre = 2422)
        assertEquals(WifiTip.Wide24(40, 3), tips(listOf(wide) + nb, wide.bssid).filterIsInstance<WifiTip.Wide24>().single())
        assertTrue(tips(listOf(wide, nb[0]), wide.bssid).none { it is WifiTip.Wide24 })
    }

    @Test fun radarChannels() {
        val own = ap5("Home", "aa:00:00:00:00:01", -50, 100)
        assertEquals(WifiTip.Dfs(100, null), tips(listOf(own), own.bssid).single())
        assertTrue(tips(listOf(ap5("Home", "aa:00:00:00:00:01", -50, 36)), "aa:00:00:00:00:01").isEmpty())
        // The box just left 100 for 36: a radar most likely.
        val now36 = ap5("Home", "aa:00:00:00:00:01", -50, 36)
        val move = ChannelMove(900_000L, "aa:00:00:00:00:01", 5500, 5180)
        assertEquals(WifiTip.Dfs(36, 100), tips(listOf(now36), now36.bssid, move = move).single())
        // An old move, or one between two ordinary channels, says nothing.
        assertTrue(tips(listOf(now36), now36.bssid, move = move, now = 900_000L + 3_600_000L).isEmpty())
        assertTrue(tips(listOf(now36), now36.bssid, move = move.copy(fromFreq = 5200)).isEmpty())
        assertTrue(WifiAdvisor.isDfs(5260) && WifiAdvisor.isDfs(5720) && !WifiAdvisor.isDfs(5240) && !WifiAdvisor.isDfs(5745))
    }

    @Test fun sameBoxBssid() {
        assertTrue(WifiAdvisor.sameBox("aa:bb:cc:dd:ee:10", "aa:bb:cc:dd:ee:14"))
        assertTrue(WifiAdvisor.sameBox("aa:bb:cc:dd:ee:10", "a2:bb:cc:dd:ee:10"))
        assertFalse(WifiAdvisor.sameBox("aa:bb:cc:dd:ee:10", "aa:bb:cc:dd:ee:10"))
        assertFalse(WifiAdvisor.sameBox("aa:bb:cc:dd:ee:10", "aa:bb:cc:dd:ef:10"))
    }

    @Test fun pathNatAndIpv6() {
        assertEquals(
            listOf(PathTip.DoubleNat("192.168.1.1", "192.168.0.1")),
            PathAdvisor.advise(listOf("192.168.1.1", "192.168.0.1", "80.10.1.1", "1.1.1.1"), true, 1500),
        )
        // An operator's 10.x router second is common and proves nothing.
        assertEquals(emptyList<PathTip>(), PathAdvisor.advise(listOf("192.168.1.1", "10.20.0.1", "80.10.1.1"), true, null))
        assertEquals(
            listOf(PathTip.CarrierNat("100.70.0.1"), PathTip.NoIpv6, PathTip.SmallMtu(1400)),
            PathAdvisor.advise(listOf("192.168.1.1", null, "100.70.0.1", "1.1.1.1"), false, 1400),
        )
        // PPPoE's 1492 is the norm.
        assertEquals(emptyList<PathTip>(), PathAdvisor.advise(listOf("192.168.1.1"), true, 1492))
        assertTrue(PathAdvisor.homeRange("172.20.0.1") && !PathAdvisor.homeRange("172.32.0.1") && PathAdvisor.carrierNat("100.127.255.1") && !PathAdvisor.carrierNat("100.128.0.1"))
    }

    @Test fun pathMtuSearch() = runBlocking {
        fun path(mtu: Int, report: Boolean = false): suspend (Int) -> MtuProbe = { p ->
            if (p + 28 <= mtu) MtuProbe(true) else MtuProbe(false, if (report) mtu else null)
        }
        assertEquals(1500, PathAdvisor.pathMtu(path(1500)))
        assertEquals(1420, PathAdvisor.pathMtu(path(1420, report = true)))
        val found = PathAdvisor.pathMtu(path(1400))!!
        assertTrue(found in 1396..1400)
        // The target ignores pings: no measure.
        assertNull(PathAdvisor.pathMtu { MtuProbe(false) })
    }

    @Test fun pingOutput() {
        assertEquals(MtuProbe(true), Net.parseWhole("PING 1.1.1.1 (1.1.1.1) 1472(1500) bytes of data.\n1480 bytes from 1.1.1.1: icmp_seq=1 ttl=57 time=12.3 ms\n"))
        assertEquals(MtuProbe(false, 1492), Net.parseWhole("From 192.168.1.1 icmp_seq=1 Frag needed and DF set (mtu = 1492)\n"))
        assertEquals(MtuProbe(false, 1400), Net.parseWhole("ping: local error: message too long, mtu=1400\n"))
        assertEquals(MtuProbe(false), Net.parseWhole("1 packets transmitted, 0 received, 100% packet loss\n"))
    }

    @Test fun bluetoothSharesTheBand() {
        val loud = (1..6).map { ap24("N$it", "1$it:00:00:00:00:01", -60, 6) }
        assertNull(BtCoexistenceAdvisor.judge(false, 2437, loud))
        assertEquals(true, BtCoexistenceAdvisor.judge(true, 2437, emptyList())?.phoneOn24)
        assertEquals(6, BtCoexistenceAdvisor.judge(true, 5180, loud)?.loudNetworks)
        assertNull(BtCoexistenceAdvisor.judge(true, 5180, loud.take(5)))
        assertNull(BtCoexistenceAdvisor.judge(true, null, null))
    }
}
