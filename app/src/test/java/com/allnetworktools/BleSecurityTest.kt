package com.allnetworktools

import android.bluetooth.BluetoothGattCharacteristic.PROPERTY_NOTIFY
import android.bluetooth.BluetoothGattCharacteristic.PROPERTY_READ
import android.bluetooth.BluetoothGattCharacteristic.PROPERTY_WRITE
import android.bluetooth.BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
import com.allnetworktools.data.Ad
import com.allnetworktools.data.BleAddrKind
import com.allnetworktools.data.BleAudit
import com.allnetworktools.data.BleAuditReport
import com.allnetworktools.data.BleDevice
import com.allnetworktools.data.BleLeaks
import com.allnetworktools.data.BondedDevice
import com.allnetworktools.data.CheckLevel
import com.allnetworktools.data.GattAccess
import com.allnetworktools.data.GattChar
import com.allnetworktools.data.GattDeviceInfo
import com.allnetworktools.data.GattNames
import com.allnetworktools.util.S
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Bluetooth devices audit and identity leaks: verdicts from what a device answered or broadcast. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "fr")
class BleSecurityTest {
    private fun dev(addr: String, name: String?, hex: String = "020106") = BleDevice.from(addr, name, -60, null, true, 0, Ad.parseHex(hex))

    // ---- identity leaks ------------------------------------------------------------------------

    @Test fun findsFirstNamesInDeviceNames() {
        fun owner(n: String) = BleLeaks.ownerName(n)
        assertEquals("Thomas", owner("AirPods de Thomas")!!.name)
        assertTrue(owner("AirPods de Thomas")!!.sure)
        assertEquals("Thomas", owner("Thomas's iPhone")!!.name)
        assertEquals("Thomas", owner("Thomas’s AirPods Pro")!!.name)
        assertEquals("Alice", owner("iPhone d'Alice")!!.name)
        assertEquals("Marco", owner("iPhone di Marco")!!.name)
        assertEquals("Max", owner("AirPods von max")?.name)
        assertEquals("Julie", owner("Galaxy Buds2 (Julie)")!!.name)
        assertFalse(owner("Galaxy Buds2 (Julie)")!!.sure)
        assertEquals("Thomas", owner("Thomas iPhone")!!.name)
        assertEquals("Marie", owner("Marie - AirPods")!!.name)
        assertEquals("Marc", owner("Clio de Marc")!!.name)
        assertEquals("Julie", owner("Peugeot 208 de Julie")!!.name)
        // Products, rooms and codes are not names.
        listOf("MX Keys", "MX Master 3S", "Peugeot 208", "AirPods de rechange", "iPhone de travail", "JBL Flip 6", "Pixel Buds Pro 2", "WH-1000XM4", "LE-Bose QC45", "Living Room TV", "Pixel 8 Pro", "Bureau - HP", "AirPods Max", "Mi Smart Band 8", "Galaxy Watch (Pro)").forEach {
            assertNull(it, owner(it))
        }
    }

    @Test fun findsIdentifiersInNames() {
        assertEquals("3A7F", BleLeaks.nameIdentifier("JBL Flip 5 3A7F"))
        assertEquals("E1C2", BleLeaks.nameIdentifier("Mi Band [E1C2]"))
        assertEquals("7A3B2C", BleLeaks.nameIdentifier("Polar H10 7A3B2C"))
        assertNull(BleLeaks.nameIdentifier("WH-1000XM4"))
        assertNull(BleLeaks.nameIdentifier("Galaxy S24"))
        assertNull(BleLeaks.nameIdentifier("Model 2023"))
        assertNull(BleLeaks.nameIdentifier("Forerunner 1234"))
    }

    @Test fun readsWhatAppleFramesGiveAway() {
        val titles = { d: BleDevice -> BleLeaks.device(d, null).map { it.title } }
        // Wi-Fi password sharing (Nearby Action 0x08): hashes of the phone number and e-mail.
        assertTrue(S(R.string.leak_wifi_share_title) in titles(dev("6C:5D:0E:91:42:A8", null, "0CFF4C000F0740081122334455")))
        // AirDrop.
        assertTrue(S(R.string.leak_airdrop_title) in titles(dev("6C:5D:0E:91:42:A8", null, "17FF4C000512" + "00".repeat(18))))
        // Nearby Info: action 13, driving.
        val driving = dev("55:3A:91:0C:7E:24", null, "0AFF4C0010051D1C8E3D21")
        assertEquals(R.string.leak_act_driving, BleLeaks.appleActivity(driving.ads))
        assertTrue(S(R.string.leak_activity_title, S(R.string.leak_act_driving)) in titles(driving))
        // A plain private address and no name: nothing given away.
        assertEquals(listOf(CheckLevel.Good), BleLeaks.device(dev("6B:20:91:C4:0F:E7", null), null).map { it.level })
    }

