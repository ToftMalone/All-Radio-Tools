package com.allnetworktools.data.sdr

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import com.allnetworktools.util.DebugLog

/**
 * A HackRF under a PortaPack running Mayhem: on USB it is a serial port, not a radio, until "HackRF" is chosen on its
 * screen, and again after each of its restarts. Its serial port takes commands, one of which, `hackrf`, does the same
 * (portapack-mayhem/mayhem-firmware, usb_serial_shell.cpp): it then leaves the bus and comes back as a HackRF.
 */
object PortaPack {
    private const val PID = 0x6018

    fun isMayhem(d: UsbDevice) = d.vendorId == HackRf.VID && d.productId == PID

    /** Its serial port. */
    interface Port {
        /** Says that a terminal is there: Mayhem starts its command line then. */
        fun connect(): Boolean
        fun write(text: String): Boolean
        /** What came within [timeoutMs], empty when nothing did. */
        fun read(timeoutMs: Int): String
    }

    /** Sends the command, once the command line answers; false when it never does. */
    fun switch(port: Port, tries: Int = TRIES): Boolean {
        if (!port.connect()) return false
        var said = ""
        repeat(tries) {
            // An empty line: it clears what an earlier program may have left typed, and brings the prompt.
            port.write("\r")
            repeat(3) {
                said = (said + port.read(READ_MS)).takeLast(200)
                if (PROMPT in said) {
                    if (!port.write("hackrf\r")) return false
                    // Its echo is read, or the PortaPack would wait for that; it is gone right after.
                    repeat(3) { port.read(READ_MS) }
                    return true
                }
            }
        }
        return false
    }

    /** Puts [device] in HackRF mode; the caller has USB access. Takes up to some seconds. */
    fun toHackRf(manager: UsbManager, device: UsbDevice): Boolean {
        val ifaces = (0 until device.interfaceCount).map(device::getInterface)
        val data = ifaces.firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA } ?: return false
        val comm = ifaces.firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_COMM } ?: return false
        fun bulk(i: UsbInterface, dir: Int): UsbEndpoint? = (0 until i.endpointCount).map(i::getEndpoint).firstOrNull { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == dir }
        val epIn = bulk(data, UsbConstants.USB_DIR_IN) ?: return false
        val epOut = bulk(data, UsbConstants.USB_DIR_OUT) ?: return false
        val conn = manager.openDevice(device) ?: return false
        try {
            if (!conn.claimInterface(comm, true) || !conn.claimInterface(data, true)) return false
            val buf = ByteArray(512)
            return switch(object : Port {
                // SET_CONTROL_LINE_STATE: terminal ready.
                override fun connect() = conn.controlTransfer(0x21, 0x22, 3, comm.id, null, 0, 500) >= 0
                override fun write(text: String) = text.toByteArray().let { conn.bulkTransfer(epOut, it, it.size, 500) == it.size }
                override fun read(timeoutMs: Int): String {
                    val n = conn.bulkTransfer(epIn, buf, buf.size, timeoutMs)
                    return if (n > 0) String(buf, 0, n, Charsets.ISO_8859_1) else ""
                }
            })
        } finally {
            runCatching { conn.releaseInterface(data); conn.releaseInterface(comm) }
            conn.close()
        }
    }

    private const val PROMPT = "ch>"
    private const val READ_MS = 300
    /** About ten seconds: plugged in, it may still be starting. */
    private const val TRIES = 10
}

/** When to switch the PortaPacks plugged in: at once, but once for each plug, and not for ever when one keeps restarting. */
class PortaPackPolicy {
    enum class Act { Nothing, AskAccess, Switch }

    private var at: String? = null
    private var sinceMs = 0L
    private var asked = false
    private var done = false
    private var looked = false
    private val switches = ArrayDeque<Long>()

    /** [place]: where a PortaPack in Mayhem is on the bus, null for none; [access]: Android lets the app use it. */
    fun look(place: String?, access: Boolean, nowMs: Long): Act {
        val first = !looked
        looked = true
        if (place != at) {
            at = place; sinceMs = nowMs; done = false
            // Plugged in while the app runs, Android itself offers to open it, which gives access: no second question
            // over that one, unless nothing came of it.
            asked = false
            if (first) sinceMs = nowMs - ASK_MS
        }
        if (place == null || done) return Act.Nothing
        if (!access) {
            if (asked || nowMs - sinceMs < ASK_MS) return Act.Nothing
            asked = true
            return Act.AskAccess
        }
        done = true
        while (switches.isNotEmpty() && nowMs - switches.first() > WINDOW_MS) switches.removeFirst()
        if (switches.size >= MOST) { DebugLog.w("SDR", "The PortaPack keeps coming back to Mayhem: left there"); return Act.Nothing }
        switches.addLast(nowMs)
        return Act.Switch
    }

    private companion object {
        const val ASK_MS = 15_000L
        const val WINDOW_MS = 60_000L
        const val MOST = 3
    }
}
