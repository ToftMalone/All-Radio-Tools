// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Kristijonas Adomaitis and OnAir contributors
// Ported to Kotlin from OnAir SDR (https://on-air.dev) and changed for All Radio Tools, 2026.

package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * LoRaWAN (LoRa Alliance TS001): what a device's uplink says in the clear around its encrypted payload: message type,
 * the device address (which names the network), frame counter, port; and for a join request the device and join EUIs.
 */
object LoraWan {
    enum class Type { JoinRequest, JoinAccept, UnconfirmedUp, UnconfirmedDown, ConfirmedUp, ConfirmedDown, Rejoin, Proprietary }

    data class Frame(
        val type: Type,
        /** Device address (data frames), as usually written: most significant byte first. */
        val devAddr: Int?,
        val fCnt: Int?,
        val fPort: Int?,
        val payloadLen: Int,
        val adr: Boolean,
        val ack: Boolean,
        val devEui: String?,
        val joinEui: String?,
        /** The MAC commands of FOpts, sent in the clear in LoRaWAN 1.0 (encrypted in 1.1: then they do not parse). */
        val mac: List<Mac> = emptyList(),
    ) {
        val uplink get() = type == Type.JoinRequest || type == Type.UnconfirmedUp || type == Type.ConfirmedUp || type == Type.Rejoin
    }

    /**
     * One MAC command (TS001 5): [name] as the specification calls it; DevStatusAns gives the battery (0 external
     * power, 1 to 254 the level, 255 unknown) and the demodulation margin (dB), LinkCheckAns the margin and how many
     * gateways heard the device.
     */
    data class Mac(val cid: Int, val name: String, val battery: Int? = null, val margin: Int? = null, val gateways: Int? = null)

    private val UP_LEN = mapOf(0x02 to 0, 0x03 to 1, 0x04 to 0, 0x05 to 1, 0x06 to 2, 0x07 to 1, 0x08 to 0, 0x09 to 0, 0x0A to 1, 0x0D to 0)
    private val DOWN_LEN = mapOf(0x02 to 2, 0x03 to 4, 0x04 to 1, 0x05 to 4, 0x06 to 0, 0x07 to 5, 0x08 to 1, 0x09 to 1, 0x0A to 4, 0x0D to 5)
    private val NAMES = mapOf(0x02 to "LinkCheck", 0x03 to "LinkADR", 0x04 to "DutyCycle", 0x05 to "RXParamSetup", 0x06 to "DevStatus", 0x07 to "NewChannel",
        0x08 to "RXTimingSetup", 0x09 to "TxParamSetup", 0x0A to "DlChannel", 0x0D to "DeviceTime")

    /** The MAC commands of [b] (FOpts); empty when they do not parse as a whole (encrypted or unknown). */
    fun macCommands(b: ByteArray, from: Int, n: Int, uplink: Boolean): List<Mac> {
        val out = ArrayList<Mac>()
        var i = from
        while (i < from + n) {
            val cid = b[i].toInt() and 0xFF
            val len = (if (uplink) UP_LEN[cid] else DOWN_LEN[cid]) ?: return emptyList()
            if (i + 1 + len > from + n) return emptyList()
            fun u(k: Int) = b[i + 1 + k].toInt() and 0xFF
            val name = NAMES.getValue(cid) + if (uplink) (if (cid == 0x02 || cid == 0x0D) "Req" else "Ans") else (if (cid == 0x02 || cid == 0x0D) "Ans" else "Req")
            out += when {
                uplink && cid == 0x06 -> Mac(cid, name, battery = u(0), margin = (u(1) and 0x3F).let { if (it >= 32) it - 64 else it })
                !uplink && cid == 0x02 -> Mac(cid, name, margin = u(0), gateways = u(1))
                else -> Mac(cid, name)
            }
            i += 1 + len
        }
        return out
    }

    private fun le(b: ByteArray, o: Int, n: Int): Long { var v = 0L; for (i in n - 1 downTo 0) v = (v shl 8) or (b[o + i].toLong() and 0xFF); return v }

