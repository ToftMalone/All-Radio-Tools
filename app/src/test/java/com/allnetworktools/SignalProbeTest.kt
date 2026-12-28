package com.allnetworktools

import com.allnetworktools.data.sdr.SignalId
import com.allnetworktools.data.sdr.SignalMod
import com.allnetworktools.data.sdr.SignalProof
import com.allnetworktools.data.sdr.SignalTraits
import com.allnetworktools.ui.pages.sdr.SignalProbe
import com.allnetworktools.ui.pages.sdr.SignalTexts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The magnifier's ear: the samples of the running radio, round after round, while its window is open. */
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35], application = FakeApp::class)
class SignalProbeTest {
    @Test fun hearsWhatTheRadioSends(): Unit = runBlocking {
        val hz = 158.3e6
        val cap = SignalLab.air(SignalLab.fsk(4800.0, 1944.0, 4, 1.6), 2e6, 1.5, 230e3, 16.0, 9e3, hz - 230e3)
        val p = SignalProbe()
        val piece = ByteArray(65_536)
        var at = 0
        // Without a window open, nothing is kept.
        p.feed(piece, piece.size, 1L)
        assertNull(p.found)
        val job = launch(Dispatchers.Default) { p.listen(2_000_000, hz.toLong()) { SignalId.Measure(hz.toLong(), 16f, 9e3, 2000.0, false) } }
        val radio = launch(Dispatchers.Default) {
            while (true) {
                if (at + piece.size > cap.len) at = 0
                System.arraycopy(cap.iq, at, piece, 0, piece.size); at += piece.size
                p.feed(piece, piece.size, cap.centreHz.toLong())
                delay(2)
            }
        }
        withTimeout(60_000) { while (p.found == null) delay(50) }
        job.cancelAndJoin(); radio.cancelAndJoin()
        val f = p.found!!
        assertEquals(SignalMod.Fsk, f.traits.mod); assertEquals(4, f.traits.levels); assertEquals(4800.0, f.traits.baud!!, 1.0)
        assertTrue(f.guesses.first().kind.key in setOf("dmr", "p25", "nxdn")); assertNull(f.proof)
    }

    @Test fun whatWasHeardStays() {
        fun found(mod: SignalMod, present: Boolean = true, proof: SignalProof.Proof? = null) =
            SignalProbe.Found(SignalId.Measure(868_300_000L, 0f, null, 2000.0, false), SignalTraits(present, 868.3e6, 30e3, 15.0, mod), proof)
        val fsk = found(SignalMod.Fsk)
        assertEquals(fsk, SignalProbe.better(fsk, found(SignalMod.Unknown)))
        assertEquals(fsk, SignalProbe.better(fsk, found(SignalMod.Unknown, present = false)))
        val lora = found(SignalMod.Chirp)
        assertSame(lora, SignalProbe.better(fsk, lora))
        val read = SignalProof.Proof("wmbus", "KAM")
        assertEquals(read, SignalProbe.better(fsk, found(SignalMod.Unknown, present = false, proof = read)).proof)
        // Over by the time the spectrum is drawn: its width comes from the samples.
        assertEquals(30e3, fsk.seen.bwHz!!, 0.0); assertTrue(fsk.seen.present)
    }

    @Test fun samplesKeptFitInMemory() {
        assertEquals(10_000_000, SignalProbe.sizeFor(2_000_000))
        assertEquals(12_000_000, SignalProbe.sizeFor(20_000_000))
    }

    @Test fun everyKindHasItsText() {
        for (k in SignalId.Kinds) assertTrue(k.key, SignalTexts[k.key] != null || k.family != null)
        assertEquals(SignalId.Kinds.size, SignalId.Kinds.map { it.key }.toSet().size)
    }
}
