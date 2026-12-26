package com.allnetworktools

import com.allnetworktools.data.Constellation
import com.allnetworktools.data.GnssIntegrity
import com.allnetworktools.data.IntegrityReport
import com.allnetworktools.data.IntegritySample
import com.allnetworktools.data.RawAgc
import com.allnetworktools.data.Satellite
import com.allnetworktools.data.SignalLoss
import com.allnetworktools.data.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** The input gain tells a jammer from walls; without it, nothing worse than orange. */
class GnssJammingTest {
    private var t = 0L

    private fun sky(cn0: (Int, Float) -> Float) = (0 until 10).map { i ->
        val el = 15f + i * 7f
        Satellite(Constellation.GPS, i + 1, cn0(i, el), el, i * 36f, true, null)
    }

    private val open = sky { _, el -> 28f + el / 4 }
    private val none = sky { _, _ -> 0f }
    /** Just inside: every signal 14 dB weaker and half the satellites gone. */
    private val inside = sky { i, el -> if (i % 2 == 0) 0f else 14f + el / 4 }

    /** One second, without any position: only the jamming clues speak. */
    private fun GnssIntegrity.second(sats: List<Satellite>, gain: Double?, ageMs: Long = 200): IntegrityReport {
        t += 1000
        val agc = listOfNotNull(gain?.let { RawAgc(Constellation.GPS, 1575.42e6, it) })
        return feed(IntegritySample(t, sats, agc, null, null, null, null, false, null, null, null, null, ageMs))
    }

    private fun outdoors(gain: Double?) = GnssIntegrity().apply { repeat(30) { second(open, gain) } }

    private fun check(jamming: Verdict, loss: SignalLoss, r: IntegrityReport) {
        assertEquals(jamming, r.jamming)
        assertEquals(loss, r.loss)
    }

    @Test fun openedInABasementIsNotJamming() {
        val g = GnssIntegrity()
        repeat(20) { check(Verdict.Ok, SignalLoss.SkyBlocked, g.second(none, 5.0 - (it % 2))) }
    }

    @Test fun walkingInsideIsNotJamming() {
        val g = outdoors(5.0)
        check(Verdict.Ok, SignalLoss.SkyBlocked, g.second(inside, 4.0))
        check(Verdict.Ok, SignalLoss.SkyBlocked, g.second(none, 5.5))
        // Few satellites still listed, none received.
        check(Verdict.Ok, SignalLoss.SkyBlocked, g.second(none.take(2), 5.0))
        // Back outside.
        check(Verdict.Ok, SignalLoss.None, g.second(open, 5.0))
    }

    @Test fun signalAndGainFallingTogetherIsJamming() {
        check(Verdict.Alert, SignalLoss.Jammer, outdoors(5.0).second(inside, -5.0))
        check(Verdict.Alert, SignalLoss.Jammer, outdoors(5.0).second(none, -5.0))
        check(Verdict.Alert, SignalLoss.Jammer, outdoors(5.0).second(emptyList(), -5.0))
    }

    @Test fun aJammerThatStaysDoesNotBecomeNormal() {
        val total = outdoors(5.0)
        repeat(600) { check(Verdict.Alert, SignalLoss.Jammer, total.second(none, -5.0)) }
        val partial = outdoors(5.0)
        repeat(600) { check(Verdict.Alert, SignalLoss.Jammer, partial.second(inside, -5.0)) }
        check(Verdict.Ok, SignalLoss.None, partial.second(open, 5.0))
    }

    @Test fun gainAloneIsOnlyToWatch() {
        check(Verdict.Warn, SignalLoss.None, outdoors(5.0).second(open, -5.0))
        check(Verdict.Warn, SignalLoss.None, outdoors(5.0).second(inside, 0.0))
    }

    @Test fun withoutGainNeverWorseThanOrange() {
        check(Verdict.Warn, SignalLoss.Unclear, GnssIntegrity().second(none, null))
        val g = outdoors(null)
        check(Verdict.Warn, SignalLoss.Unclear, g.second(inside, null))
        repeat(60) { check(Verdict.Warn, SignalLoss.Unclear, g.second(none, null)) }
        check(Verdict.Ok, SignalLoss.None, g.second(open, null))
    }

    @Test fun anOldGainValueIsIgnored() {
        // Low, then silent: not a proof of jamming any more.
        check(Verdict.Warn, SignalLoss.Unclear, outdoors(5.0).second(none, -5.0, ageMs = 30_000))
        // Steady, then silent: not a proof of walls either.
        val r = outdoors(5.0).second(none, 5.0, ageMs = 30_000)
        check(Verdict.Warn, SignalLoss.Unclear, r)
        assertEquals(Verdict.Unknown, r.checks[1].verdict)
        // The two reasons for having no gain are told apart.
        assertNotEquals(GnssIntegrity().second(none, null).checks[1].detail, r.checks[1].detail)
    }

    @Test fun nothingHeardYetSaysNothing() {
        check(Verdict.Unknown, SignalLoss.None, GnssIntegrity().second(emptyList(), 5.0))
        check(Verdict.Unknown, SignalLoss.None, GnssIntegrity().second(emptyList(), null))
    }
}