    @Test fun fixedAddressesCanBeFollowed() {
        val static = BleLeaks.device(dev("C3:7A:19:E1:C2:05", "Mi Band [E1C2]"), null)
        assertTrue(static.any { it.title == S(R.string.leak_addr_title) })
        assertTrue(static.any { it.title == S(R.string.leak_id_title, "E1C2") })
        val public = BleLeaks.device(dev("00:1B:66:12:34:56", null), "Sennheiser")
        assertTrue(public.first { it.title == S(R.string.leak_addr_title) }.detail.contains("Sennheiser"))
    }

    @Test fun pairedDevicesOnlyWhenNearby() {
        fun b(a: String, n: String, on: Boolean) = BondedDevice(a, n, "", "", on, emptyList())
        val bt = com.allnetworktools.data.BluetoothSnapshot(
            com.allnetworktools.data.AdapterInfo("Galaxy S24 de Thomas", emptyList()),
            listOf(b("aa", "AirPods de Thomas", false), b("bb", "JBL de Marie", true), b("cc", "JBL Flip 6", true), b("dd", "Clio de Marc", true)),
        )
        // Neither this phone nor the paired devices that are away; the connected one, and the one heard, once.
        val heard = listOf(dev("dd", "Clio de Marc", "020106"), dev("C3:7A:19:E1:C2:05", "Mi Band [E1C2]", "020106"))
        val list = com.allnetworktools.ui.pages.bt.leakingDevices(null, heard, emptyList(), bt)
        assertEquals(listOf("Clio de Marc", "Mi Band [E1C2]", "JBL de Marie"), list.map { it.name })
        assertEquals(listOf(true, false, true), list.map { it.mine })
        assertEquals(CheckLevel.Bad, list.last().worst)
        // Renamed on this phone only: that name goes nowhere. Heard as "LE-…" under another address: once, as the user's.
        val renamed = bt.copy(bonded = listOf(b("ee", "JBL de Marie", true).copy(ownName = "JBL Flip 6"), b("ff", "Bose de Paul", true)))
        val once = com.allnetworktools.ui.pages.bt.leakingDevices(null, listOf(dev("C3:7A:19:E1:C2:06", "LE-Bose de Paul", "020106")), emptyList(), renamed)
        assertEquals(listOf("LE-Bose de Paul" to true), once.map { it.name to it.mine })
        assertTrue(com.allnetworktools.ui.pages.bt.leakingDevices(null, emptyList(), emptyList(), bt.copy(bonded = bt.bonded.map { it.copy(connected = false) })).isEmpty())
    }

    // ---- Bluetooth devices audit -----------------------------------------------------------------

    private val custom: UUID = UUID.fromString("0000ff10-0000-1000-8000-00805f9b34fb".replace("ff10", "ff10"))
    private val customService: UUID = UUID.fromString("12345678-1234-5678-1234-56789abcdef0")
    private val customChar: UUID = UUID.fromString("12345678-1234-5678-1234-56789abcdef1")

    private fun report(chars: List<GattChar>, services: List<UUID> = chars.map { it.service }.distinct(), kind: BleAddrKind = BleAddrKind.Resolvable, info: GattDeviceInfo = GattDeviceInfo(), oui: String? = null) =
        BleAuditReport("4F:21:8A:33:C0:17", "Lampe", -60, kind, oui, null, connected = true, services = services, chars = chars, info = info)

    @Test fun writesAcceptedWithoutPairingAreConfirmed() {
        val r = report(listOf(GattChar(customService, customChar, PROPERTY_READ or PROPERTY_WRITE, GattAccess.Open, byteArrayOf(1, 2), GattAccess.Open)))
        val bad = r.findings.first { it.level == CheckLevel.Bad }
        assertTrue(bad.detail.contains(S(R.string.bta_confirmed)))
        assertEquals(CheckLevel.Bad, r.worst)
    }

    @Test fun pairingProtectionIsGood() {
        val r = report(listOf(GattChar(customService, customChar, PROPERTY_READ or PROPERTY_WRITE, GattAccess.Protected)))
        assertTrue(r.findings.any { it.title == S(R.string.bta_protected_title) && it.level == CheckLevel.Good })
        assertFalse(r.findings.any { it.level == CheckLevel.Bad })
    }

