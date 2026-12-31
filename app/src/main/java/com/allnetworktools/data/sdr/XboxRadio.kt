package com.allnetworktools.data.sdr

/** The state of a controller's buttons, however it was learnt: sticks from -1 to 1 (right and down positive), triggers from 0 to 1. */
data class PadState(
    val buttons: Set<PadButton> = emptySet(),
    val leftX: Float = 0f, val leftY: Float = 0f, val rightX: Float = 0f, val rightY: Float = 0f,
    val leftTrigger: Float = 0f, val rightTrigger: Float = 0f,
)

/** The buttons of a controller by where they are, as every make places the same ones. */
enum class PadButton { South, East, West, North, Up, Down, Left, Right, L1, R1, L2, R2, L3, R3, Select, Start, Home, Share }

/**
 * Xbox One and Series controllers on their console, or on the "Xbox Wireless Adapter" of a PC: Wi-Fi frames, in a network
 * of their own. The console sends beacons carrying a Microsoft element, in 802.11a at 6 Mbit/s; the controller answers in
 * 802.11n at 6.5 Mbit/s, some 125 times a second even with nothing pressed, in data frames, empty or holding GIP packets ("Game Input Protocol"), encrypted (AES-CCMP) once the two have recognised each other. Addresses are never
 * encrypted. Frame facts from the Linux driver xone, by Severin von Wnuck-Lipinski, and from the captures of a controller
 * and its adapter published by Alfred Krohmer.
 */
object XboxRadio {
    /**
     * The channels adapters choose from (xone), then the others Xbox controllers are approved for (FCC C3K1537 and
     * C3K1914: 5260 to 5320 and 5500 to 5700 MHz), where a console may be.
     */
    val CHANNELS = listOf(1, 6, 11, 36, 40, 44, 48, 149, 153, 157, 161, 165) + (52..64 step 4) + (100..140 step 4)

    fun channelHz(ch: Int): Long = if (ch <= 14) Wifi80211.channelHz(ch) else 5_000_000_000L + 5_000_000L * ch

    /** An address Xbox controllers give themselves: 7E:ED:8. */
    fun isPad(address: Long) = address ushr 28 == 0x7EED8L

    /** One of those of Microsoft's adapters: 62:45:B. */
    fun isAdapter(address: Long) = address ushr 28 == 0x6245BL

    /**
     * The pairing byte of an Xbox beacon (0 when it is not looking for a controller); null for any other frame. The same
     * element with 8 bytes tells what a phone's hotspot costs (Microsoft's MS-NCT).
     */
    fun beacon(f: WifiFrame): Boolean? {
        if (!f.isBeacon || f.body.size < 12) return null
        val e = Wifi80211.elements(f.body, 12).firstOrNull { (id, d) ->
            id == 221 && d.size > 8 && d[0].toInt() == 0 && d[1].toInt() == 0x50 && d[2].toInt() == 0xF2.toByte().toInt() && d[3].toInt() == 0x11
        } ?: return null
        return e.second[6].toInt() != 0
    }

    /**
     * Whether a frame may matter here, from its [length] and first bytes: spares decoding all of the ordinary Wi-Fi around.
     * An Xbox's beacons are short and have no name.
     */
    fun mayMatter(length: Int, start: ByteArray): Boolean {
        val type = (start[0].toInt() ushr 2) and 3
        val subtype = (start[0].toInt() ushr 4) and 15
        fun pad(at: Int) = start[at].toInt() == 0x7E && start[at + 1].toInt() == 0xED.toByte().toInt() && start[at + 2].toInt() and 0xF0 == 0x80
        return when {
            type != 1 && (pad(4) || pad(10)) -> true
            type == 0 && subtype == 8 -> length < 300 && start[36].toInt() == 0 && (start[37].toInt() == 0 || start[38].toInt() == 0)
            // A probe's answer, authentication and the rest of ordinary Wi-Fi's management say nothing more of an Xbox.
            type == 0 -> subtype == 7 || subtype == 0 || subtype == 10
            // Reports are short: the long ones are somebody's Internet.
            else -> type == 2 && length <= 200
        }
    }

    /** The command of a management frame only Xbox devices send (a subtype 802.11 leaves reserved); null otherwise. */
    fun command(f: WifiFrame): Int? =
        if (f.type == 0 && f.subtype == 7 && f.body.size >= 2 && f.body[0].toInt() == 0x70) f.body[1].toInt() and 0xFF else null

