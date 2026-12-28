package com.allnetworktools

import com.allnetworktools.data.sdr.Tetra
import com.allnetworktools.data.sdr.TetraCall
import com.allnetworktools.data.sdr.TetraCallTracker
import com.allnetworktools.data.sdr.TetraDemod
import com.allnetworktools.data.sdr.TetraEvent
import com.allnetworktools.data.sdr.TetraProof

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class TetraTest {
    private val sync = Tetra.Sync(colour = 13, timeslot = 1, frame = 18, multiframe = 5, mcc = 208, mnc = 1234)

    @Test fun motherCodeMatchesMayhemTable() {
        // next_output of Mayhem's tetra_viterbi.cpp
        val table = arrayOf(intArrayOf(0, 15), intArrayOf(11, 4), intArrayOf(6, 9), intArrayOf(13, 2), intArrayOf(5, 10), intArrayOf(14, 1), intArrayOf(3, 12), intArrayOf(8, 7),
            intArrayOf(15, 0), intArrayOf(4, 11), intArrayOf(9, 6), intArrayOf(2, 13), intArrayOf(10, 5), intArrayOf(1, 14), intArrayOf(12, 3), intArrayOf(7, 8))
        for (s in 0 until 16) for (u in 0..1) assertEquals("state $s bit $u", table[s][u], Tetra.outputs(s, u))
    }

    @Test fun blocksRoundTripAndCorrectErrors() {
        val rnd = Random(3)
        for (t in listOf(Tetra.BSCH, Tetra.SCH_HD, Tetra.SCH_F)) {
            val info = IntArray(t.type1) { rnd.nextInt(2) }
            val coded = Tetra.encodeBlock(t, info, 0x1234567)
            assertEquals(t.type5, coded.size)
            // A few bit errors spread over the block are corrected.
            for (k in 0 until coded.size / 40) coded[(k * 37 + 5) % coded.size] = coded[(k * 37 + 5) % coded.size] xor 1
            assertTrue(Tetra.decodeBlock(t, coded, 0x1234567)!!.contentEquals(info))
            // The wrong scrambling fails the CRC.
            assertNull(Tetra.decodeBlock(t, Tetra.encodeBlock(t, info, 0x1234567), 3))
        }
    }

    @Test fun syncParsesBack() {
        val b = Tetra.decodeBlock(Tetra.BSCH, Tetra.encodeBlock(Tetra.BSCH, Tetra.syncBits(sync), Tetra.SCRAMB_BSCH), Tetra.SCRAMB_BSCH)
        assertEquals(sync, Tetra.parseSync(b!!))
    }

    private fun sysInfo(la: Int, enc: Boolean): IntArray {
        val b = IntArray(124)
        b[0] = 1; b[1] = 0 // MAC-BROADCAST
        for (i in 0 until 14) b[82 + i] = (la shr (13 - i)) and 1
        b[122] = if (enc) 1 else 0
        return b
    }

    internal fun stream(slots: Int, offsetHz: Double = 0.0, noise: Float = 0f): Pair<FloatArray, FloatArray> {
        val sc = Tetra.cellScrambling(sync.mcc, sync.mnc, sync.colour)
        val bits = ArrayList<Int>()
        for (s in 0 until slots) {
            val slot = if (s % 18 == 3) Tetra.syncSlot(sync, sysInfo(4321, true), Random(s.toLong()))
            else Tetra.normalSlot(sc, null, sysInfo(4321, true), Random(s.toLong()))
            slot.forEach { bits += it }
        }
        val (re, im) = Tetra.modulate(bits.toIntArray(), TetraDemod.SPS, offsetHz)
        if (noise > 0f) { val r = Random(9); for (i in re.indices) { re[i] += noise * r.nextGaussian().toFloat(); im[i] += noise * r.nextGaussian().toFloat() } }
        return re to im
    }

    @Test fun demodulatorFindsTheCellAndDecodesItsBlocks() {
        val events = ArrayList<TetraEvent>()
        val d = TetraDemod { events += it }
        val (re, im) = stream(60, offsetHz = 300.0, noise = 0.05f)
        d.feed(re, im, re.size)
        val cell = events.filterIsInstance<TetraEvent.Cell>().firstOrNull()
        assertNotNull(cell)
        assertEquals(208, cell!!.sync.mcc)
        assertEquals(1234, cell.sync.mnc)
        val blocks = events.filterIsInstance<TetraEvent.Block>()
        assertTrue("blocks ${blocks.size}", blocks.count { it.ok } >= 40)
        assertTrue(blocks.count { !it.ok } <= 2)
        assertEquals(Tetra.Mac.SysInfo(4321, true), blocks.first { it.ok }.mac)
    }

    @Test fun proofFindsTetraNotNoise() {
        val (re, im) = stream(20, offsetHz = -400.0, noise = 0.1f)
        assertTrue(TetraProof.count(re, im, re.size) >= 8)
        val r = Random(4)
        val nr = FloatArray(re.size) { r.nextGaussian().toFloat() }
        val ni = FloatArray(re.size) { r.nextGaussian().toFloat() }
        assertTrue(TetraProof.count(nr, ni, nr.size) <= 1)
    }

    /** The whole chain from the radio's bytes: tuned a quarter of the rate below, the carrier 1.5 kHz off. */
    @Test fun receiverFromRadioBytes() {
        val rate = com.allnetworktools.data.sdr.TetraReceiver.SAMPLE_RATE
        val sps = rate / Tetra.SYMBOL_RATE
        val sc = Tetra.cellScrambling(sync.mcc, sync.mnc, sync.colour)
        val bits = (0 until 40).flatMap { s ->
            (if (s % 18 == 2) Tetra.syncSlot(sync, sysInfo(77, false), Random(s.toLong())) else Tetra.normalSlot(sc, null, sysInfo(77, false), Random(s.toLong()))).toList()
        }.toIntArray()
        val (re, im) = Tetra.modulate(bits, sps, rate / 4.0 + 1_500.0)
        val peak = re.indices.maxOf { kotlin.math.hypot(re[it].toDouble(), im[it].toDouble()) }
        val r = Random(7)
        val bytes = ByteArray(2 * re.size)
        for (i in re.indices) {
            bytes[2 * i] = (re[i] / peak * 50 + r.nextGaussian() * 3).toInt().coerceIn(-127, 127).toByte()
            bytes[2 * i + 1] = (im[i] / peak * 50 + r.nextGaussian() * 3).toInt().coerceIn(-127, 127).toByte()
        }
        val events = ArrayList<com.allnetworktools.data.sdr.TetraEvent>()
        val rx = com.allnetworktools.data.sdr.TetraReceiver { events += it }
        var off = 0
        while (off < bytes.size) { val n = minOf(131072, bytes.size - off); rx.feed(bytes.copyOfRange(off, off + n), n); off += n }
        assertEquals(1234, events.filterIsInstance<com.allnetworktools.data.sdr.TetraEvent.Cell>().first().sync.mnc)
        val blocks = events.filterIsInstance<com.allnetworktools.data.sdr.TetraEvent.Block>()
        assertTrue("ok ${blocks.count { it.ok }} bad ${blocks.count { !it.ok }}", blocks.count { it.ok } >= 25)
        assertEquals(Tetra.Mac.SysInfo(77, false), blocks.first { it.ok }.mac)
    }

    // --- The MAC, LLC, MLE and CMCE layers on synthetic PDUs, written bit by bit as EN 300 392-2 lays them out (issue #41).

    /** Bits written in order, most significant first. */
    private class Bits {
        val l = ArrayList<Int>()
        fun put(n: Int, v: Long): Bits { for (i in n - 1 downTo 0) l += ((v shr i) and 1L).toInt(); return this }
        fun put(n: Int, v: Int) = put(n, v.toLong())
        fun put(b: Bits): Bits { l += b.l; return this }
        val size get() = l.size
    }

    private val ssi = 0xABCDE1L
    private val addressBits = mapOf(1 to 24, 2 to 10, 3 to 24, 4 to 24, 5 to 34, 6 to 30, 7 to 34)

    /** Basic service information (14.8.2): circuit mode, end-to-end flag, communication type, then 2 bits. */
    private fun basic(circuit: Int, e2e: Boolean, comm: Int) = (circuit shl 5) or ((if (e2e) 1 else 0) shl 4) or (comm shl 2)

    /** D-SETUP (14.7.1.12) without optional elements. */
    private fun dSetup(id: Int, basic: Int, grant: Int = 3, priority: Int = 5, duplex: Boolean = false) = Bits()
        .put(5, 7).put(14, id).put(4, 3).put(1, 0).put(1, if (duplex) 1 else 0).put(8, basic).put(2, grant).put(1, 1).put(4, priority).put(1, 0)

    /** D-CONNECT (14.7.1.4) with its optional call priority and basic service information. */
    private fun dConnect(id: Int, grant: Int, priority: Int, basic: Int) = Bits()
        .put(5, 2).put(14, id).put(4, 3).put(1, 0).put(1, 0).put(2, grant).put(1, 1).put(1, 1)
        .put(1, 1).put(1, 1).put(4, priority).put(1, 1).put(8, basic).put(1, 0).put(1, 0).put(1, 0).put(1, 0)

    private fun dTxGranted(id: Int, grant: Int, e2e: Boolean = false) = Bits()
        .put(5, 11).put(14, id).put(2, grant).put(1, 1).put(1, if (e2e) 1 else 0).put(1, 0).put(1, 0)
    private fun dTxCeased(id: Int) = Bits().put(5, 9).put(14, id).put(1, 1).put(1, 0)
    private fun dRelease(id: Int) = Bits().put(5, 6).put(14, id).put(5, 1).put(1, 0)

    /** MLE (18.5.21): the protocol discriminator, then the PDU. */
    private fun mle(pd: Int, pdu: Bits) = Bits().put(3, pd).put(pdu)

    /** MLE protocol discriminators written as the spec numbers them (18.5.21), not from the parser's constants. */
    private val MM = 1
    private val CMCE = 2

    @Test fun protocolNumbersAreTheSpecs() {
        // EN 300 392-2 18.5.21 and 14.8.28, as osmo-tetra has them: the encoder above writes these literals.
        assertEquals(1, Tetra.MLE_MM)
        assertEquals(2, Tetra.MLE_CMCE)
        assertEquals(
            listOf(0, 1, 2, 3, 4, 6, 7, 9, 11, 12, 13, 15),
            listOf(Tetra.D_ALERT, Tetra.D_CALL_PROCEEDING, Tetra.D_CONNECT, Tetra.D_CONNECT_ACK, Tetra.D_DISCONNECT, Tetra.D_RELEASE,
                Tetra.D_SETUP, Tetra.D_TX_CEASED, Tetra.D_TX_GRANTED, Tetra.D_TX_WAIT, Tetra.D_TX_INTERRUPT, Tetra.D_SDS_DATA),
        )
    }

    /** An LLC PDU (21.2.1) of [type]: its N(R) / N(S) set to 1 so a wrong skip shows, and the FCS of types 4-7. */
    private fun llc(type: Int, sdu: Bits): Bits {
        val b = Bits().put(4, type)
        when (type) { 0, 4 -> b.put(2, 3); 1, 3, 5, 7 -> b.put(1, 1) }
        b.put(sdu)
        if (type >= 4) b.put(32, 0xDEADBEEFL)
        return b
    }

    /** A channel allocation element (21.5.2). */
    private fun alloc(slots: Int, carrier: Int, ext: Triple<Int, Int, Int>? = null, monitoring: Int = 1, upDown: Int = 3, type: Int = 0): Bits {
        val b = Bits().put(2, type).put(4, slots).put(2, upDown).put(1, 0).put(1, 0).put(12, carrier)
        if (ext == null) b.put(1, 0) else b.put(1, 1).put(4, ext.first).put(2, ext.second).put(3, ext.third).put(1, 0)
        b.put(2, monitoring)
        if (monitoring == 0) b.put(2, 1)
        if (upDown == 0) {
            b.put(2, 3).put(3, 0).put(3, 0).put(3, 0).put(3, 0).put(3, 0).put(4, 0).put(5, 0)
            b.put(2, 1).put(11, 0x5A5) // napping information
            b.put(4, 0).put(1, 1).put(16, 0xFFFF).put(1, 0).put(1, 0)
        }
        return b
    }

    /** A MAC-RESOURCE (21.4.3.1) with its length and fill bits worked out; past the address, random bits when encrypted. */
    private fun resource(sdu: Bits?, alloc: Bits? = null, addrType: Int = 1, enc: Int = 0, powerControl: Boolean = true, slotGranting: Boolean = true): Bits {
        val b = Bits().put(2, 0).put(1, 0).put(1, 0).put(2, enc).put(1, 0).put(6, 0).put(3, addrType)
        b.put(addressBits.getValue(addrType), ssi and ((1L shl addressBits.getValue(addrType)) - 1))
        if (enc != 0) { val r = Random(5); repeat(60) { b.l += r.nextInt(2) } }
        else {
            if (powerControl) b.put(1, 1).put(4, 9) else b.put(1, 0)
            if (slotGranting) b.put(1, 1).put(8, 0xC3) else b.put(1, 0)
            if (alloc != null) b.put(1, 1).put(alloc) else b.put(1, 0)
            sdu?.let { b.put(it) }
        }
        if (b.size % 8 != 0) { b.l[2] = 1; b.l += 1; while (b.size % 8 != 0) b.l += 0 }
        val octets = b.size / 8
        for (i in 0 until 6) b.l[7 + i] = (octets shr (5 - i)) and 1
        return b
    }

    private fun block(vararg pdus: Bits, size: Int = Tetra.SCH_F.type1): IntArray {
        val all = pdus.flatMap { it.l }
        assertTrue("PDUs of ${all.size} bits", all.size <= size)
        return IntArray(size) { if (it < all.size) all[it] else 0 }
    }

    private fun only(b: IntArray) = Tetra.parseMacs(b).single() as Tetra.Mac.Resource

    @Test fun callControlIsDiscriminatorTwoNotMobilityManagement() {
        val setup = only(block(resource(llc(2, mle(2, dSetup(1234, basic(0, false, 1)))))))
        assertEquals(2, setup.mle)
        assertEquals(7, setup.cmce!!.type)
        assertEquals(1234, setup.cmce.callId)
        // A mobility management message of type 7 is not a call set-up.
        val mm = only(block(resource(llc(2, mle(1, Bits().put(4, 7).put(20, 0))))))
        assertEquals(1, mm.mle)
        assertNull(mm.cmce)
    }

    @Test fun everyBasicLinkPduTypeFindsItsSdu() {
        for (type in 0..7) {
            val r = only(block(resource(llc(type, mle(CMCE, dSetup(77, basic(0, false, 1), priority = 9))))))
            assertEquals("LLC type $type", 77, r.cmce?.callId)
            assertEquals("LLC type $type", 9, r.cmce?.priority)
        }
        // The advanced link is not read.
        assertNull(only(block(resource(Bits().put(4, 8).put(40, 0)))).cmce)
    }

    @Test fun everyAddressTypeIsSkippedAndNeverKept() {
        for (t in 1..7) {
            val r = only(block(resource(llc(1, mle(CMCE, dSetup(300 + t, basic(0, false, 1)))), addrType = t)))
            assertEquals("address type $t", 300 + t, r.cmce?.callId)
            assertFalse(r.toString().contains(ssi.toString()))
        }
    }

    @Test fun channelAllocationIsReadAndTheSduFollows() {
        val plain = only(block(resource(llc(0, mle(CMCE, dSetup(5, basic(0, false, 1)))), alloc(0b0100, 1234))))
        assertEquals(Tetra.ChannelAlloc(0, 0b0100, 3, false, false, 1234, monitoring = 1), plain.alloc)
        assertEquals(listOf(2), plain.alloc!!.slots)
        assertEquals(5, plain.cmce?.callId)
        // Another band, frame 18 monitoring and the augmented allocation, without power control or slot granting.
        val ext = only(block(resource(llc(0, mle(CMCE, dSetup(6, basic(0, false, 1)))), alloc(0b0011, 600, Triple(4, 2, 3), monitoring = 0, upDown = 0), powerControl = false, slotGranting = false)))
        val a = ext.alloc!!
        assertEquals(listOf(3, 4), a.slots)
        assertEquals(600, a.carrier); assertEquals(4, a.band); assertEquals(2, a.offset); assertEquals(3, a.duplexSpacing)
        assertEquals(6, ext.cmce?.callId)
        assertEquals(Tetra.D_SETUP, ext.cmce?.type)
    }

    @Test fun encryptedResourceIsFlaggedAndNotRead() {
        val r = only(block(resource(llc(0, mle(CMCE, dSetup(5, basic(0, false, 1)))), enc = 2)))
        assertTrue(r.encrypted)
        assertNull(r.cmce); assertNull(r.alloc)
    }

    @Test fun associatedPdusInOneBlock() {
        val macs = Tetra.parseMacs(block(
            resource(llc(1, mle(CMCE, dTxCeased(10)))),
            resource(llc(2, mle(CMCE, dSetup(11, basic(0, false, 1))))),
        ))
        assertEquals(listOf(Tetra.D_TX_CEASED, Tetra.D_SETUP), macs.map { (it as Tetra.Mac.Resource).cmce?.type })
        assertEquals(listOf(10, 11), macs.map { (it as Tetra.Mac.Resource).cmce?.callId })
    }

    @Test fun callControlFields() {
        val s = only(block(resource(llc(1, mle(CMCE, dSetup(42, basic(1, true, 0), grant = 0, priority = 12, duplex = true)))))).cmce!!
        assertEquals(Tetra.Cmce(Tetra.D_SETUP, 42, true, Tetra.BasicService(1, true, 0), 0, 12), s)
        assertFalse(s.basic!!.speech)
        val c = only(block(resource(llc(1, mle(CMCE, dConnect(43, 0, 7, basic(0, false, 1))))))).cmce!!
        assertEquals(7, c.priority); assertEquals(Tetra.BasicService(0, false, 1), c.basic); assertEquals(0, c.txGrant)
        val g = only(block(resource(llc(1, mle(CMCE, dTxGranted(44, 3, e2e = true)))))).cmce!!
        assertEquals(3, g.txGrant); assertEquals(true, g.endToEnd)
        // Short data is counted by type, with no call and nothing of its content.
        val sds = only(block(resource(llc(1, mle(CMCE, Bits().put(5, 15).put(2, 1).put(24, ssi).put(40, 0x1234567890L)))))).cmce!!
        assertEquals(Tetra.Cmce(Tetra.D_SDS_DATA), sds)
    }

    @Test fun halfSlotPduWithFillBits() {
        val b = block(resource(llc(2, mle(CMCE, dTxCeased(99))), powerControl = false, slotGranting = false), size = Tetra.SCH_HD.type1)
        assertEquals(99, only(b).cmce?.callId)
    }

    @Test fun sysInfoGivesTheCarrierFrequency() {
        val b = IntArray(124)
        fun put(at: Int, n: Int, v: Int) { for (i in 0 until n) b[at + i] = (v shr (n - 1 - i)) and 1 }
        put(0, 2, 2); put(2, 2, 0); put(4, 12, 3600); put(16, 4, 3); put(20, 2, 1); put(22, 3, 5); b[25] = 1
        put(82, 14, 1042); b[122] = 1
        val s = Tetra.parseMac(b) as Tetra.Mac.SysInfo
        assertEquals(Tetra.Mac.SysInfo(1042, true, 3600, 3, 1, 5, true), s)
        assertEquals(390_006_250L, s.mainHz)
        assertEquals(390_000_000L, Tetra.downlinkHz(3, 3600, 0))
        assertEquals(389_993_750L, Tetra.downlinkHz(3, 3600, 2))
        assertEquals(420_012_500L, Tetra.downlinkHz(4, 800, 3))
    }

    private fun res(pdu: Bits, alloc: Bits? = null) = only(block(resource(llc(1, mle(CMCE, pdu)), alloc)))

    @Test fun callTrackerLifecycle() {
        val t = TetraCallTracker()
        t.sysInfo(Tetra.Mac.SysInfo(1, false, mainCarrier = 3600, band = 3, offset = 0))
        t.resource(res(dSetup(500, basic(0, false, 1), grant = 3, priority = 4), alloc(0b0100, 3600)), 1_000)
        var c = t.calls(2_000).single()
        assertEquals(TetraCall.Kind.GROUP, c.kind)
        assertEquals(true, c.speech)
        assertEquals(TetraCall.Cipher.CLEAR, c.cipher)
        assertEquals(listOf(2), c.timeslots)
        assertEquals(3600, c.carrier)
        assertEquals(390_000_000L, c.frequencyHz)
        assertEquals(true, c.onThisCarrier)
        assertEquals(4, c.priority)
        assertEquals(1_000L, c.durationMs)
        assertTrue(c.transmitting)
        t.resource(res(dTxCeased(500)), 5_000)
        assertFalse(t.calls(5_000).single().transmitting)
        t.resource(res(dTxGranted(500, 3)), 8_000)
        assertTrue(t.calls(8_000).single().transmitting)
        t.resource(res(dTxCeased(500)), 9_000)
        t.resource(res(dRelease(500)), 12_000)
        assertTrue(t.calls(12_000).isEmpty())
    }

    @Test fun callTrackerTimesOut() {
        val t = TetraCallTracker()
        t.resource(res(dSetup(1, basic(0, false, 0), grant = 1)), 0)
        t.resource(res(dSetup(2, basic(0, false, 1), grant = 3)), 0)
        t.expire(TetraCallTracker.IDLE_TIMEOUT_MS + 1)
        // The idle call is gone; the one with the floor lasts longer.
        assertEquals(listOf(TetraCall.Kind.GROUP), t.calls(TetraCallTracker.IDLE_TIMEOUT_MS + 1).map { it.kind })
        t.expire(TetraCallTracker.ON_AIR_TIMEOUT_MS + 1)
        assertTrue(t.calls(TetraCallTracker.ON_AIR_TIMEOUT_MS + 1).isEmpty())
    }

    @Test fun trafficOnItsSlotKeepsACallAlive() {
        val t = TetraCallTracker()
        t.sysInfo(Tetra.Mac.SysInfo(1, false, mainCarrier = 100, band = 4))
        t.resource(res(dSetup(9, basic(0, false, 1), grant = 1), alloc(0b0010, 100)), 0)
        t.traffic(2, 25_000) // another timeslot
        t.traffic(3, 25_000)
        t.expire(40_000)
        assertEquals(1, t.calls(40_000).size)
        // Elsewhere: not on this carrier, and traffic here does not keep it.
        t.resource(res(dSetup(10, basic(0, false, 1), grant = 1), alloc(0b0010, 101)), 40_000)
        assertEquals(false, t.calls(40_000).first().onThisCarrier)
        t.traffic(3, 60_000)
        t.expire(71_000)
        assertEquals(listOf(true), t.calls(71_000).map { it.onThisCarrier })
    }

    @Test fun encryptionClassification() {
        val t = TetraCallTracker()
        t.resource(res(dSetup(1, basic(0, true, 1))), 0)
        assertEquals(TetraCall.Cipher.END_TO_END, t.calls(0).single().cipher)
        t.resource(res(dSetup(2, basic(0, false, 0))), 0)
        assertEquals(TetraCall.Cipher.CLEAR, t.calls(0).first().cipher)
        t.resource(res(dTxGranted(2, 0, e2e = true)), 0)
        assertEquals(TetraCall.Cipher.END_TO_END, t.calls(0).first().cipher)
        t.resource(res(dSetup(3, basic(0, false, 3))), 0)
        assertEquals(TetraCall.Kind.BROADCAST, t.calls(0).first().kind)
        // The cell offers air interface encryption: that says nothing of a call whose call control came in the clear.
        t.sysInfo(Tetra.Mac.SysInfo(1, true))
        assertEquals(TetraCall.Cipher.CLEAR, t.calls(0).first().cipher)
        assertEquals(TetraCall.Cipher.END_TO_END, t.calls(0).last().cipher)
    }

    @Test fun anEncryptedResourceAddsNoCall() {
        val t = TetraCallTracker()
        val r = only(block(resource(llc(1, mle(CMCE, dSetup(7, basic(0, false, 1)))), alloc(0b0100, 3600), enc = 1)))
        assertTrue(r.encrypted)
        t.resource(r, 0)
        // Neither its call identifier nor its channel allocation can be read: nothing to show.
        assertTrue(t.calls(0).isEmpty())
    }

    @Test fun thisCarrierFollowsTheTuningNotTheMainCarrier() {
        val t = TetraCallTracker()
        // Main carrier 3600 (390.000 MHz), the radio tuned to the secondary carrier 3604 (390.100 MHz), 3 kHz off.
        t.sysInfo(Tetra.Mac.SysInfo(1, false, mainCarrier = 3600, band = 3, offset = 0))
        t.tunedHz = 390_103_000L
        t.resource(res(dSetup(1, basic(0, false, 1), grant = 1), alloc(0b0100, 3604)), 0)
        t.resource(res(dSetup(2, basic(0, false, 1), grant = 1), alloc(0b0010, 3600)), 0)
        assertEquals(listOf(false, true), t.calls(0).map { it.onThisCarrier })
        // Traffic on timeslot 2 of the tuned carrier keeps the call there, not the one on the main carrier.
        t.traffic(2, 25_000)
        t.expire(40_000)
        assertEquals(listOf(listOf(2)), t.calls(40_000).map { it.timeslots })
        // With no tuning known, the cell's main carrier is taken as the tuned one.
        val u = TetraCallTracker()
        u.sysInfo(Tetra.Mac.SysInfo(1, false, mainCarrier = 3600, band = 3, offset = 0))
        u.resource(res(dSetup(3, basic(0, false, 1)), alloc(0b0100, 3600)), 0)
        assertEquals(true, u.calls(0).single().onThisCarrier)
    }

    @Test fun noIdentityReachesTheCalls() {
        val t = TetraCallTracker()
        t.resource(res(dSetup(12345, basic(0, false, 0)), alloc(0b1000, 2000)), 1_000)
        val c = t.calls(3_000).single()
        // Only what kind of call, where and how long: no address, no call identifier.
        assertEquals(
            setOf("kind", "speech", "cipher", "duplex", "priority", "timeslots", "carrier", "frequencyHz", "onThisCarrier", "startMs", "durationMs", "transmitting"),
            TetraCall::class.java.declaredFields.filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) }.map { it.name }.toSet(),
        )
        assertFalse(c.toString().contains("12345"))
        assertFalse(c.toString().contains(ssi.toString()))
    }

    @Test fun demodulatorNumbersTrafficSlotsAndReadsSecondHalves() {
        val s2 = Tetra.Sync(colour = 5, timeslot = 1, frame = 17, multiframe = 2, mcc = 208, mnc = 77)
        val sc = Tetra.cellScrambling(s2.mcc, s2.mnc, s2.colour)
        val second = block(resource(llc(1, mle(CMCE, dTxCeased(321))), powerControl = false, slotGranting = false), size = Tetra.SCH_HD.type1)
        val bits = ArrayList<Int>()
        val slots = 32
        for (s in 0 until slots) {
            val r = Random(100L + s)
            val slot = when {
                s == 3 -> Tetra.syncSlot(s2, sysInfo(9, false), r)
                s < 3 || s == 5 -> Tetra.normalSlot(sc, null, sysInfo(9, false), r, half2 = second)
                // A traffic slot: training 1 around bits that are no signalling block.
                else -> IntArray(Tetra.SLOT_BITS) { r.nextInt(2) }.also { Tetra.N_TRAIN.copyInto(it, Tetra.NB_BLOCK1 + 216 + 14) }
            }
            slot.forEach { bits += it }
        }
        val (re, im) = Tetra.modulate(bits.toIntArray(), TetraDemod.SPS, 200.0)
        val events = ArrayList<TetraEvent>()
        val d = TetraDemod { events += it }
        d.feed(re, im, re.size)
        // Silence after, so the last bursts are passed on.
        d.feed(FloatArray(4000), FloatArray(4000), 4000)
        // After the synchronisation burst (frame 17, timeslot 1): slot k is timeslot k mod 4 + 1; frame 18 carries none.
        val expected = (4 until slots).filter { it != 5 }.map { it - 3 }.filter { k -> (16 * 4 + k) / 4 % 18 != 17 }.map { k -> k % 4 + 1 }
        assertEquals(expected, events.filterIsInstance<TetraEvent.Traffic>().map { it.timeslot })
        val blocks = events.filterIsInstance<TetraEvent.Block>()
        val ceased = blocks.flatMap { it.macs }.filterIsInstance<Tetra.Mac.Resource>().mapNotNull { it.cmce }
        assertEquals(listOf(321), ceased.map { it.callId })
        // Second halves are passed on for their PDUs only, kept out of the error rate; the first halves count.
        assertTrue(blocks.filter { !it.counted }.all { b -> b.macs.any { (it as? Tetra.Mac.Resource)?.cmce?.callId == 321 } })
        assertEquals(1, blocks.count { !it.counted })
        assertTrue(blocks.any { it.counted && it.ok && it.mac is Tetra.Mac.SysInfo })
        // In the order of the bursts: the cell before its blocks.
        assertTrue(events.indexOfFirst { it is TetraEvent.Cell } < events.indexOfFirst { it is TetraEvent.Traffic })
    }
}