    /** Null when the frame cannot be LoRaWAN (wrong major version, too short for its type). */
    fun parse(p: ByteArray): Frame? {
        if (p.size < 12) return null
        val mhdr = p[0].toInt() and 0xFF
        if (mhdr and 3 != 0) return null
        val type = Type.entries[mhdr shr 5]
        return when (type) {
            Type.JoinRequest -> if (p.size != 23) null else Frame(type, null, null, null, 0, false, false, "%016X".format(le(p, 9, 8)), "%016X".format(le(p, 1, 8)))
            Type.JoinAccept, Type.Rejoin, Type.Proprietary -> Frame(type, null, null, null, p.size - 5, false, false, null, null)
            else -> {
                val fctrl = p[5].toInt() and 0xFF
                val foptsLen = fctrl and 15
                val rest = p.size - 8 - foptsLen - 4
                if (rest < 0) return null
                val port = if (rest > 0) p[8 + foptsLen].toInt() and 0xFF else null
                val up = type == Type.UnconfirmedUp || type == Type.ConfirmedUp
                Frame(type, le(p, 1, 4).toInt(), le(p, 6, 2).toInt(), port, maxOf(0, rest - 1), fctrl and 0x80 != 0, fctrl and 0x20 != 0, null, null, macCommands(p, 8, foptsLen, up))
            }
        }
    }

    private class Net(val subnet: Long, val bits: Int, val name: String)

