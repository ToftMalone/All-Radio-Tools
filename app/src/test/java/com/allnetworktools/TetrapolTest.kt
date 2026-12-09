package com.allnetworktools

import com.allnetworktools.data.sdr.Tetrapol
import com.allnetworktools.data.sdr.TetrapolEvent
import com.allnetworktools.data.sdr.TetrapolReceiver
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class TetrapolTest {
    private fun bits152(frame: ByteArray): ByteArray {
        // the differential on air, then undone as the receiver does
        val tx = frame.copyOf()
        Tetrapol.diffEncode(tx, 0)
        return Tetrapol.frameBits152(tx, 0, false)
    }

    @Test
    fun dataFrameRoundTripBothBands() {
        val rnd = Random(3)
        for (band in intArrayOf(Tetrapol.UHF, Tetrapol.VHF)) for (scr in intArrayOf(0, 1, 77, 127)) {
            val d = Tetrapol.DataFrame(scramble = scr)
            for (i in 0 until Tetrapol.PAYLOAD_BITS) d.payload[i] = rnd.nextInt(2).toByte()
            d.asb[0] = 1
            val frame = Tetrapol.encodeData(d, band)
            val b = bits152(frame)
            val f = Tetrapol.decode(b, band, scr)!!
            assertTrue(f.ok); assertEquals(Tetrapol.DATA, f.type); assertEquals(0, f.metric)
            assertArrayEquals(d.payload, f.data.payload)
            assertEquals(1, f.data.asb[0].toInt())
            // two coded bits wrong are corrected
            b[10] = (b[10].toInt() xor 1).toByte(); b[90] = (b[90].toInt() xor 1).toByte()
            val g = Tetrapol.decode(b, band, scr)!!
            assertTrue(g.ok); assertArrayEquals(d.payload, g.data.payload)
        }
    }

    @Test
    fun voiceFrameRoundTrip() {
        val v = Tetrapol.VoiceFrame(scramble = 40)
        for (i in 0 until Tetrapol.VOICE_BITS) v.codec[i] = (i % 3 % 2).toByte()
        val f = Tetrapol.decode(bits152(Tetrapol.encodeVoice(v, Tetrapol.UHF)), Tetrapol.UHF, 40)!!
        assertTrue(f.ok); assertEquals(Tetrapol.VOICE, f.type)
        assertArrayEquals(v.codec, f.voice.codec)
    }

    @Test
    fun wrongScrambleFails() {
        val d = Tetrapol.DataFrame(scramble = 20)
        d.payload[5] = 1
        val b = bits152(Tetrapol.encodeData(d, Tetrapol.UHF))
        assertFalse(Tetrapol.decode(b, Tetrapol.UHF, 21)?.ok ?: false)
    }

    @Test
    fun headerAndSequence() {
        val tx = Tetrapol.encodeData(Tetrapol.DataFrame(), Tetrapol.UHF)
        Tetrapol.diffEncode(tx, 0)
        assertEquals(0, Tetrapol.syncErrors(tx, 0, false))
        val inv = ByteArray(tx.size) { (tx[it].toInt() xor 1).toByte() }
        assertEquals(0, Tetrapol.syncErrors(inv, 0, true))
        // s(0..6) = 1, s(7) = s(6) + s(0) = 0
        assertEquals(1, Tetrapol.scrambleBit(0, 1)); assertEquals(0, Tetrapol.scrambleBit(6, 1)); assertEquals(0, Tetrapol.scrambleBit(5, 0))
    }

    @Test
    fun blocksRepairOneLostFrame() {
        val bytes = ByteArray(32) { (it * 7 + 1).toByte() }
        val frames = Tetrapol.blockFrames(bytes, 5)
        assertEquals(5, frames.size)
        val a = Tetrapol.BlockAssembler()
        var out: ByteArray? = null
        frames.forEachIndexed { i, f -> out = if (i == 2) a.push(null, false) else a.push(f, true) ?: out }
        assertArrayEquals(bytes, out)
        assertEquals(1, a.repaired)
        // a single and a two-frame block
        val one = ByteArray(8) { 9 }
        assertArrayEquals(one, a.push(Tetrapol.blockFrames(one, 0)[0], true))
        val two = ByteArray(16) { it.toByte() }
        val tf = Tetrapol.blockFrames(two, 0)
        assertNull(a.push(tf[0], true)); assertArrayEquals(two, a.push(tf[1], true))
    }

    @Test
    fun hdlcSysInfoAndGroup() {
        val si = Tetrapol.SysInfo(country = 33, systemId = 4, locArea = 12, bnId = 7, bsId = 21, rswId = 3, uScramble = 88, cellConfig = 0)
        val t = Tetrapol.buildSysInfo(si)
        val n = Tetrapol.uiBlockBytes(t.size)
        assertEquals(24, n)
        val blk = Tetrapol.buildHdlc(0, 0, 0, Tetrapol.CMD_UI, Tetrapol.uiInfo(t, n), n)
        val h = Tetrapol.parseHdlc(blk)!!
        val back = Tetrapol.parseSysInfo(Tetrapol.tsduOf(h)!!)!!
        assertEquals(33, back.country); assertEquals(4, back.systemId); assertEquals(21, back.bsId); assertEquals(3, back.rswId); assertEquals(88, back.uScramble)
        blk[5] = (blk[5].toInt() xor 1).toByte()
        assertNull(Tetrapol.parseHdlc(blk))

        val g = Tetrapol.parseCallSignal(Tetrapol.buildGroupActivation(1234, 567, 99, 0x21))!!
        assertEquals(Tetrapol.CallSignal.Kind.GroupActivation, g.kind)
        assertEquals(1234, g.groupId); assertEquals(567, g.channelId); assertEquals(99, g.dScramble); assertEquals(0x21, g.keyRef)
        assertFalse(Tetrapol.keyRefClear(g.keyRef)); assertTrue(Tetrapol.keyRefClear(0xF0))
        assertEquals("D_GROUP_ACTIVATION", Tetrapol.codopName(0x55))
        assertEquals(0x83, Tetrapol.parseCallSignal(byteArrayOf(0x3E, 0x83.toByte(), 0x83.toByte()))!!.keyRef)
    }

    /** A control channel: D_SYSTEM_INFO in frames 0..3 and 100..103, a group call announced, single-frame fill elsewhere. */
    private fun controlChannel(band: Int, scr: Int, superframes: Int): ByteArray {
        fun ui(t: ByteArray): ByteArray { val n = Tetrapol.uiBlockBytes(t.size); return Tetrapol.buildHdlc(0, 0, 0, Tetrapol.CMD_UI, Tetrapol.uiInfo(t, n), n) }
        val si0 = ui(Tetrapol.buildSysInfo(Tetrapol.SysInfo(country = 33, systemId = 2, locArea = 5, bnId = 1, bsId = 9, rswId = 2, uScramble = 50, cellConfig = 0)))
        val si1 = ui(Tetrapol.buildSysInfo(Tetrapol.SysInfo(country = 33, systemId = 2, locArea = 5, bnId = 1, bsId = 9, rswId = 2, uScramble = 50, cellConfig = 0, bch = 1)))
        val grp = ui(Tetrapol.buildGroupActivation(2345, 120, 61, 0x00))
        val fill = Tetrapol.blockFrames(ByteArray(8), scr)[0]
        val out = ArrayList<Byte>()
        for (s in 0 until superframes) {
            var i = 0
            while (i < 200) {
                val m = i % 100
                val fr = when {
                    m == 0 -> Tetrapol.blockFrames(if (i == 0) si0 else si1, scr)
                    m == 20 -> Tetrapol.blockFrames(grp, scr)
                    else -> listOf(fill)
                }
                for (f in fr) out += Tetrapol.encodeData(f, band).toList()
                i += fr.size
            }
        }
        return out.toByteArray()
    }

    @Test
    fun receiverReadsAControlChannel() {
        for (band in intArrayOf(Tetrapol.UHF, Tetrapol.VHF)) {
            val ev = ArrayList<TetrapolEvent>()
            val rx = TetrapolReceiver { ev += it }
            val (re, im) = TetrapolReceiver.modulate(controlChannel(band, 73, 2))
            val rnd = Random(1)
            for (i in re.indices) { re[i] += (rnd.nextFloat() - 0.5f) * 0.3f; im[i] += (rnd.nextFloat() - 0.5f) * 0.3f }
            var o = 0
            while (o < re.size) { val k = minOf(4096, re.size - o); rx.feedBaseband(re.copyOfRange(o, o + k), im.copyOfRange(o, o + k), k); o += k }
            val lock = ev.filterIsInstance<TetrapolEvent.Locked>().firstOrNull()
            assertNotNull(lock); assertEquals(band, lock!!.band); assertEquals(73, lock.scramble); assertTrue(lock.inverted)
            val cell = ev.filterIsInstance<TetrapolEvent.Cell>().firstOrNull()
            assertNotNull(cell); assertEquals(33, cell!!.info.country); assertEquals(9, cell.info.bsId)
            val g = ev.filterIsInstance<TetrapolEvent.Group>().firstOrNull()
            assertNotNull(g); assertEquals(2345, g!!.groupId); assertEquals(120, g.channelId); assertTrue(g.clear)
        }
    }

    @Test
    fun receiverFromRawHackRfSamples() {
        // the frames as FM at 2.048 MS/s, the channel a quarter of the rate above the tuned frequency, 8-bit I/Q
        val bits = controlChannel(Tetrapol.UHF, 12, 1)
        Tetrapol.diffEncode(bits, 0)
        val fs = TetrapolReceiver.SAMPLE_RATE.toDouble()
        val sps = 256
        val buf = ByteArray(bits.size * sps * 2)
        var ph = 0.0; var lvl = 0.0
        val rnd = Random(5)
        for (i in 0 until bits.size * sps) {
            val target = if (bits[i / sps].toInt() == 0) -1.0 else 1.0   // inverted, as a downlink
            lvl += (target - lvl) * 0.03
            ph += 2 * Math.PI * (512_000.0 + 2000.0 * lvl) / fs
            buf[2 * i] = (60 * Math.cos(ph) + rnd.nextInt(-8, 9)).toInt().toByte()
            buf[2 * i + 1] = (60 * Math.sin(ph) + rnd.nextInt(-8, 9)).toInt().toByte()
        }
        val ev = ArrayList<TetrapolEvent>()
        val rx = TetrapolReceiver { ev += it }
        var o = 0
        while (o < buf.size) { val k = minOf(262_144, buf.size - o); rx.feed(buf.copyOfRange(o, o + k), k); o += k }
        val lock = ev.filterIsInstance<TetrapolEvent.Locked>().firstOrNull()
        assertNotNull(lock); assertEquals(12, lock!!.scramble); assertTrue(lock.inverted)
        assertTrue(ev.any { it is TetrapolEvent.Cell })
        assertTrue(ev.any { it is TetrapolEvent.Group })
    }
}
