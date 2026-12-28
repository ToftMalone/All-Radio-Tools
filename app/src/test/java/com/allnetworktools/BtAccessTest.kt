package com.allnetworktools

import com.allnetworktools.data.AdapterInfo
import com.allnetworktools.data.Ad
import com.allnetworktools.data.BleDevice
import com.allnetworktools.data.BleLeaks
import com.allnetworktools.data.BluetoothSnapshot
import com.allnetworktools.data.BondedDevice
import com.allnetworktools.data.BtClass
import com.allnetworktools.data.CheckLevel
import com.allnetworktools.data.ClassicDevice
import com.allnetworktools.ui.pages.bt.leakingDevices
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.util.S
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The Bluetooth classic devices that answer anyone's search. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "fr")
class BtAccessTest {
    // ---- class of device -------------------------------------------------------------------------

    @Test fun readsClasses() {
        assertEquals(Sym.DirectionsCar to S(R.string.car), BtClass.describe(BtClass.CAR_AUDIO))
        assertEquals(Sym.DirectionsCar to S(R.string.car), BtClass.describe(BtClass.HANDSFREE))
        assertEquals(Sym.Speaker to S(R.string.speaker), BtClass.describe(BtClass.LOUDSPEAKER))
        assertEquals(Sym.Keyboard to S(R.string.keyboard), BtClass.describe(0x0540))
        assertEquals(Sym.Mouse to S(R.string.mouse), BtClass.describe(0x0580))
        assertEquals(Sym.Gamepad to S(R.string.peripheral), BtClass.describe(0x0508))
        assertEquals(Sym.Watch to S(R.string.watch), BtClass.describe(0x0704))
        assertEquals(Sym.Smartphone to S(R.string.phone), BtClass.describe(0x020C))
        assertEquals(Sym.Bluetooth to S(R.string.device_2), BtClass.describe(null))
    }

    // ---- Bluetooth classic in identity leaks -----------------------------------------------------

    private fun classic(addr: String, name: String?, cls: Int? = null) = ClassicDevice(addr, name, -70, cls, 0, 0)

    @Test fun classicDevicesGiveTheirNameAndFixedAddressToAnyone() {
        val car = BleLeaks.classic(classic("00:1E:AE:4D:21:9C", "Clio de Marc", BtClass.CAR_AUDIO), "Continental")
        assertEquals(CheckLevel.Bad, car.first().level)
        assertEquals(S(R.string.leak_name_title, "Marc"), car.first().title)
        val visible = car.first { it.title == S(R.string.leak_classic_visible_title) }
        assertEquals(CheckLevel.Warn, visible.level)
        assertEquals(S(R.string.leak_classic_visible_fix), visible.fix)
        val address = car.first { it.title == S(R.string.leak_addr_title) }
        assertEquals(S(R.string.leak_addr_public_detail, "00:1E:AE:4D:21:9C", "Continental"), address.detail)
        // Hiding it is the fix for both: told once.
        assertNull(address.fix)
        // No name yet: still visible, still followable.
        val nameless = BleLeaks.classic(classic("F8:DF:15:7A:0B:44", null), null)
        assertEquals(setOf(S(R.string.leak_classic_visible_title), S(R.string.leak_addr_title)), nameless.map { it.title }.toSet())
        // An unknown maker is left out rather than shown as a dash.
        assertEquals(S(R.string.leak_addr_fixed_detail, "F8:DF:15:7A:0B:44"), nameless.first { it.title == S(R.string.leak_addr_title) }.detail)
        assertTrue(BleLeaks.classic(classic("F8:DF:15:7A:0B:45", "JBL Charge 5 3A7F"), null).any { it.title == S(R.string.leak_id_title, "3A7F") })
    }

    @Test fun classicDevicesJoinTheLeaksListOnce() {
        val ble = BleDevice.from("A8:9C:ED:12:5F:30", "Galaxy A54 de Chloé", -60, null, true, 0, Ad.parseHex("020106"))
        val found = listOf(
            classic("A8:9C:ED:12:5F:30", "Galaxy A54 de Chloé", 0x020C),
            classic("00:1E:AE:4D:21:9C", "Clio de Marc", BtClass.CAR_AUDIO),
            classic("F8:DF:15:7A:0B:44", null, BtClass.LOUDSPEAKER),
        )
        val bt = BluetoothSnapshot(AdapterInfo(null, emptyList()), listOf(BondedDevice("F8:DF:15:7A:0B:44", "JBL Charge 5", "", "", false, emptyList())))
        val list = leakingDevices(null, listOf(ble), found, bt)
        // The phone heard over BLE and found by the search is shown once, as heard over BLE.
        assertEquals(listOf("A8:9C:ED:12:5F:30", "00:1E:AE:4D:21:9C", "F8:DF:15:7A:0B:44"), list.map { it.address })
        assertFalse(list[0].classic)
        val car = list[1]
        assertTrue(car.classic)
        assertTrue(car.trackable)
        assertEquals("Clio de Marc", car.title)
        assertFalse(car.mine)
        // Without a name, the kind stands for it; a paired one is marked as this user's.
        assertEquals(S(R.string.speaker), list[2].title)
        assertTrue(list[2].mine)
    }
}