    /**
     * The networks that hold a NetID, by the device address range it gives them (LoRa Alliance NetID allocation,
     * June 2022: NetID types 0, 3, 6 and 7). Helium's first addresses (48000000/7) predate its NetIDs.
     */
    private val nets = listOf(
        Net(0x04000000L, 7, "Actility"),
        Net(0x06000000L, 7, "Proximus"),
        Net(0x08000000L, 7, "Swisscom"),
        Net(0x0E000000L, 7, "Bouygues Telecom"),
        Net(0x10000000L, 7, "Orbiwise"),
        Net(0x12000000L, 7, "Senet"),
        Net(0x14000000L, 7, "KPN"),
        Net(0x16000000L, 7, "Everynet"),
        Net(0x1A000000L, 7, "SK Telecom"),
        Net(0x1C000000L, 7, "SagemCom"),
        Net(0x1E000000L, 7, "Orange"),
        Net(0x20000000L, 7, "A2A Smart City"),
        Net(0x24000000L, 7, "Kerlink"),
        Net(0x26000000L, 7, "The Things Network"),
        Net(0x2A000000L, 7, "Cisco Systems"),
        Net(0x2E000000L, 7, "MultiTech Systems"),
        Net(0x30000000L, 7, "Loriot"),
        Net(0x32000000L, 7, "NNNCo"),
        Net(0x3E000000L, 7, "Axatel"),
        Net(0x44000000L, 7, "Comcast"),
        Net(0x46000000L, 7, "Ventia"),
        Net(0x60000000L, 7, "SoftBank"),
        Net(0x6A000000L, 7, "Tencent"),
        Net(0x6C000000L, 7, "Netze BW GmbH"),
        Net(0x6E000000L, 7, "Tektelic"),
        Net(0x70000000L, 7, "Charter Communications"),
        Net(0x72000000L, 7, "Amazon"),
        Net(0xE0020000L, 15, "Digita"),
        Net(0xE0040000L, 15, "Netmore"),
        Net(0xE0060000L, 15, "QuaeNet Inc."),
        Net(0xE0080000L, 15, "eleven-x"),
        Net(0xE00A0000L, 15, "IoT Network AS"),
        Net(0xE00E0000L, 15, "EDF"),
        Net(0xE0100000L, 15, "Unidata"),
        Net(0xE0140000L, 15, "Öresundskraft"),
        Net(0xE01C0000L, 15, "Spark"),
        Net(0xE0200000L, 15, "Senet"),
        Net(0xE0260000L, 15, "Actility"),
        Net(0xE0280000L, 15, "Kerlink"),
        Net(0xE02C0000L, 15, "Cisco"),
        Net(0xE02E0000L, 15, "Schneider Electric"),
        Net(0xE0300000L, 15, "Minol ZENNER Connect GmbH"),
        Net(0xE0340000L, 15, "NEC Corporation"),
        Net(0xE0360000L, 15, "Tencent"),
        Net(0xE0380000L, 15, "MachineQ/Comcast"),
        Net(0xE03A0000L, 15, "NTT"),
        Net(0xE03E0000L, 15, "KPN"),
        Net(0xE0400000L, 15, "Spectrum"),
        Net(0xE0420000L, 15, "Microshare Inc."),
        Net(0xE0480000L, 15, "Netze BW GmbH"),
        Net(0xE04A0000L, 15, "Tektelic"),
        Net(0xE04E0000L, 15, "Birdz"),
        Net(0xE0500000L, 15, "Charter Communications"),
        Net(0xE0520000L, 15, "Machines Talk"),
        Net(0xE0540000L, 15, "Neptune Technology Group"),
        Net(0xE0560000L, 15, "Amazon"),
        Net(0xE0580000L, 15, "myDevices"),
        Net(0xE05A0000L, 15, "Helium (DeWi)"),
        Net(0xE05C0000L, 15, "Eutelsat S.A."),
        Net(0xFC000800L, 22, "ResIOT"),
        Net(0xFC000C00L, 22, "SYSDEV"),
        Net(0xFC001400L, 22, "Macnica"),
        Net(0xFC002000L, 22, "Definium Technologies"),
        Net(0xFC002800L, 22, "SenseWay"),
        Net(0xFC002C00L, 22, "3S"),
        Net(0xFC003400L, 22, "Packetworx"),
        Net(0xFC003C00L, 22, "Antenna Hungaria Co"),
        Net(0xFC004800L, 22, "Netmore"),
        Net(0xFC004C00L, 22, "Lyse AS"),
        Net(0xFC005000L, 22, "VTC Digicom"),
        Net(0xFC005400L, 22, "Machines Talk"),
        Net(0xFC005800L, 22, "Schneider Electric"),
        Net(0xFC005C00L, 22, "Connexin"),
        Net(0xFC006000L, 22, "Minol ZENNER Connect GmbH"),
        Net(0xFC006400L, 22, "Telekom Srbija"),
        Net(0xFC006800L, 22, "REQUEA"),
        Net(0xFC006C00L, 22, "Sensor Network Services"),
        Net(0xFC007400L, 22, "Boston Networks Limited"),
        Net(0xFC007C00L, 22, "mcf88 SRL"),
        Net(0xFC008000L, 22, "NEC Corporation"),
        Net(0xFC008400L, 22, "Hiber"),
        Net(0xFC009000L, 22, "NTT"),
        Net(0xFC009400L, 22, "ICFOSS"),
        Net(0xFC00A000L, 22, "Lacuna Space"),
        Net(0xFC00A400L, 22, "Andorra Telecom"),
        Net(0xFC00A800L, 22, "Xiamen Milesight IoT Co., Ltd."),
        Net(0xFC00AC00L, 22, "Grenoble Alps University"),
        Net(0xFC00B800L, 22, "Spectrum"),
        Net(0xFC00BC00L, 22, "Afnic"),
        Net(0xFC00C800L, 22, "Microshare Inc."),
        Net(0xFC00CC00L, 22, "HEIG-VD"),
        Net(0xFC00DC00L, 22, "Alperia Fiber"),
        Net(0xFC00E000L, 22, "First Snow Co., Ltd"),
        Net(0xFC00E400L, 22, "Acklio"),
        Net(0xFC00E800L, 22, "Vutility"),
        Net(0xFC00EC00L, 22, "Meshed Pty Ltd"),
        Net(0xFC00F000L, 22, "Birdz"),
        Net(0xFC00F400L, 22, "Arthur D Riley & Co Ltd"),
        Net(0xFC00F800L, 22, "Komro GmbH"),
        Net(0xFC00FC00L, 22, "RSAWEB"),
        Net(0xFC010000L, 22, "Ceske Radiokomunikace"),
        Net(0xFC010400L, 22, "CM Systems LLC"),
        Net(0xFC010800L, 22, "MIOT Melita.io Technology GmbH"),
        Net(0xFC010C00L, 22, "PROESYS S.r.l."),
        Net(0xFC011000L, 22, "MeWe, Inc"),
        Net(0xFC011400L, 22, "Alpha-Omega Technology GmbH & Co. KG"),
        Net(0xFC011800L, 22, "Mayflower Smart Control"),
        Net(0xFC011C00L, 22, "VEGA Grieshaber KG"),
        Net(0xFC012000L, 22, "Afghan Wireless Communication Company"),
        Net(0xFC012400L, 22, "API-K"),
        Net(0xFC012800L, 22, "Decstream LLC"),
        Net(0xFC012C00L, 22, "Nova Track Ltd"),
        Net(0xFC013000L, 22, "IMT Atlantique"),
        Net(0xFC013400L, 22, "Machines Talk"),
        Net(0xFC013800L, 22, "Yosensi Sp. z o.o."),
        Net(0xFC013C00L, 22, "The IoT Solutions"),
        Net(0xFC014000L, 22, "Neptune Technology Group"),
        Net(0xFC014400L, 22, "myDevices"),
        Net(0xFC014800L, 22, "Savoie Mont Blanc University"),
        Net(0xFC014C00L, 22, "Helium (DeWi)"),
        Net(0xFC015000L, 22, "X-Telia Group Inc"),
        Net(0xFC015400L, 22, "Deviceroy"),
        Net(0xFC015800L, 22, "Eutelsat S.A."),
        Net(0xFC015C00L, 22, "Bejing Dingtek Technology Corp. Ltd"),
        Net(0xFC016000L, 22, "The Things Network"),
        Net(0xFC016400L, 22, "Quandify AB"),
        Net(0xFC016800L, 22, "Hutchison Drei Austria GmbH"),
        Net(0xFC016C00L, 22, "Agrology, PBC"),
        Net(0xFC017000L, 22, "mhascaro GmbH"),
        Net(0xFC017400L, 22, "Log5 Data"),
        Net(0xFC017800L, 22, "Citysens GmbH"),
        Net(0xFE001000L, 21, "Techtenna b.v."),
        Net(0xFE001800L, 21, "LNX Solutions"),
        Net(0xFE002000L, 21, "Cometa Sas"),
        Net(0xFE002800L, 21, "Senwize B.V."),
        Net(0x48000000L, 7, "Helium"),
    )

