package com.allnetworktools

import com.allnetworktools.data.Ad
import com.allnetworktools.data.BleDevice
import com.allnetworktools.data.BleKind
import com.allnetworktools.data.NearbyShare
import com.allnetworktools.data.ShareEndpoint
import com.allnetworktools.data.ShareKind
import com.allnetworktools.data.ShareLanDevice
import com.allnetworktools.data.ShareSystem
import com.allnetworktools.data.ShareWatch
import java.util.Base64
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = FakeApp::class)
class NearbyShareTest {
    companion object {
        private fun hex(b: ByteArray) = b.joinToString("") { "%02X".format(it) }
        private fun ad(type: Int, body: String) = "%02X%02X".format(body.length / 2 + 1, type) + body

        fun info(name: String?, kind: Int): String {
            val n = name?.toByteArray()
            return "%02X".format((kind shl 1) or (if (n == null) 0x10 else 0)) + "11".repeat(16) + if (n == null) "" else "%02X".format(n.size) + hex(n)
        }

        /** The whole advertisement of a receiver visible to everyone (BLE 5), as google/nearby writes it. */
        fun receiver(name: String, kind: Int, id: String = "A1B2"): String {
            val i = info(name, kind)
            val data = "23FC9F5E" + hex(id.toByteArray()) + "%02X".format(i.length / 2) + i + "00".repeat(6) + "0000"
            return ad(0x16, "F3FE48FC9F5E" + "%08X".format(data.length / 2) + data + "ABCD")
        }

        /** The short form, that fits in a scan response: contacts only, no name. */
        fun hiddenReceiver(kind: Int): String {
            val data = "23" + hex("Z9Y8".toByteArray()) + "11" + info(null, kind)
            return ad(0x16, "F3FE4A" + "%02X".format(data.length / 2) + data + "ABCD")
        }
    }

    private fun signs(raw: String) = NearbyShare.signs(Ad.parseHex(raw))

    @Test fun airDrop() {
        val send = signs(ad(0xFF, "4C000512" + "00".repeat(18))).single()
        assertEquals(ShareSystem.AirDrop, send.system)
        assertTrue(send.sending && !send.receiving)
        // Nearby Info: reception on (0x4 in the flags), then off; after another message (Handoff) too.
        assertTrue(signs(ad(0xFF, "4C001005471C8E3D21")).single().receiving)
        assertTrue(signs(ad(0xFF, "4C000C0E" + "00".repeat(14) + "1005471C8E3D21")).single().receiving)
        assertTrue(signs(ad(0xFF, "4C001005071C8E3D21")).isEmpty())
        // An iBeacon and a Find My tag say nothing of it, whatever their bytes.
        assertTrue(signs(ad(0xFF, "4C000215" + "1005470512".repeat(4) + "C5")).isEmpty())
        assertTrue(signs(ad(0xFF, "4C001219" + "10054705121005470512".repeat(2) + "1005471005")).isEmpty())
    }

    @Test fun quickShareSender() {
        val s = signs(ad(0x16, "2CFEFC128E0142" + "00".repeat(9) + "11".repeat(10))).single()
        assertTrue(s.sending && !s.receiving && s.system == ShareSystem.QuickShare)
        // Fast Pair accessories use the same service: a model alone, or an account filter.
        assertTrue(signs(ad(0x16, "2CFEFC128E")).isEmpty())
        assertTrue(signs(ad(0x16, "2CFECD8256")).isEmpty())
        assertTrue(signs(ad(0x16, "2CFE00421122334455")).isEmpty())
    }

    @Test fun quickShareReceivers() {
        assertEquals(ShareEndpoint("Pixel de Léa", ShareKind.Phone, true, "A1B2"), signs(receiver("Pixel de Léa", 1)).single().endpoint)
        assertEquals(ShareEndpoint(null, ShareKind.Tablet, false, "Z9Y8"), signs(hiddenReceiver(2)).single().endpoint)
        // The header, whose filter holds NearbySharing (bits 5, 28, 33, 56, 57); another service's; a full one.
        val filter = ByteArray(10).also { f -> for (b in intArrayOf(5, 28, 33, 56, 57, 3, 71)) f[b / 8] = (f[b / 8].toInt() or (1 shl (b % 8))).toByte() }
        assertTrue(signs(ad(0x16, "F3FE51" + hex(filter) + "01020304" + "0085")).single().receiving)
        assertTrue(signs(ad(0x16, "F3FE51" + "08040000100000000080" + "01020304" + "0085")).isEmpty())
        assertTrue(signs(ad(0x16, "F3FE51" + "FF".repeat(10) + "01020304" + "0085")).isEmpty())
        // The newer one: hash 6DFD, PSM, "Pixel d" cut.
        assertEquals("Pixel d…", signs(ad(0x16, "73FC20" + "256DFD" + "240085" + "8807" + "85" + hex("Pixel d".toByteArray()))).single().endpoint!!.name)
        assertTrue(signs(ad(0x16, "73FC20" + "251234" + "240085" + "8807" + "85" + hex("Pixel d".toByteArray()))).isEmpty())
    }