    @Test fun firmwareUpdateAndSerialServicesAreFlagged() {
        val dfu = GattNames.uuid(0xFE59)
        val uart = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        val r = report(
            listOf(
                GattChar(dfu, UUID.fromString("8ec90003-f315-4f60-9fb8-838830daea50"), PROPERTY_WRITE or PROPERTY_NOTIFY),
                GattChar(uart, UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e"), PROPERTY_WRITE_NO_RESPONSE),
            ),
        )
        assertTrue(r.findings.any { it.title == S(R.string.bta_dfu_title, "Nordic DFU") })
        assertTrue(r.findings.any { it.title == S(R.string.bta_serial_title, "Nordic UART") })
    }

    @Test fun healthDataAndSerialNumberReadWithoutPairing() {
        val hr = GattNames.uuid(0x180D)
        val dis = GattNames.uuid(0x180A)
        val r = report(
            listOf(
                GattChar(hr, GattNames.uuid(0x2A38), PROPERTY_READ, GattAccess.Open, byteArrayOf(1)),
                GattChar(dis, GattNames.uuid(0x2A25), PROPERTY_READ, GattAccess.Open, "SN123456".toByteArray()),
            ),
            info = GattDeviceInfo(serial = "SN123456"),
        )
        assertTrue(r.findings.any { it.title == S(R.string.bta_health_title, S(R.string.heart_rate)) && it.level == CheckLevel.Bad })
        assertTrue(r.findings.any { it.title == S(R.string.bta_serial_number_title) })
    }

    @Test fun neverRewritesControlPointsOrUpdates() {
        val alert = GattChar(GattNames.uuid(0x1802), GattNames.uuid(0x2A06), PROPERTY_READ or PROPERTY_WRITE, GattAccess.Open, byteArrayOf(0))
        assertFalse(BleAudit.mayRewrite(alert))
        val dfu = GattChar(GattNames.uuid(0xFE59), customChar, PROPERTY_READ or PROPERTY_WRITE, GattAccess.Open, byteArrayOf(0))
        assertFalse(BleAudit.mayRewrite(dfu))
        val big = GattChar(customService, customChar, PROPERTY_READ or PROPERTY_WRITE, GattAccess.Open, ByteArray(64))
        assertFalse(BleAudit.mayRewrite(big))
        assertTrue(BleAudit.mayRewrite(GattChar(customService, customChar, PROPERTY_READ or PROPERTY_WRITE, GattAccess.Open, byteArrayOf(7))))
    }

    @Test fun chipMakersWithPublishedFlaws() {
        val telink = report(emptyList(), info = GattDeviceInfo(manufacturer = "Telink Semiconductor"))
        assertEquals("Telink", BleAudit.chipFlaw(telink)!!.maker)
        assertTrue(telink.findings.any { "CVE-2019-19194" in it.detail })
        assertNotNull(BleAudit.chipFlaw(report(emptyList(), kind = BleAddrKind.Public, oui = "Texas Instruments")))
        assertNull(BleAudit.chipFlaw(report(emptyList(), info = GattDeviceInfo(manufacturer = "Nordic Semiconductor"))))
    }

    @Test fun unreachableDevicesOnlyGetWhatTheAdvertisementSays() {
        val r = BleAuditReport("C3:7A:19:E1:C2:05", "Mi Band", -70, BleAddrKind.Static, null, null, connected = false, error = "GATT 133")
        assertEquals(listOf(S(R.string.bta_addr_static_title), S(R.string.bta_no_connect_title)), r.findings.map { it.title })
        assertTrue(r.products.isEmpty())
    }

    @Test fun firmwareIsLookedUpFromTheDeviceInformation() {
        val r = report(emptyList(), info = GattDeviceInfo(manufacturer = "TP-Link", model = "Tapo P100", firmware = "1.4.2"))
        assertEquals("cpe:2.3:o:tp-link:tapo_p100_firmware", r.products.single().cpes.single().prefix)
        assertTrue(com.allnetworktools.data.AuditReport.text(com.allnetworktools.data.AuditReport.bluetooth(listOf(r), emptyMap(), 0)).contains("Lampe"))
    }

    // ---- lists -----------------------------------------------------------------------------------

    /** The audit and leak lists keep the order devices were first heard in, whatever their signal does. */
    @Test fun listsKeepTheOrderDevicesWereFirstHeardIn() {
        val o = com.allnetworktools.ui.pages.bt.FirstHeard()
        assertEquals(listOf("m", "n"), o.order(listOf("n", "m")) { it })
        Thread.sleep(5)
        // A newcomer goes last, however loud; the others keep their place whatever order the scan gives.
        assertEquals(listOf("m", "n", "a"), o.order(listOf("a", "n", "m")) { it })
        // Gone, then back: it is heard anew, at the end.
        o.order(listOf("a", "n")) { it }
        Thread.sleep(5)
        assertEquals(listOf("n", "a", "m"), o.order(listOf("m", "a", "n")) { it })
    }
}
