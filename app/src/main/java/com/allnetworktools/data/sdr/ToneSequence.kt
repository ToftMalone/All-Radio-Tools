package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Two audio tones on FM at 1200 Bd: [mark] and [space] in hertz, and the [deviations] senders give them (hertz on each tone), flat and
 * pre-emphasised. The tones are a whole number of sixths of the baud rate apart.
 */
internal class ToneModem(val mark: Double, val space: Double, val deviations: List<Pair<Double, Double>>) {
    /** Deviations between all those. */
    val middling = Pair(deviations.map { it.first }.average(), deviations.map { it.second }.average())
    /** Tone phases to try, [ToneBurst.PHASES] a sixth of a turn: a space turns the tone by sixths (Bell 202) or by thirds (DSC) from a mark's. */
    val phases = if ((space - mark) * 3 % BAUD == 0.0) 2 * ToneBurst.PHASES else ToneBurst.PHASES

    companion object {
        const val BAUD = 1200.0
        /** Bell 202: APRS and the beacons of small satellites. */
        val BELL = ToneModem(1200.0, 2200.0, listOf(2200.0 to 2200.0, 3200.0 to 3200.0, 4300.0 to 4300.0, 1900.0 to 3500.0, 2700.0 to 4900.0))
        /** DSC on VHF (ITU-R M.493): index 2 on both tones, or the same deviation. */
        val DSC = ToneModem(1300.0, 2100.0, listOf(2600.0 to 4200.0, 3000.0 to 3000.0, 2000.0 to 3200.0))
    }
}

/** What a reading knows of a sender at the edge of a bit. Angles are in turns, times in samples. */
internal class ToneFit {
    /** Where the bit starts and how long a bit lasts. */
    var at = 0.0; var bit = 0.0
    /** The audio phase there, and how much further than it should each tone goes in a bit. */
    var tone = 0.0; var markOff = 0.0; var spaceOff = 0.0
    /** How far each tone swings the carrier's phase. */
    var mark = 0.0; var space = 0.0
    /** The carrier's turn in a bit. */
    var turn = 0.0
    var score = 0.0

    fun set(o: ToneFit) {
        at = o.at; bit = o.bit; tone = o.tone; markOff = o.markOff; spaceOff = o.spaceOff; mark = o.mark; space = o.space; turn = o.turn; score = o.score
    }
}

/**
 * Tones on FM read as what they are on the air: a carrier whose phase swings with the tone, C + b sin(p), which is known for the whole of
 * a bit once the tone is. Every bit is compared with both waveforms, in phase with the bits before it, and the likeliest sequence is
 * kept. An FM discriminator throws that phase away, and breaks into clicks 10 dB earlier.
 *
 * The tone goes on from bit to bit and a space turns it some sixths of a turn away from where a mark would: six survivors, one for each
 * number of spaces so far modulo six, hold every phase it may have. Each follows its own carrier, tones, deviations and bit clock.
 */
internal class ToneSequence(private val modem: ToneModem, private val rate: Double, maxBits: Int) {
    private class Path {
        var score = 0f; var carrier = 0.0; var tone = 0.0; var at = 0.0; var bit = 0.0; var turn = 0f
        var markOff = 0f; var spaceOff = 0f; var mark = 0f; var space = 0f
        fun store(f: ToneFit) { f.at = at; f.bit = bit; f.tone = tone; f.markOff = markOff.toDouble(); f.spaceOff = spaceOff.toDouble(); f.mark = mark.toDouble(); f.space = space.toDouble(); f.turn = turn.toDouble() }
    }

    private var now = Array(STATES) { Path() }
    private var next = Array(STATES) { Path() }
    private val spaces = ByteArray(maxBits * STATES)
    private val lead = FloatArray(maxBits * STATES)
    private val kept = Array(STATES) { ToneFit() }
    /** The last bits read: 1 for a mark, and how sure each is. */
    val bits = ByteArray(maxBits)
    val sure = FloatArray(maxBits)
    private val states = ByteArray(maxBits + 1)
    /** The phase a space adds to the tone, past a mark's. */
    private val apart = (modem.space - modem.mark) / ToneModem.BAUD
    private val markTurn = modem.mark / rate
    private val spaceTurn = modem.space / rate
    private val nominal = rate / ToneModem.BAUD

    // What the last comparison of a bit with a waveform said: the signal in phase with it and across it, the errors of the tone's phase and of
    // its swing (radians), how far the bit turns the tone, and how far it moves what the carrier swings about (turns).
    private var along = 0f
    private var across = 0f
    private var toneErr = 0f
    private var swingErr = 0f
    private var advance = 0.0
    private var moved = 0f