    @Test fun mdns() {
        fun b64(h: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(h.length / 2) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() })
        val name = b64("23" + hex("K7QX".toByteArray()) + "FC9F5E0000")
        assertEquals(ShareEndpoint("PC de Paul", ShareKind.Laptop, true, "K7QX"), NearbyShare.mdnsReceiver(name, b64(info("PC de Paul", 3)).toByteArray()))
        assertEquals(ShareEndpoint(null, null, null, "K7QX"), NearbyShare.mdnsReceiver(name, null))
        assertNull(NearbyShare.mdnsReceiver("Imprimante HP", null))
    }

    @Test fun neverCrashesOnRandomBytes() {
        val r = Random(4)
        repeat(20_000) {
            val d = r.nextBytes(r.nextInt(0, 60))
            if (d.isNotEmpty() && it % 2 == 0) d[0] = intArrayOf(0x48, 0x4A, 0x20, 0x51)[it / 2 % 4].toByte()
            NearbyShare.bleReceiver(d); NearbyShare.dctReceiver(d); NearbyShare.endpointInfo(d)
            signs(ad(0xFF, "4C00" + hex(d)))
        }
    }

    @Test fun watchHoldsAndJoins() {
        fun dev(a: String, raw: String, at: Long) = BleDevice(a, null, -60, null, BleKind.Unknown, null, true, at, ads = Ad.parseHex(raw))
        val w = ShareWatch()
        val drop = ad(0xFF, "4C000512" + "00".repeat(18))
        val ready = ad(0xFF, "4C001005471C8E3D21")
        assertTrue(w.update(listOf(dev("a", drop, 1_000)), emptyList(), 1_000).single().let { it.sending && !it.receiving })
        // The iPhone's next message hides the AirDrop one: still sharing, and ready; then only ready; then gone.
        assertTrue(w.update(listOf(dev("a", ready, 5_000)), emptyList(), 5_000).single().let { it.sending && it.receiving })
        assertTrue(w.update(listOf(dev("a", ready, 15_000)), emptyList(), 15_000).single().let { !it.sending && it.receiving })
        assertTrue(w.update(emptyList(), emptyList(), 30_000).isEmpty())
        // The same phone on Bluetooth and Wi-Fi is one line; another receiver of the network is its own.
        val lan = listOf(
            ShareLanDevice("192.168.1.20", ShareEndpoint("Pixel de Léa", ShareKind.Phone, true, "A1B2")),
            ShareLanDevice("192.168.1.31", ShareEndpoint("PC de Paul", ShareKind.Laptop, true, "K7QX")),
        )
        val both = w.update(listOf(dev("b", receiver("Pixel de Léa", 1), 31_000)), lan, 31_000)
        assertEquals(listOf("Pixel de Léa" to "192.168.1.20", "PC de Paul" to "192.168.1.31"), both.map { it.title to it.ip })
        // Its header, from another address, is the same phone; a second header is somebody else's.
        val header = ad(0x16, "F3FE51" + "2a000010020000038000" + "01020304" + "0085")
        val v = ShareWatch()
        val near = listOf(dev("b", receiver("Pixel de Léa", 1), 1_000), dev("c", header, 1_000))
        assertEquals(listOf("Pixel de Léa"), v.update(near, emptyList(), 1_000).map { it.title })
        assertEquals(2, v.update(near + dev("d", header, 2_000).copy(rssi = -90), emptyList(), 2_000).size)
        assertEquals(1, ShareWatch().update(listOf(dev("c", header, 1_000)), emptyList(), 1_000).size)
        // The newer advertisement cuts the name: the network gives it whole, on one line.
        val dct = ad(0x16, "73FC20" + "256DFD" + "240085" + "8807" + "85" + hex("PC de P".toByteArray()))
        assertEquals(listOf("Pixel de Léa" to "192.168.1.20", "PC de Paul" to "192.168.1.31").toSet(), ShareWatch().update(listOf(dev("e", dct, 1_000)), lan, 1_000).map { it.title to it.ip }.toSet())
    }
}