    /** The network that gave out a device address, when its range is in the LoRa Alliance's allocation table. */
    fun network(devAddr: Int): String? {
        val a = devAddr.toLong() and 0xFFFFFFFFL
        return nets.firstOrNull { (a ushr (32 - it.bits)) == (it.subnet ushr (32 - it.bits)) }?.name
    }

    /** The NwkID of a type 0 address (6 bits), shown when the network is not known. */
    fun nwkId(devAddr: Int) = if (devAddr ushr 31 == 0) (devAddr ushr 25) and 0x3F else null
}

/**
 * Sigfox uplink frames (EP-SPECS Rev. 1.3, the public radio specification): 19 preamble bits, a 13-bit frame type that
 * gives the container size and the frame's rank among three repetitions, then the container (length indicator,
 * message counter, device ID, payload, authentication) and a CRC, convolution-coded by rank. The authentication needs
 * the device's secret key and is never checked. Ported from OnAir (core/src/sigfox, GPL-3.0-or-later).
 */
object Sigfox {
    const val PREAMBLE = 19
    const val FT_BITS = 13

    class FrameType(val ft: Int, val container: Int, val rank: Int, val control: Boolean)
    val types = listOf(
        FrameType(0x006B, 8, 1, false), FrameType(0x06E0, 8, 2, false), FrameType(0x0034, 8, 3, false),
        FrameType(0x008D, 9, 1, false), FrameType(0x00D2, 9, 2, false), FrameType(0x0302, 9, 3, false),
        FrameType(0x035F, 12, 1, false), FrameType(0x0598, 12, 2, false), FrameType(0x05A3, 12, 3, false),
        FrameType(0x0611, 16, 1, false), FrameType(0x06BF, 16, 2, false), FrameType(0x072C, 16, 3, false),
        FrameType(0x094C, 20, 1, false), FrameType(0x0971, 20, 2, false), FrameType(0x0997, 20, 3, false),
        FrameType(0x0F67, 16, 1, true), FrameType(0x0FC9, 16, 2, true), FrameType(0x11BE, 16, 3, true),
    )

    fun typeOf(ft: Int, maxErrors: Int): FrameType? {
        val d = types.map { Integer.bitCount((it.ft xor ft) and 0x1FFF) }
        val best = d.min()
        if (best > maxErrors || d.count { it == best } > 1) return null
        return types[d.indexOf(best)]
    }

