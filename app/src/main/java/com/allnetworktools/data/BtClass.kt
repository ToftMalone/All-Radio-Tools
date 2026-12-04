package com.allnetworktools.data

import com.allnetworktools.R
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.util.S
import java.util.UUID

/** The Bluetooth class of device (what a classic device says it is) and the 16-bit service UUIDs. */
object BtClass {
    const val COMPUTER = 0x0100
    const val PHONE = 0x0200
    const val AUDIO_VIDEO = 0x0400
    const val PERIPHERAL = 0x0500
    const val IMAGING = 0x0600
    const val WEARABLE = 0x0700
    const val HEALTH = 0x0900

    const val HEADSET = 0x0404
    const val HANDSFREE = 0x0408
    const val LOUDSPEAKER = 0x0414
    const val PORTABLE_AUDIO = 0x041C
    const val CAR_AUDIO = 0x0420
    const val HIFI_AUDIO = 0x0428
    const val VIDEO_MONITOR = 0x0438
    const val VIDEO_DISPLAY_AND_LOUDSPEAKER = 0x043C

    /** The service bits of a class ([android.bluetooth.BluetoothClass.Service]). */
    object Service {
        const val NETWORKING = 0x020000
        const val OBJECT_TRANSFER = 0x100000
        const val AUDIO = 0x200000
        const val TELEPHONY = 0x400000
        val all = listOf(0x010000, NETWORKING, 0x040000, 0x080000, OBJECT_TRANSFER, AUDIO, TELEPHONY, 0x800000)
    }

    fun major(deviceClass: Int) = deviceClass and 0x1F00

    /** Icon and kind of a device from its class of device; a generic device when it gave none. */
    fun describe(deviceClass: Int?): Pair<String, String> {
        val c = deviceClass ?: return Sym.Bluetooth to S(R.string.device_2)
        return when (major(c)) {
            AUDIO_VIDEO -> when (c) {
                LOUDSPEAKER, PORTABLE_AUDIO, HIFI_AUDIO -> Sym.Speaker to S(R.string.speaker)
                CAR_AUDIO, HANDSFREE -> Sym.DirectionsCar to S(R.string.car)
                VIDEO_DISPLAY_AND_LOUDSPEAKER, VIDEO_MONITOR -> Sym.Tv to S(R.string.display)
                else -> Sym.Headphones to "Audio"
            }
            WEARABLE, HEALTH -> Sym.Watch to S(R.string.watch)
            PERIPHERAL -> when {
                c and 0x40 != 0 -> Sym.Keyboard to S(R.string.keyboard)
                c and 0x80 != 0 -> Sym.Mouse to S(R.string.mouse)
                else -> Sym.Gamepad to S(R.string.peripheral)
            }
            COMPUTER -> Sym.Laptop to S(R.string.computer)
            PHONE -> Sym.Smartphone to S(R.string.phone)
            IMAGING -> Sym.Print to S(R.string.printer)
            else -> Sym.Bluetooth to S(R.string.device_2)
        }
    }

    private const val BASE = "-0000-1000-8000-00805f9b34fb"

    /** 0x112E for 0000112e-0000-1000-8000-00805f9b34fb; null for a UUID outside the Bluetooth base. */
    fun uuid16(u: UUID): Int? {
        val s = u.toString().lowercase()
        if (!s.startsWith("0000") || !s.endsWith(BASE)) return null
        return s.substring(4, 8).toIntOrNull(16)
    }
}