    /** Compares the bit of [re] and [im] where [p] stands with the waveform of a mark or of a space. */
    private fun compare(re: FloatArray, im: FloatArray, n: Int, p: Path, mark: Boolean) {
        val w = if (mark) markTurn + p.markOff / p.bit else spaceTurn + p.spaceOff / p.bit
        val own = (if (mark) p.mark else p.space) * TABLE
        var i = ceil(p.at).toInt()
        val end = min(n, ceil(p.at + p.bit).toInt())
        var t = ((p.tone + w * (i - p.at)) * TABLE).toFloat()
        val step = (w * TABLE).toFloat()
        val s0 = SINE[(p.tone * TABLE).toInt() and MASK]
        // A mark moves the swing the space before it ended with, and its own is counted from where it starts.
        val lag = (p.space * TABLE - own) / own * SINE[((p.tone * TABLE).toInt() + QUARTER) and MASK]
        val d0 = if (mark) s0 else 0f
        // The carrier's phase where the bit starts, less the tone's own swing there.
        val base = ((p.carrier + 2) * TABLE).toFloat() + (p.space * TABLE - own) * s0
        var x = 0f; var y = 0f; var e = 0f; var g = 1e-6f; var h = 0f; var q = 1e-6f
        if (i < 0) { t += step * -i; i = 0 }
        while (i < end) {
            val a = t.toInt()
            val s = SINE[a and MASK]
            val c = SINE[(a + QUARTER) and MASK]
            val ph = (base + own * s).toInt()
            val cp = SINE[(ph + QUARTER) and MASK]
            val sp = SINE[ph and MASK]
            val u = re[i] * cp + im[i] * sp
            val v = im[i] * cp - re[i] * sp
            x += u; y += v
            val b = c + lag
            e += v * b; g += b * b
            val d = s - d0
            h += v * d; q += d * d
            t += step; i++
        }
        val len = p.bit.toFloat()
        along = x / len; across = y / len
        toneErr = e / (g * (own * TO_RAD))
        swingErr = h / q
        advance = w * p.bit
        val s1 = SINE[((p.tone + advance) * TABLE).toInt() and MASK]
        moved = (p.space - own / TABLE) * (s0 - s1)
    }

    /**
     * Reads [count] bits of [re] and [im] ([n] samples of a signal of amplitude one, centred) from [from] on, whose carrier phase is not known.
     * With [keep], the fit of the best path at edge [keepAt] goes there. Returns the score, the signal explained in bits.
     */
    fun read(re: FloatArray, im: FloatArray, n: Int, from: ToneFit, count: Int, g: Gains, keepAt: Int = -1, keep: ToneFit? = null): Double {
        for (s in 0 until STATES) now[s].apply {
            score = 0f; carrier = 0.0; tone = from.tone + s * apart; tone -= floor(tone); at = from.at; bit = from.bit; turn = from.turn.toFloat()
            markOff = from.markOff.toFloat(); spaceOff = from.spaceOff.toFloat(); mark = from.mark.toFloat(); space = from.space.toFloat()
        }
        var total = 0.0
        for (k in 0 until count) {
            if (k == keepAt) for (s in 0 until STATES) now[s].store(kept[s])
            var top = -1e30f
            for (s in 0 until STATES) {
                val m = now[s]
                val b = now[if (s == 0) STATES - 1 else s - 1]
                compare(re, im, n, m, true)
                val mx = along; val my = across; val me = toneErr; val mh = swingErr; val ma = advance; val mw = moved
                compare(re, im, n, b, false)
                val vm = m.score + if (k == 0) hypot(mx, my) else mx
                val vs = b.score + if (k == 0) hypot(along, across) else along
                val isMark = vm >= vs
                val p = if (isMark) m else b
                val o = next[s]
                val x = if (isMark) mx else along
                val y = if (isMark) my else across
                val e = (if (isMark) me else toneErr).coerceIn(-1f, 1f)
                val h = (if (isMark) mh else swingErr).coerceIn(-1f, 1f)
                spaces[k * STATES + s] = if (isMark) 0 else 1
                lead[k * STATES + s] = abs(vm - vs)
                o.score = if (isMark) vm else vs
                if (o.score > top) top = o.score
                if (k == 0) {
                    o.turn = p.turn
                    o.carrier = p.carrier + p.turn + atan2(y, x) * TO_TURNS
                } else {
                    val z = y.coerceIn(-1.5f, 1.5f) * TO_TURNS
                    o.turn = p.turn + g.turn * z
                    o.carrier = p.carrier + o.turn + g.carrier * z
                }
                o.carrier += if (isMark) mw else moved
                o.carrier -= floor(o.carrier)
                o.tone = p.tone + g.tone * e * TO_TURNS + (if (isMark) ma else advance)
                o.tone -= floor(o.tone)
                o.markOff = p.markOff; o.spaceOff = p.spaceOff; o.mark = p.mark; o.space = p.space
                // After a change of tone, a tone that seems late is a bit that started late, by this many samples; otherwise it is the tone's own.
                val before = if (k == 0) 0 else spaces[(k - 1) * STATES + (if (isMark) s else if (s == 0) STATES - 1 else s - 1)].toInt()
                val changed = k > 0 && (before == 1) == isMark
                val late = if (!changed) 0.0 else (if (isMark) -e else e) * TO_TURNS / (spaceTurn - markTurn)
                val drift = if (changed) 0f else g.drift * e * TO_TURNS
                if (isMark) { o.markOff += drift; o.mark = (p.mark + g.swing * h * TO_TURNS).coerceIn(0.13f, 0.75f) }
                else { o.spaceOff += drift; o.space = (p.space + g.swing * h * TO_TURNS).coerceIn(0.09f, 0.6f) }
                o.at = p.at + p.bit - g.clock * late
                o.bit = (p.bit - g.pace * late).coerceIn(nominal * (1 - MOST_OFF), nominal * (1 + MOST_OFF))
            }
            for (s in 0 until STATES) next[s].score -= top
            total += top
            val t = now; now = next; next = t
        }
        trace(count, keepAt, keep)
        return total
    }