    const val PAIR_REQUEST = 1
    private const val INPUT = 0x20

    /** The buttons in a GIP packet sent in the clear; null when it holds something else. */
    fun input(b: ByteArray): PadState? {
        var p = 0
        while (p + 4 <= b.size) {
            val command = b[p].toInt() and 0xFF
            val options = b[p + 1].toInt() and 0xFF
            var o = p + 3
            var size = 0
            var shift = 0
            while (o < b.size && shift < 28) { val v = b[o++].toInt(); size = size or ((v and 0x7F) shl shift); shift += 7; if (v and 0x80 == 0) break }
            // Part of a longer message: none of the buttons' are.
            if (options and 0x80 != 0 || size == 0 || o + size > b.size) return null
            if (command == INPUT && size >= 14) return state(b, o)
            p = o + size
        }
        return null
    }

    private fun state(b: ByteArray, o: Int): PadState {
        fun u16(i: Int) = (b[o + i].toInt() and 0xFF) or ((b[o + i + 1].toInt() and 0xFF) shl 8)
        fun axis(i: Int) = u16(i).toShort() / 32768f
        val bits = u16(0)
        val lt = u16(2) / 1023f
        val rt = u16(4) / 1023f
        val on = BITS.filter { (bit, _) -> bits and (1 shl bit) != 0 }.values.toMutableSet()
        if (lt > 0.1f) on += PadButton.L2
        if (rt > 0.1f) on += PadButton.R2
        return PadState(on, axis(6), -axis(8), axis(10), -axis(12), lt.coerceIn(0f, 1f), rt.coerceIn(0f, 1f))
    }

    private val BITS = mapOf(
        2 to PadButton.Start, 3 to PadButton.Select, 4 to PadButton.South, 5 to PadButton.East, 6 to PadButton.West, 7 to PadButton.North,
        8 to PadButton.Up, 9 to PadButton.Down, 10 to PadButton.Left, 11 to PadButton.Right, 12 to PadButton.L1, 13 to PadButton.R1, 14 to PadButton.L3, 15 to PadButton.R3,
    )
}

/** An Xbox console, or the adapter of a PC. */
data class XboxConsole(val address: Long, val channel: Int, val pairing: Boolean, val levelDb: Float, val lastMs: Long)

/** An Xbox controller heard: [console] is the one it plays on, null while it looks for one. */
data class XboxPad(
    val address: Long, val console: Long?, val channel: Int, val packets: Int, val perSecond: Int,
    /** Its reports cannot be read; null before the first. */
    val encrypted: Boolean?,
    /** Its buttons, while its reports are in the clear. */
    val state: PadState?,
    /** NaN while only its console is heard, talking to it. */
    val levelDb: Float, val lastMs: Long,
)

/** Tells the Xbox consoles and controllers among the Wi-Fi frames of a channel. */
class XboxWatch {
    /**
     * The channel something is on. What it sends may be read 20 MHz above and below too, far fainter and one half of the
     * spectrum almost gone ([OfdmFrame.leanDb]), and a radio on the move may be a hair late: another channel is believed
     * when it is clearly louder there, or once the one before has gone silent.
     */
    private class Place {
        var channel = 0
            private set
        private var level = 0f
        var ms = Long.MIN_VALUE / 2
            private set

        /** Heard on [ch], its fainter half at [levelDb]: is it there? */
        fun heard(ch: Int, levelDb: Float, nowMs: Long): Boolean {
            if (channel != 0 && ch != channel && levelDb < level + LOUDER_DB && nowMs - ms < GONE_MS) return false
            channel = ch; level = levelDb; ms = nowMs
            return true
        }
    }

    private class Console(val address: Long) {
        val place = Place()
        var pairing = false
        var level = Float.NaN
        var lastMs = 0L

        fun heard(ch: Int, levelDb: Float, leanDb: Float, nowMs: Long): Boolean {
            lastMs = nowMs
            return place.heard(ch, levelDb - leanDb, nowMs).also { if (it) level = levelDb }
        }
    }

    private class Pad(val address: Long) {
        var console: Long? = null
        /** By its own frames, and by those of its console, which is louder or fainter. */
        val own = Place()
        val answered = Place()
        val channel get() = if (own.channel == 0 || answered.ms - own.ms > GONE_MS) answered.channel else own.channel
        var packets = 0
        var encrypted: Boolean? = null
        var state: PadState? = null
        var stateMs = 0L
        var level = Float.NaN
        var lastMs = 0L
        val recent = ArrayDeque<Long>()
    }