    /** Payload bytes for a container and length indicator; -1 when invalid; -2 for a one-bit message. */
    fun payloadBytes(container: Int, li: Int) = when (container) {
        8 -> if (li == 0) 0 else if (li >= 2) -2 else -1
        9 -> if (li == 0) 1 else -1
        12 -> when (li) { 2 -> 2; 1 -> 3; 0 -> 4; else -> -1 }
        16 -> 8 - li
        20 -> 12 - li
        else -> -1
    }

    fun crc16(b: IntArray): Int {
        var r = 0
        for (v in b) { r = r xor (v shl 8); repeat(8) { r = if (r and 0x8000 != 0) (r shl 1) xor 0x1021 else r shl 1 }; r = r and 0xFFFF }
        return r xor 0xFFFF
    }

    fun convEncode(bits: IntArray, rank: Int): IntArray {
        if (rank <= 1) return bits
        var s1 = 0; var s2 = 0
        return IntArray(bits.size) { i -> val o = (bits[i] xor (if (rank == 2) s1 else 0) xor s2) and 1; s2 = s1; s1 = bits[i]; o }
    }

    fun convDecode(bits: IntArray, rank: Int): IntArray {
        if (rank <= 1) return bits
        var s1 = 0; var s2 = 0
        return IntArray(bits.size) { i -> val o = (bits[i] xor (if (rank == 2) s1 else 0) xor s2) and 1; s2 = s1; s1 = o; o }
    }

    data class Uplink(val id: Int, val counter: Int, val payload: ByteArray, val singleBit: Boolean, val bitValue: Boolean, val downlinkRequest: Boolean, val rank: Int, val control: Boolean) {
        val idHex get() = "%08X".format(id)
    }

    /** Bits of a frame (tests): made-up authentication bytes, since real ones need the device key. */
    fun buildFrame(id: Int, counter: Int, payload: ByteArray, rank: Int, downlinkRequest: Boolean = false): IntArray {
        val n = payload.size
        var container = 0
        var li = 0
        loop@ for (c in intArrayOf(8, 9, 12, 16, 20)) for (l in 0 until 4) if (payloadBytes(c, l) == n) { container = c; li = l; break@loop }
        val c = ArrayList<Int>()
        c += (li shl 6) or ((if (downlinkRequest) 1 else 0) shl 5) or ((counter shr 8) and 15)
        c += counter and 0xFF
        for (k in 0 until 4) c += (id ushr (8 * k)) and 0xFF
        payload.forEach { c += it.toInt() and 0xFF }
        while (c.size < container) c += (c.size * 73 + id) and 0xFF
        val crc = crc16(c.toIntArray())
        val content = ArrayList<Int>()
        for (v in c) for (i in 7 downTo 0) content += (v shr i) and 1
        for (i in 15 downTo 0) content += (crc shr i) and 1
        val ft = types.first { it.container == container && it.rank == rank && !it.control }.ft
        return IntArray(PREAMBLE) { if (it % 2 == 0) 1 else 0 } + IntArray(FT_BITS) { (ft shr (FT_BITS - 1 - it)) and 1 } + convEncode(content.toIntArray(), rank)
    }

    /** Reads a frame whose frame type starts at [pos]; null unless the CRC matches. */
    fun parse(bits: IntArray, pos: Int): Uplink? {
        if (pos + FT_BITS > bits.size) return null
        var ft = 0
        for (i in 0 until FT_BITS) ft = (ft shl 1) or bits[pos + i]
        val f = typeOf(ft, 1) ?: return null
        val n = 8 * f.container + 16
        if (pos + FT_BITS + n > bits.size) return null
        val d = convDecode(bits.copyOfRange(pos + FT_BITS, pos + FT_BITS + n), f.rank)
        val c = IntArray(f.container) { i -> var v = 0; for (k in 0 until 8) v = (v shl 1) or d[8 * i + k]; v }
        var crc = 0
        for (k in 0 until 16) crc = (crc shl 1) or d[8 * f.container + k]
        if (crc16(c) != crc) return null
        val li = c[0] shr 6
        val p = payloadBytes(f.container, li)
        if (p == -1) return null
        val id = c[2] or (c[3] shl 8) or (c[4] shl 16) or (c[5] shl 24)
        val payload = if (p > 0) ByteArray(p) { c[6 + it].toByte() } else ByteArray(0)
        return Uplink(id, ((c[0] and 15) shl 8) or c[1], payload, p == -2, p == -2 && li and 1 == 1, (c[0] shr 5) and 1 == 1, f.rank, f.control)
    }
}

