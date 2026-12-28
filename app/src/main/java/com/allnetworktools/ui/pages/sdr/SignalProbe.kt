package com.allnetworktools.ui.pages.sdr

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.allnetworktools.data.sdr.IqCapture
import com.allnetworktools.data.sdr.SignalId
import com.allnetworktools.data.sdr.SignalMod
import com.allnetworktools.data.sdr.SignalProof
import com.allnetworktools.data.sdr.SignalScope
import com.allnetworktools.data.sdr.SignalTraits
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * The ear of the analyser's magnifier. While its window is open, a second or two of the radio's samples are kept at a time,
 * and what is sent at the marker is examined in them ([SignalScope]), then read by the app's own receivers
 * ([SignalProof]). Round after round, so that a sensor that speaks once in a while ends up heard. Nothing is kept, nor
 * costs anything, once the window is closed.
 */
class SignalProbe {
    /** What is known so far: the spectrum's measure it was drawn from, what the samples show, what was read. */
    data class Found(val measure: SignalId.Measure, val traits: SignalTraits, val proof: SignalProof.Proof?) {
        /** The measure the guess is made from: a transmission over by the time the spectrum is drawn is measured in the samples. */
        val seen: SignalId.Measure
            get() = if (measure.present || !traits.present) measure
            else SignalId.Measure(traits.centreHz.toLong(), traits.snrDb.toFloat(), traits.widthHz, measure.resolutionHz, false)
        val guesses: List<SignalId.Guess> by lazy { SignalId.identify(seen, 3, traits, proof) }
    }

    /** Null until the first samples were examined. */
    var found by mutableStateOf<Found?>(null)
        private set

    /** The marker [found] is about. */
    var marker = 0L
        private set

    private class Tape(val bytes: ByteArray, val rate: Double) {
        var hz = 0L
        var at = 0
        var skipUntil = 0L
        @Volatile var full = false
    }

    @Volatile private var tape: Tape? = null

    /** Every transfer of the radio, tuned to [tunedHz], on its own thread: kept while a recording is asked for. */
    fun feed(data: ByteArray, len: Int, tunedHz: Long) {
        val t = tape ?: return
        if (t.full) return
        if (t.hz != tunedHz) {
            // The radio moved: the samples still on their way belong to the former frequency.
            t.skipUntil = System.nanoTime() + if (t.hz == 0L) 0L else SETTLE_NS
            t.hz = tunedHz
            t.at = 0
        }
        if (System.nanoTime() < t.skipUntil) return
        val n = minOf(len and 1.inv(), t.bytes.size - t.at)
        System.arraycopy(data, 0, t.bytes, t.at, n)
        t.at += n
        if (t.at >= t.bytes.size) t.full = true
    }

    /** Listens at the marker [at], until cancelled, to a radio sending [rate] samples a second; [measure] gives what the spectrum shows at the marker now. */
    suspend fun listen(rate: Int, at: Long, measure: () -> SignalId.Measure) {
        found = null
        marker = at
        var mine: Tape? = null
        try {
            val bytes = ByteArray(sizeFor(rate))
            while (true) {
                val t = Tape(bytes, rate.toDouble())
                mine = t
                tape = t
                while (!t.full) delay(50)
                val m = measure()
                val before = found
                found = withContext(Dispatchers.Default) {
                    val cap = IqCapture(t.bytes, t.bytes.size, t.rate, t.hz.toDouble())
                    val traits = SignalScope.examine(cap, m.hz.toDouble(), m.bwHz.takeIf { m.present && !m.truncated }, 3 * m.resolutionHz)
                    ensureActive()
                    // Read once is read for good.
                    val proof = before?.proof ?: if (traits.present) SignalProof.prove(cap, traits) { !isActive } else null
                    ensureActive()
                    better(before, Found(m, traits, proof))
                }
                delay(REST_MS)
            }
        } catch (_: OutOfMemoryError) {
            // A phone short of memory keeps the guess made from the spectrum.
        } finally {
            // A newer call may already have its own tape.
            if (tape === mine) tape = null
        }
    }

    internal fun setForTest(f: Found?, at: Long) { found = f; marker = at }

    companion object {
        private const val SETTLE_NS = 400_000_000L
        private const val REST_MS = 200L

        /** 2.5 s of samples, or what fits in 12 MB: 0.3 s at 20 MS/s. */
        internal fun sizeFor(rate: Int): Int = minOf(12_000_000L, rate * 5L).toInt() and 1.inv()

        /** The better known of the two: silence or a doubt never replaces what was heard. */
        internal fun better(a: Found?, b: Found): Found = when {
            a == null -> b
            a.traits.present && !b.traits.present -> a.copy(proof = b.proof)
            a.traits.mod != SignalMod.Unknown && b.traits.mod == SignalMod.Unknown -> a.copy(proof = b.proof)
            else -> b
        }
    }
}
