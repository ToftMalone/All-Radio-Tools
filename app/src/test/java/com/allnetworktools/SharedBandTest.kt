package com.allnetworktools

import com.allnetworktools.data.BandAnalyzer
import com.allnetworktools.data.BleDevice
import com.allnetworktools.data.BleKind
import com.allnetworktools.data.BondedDevice
import com.allnetworktools.data.ChannelLoad
import com.allnetworktools.data.CoexFactor
import com.allnetworktools.data.CoexLevel
import com.allnetworktools.data.DualRadio
import com.allnetworktools.data.WifiAp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedBandTest {
    private fun ap(ssid: String, bssid: String, rssi: Int, ch: Int, width: Int = 20, centre: Int = 2407 + 5 * ch) =
        WifiAp(ssid, bssid, rssi, 2407 + 5 * ch, width, "WPA2", 4, centre)

    private fun bonded(addr: String, name: String, connected: Boolean = false, profiles: List<String> = emptyList()) =
        BondedDevice(addr, name, "", "", connected, profiles)

    @Test fun advertisingChannelsUnderWifi() {
        assertEquals(listOf(1), BandAnalyzer.wifiChannelsOver(2402))
        assertEquals(listOf(2, 3, 4, 5), BandAnalyzer.wifiChannelsOver(2426))
        assertEquals(listOf(13), BandAnalyzer.wifiChannelsOver(2480))
        val map = BandAnalyzer.map(listOf(ap("A", "11:00:00:00:00:01", -50, 1), ap("B", "12:00:00:00:00:01", -70, 4), ap("C", "13:00:00:00:00:01", -80, 11)), null, null)
        // 37 under channel 1, 38 under channel 4, 39 clear of 11.
        assertEquals(listOf(1, 1, 0), map.adv.map { it.networks })
        assertEquals(ChannelLoad.Saturated, map.adv[0].load)
        assertEquals(ChannelLoad.Busy, map.adv[1].load)
        assertEquals(ChannelLoad.Free, map.adv[2].load)
        // 5 GHz networks are not on the map.
        assertTrue(BandAnalyzer.map(listOf(WifiAp("X", "aa", -40, 5180, 80, "WPA2", 6, 5210)), null, null).blocks.isEmpty())
    }

    @Test fun scoreFromThePhoneAndTheAir() {
        val quiet = BandAnalyzer.map(listOf(ap("Far", "11:00:00:00:00:01", -88, 11)), 5180, null)
        val s0 = BandAnalyzer.score(quiet, listOf(bonded("F4:0E:11:A2:3C:9B", "Buds", true, listOf("A2DP"))))
        assertEquals(100, s0.score)
        assertEquals(CoexLevel.Good, s0.level)
        // Phone on 2.4 GHz with earbuds playing, four loud neighbours, 37 and 38 under busy Wi-Fi.
        val loud = (1..4).map { ap("N$it", "1$it:00:00:00:00:01", -55, if (it % 2 == 0) 1 else 4) }
        val busy = BandAnalyzer.map(loud + ap("Home", "aa:00:00:00:00:01", -40, 11), 2462, "aa:00:00:00:00:01")
        val s = BandAnalyzer.score(busy, listOf(bonded("F4:0E:11:A2:3C:9B", "Buds", true, listOf("A2DP", "HFP"))))
        assertEquals(CoexFactor.PhoneOn24(true, 40), s.factors[0])
        assertEquals(CoexFactor.LoudNetworks(4, 12), s.factors.filterIsInstance<CoexFactor.LoudNetworks>().single())
        assertEquals(listOf(37, 38), s.factors.filterIsInstance<CoexFactor.BusyAdvertising>().single().channels)
        assertEquals(CoexLevel.Poor, s.level)
        // Without audio the phone's own band weighs less; many links take a little more.
        val links = (1..4).map { bonded("0$it:00:00:00:00:01", "D$it", true, listOf("GATT")) }
        val s2 = BandAnalyzer.score(BandAnalyzer.map(emptyList(), 2437, null), links)
        assertEquals(listOf<CoexFactor>(CoexFactor.PhoneOn24(false, 25), CoexFactor.ManyLinks(4, 10)), s2.factors)
        assertEquals(65, s2.score)
    }

    @Test fun twoRadiosOfOneDevice() {
        assertTrue(DualRadio.sameDevice("66:1c:ae:52:9d:41", "64:1C:AE:52:9D:40"))
        assertTrue(DualRadio.sameDevice("64:1c:ae:52:9d:44", "64:1C:AE:52:9D:40"))
        assertFalse(DualRadio.sameDevice("64:1c:ae:52:9d:45", "64:1C:AE:52:9D:40"))
        assertFalse(DualRadio.sameDevice("64:1c:ae:53:9d:41", "64:1C:AE:52:9D:40"))
        assertFalse(DualRadio.sameDevice("64:1c:ae:52:9d:40", "64:1C:AE:52:9D:40"))
        // A random Bluetooth address (local bit set) never matches.
        assertFalse(DualRadio.sameDevice("66:1c:ae:52:9d:41", "66:1C:AE:52:9D:40"))
    }

    @Test fun findPairsPairedAndHeardDevices() {
        val scan = listOf(
            ap("DIRECT-40-[TV] Samsung Q80", "66:1c:ae:52:9d:41", -61, 11),
            ap("Car", "02:1e:ae:31:7a:12", -77, 1),
            ap("Box", "a4:3e:51:7c:2a:9e", -45, 6),
            ap("Printer", "3c:2a:f4:10:20:33", -70, 6),
        )
        val ble = listOf(
            BleDevice("3C:2A:F4:10:20:30", "HP LaserJet", -66, null, BleKind.Unknown, null, true, 0L, publicAddress = true),
            BleDevice("5A:11:22:33:44:55", null, -50, null, BleKind.Unknown, null, true, 0L, publicAddress = false),
        )
        val found = DualRadio.find(scan, listOf(bonded("64:1C:AE:52:9D:40", "[TV] Samsung Q80"), bonded("00:1E:AE:31:7A:10", "Peugeot 208")), ble) { if (it.startsWith("64")) "Samsung" else null }
        assertEquals(listOf("[TV] Samsung Q80", "Peugeot 208", "HP LaserJet"), found.map { it.btName })
        assertEquals("Samsung", found[0].maker)
        assertTrue(found[0].paired && !found[2].paired)
        assertEquals(-66, found[2].btRssi)
    }
}