/** What the 868 MHz band gave: a LoRa frame on a channel, or a Sigfox uplink. */
sealed class LpwanEvent {
    class Lora(val hz: Long, val sf: Int, val frame: LoraFrame, val lorawan: LoraWan.Frame?, val downlink: Boolean = false) : LpwanEvent()
    class SigfoxUp(val hz: Double, val up: Sigfox.Uplink) : LpwanEvent()
}

/**
 * HackRF bytes at 2 MS/s in, LoRa frames and Sigfox uplinks out.
 *
 * - Narrow ([wide] false): 868.3 MHz at +fs/4, brought down to 1 MS/s; the three LoRaWAN channels every EU868 device
 *   uses (868.1, 868.3, 868.5 MHz, 125 kHz) and the Sigfox macro channel (868.034 to 868.226 MHz).
 * - Wide: 2 MS/s centred on [WIDE_CENTRE_HZ] (867.8 MHz, between two channels), for the five more channels The Things
 *   Network, Orange and most EU868 networks add (867.1 to 867.9 MHz): devices hop over all eight, so the narrow mode
 *   hears about three frames in eight of theirs. Each channel first halves the rate with a short filter.
 *
 * Every channel goes to LoRa receivers for SF7 to SF12, Sigfox to its receiver at 200 kS/s. The channels and Sigfox are
 * independent and run on a small pool of threads (on one core the narrow mode is barely twice real time on a desktop,
 * so a phone could fall behind and drop buffers); their events are handed to [onEvent] on the caller's thread, in
 * order, once each block is done.
 */
class LpwanReceiver(val wide: Boolean = false, private val downlinks: Boolean = false, private val onEvent: (LpwanEvent) -> Unit) {
    private val threads = minOf(if (wide) 6 else 4, Runtime.getRuntime().availableProcessors())
    private val pool: java.util.concurrent.ExecutorService? = if (threads < 2) null else
        java.util.concurrent.Executors.newFixedThreadPool(threads) { r -> Thread(r, "lpwan-dsp").apply { isDaemon = true } }
    private val d1 = Decimator(2, 450_000.0 / 2_000_000.0, 32)
    private val rate = if (wide) 2_000_000.0 else 1_000_000.0
    private val centre = if (wide) WIDE_CENTRE_HZ else CENTRE_HZ
    private val re = FloatArray(131072 + 8)
    private val im = FloatArray(re.size)

    private inner class Mixer(offHz: Double, decim: Int, cutoffHz: Double, taps: Int) {
        /** In the wide mode, a short first stage to 1 MS/s: only what folds onto the channel must go. */
        val pre = if (wide) FloatDecimator(2, 200_000.0 / 2_000_000.0, 16) else null
        val dec = FloatDecimator(decim, cutoffHz / 1_000_000.0, taps)
        private val sr = cos(-2 * PI * offHz / rate)
        private val sj = sin(-2 * PI * offHz / rate)
        private var pr = 1.0
        private var pi = 0.0
        val mr = FloatArray(re.size)
        val mi = FloatArray(re.size)
        val hr = FloatArray(re.size)
        val hi = FloatArray(re.size)
        val or = FloatArray(re.size)
        val oi = FloatArray(re.size)
        fun run(k: Int): Int {
            var p = pr; var q = pi
            for (i in 0 until k) {
                mr[i] = (re[i] * p - im[i] * q).toFloat(); mi[i] = (re[i] * q + im[i] * p).toFloat()
                val n = p * sr - q * sj; q = p * sj + q * sr; p = n
            }
            val g = 1 / hypot(p, q); pr = p * g; pi = q * g
            val f = pre ?: return dec.process(mr, mi, k, or, oi)
            val h = f.process(mr, mi, k, hr, hi)
            return dec.process(hr, hi, h, or, oi)
        }
    }

