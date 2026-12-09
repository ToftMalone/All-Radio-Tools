package com.allnetworktools

import com.allnetworktools.data.sdr.Nxdn
import com.allnetworktools.data.sdr.NxdnEvent
import com.allnetworktools.data.sdr.NxdnReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class NxdnTest {
    @Test
    fun channelsRoundTrip() {
        val rnd = Random(3)
        for (c in Nxdn.Ch.entries) {
            val info = IntArray(c.info) { rnd.nextInt(2) }
            val air = Nxdn.encode(c, info)
            assertEquals(c.air, air.size)
            val soft = FloatArray(air.size) { if (air[it] == 1) 1f else -1f }
            for (k in 0 until 4) soft[rnd.nextInt(soft.size)] *= -1f
            assertTrue(c.name, Nxdn.decode(c, soft, 0)!!.contentEquals(info))
        }
        val m = Nxdn.Msg(Nxdn.VCALL, callType = 1, src = 1001, dst = 200, option = 0x80)
        assertEquals(m, Nxdn.parse(Nxdn.build(m, 80), 0, 80))
        val l = Nxdn.Lich(1, 2, 3, 1)
        assertEquals(l, Nxdn.lichDecode(Nxdn.lichEncode(l)))
    }

    private fun fm(sym: IntArray, symRate: Int, rnd: Random): FloatArray {
        val sps = 50_000.0 / symRate
        val lead = 5000
        val n = lead + (sym.size * sps).toInt() + 5000
        val unit = NxdnReader.outerHz(symRate) / 3
        return FloatArray(n) { i ->
            val k = ((i - lead) / sps).toInt()
            val v = if (i >= lead && k < sym.size) sym[k] * unit else 0.0
            (v + 300 + rnd.nextGaussian() * 0.15 * unit).toFloat()
        }
    }

    private fun Random.nextGaussian(): Double {
        val u = nextDouble().coerceAtLeast(1e-12); val v = nextDouble()
        return kotlin.math.sqrt(-2 * kotlin.math.ln(u)) * kotlin.math.cos(2 * Math.PI * v)
    }

    @Test
    fun decodesCallsAtBothRates() {
        for (rate in intArrayOf(2400, 4800)) {
            val msgs = ArrayList<Nxdn.Msg>()
            var voice = 0
            val rx = NxdnReader { e -> when (e) { is NxdnEvent.Message -> msgs += e.msg; is NxdnEvent.Voice -> voice++ } }
            val call = Nxdn.Msg(Nxdn.VCALL, callType = 1, src = 1001, dst = 200)
            val rnd = Random(rate)
            val sym = Nxdn.callSymbols(call, 5, 3) { f -> IntArray(72) { (f * 7 + it * 13) % 2 } }
            for (x in fm(sym, rate, rnd)) rx.push(x)
            val vc = msgs.filter { it.type == Nxdn.VCALL }
            assertTrue("rate $rate: ${msgs.size}", vc.size >= 2)
            assertEquals(1001, vc.first().src)
            assertEquals(200, vc.first().dst)
            assertNotNull(msgs.firstOrNull { it.type == Nxdn.TX_REL })
            assertEquals(3 * 4 * 4, voice)
        }
    }
}