    private val consoles = LinkedHashMap<Long, Console>()
    private val pads = LinkedHashMap<Long, Pad>()

    @Synchronized fun consoles(): List<XboxConsole> = consoles.values.map { XboxConsole(it.address, it.place.channel, it.pairing, it.level, it.lastMs) }

    @Synchronized fun pads(nowMs: Long): List<XboxPad> = pads.values.map { p ->
        while (p.recent.isNotEmpty() && nowMs - p.recent.first() > 2_000) p.recent.removeFirst()
        XboxPad(p.address, p.console, p.channel, p.packets, p.recent.size / 2, p.encrypted,
            // A release can be missed, the radio being elsewhere: nothing stays held for good.
            p.state?.let { if (nowMs - p.stateMs > HELD_MS) PadState() else it }, p.level, p.lastMs)
    }

    /** A frame with a good FCS, one half of its spectrum [leanDb] fainter than the other; true when an Xbox device sent it, or was answered, on this very [channel]. */
    @Synchronized fun frame(f: WifiFrame, levelDb: Float, channel: Int, nowMs: Long, leanDb: Float = 0f): Boolean {
        val from = f.addr2 ?: return answer(f, levelDb - leanDb, channel, nowMs)
        XboxRadio.beacon(f)?.let { pairing ->
            val c = console(from) ?: return false
            c.pairing = pairing
            return c.heard(channel, levelDb, leanDb, nowMs)
        }
        val command = XboxRadio.command(f)
        val to = f.addr1
        // What a console, or an adapter, says to a controller tells that both are there, however faint the controller.
        if (from in consoles || (XboxRadio.isPad(to) && !XboxRadio.isPad(from))) {
            if (XboxRadio.isPad(to)) pad(to)?.let { it.console = from; it.lastMs = nowMs; it.answered.heard(channel, levelDb - leanDb, nowMs) }
            return console(from)?.heard(channel, levelDb, leanDb, nowMs) == true
        }
        // Only frames for an Xbox, from a controller's address or of the kind only Xbox devices send: any other Wi-Fi
        // device sends data frames too.
        val base = to.takeIf { it in consoles || XboxRadio.isAdapter(it) || (f.type == 2 && XboxRadio.isPad(from)) }
        if (base == null && command == null && !XboxRadio.isPad(from)) return false
        // The answer of a console whose beacon was not heard yet names it as the network.
        if (command != null && command != XboxRadio.PAIR_REQUEST && from == f.addr3) return true
        val p = pad(from) ?: return false
        if (base != null) p.console = base
        p.lastMs = nowMs
        val before = p.own.channel
        val here = p.own.heard(channel, levelDb - leanDb, nowMs)
        if (here) p.level = if (channel != before) levelDb else p.level + 0.2f * (levelDb - p.level)
        p.packets++
        p.recent.addLast(nowMs)
        if (p.recent.size > 4_000) p.recent.removeFirst()
        if (f.type == 2 && (f.protected || f.body.isNotEmpty())) {
            p.encrypted = f.protected
            if (f.protected) p.state = null else XboxRadio.input(f.body)?.let { p.state = it; p.stateMs = nowMs }
        }
        return here
    }

    private fun pad(address: Long): Pad? = pads[address] ?: if (pads.size < MAX) Pad(address).also { pads[address] = it } else null

    private fun console(address: Long): Console? = consoles[address] ?: if (consoles.size < MAX) Console(address).also { consoles[address] = it } else null

    /**
     * An acknowledgement, the shortest and surest of frames, names only whom it answers: a controller whose own frames are
     * too faint, or a console a controller just spoke to.
     */
    private fun answer(f: WifiFrame, levelDb: Float, channel: Int, nowMs: Long): Boolean {
        if (f.type != 1 || (f.subtype != 13 && f.subtype != 12)) return false
        if (!XboxRadio.isPad(f.addr1)) return consoles[f.addr1]?.let { it.place.channel == channel } ?: XboxRadio.isAdapter(f.addr1)
        val p = pad(f.addr1) ?: return false
        p.lastMs = nowMs
        return p.answered.heard(channel, levelDb, nowMs)
    }

    private companion object {
        const val MAX = 200
        const val HELD_MS = 3_000L
        /** Between a frame's level on its channel and what is left of it on the next ones: 25 dB and more, less with echoes. */
        const val LOUDER_DB = 6f
        const val GONE_MS = 2_000L
    }
}
