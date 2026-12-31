package com.allnetworktools

import com.allnetworktools.data.sdr.PortaPack
import com.allnetworktools.data.sdr.PortaPackPolicy
import com.allnetworktools.data.sdr.PortaPackPolicy.Act
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PortaPackTest {
    /** Mayhem's command line, as its sources have it: started by the terminal, it echoes, and runs a line on a return. */
    private class Mayhem(private val busyReads: Int = 0, left: String = "", private val old: Boolean = false) : PortaPack.Port {
        private var open = false
        private var line = left
        private var out = ""
        private var reads = 0
        var hackRf = false
        val ran = ArrayList<String>()
        private var waiting = ""
        override fun connect(): Boolean { open = true; if (busyReads == 0) out += "\r\nChibiOS/RT Shell\r\nch> "; return true }
        override fun write(text: String): Boolean { if (hackRf) return false; waiting += text; pump(); return true }
        private fun pump() {
            if (!open || reads < busyReads || old) return
            val typed = waiting
            waiting = ""
            for (c in typed) if (c == '\r') {
                if (line.isNotEmpty()) ran += line
                if (line == "hackrf") { hackRf = true; return }
                out += "\r\n" + (if (line.isEmpty()) "" else "$line ?\r\n") + "ch> "; line = ""
            } else { line += c; out += c }
        }
        override fun read(timeoutMs: Int): String {
            reads++
            pump()
            // In pieces, as USB may give it.
            return out.take(3).also { out = out.drop(3) }
        }
    }

    @Test
    fun itGoesToHackRfMode() {
        for (m in listOf(Mayhem(), Mayhem(busyReads = 8))) { assertTrue(PortaPack.switch(m)); assertTrue(m.hackRf) }
        // What another program left typed does not spoil the command.
        val m = Mayhem(left = "ls foo")
        assertTrue(PortaPack.switch(m))
        assertEquals("hackrf", m.ran.last()); assertTrue(m.hackRf)
        assertFalse(PortaPack.switch(Mayhem(old = true, busyReads = 1)))
    }

    @Test
    fun onceForEachPlugAndNotForEver() {
        val p = PortaPackPolicy()
        assertEquals(Act.Nothing, p.look(null, false, 0))
        // Plugged in while the app runs: Android asks first.
        assertEquals(Act.Nothing, p.look("/1", false, 2_000))
        assertEquals(Act.Switch, p.look("/1", true, 4_000))
        assertEquals(Act.Nothing, p.look("/1", true, 6_000))
        // Now a HackRF, then restarted: Mayhem again.
        assertEquals(Act.Nothing, p.look(null, false, 8_000))
        assertEquals(Act.Switch, p.look("/3", true, 10_000))
        assertEquals(Act.Switch, p.look("/5", true, 20_000))
        assertEquals(Act.Nothing, p.look("/7", true, 30_000))
        assertEquals(Act.Switch, p.look("/9", true, 90_000))
        // Refused: asked once, not again.
        assertEquals(Act.Nothing, p.look("/11", false, 100_000))
        assertEquals(Act.AskAccess, p.look("/11", false, 116_000))
        assertEquals(Act.Nothing, p.look("/11", false, 200_000))
        assertEquals(Act.Switch, p.look("/11", true, 202_000))
        // There before the app: nobody asked yet.
        assertEquals(Act.AskAccess, PortaPackPolicy().look("/1", false, 1_000))
    }
}