    private inner class Channel(val hz: Long) {
        val events = ArrayList<LpwanEvent>()
        val mixer = Mixer((hz - centre).toDouble(), 4, 77_500.0, 96) // steep: the next channel, 200 kHz away, must not fold in; room for a sender 20 ppm off
        val rx = (7..12).map { sf -> LoraReceiver(sf, 125_000.0, hz.toDouble()) { f -> events += LpwanEvent.Lora(hz, sf, f, if (f.crcOk) LoraWan.parse(f.payload) else null) } }
        // Gateway downlinks (RX1, on the uplink's channel) send their chirps the other way: the same receivers on the conjugate.
        // Their header has no CRC, so only frames that parse as downlinks are kept.
        val down = if (!downlinks) emptyList() else (7..12).map { sf ->
            LoraReceiver(sf, 125_000.0, hz.toDouble()) { f ->
                val w = LoraWan.parse(f.payload)
                if (w != null && !w.uplink && w.type != LoraWan.Type.Proprietary) events += LpwanEvent.Lora(hz, sf, f, w, downlink = true)
            }
        }
        private val ci = if (downlinks) FloatArray(re.size) else FloatArray(0)
        fun run(k: Int) {
            val n = mixer.run(k)
            for (r in rx) r.feed(mixer.or, mixer.oi, n)
            if (down.isNotEmpty()) {
                for (i in 0 until n) ci[i] = -mixer.oi[i]
                for (r in down) r.feed(mixer.or, ci, n)
            }
        }
    }

    val channelsHz = if (wide) LORAWAN_WIDE_HZ else LORAWAN_HZ
    private val channels = channelsHz.map { Channel(it) }
    private val sigMixer = Mixer(SIGFOX_HZ - centre, 5, 100_000.0, 48)
    private val sigEvents = ArrayList<LpwanEvent>()
    val sigfox = SigfoxReceiver(200_000.0) { up, f -> sigEvents += LpwanEvent.SigfoxUp(SIGFOX_HZ + f, up) }
    val lora get() = channels.flatMap { it.rx }
    private val jobs: List<(Int) -> Unit> = channels.map { c -> { k: Int -> c.run(k) } } + { k: Int -> sigfox.feed(sigMixer.or, sigMixer.oi, sigMixer.run(k)) }

    /** Stops the worker threads (they are daemons, so this only frees them sooner). */
    fun close() { pool?.shutdown() }

    fun feed(buf: ByteArray, len: Int) {
        var off = 0
        while (off < len) {
            val m = minOf(2 * 2 * 65536, len - off)
            val k = if (wide) {
                val n = m / 2
                for (i in 0 until n) { re[i] = buf[off + 2 * i].toFloat(); im[i] = buf[off + 2 * i + 1].toFloat() }
                n
            } else d1.process(buf.copyOfRange(off, off + m), m, re, im, 0)
            feedFloat(k)
            off += m
        }
    }

    private fun feedFloat(k: Int) {
        val p = pool
        if (p == null || p.isShutdown) jobs.forEach { it(k) }
        else p.invokeAll(jobs.map { j -> java.util.concurrent.Callable { j(k) } }).forEach { it.get() }
        for (c in channels) { c.events.forEach(onEvent); c.events.clear() }
        sigEvents.forEach(onEvent); sigEvents.clear()
    }

    /** Samples at 1 MS/s centred on 868.3 MHz (tests). */
    fun feedComplex(r: FloatArray, i: FloatArray, n: Int) {
        var off = 0
        while (off < n) {
            val m = minOf(65536, n - off)
            System.arraycopy(r, off, re, 0, m); System.arraycopy(i, off, im, 0, m)
            feedFloat(m)
            off += m
        }
    }

    companion object {
        const val SAMPLE_RATE = 2_000_000
        const val CENTRE_HZ = 868_300_000L
        val LORAWAN_HZ = listOf(868_100_000L, 868_300_000L, 868_500_000L)
        /** The eight uplink channels of The Things Network's and most operators' EU868 plans. */
        val LORAWAN_WIDE_HZ = listOf(867_100_000L, 867_300_000L, 867_500_000L, 867_700_000L, 867_900_000L) + LORAWAN_HZ
        const val WIDE_CENTRE_HZ = 867_800_000L
        const val SIGFOX_HZ = 868_130_000.0
    }
}
