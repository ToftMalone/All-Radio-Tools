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
import com.allnetworktools.data.PairedAccess
import com.allnetworktools.data.PairedRight
import com.allnetworktools.ui.pages.bt.leakingDevices
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.util.S
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What paired devices may read or do, and the Bluetooth classic devices that answer anyone's search. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "fr")
class BtAccessTest {
    private fun paired(name: String, cls: Int?, vararg uuids: Int, profiles: List<String> = emptyList()) =
        BondedDevice(name.lowercase(), name, "", "", false, profiles, deviceClass = cls, uuids = uuids.toList())

    // ---- class of device and service UUIDs -------------------------------------------------------

    @Test fun readsClassesAndShortUuids() {
        assertEquals(0x112E, BtClass.uuid16(UUID.fromString("0000112e-0000-1000-8000-00805f9b34fb")))
        assertEquals(0x1812, BtClass.uuid16(UUID.fromString("00001812-0000-1000-8000-00805F9B34FB")))
        // 32-bit and vendor UUIDs are not 16-bit services.
        assertNull(BtClass.uuid16(UUID.fromString("0001112e-0000-1000-8000-00805f9b34fb")))
        assertNull(BtClass.uuid16(UUID.fromString("12345678-1234-5678-1234-56789abcdef0")))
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

    // ---- paired devices' access ------------------------------------------------------------------

    @Test fun carKitsCopyContactsAndTexts() {
        val car = PairedAccess.audit(paired("Peugeot 208", BtClass.CAR_AUDIO, 0x110B, 0x111E, 0x112E, 0x1133))
        assertEquals(setOf(PairedRight.Contacts, PairedRight.Messages, PairedRight.Calls, PairedRight.Audio), car.rights)
        assertEquals(CheckLevel.Bad, car.worst)
        val contacts = car.checks.first()
        assertEquals(S(R.string.pa_contacts_title), contacts.title)
        assertEquals(S(R.string.pa_contacts_car_detail), contacts.detail)
        assertEquals(S(R.string.pa_car_fix), contacts.fix)
        val messages = car.checks.first { it.title == S(R.string.pa_messages_title) }
        assertEquals(CheckLevel.Bad, messages.level)
        // One fix for both, given once.
        assertNull(messages.fix)
        // Riskiest first.
        assertEquals(car.checks.sortedBy { it.level.ordinal }, car.checks)
        // A car kit that gave no class nor services is known by its name.
        assertTrue(PairedRight.Contacts in PairedAccess.rights(paired("R-Link 2", null)))
        assertTrue(PairedRight.Messages in PairedAccess.rights(paired("MB Bluetooth", null)))
        assertTrue(PairedRight.Contacts in PairedAccess.rights(paired("Toyota Yaris", null)))
        // Names that only look like one, and a class that says otherwise, are not cars.
        assertFalse(PairedAccess.isCar(paired("AirPods de Carla", null)))
        assertFalse(PairedAccess.isCar(paired("Oscar's speaker", null)))
        assertFalse(PairedAccess.isCar(paired("Peugeot buds", BtClass.HEADSET)))
    }

    @Test fun phonebookAndMessageClientsOutsideCars() {
        val pc = PairedAccess.audit(paired("PC du salon", 0x010C, 0x112E, 0x1133, 0x1105))
        assertEquals(setOf(PairedRight.Contacts, PairedRight.Messages, PairedRight.Files), pc.rights)
        assertEquals(CheckLevel.Warn, pc.worst)
        val contacts = pc.checks.first { it.title == S(R.string.pa_contacts_title) }
        assertEquals(S(R.string.pa_contacts_detail), contacts.detail)
        assertEquals(S(R.string.pa_forget_fix), contacts.fix)
        assertNull(pc.checks.first { it.title == S(R.string.pa_messages_title) }.fix)
        // A message client alone keeps its fix.
        val tablet = PairedAccess.audit(paired("Tablette", null, 0x1133))
        assertEquals(setOf(PairedRight.Messages), tablet.rights)
        assertEquals(S(R.string.pa_forget_fix), tablet.checks.single().fix)
    }

    @Test fun keyboardsAndMiceCanType() {
        val keys = PairedAccess.audit(paired("MX Keys", 0x0540, 0x1812))
        assertEquals(setOf(PairedRight.Input), keys.rights)
        assertEquals(CheckLevel.Warn, keys.worst)
        assertEquals(S(R.string.pa_input_fix), keys.checks.single().fix)
        // Known by its services alone (no class), over Bluetooth classic or LE.
        assertTrue(PairedRight.Input in PairedAccess.rights(paired("BT Keyboard", null, 0x1124)))
        assertTrue(PairedRight.Input in PairedAccess.rights(paired("Mouse", null, 0x1812)))
        // When this phone is the keyboard of a computer, the computer does not type on it.
        assertFalse(PairedRight.Input in PairedAccess.rights(paired("PC du salon", 0x010C, profiles = listOf("HID"))))
    }

    @Test fun watchesGetNotifications() {
        val watch = PairedAccess.audit(paired("Pixel Watch 3", 0x0704))
        assertEquals(setOf(PairedRight.Notifications), watch.rights)
        assertEquals(S(R.string.pa_notif_fix), watch.checks.single().fix)
        assertTrue(PairedAccess.isWatch(paired("Galaxy Watch6 (4F2A)", null)))
        assertTrue(PairedAccess.isWatch(paired("Mi Smart Band 8", null)))
        assertTrue(PairedAccess.isWatch(paired("Fitbit Charge 6", 0x0900)))
        // A headset with "band" in its name stays a headset.
        assertFalse(PairedAccess.isWatch(paired("Sound band", BtClass.HEADSET)))
        assertFalse(PairedAccess.isWatch(paired("Bandit", null)))
    }

    @Test fun speakersOnlyGetSound() {
        val speaker = PairedAccess.audit(paired("JBL Flip 6", BtClass.LOUDSPEAKER, 0x110B, 0x110E))
        assertEquals(setOf(PairedRight.Audio), speaker.rights)
        assertEquals(CheckLevel.Good, speaker.worst)
        assertEquals(S(R.string.pa_audio_title), speaker.checks.single().title)
        // Earbuds also take calls: nothing to fix, but more than sound.
        val buds = PairedAccess.audit(paired("Pixel Buds Pro 2", BtClass.HEADSET, 0x110B, 0x110E, 0x111E, 0x184E))
        assertEquals(setOf(PairedRight.Calls, PairedRight.Audio), buds.rights)
        assertEquals(CheckLevel.Info, buds.worst)
        assertEquals(listOf(S(R.string.pa_calls_title)), buds.checks.map { it.title })
    }

    @Test fun unknownDevicesAskToBeChecked() {
        val unknown = PairedAccess.audit(paired("XQ-7", null))
        assertTrue(unknown.rights.isEmpty())
        val check = unknown.checks.single()
        assertEquals(CheckLevel.Info, check.level)
        assertEquals(S(R.string.pa_unknown_title), check.title)
        assertEquals(S(R.string.pa_forget_fix), check.fix)
        // Tethering and file transfer are told, without alarm.
        val laptop = PairedAccess.audit(paired("ThinkPad", 0x010C, 0x1115))
        assertEquals(setOf(PairedRight.Files, PairedRight.Internet), laptop.rights)
        assertEquals(CheckLevel.Info, laptop.worst)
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