    /** The best path back, and how sure each bit is: no surer than the closest path that had it otherwise (Hagenauer). */
    private fun trace(count: Int, keepAt: Int, keep: ToneFit?) {
        var s = 0
        for (k in 1 until STATES) if (now[k].score > now[s].score) s = k
        states[count] = s.toByte()
        for (k in count - 1 downTo 0) {
            val space = spaces[k * STATES + s].toInt()
            bits[k] = (1 - space).toByte()
            if (space == 1) s = if (s == 0) STATES - 1 else s - 1
            states[k] = s.toByte()
        }
        keep?.set(kept[states[keepAt].toInt()])
        java.util.Arrays.fill(sure, 0, count, 1e9f)
        for (k in 0 until count) {
            val d = lead[k * STATES + states[k + 1]]
            if (d < sure[k]) sure[k] = d
            // The path that lost there ended with the other bit.
            var o = states[k + 1].toInt()
            if (bits[k].toInt() == 1) o = if (o == 0) STATES - 1 else o - 1
            var j = k - 1
            while (j >= 0 && j > k - DEPTH && o != states[j + 1].toInt()) {
                val space = spaces[j * STATES + o].toInt()
                if (space == bits[j].toInt() && d < sure[j]) sure[j] = d
                if (space == 1) o = if (o == 0) STATES - 1 else o - 1
                j--
            }
        }
    }

    /** How fast a reading follows what it reads, a bit: shares of the error seen. */
    class Gains(val carrier: Float, val turn: Float, val tone: Float, val drift: Float, val clock: Float, val pace: Float, val swing: Float)

    companion object {
        private const val STATES = 6
        /** Bits back from a merge that it may still cast doubt on. */
        private const val DEPTH = 32
        /** How far off a sender's clock may be followed. */
        const val MOST_OFF = 0.02
        private const val TABLE = 2048
        private const val MASK = TABLE - 1
        private const val QUARTER = TABLE / 4
        private const val TO_TURNS = (1 / (2 * PI)).toFloat()
        private const val TO_RAD = (2 * PI / TABLE).toFloat()
        private val SINE = FloatArray(TABLE) { sin(2 * PI * (it + 0.5) / TABLE).toFloat() }
        /** Loops twice as quick lose 0.4 dB; half as quick, they lose the senders whose tones are 1 % or whose clock is 0.2 % off. */
        val FOLLOW = Gains(0.10f, 0.003f, 0.10f, 0.004f, 0.05f, 6e-4f, 0.01f)
        /** To find the start with, over some tens of bits. */
        val FIND = Gains(0.10f, 0.003f, 0.05f, 0f, 0.01f, 0f, 0f)
    }
}
