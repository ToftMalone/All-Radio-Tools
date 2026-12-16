package com.allnetworktools

import com.allnetworktools.data.osnma.Bits
import com.allnetworktools.data.osnma.Crc24q
import com.allnetworktools.data.osnma.Gst
import com.allnetworktools.data.osnma.InavPage
import com.allnetworktools.data.osnma.Osnma
import com.allnetworktools.data.osnma.OsnmaCrypto
import com.allnetworktools.data.osnma.OsnmaPublicKey
import com.allnetworktools.data.osnma.OsnmaReport
import com.allnetworktools.data.osnma.OsnmaVerdict
import com.allnetworktools.data.osnma.TrustAnchors
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Random

/**
 * Galileo OSNMA, end to end on a made-up Galileo: a fresh ECDSA key in a Merkle tree, a TESLA chain signed with it,
 * and four satellites broadcasting their pages with tags over their navigation data.
 */
class OsnmaTest {
    private val rnd = Random(42)
    private fun random(n: Int) = Bits(BooleanArray(n) { rnd.nextBoolean() })
    private fun u(v: Number, n: Int) = Bits.uint(v.toLong(), n)
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun keyPair(curve: String): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec(curve)) }.generateKeyPair()

    private fun compressed(k: ECPublicKey): ByteArray {
        val len = (k.params.curve.field.fieldSize + 7) / 8
        val x = k.w.affineX.toByteArray().let { b -> ByteArray(len - minOf(len, b.size)) + b.takeLast(minOf(len, b.size)) }
        return byteArrayOf(if (k.w.affineY.testBit(0)) 3 else 2) + x
    }

    /** The JCA's DER signature as Galileo sends it: r ‖ s. */
    private fun raw(der: ByteArray, len: Int): ByteArray {
        var i = 2 + if (der[1].toInt() and 0x80 != 0) der[1].toInt() and 0x7F else 0
        fun int(): ByteArray {
            val n = der[i + 1].toInt() and 0xFF
            val v = der.copyOfRange(i + 2, i + 2 + n).dropWhile { it.toInt() == 0 }.toByteArray()
            i += 2 + n
            return ByteArray(len - v.size) + v
        }
        return int() + int()
    }

    /** Four satellites, a TESLA chain of 40 keys from 10:00 on week 1300, MAC look-up table 33. */
    private inner class Galileo {
        val sats = listOf(3, 11, 24, 30)
        private val kp = keyPair("secp256r1")
        private val pk = OsnmaPublicKey(1, 1, compressed(kp.public as ECPublicKey))
        private val siblings = List(4) { ByteArray(32).also(rnd::nextBytes) }
        val anchors = TrustAnchors(OsnmaCrypto.merkleRoot(pk.leaf, 0, siblings), listOf(pk to (0 to siblings)))
        val gst0 = Gst(1300, 10 * 3600)
        private val alpha = random(48)
        private val keys: List<ByteArray>
        private val nmaHeader = u(0b10_00_001_0, 8)
        private val dsm: Bits
        /** The data each satellite should broadcast (the tags cover it), and what it does broadcast. */
        private val words = HashMap<Int, Map<Int, Bits>>()
        val sent = HashMap<Int, MutableMap<Int, Bits>>()

        init {
            val chain = ArrayList<ByteArray>()
            chain += ByteArray(16).also(rnd::nextBytes)
            for (i in 40 downTo 1) chain += OsnmaCrypto.sha256(chain.last() + gstOf(i - 1).bits.bytes() + alpha.bytes()).copyOf(16)
            keys = chain.reversed()
            val fields = u(2, 4) + u(1, 4) + u(0, 2) + u(1, 2) + u(0, 2) + u(0, 2) + u(4, 4) + u(9, 4) + u(33, 8) + u(0, 4) +
                u(gst0.wn, 12) + u(gst0.tow / 3600, 8) + alpha + Bits.of(keys[0])
            val m = nmaHeader + fields.sub(8)
            val der = Signature.getInstance("SHA256withECDSA").run { initSign(kp.private); update(m.bytes()); sign() }
            val ds = Bits.of(raw(der, 32))
            dsm = fields + ds + Bits.of(OsnmaCrypto.sha256((m + ds).bytes()), 0, 832 - 232 - 512)
            sats.forEach { s ->
                val iod = rnd.nextInt(1024)
                words[s] = mapOf(
                    1 to u(1, 6) + u(iod, 10) + random(112), 2 to u(2, 6) + u(iod, 10) + random(112),
                    3 to u(3, 6) + u(iod, 10) + random(112), 4 to u(4, 6) + u(iod, 10) + random(112),
                    5 to u(5, 6) + random(67), 6 to u(6, 6) + random(99), 8 to u(8, 6) + random(122), 10 to u(10, 6) + random(122),
                )
                sent[s] = words[s]!!.toMutableMap()
            }
        }

        fun gstOf(i: Int) = gst0 + (30L * i - 30)
        private fun index(sf: Gst) = ((sf - gst0) / 30).toInt() + 1

        private fun ephemeris(w: Map<Int, Bits>) = w[1]!!.sub(6, 120) + w[2]!!.sub(6, 120) + w[3]!!.sub(6, 122) + w[4]!!.sub(6, 120) + w[5]!!.sub(6, 67)
        private fun time(w: Map<Int, Bits>) = w[6]!!.sub(6, 99) + w[10]!!.sub(86, 42)

        private fun mack(prnA: Int, sf: Gst): Bits {
            val idx = index(sf)
            val slots = if (sf.tow % 60 == 0) listOf("00S", "00E", "04S", "00E", "12S", "00E") else listOf("00S", "00E", "00E", "12S", "00E", "12E")
            val others = sats - prnA
            var o = sf.tow / 30
            val tags = slots.mapIndexed { t, slot ->
                val prnD = if (slot[2] == 'S') prnA else others[o++ % others.size]
                val adkd = slot.substring(0, 2).toInt()
                val nav = if (adkd == 4) time(words[prnD]!!) else ephemeris(words[prnD]!!)
                val head = (if (t == 0) u(prnA, 8) else u(prnD, 8) + u(prnA, 8)) + sf.bits + u(t + 1, 8) + nmaHeader.sub(0, 2)
                val key = keys[idx + if (adkd == 12) 11 else 1]
                val tag = Bits.of(OsnmaCrypto.mac(0, key, (head + nav).bytes())!!, 0, 40)
                if (t == 0) tag + u(0, 12) + u(5, 4) else tag + u(prnD, 8) + u(adkd, 4) + u(5, 4)
            }
            return Bits.concat(tags) + Bits.of(keys[idx]) + u(0, 16)
        }

        /** Page [i] of subframe [sf] from [svid], with the time words carrying that page's time. */
        fun page(svid: Int, sf: Gst, i: Int): InavPage {
            val tow = sf.tow + 2 * i + 1
            val w = sent[svid]!!
            val word = when (i) {
                0 -> w[2]!!
                1 -> w[4]!!
                2 -> w[6]!! + u(tow, 20) + u(0, 3)
                4 -> if ((sf.tow / 30) % 2 == 1) w[10]!! else w[8]!!
                10 -> w[1]!!
                11 -> w[3]!!
                12 -> w[5]!! + u(sf.wn, 12) + u(tow, 20) + u(0, 23)
                else -> u(0, 6) + u(2, 2) + u(0, 88) + u(sf.wn, 12) + u(tow, 20)
            }
            val n = (sf.tow / 30) + sats.indexOf(svid)
            val bid = n % 8
            val hkroot = nmaHeader + u(0, 4) + u(bid, 4) + dsm.sub(bid * 104, 104)
            val osnma = hkroot.sub(i * 8, 8) + mack(svid, sf).sub(i * 32, 32)
            val even = u(0, 2) + word.sub(0, 112)
            val odd = u(2, 2) + word.sub(112, 16) + osnma + u(0, 24)
            val crc = Crc24q.of(even + odd, 0, 196)
            return InavPage(even + u(0, 6) + odd + u(crc, 24) + u(0, 14))
        }
    }

    /** A lone page of word type 0 from [svid], claiming the time [gst] (which nothing authenticates). */
    private fun timeOnlyPage(svid: Int, gst: Gst): InavPage {
        val word = u(0, 6) + u(2, 2) + u(0, 88) + u(gst.wn, 12) + u(gst.tow, 20)
        val even = u(0, 2) + word.sub(0, 112)
        val odd = u(2, 2) + word.sub(112, 16) + u(0, 40) + u(0, 24)
        return InavPage(even + u(0, 6) + odd + u(Crc24q.of(even + odd, 0, 196), 24) + u(0, 14)).also { assertTrue(it.crcOk) }
    }

    /** How the pages reach the engine: as decoded pages, or as Android's bytes, with or without the 4 padding bits. */
    private enum class Layout { Pages, Android, Padded }

    /** The phone's clock (UTC, ms) reading [gstSeconds] of Galileo time. */
    private fun utcOf(gstSeconds: Double) = Math.round((gstSeconds + 1024 * Gst.Week - 18) * 1000) + 315_964_800_000L

    /**
     * Twelve subframes (six minutes) of all four satellites, from 10:01:30: each page as it ends, or with [bursts],
     * each satellite's whole subframe at once, as some chips hand them over. The phone's clock reads Galileo time
     * [delayS] seconds after each page went out (a replay of the signal that late), or nothing when null.
     */
    private fun listen(
        g: Galileo, osnma: Osnma = Osnma(g.anchors), layout: Layout = Layout.Pages, bursts: Boolean = false, delayS: Double? = 0.0,
        forgeTime: Boolean = false,
    ): OsnmaReport {
        val start = g.gst0 + 90
        for (n in 0 until 12) {
            val sf = start + 30L * n
            val order = if (bursts) g.sats.indices.flatMap { k -> (0 until 15).map { k to it } } else (0 until 15).flatMap { i -> g.sats.indices.map { it to i } }
            for ((k, i) in order) {
                val s = g.sats[k]
                val p = g.page(s, sf, i)
                val at = if (bursts) (sf - start + 30) * 1000 + 1150 + k * 40L + i else (sf - start + 2 * i + 1) * 1000 + 1150 + k * 20L
                val android = p.bits.sub(0, 114) + p.bits.sub(120, 114)
                val utc = delayS?.let { utcOf(start.seconds + at / 1000.0 + it) }
                when (layout) {
                    Layout.Pages -> osnma.page(s, p, at, utc)
                    // A page that reads two ways before the chip's layout is known is dropped.
                    Layout.Android -> osnma.androidPage(s, android.bytes(), at, utc)
                    Layout.Padded -> osnma.androidPage(s, (Bits.uint(0, 4) + android).bytes(), at, utc)
                }
                // With [forgeTime], a fake satellite 5 sends, now and then, a page whose time matches the phone's clock.
                if (forgeTime && delayS != null && i == 7 && k == 0) {
                    val phoneS = start.seconds + at / 1000.0 + delayS
                    osnma.page(5, timeOnlyPage(5, Gst.of(phoneS.toLong() - 1)), at + 5, utcOf(phoneS + 0.005))
                }
            }
        }
        return osnma.report()
    }

    @Test fun authenticGalileoIsAuthenticated() {
        val g = Galileo()
        val r = listen(g, layout = Layout.Android)
        assertTrue(r.krootVerified)
        assertEquals(8, r.krootTotal)
        assertEquals(128, r.keySize)
        assertEquals(40, r.tagSize)
        assertTrue("keys ${r.keysOk}", r.keysOk >= 40)
        assertEquals(0, r.keysFailed)
        assertTrue("tags ${r.tagsOk}", r.tagsOk > 100)
        assertEquals(0, r.tagsFailed)
        assertFalse(r.alert)
        assertTrue("dropped ${r.badPages}", r.badPages <= 20)
        g.sats.forEach { s ->
            val sat = r.satellites.first { it.svid == s }
            assertTrue(sat.sendsOsnma == true && sat.navOk > 0 && sat.timeOk > 0 && sat.fails == 0)
            // Each satellite is vouched for by itself and by the others.
            assertTrue(sat.vouchedBy.size > 1)
        }
        assertEquals(1300, r.gst!!.wn)
        assertTrue(r.clockChecked)
        assertEquals(0.0, r.clockOffsetS!!, 1.0)
        assertTrue(r.clockSynced)
        assertEquals(0, r.tagsLate)
        assertEquals(OsnmaVerdict.Authentic, r.verdict)
    }

    @Test fun replayedSignalIsNotAuthentic() {
        // A spoofer replays the genuine signal 40 s late: by then each 30 s key is out, so it could forge the
        // ephemerides and their tags. Those tags reach the phone after their key: none of them counts.
        val r = listen(Galileo(), delayS = 40.0)
        assertTrue(r.krootVerified)
        assertEquals(0, r.tagsFailed)
        assertTrue("late ${r.tagsLate}", r.tagsLate > 100)
        r.satellites.forEach { assertEquals(0, it.timeOk) }
        // Only slow-MAC tags (key out 5 min later) still came in time; the phone's clock is 40 s off anyway.
        assertFalse(r.clockSynced)
        assertEquals(OsnmaVerdict.Unverified, r.verdict)
    }

    @Test fun forgedPageTimeDoesNotSyncTheClock() {
        // The 40 s replay again, with a fake satellite's pages claiming the phone's own time: that time is not
        // authenticated, the clock is read on the verified keys, which come 40 s late.
        val r = listen(Galileo(), delayS = 40.0, forgeTime = true)
        assertTrue(r.krootVerified)
        assertTrue(r.clockChecked)
        assertEquals(-40.0, r.clockOffsetS!!, 3.0)
        assertFalse(r.clockSynced)
        assertEquals(OsnmaVerdict.Unverified, r.verdict)
        // The same fake pages beside a genuine signal change nothing.
        val ok = listen(Galileo(), forgeTime = true)
        assertTrue(ok.clockSynced)
        assertEquals(OsnmaVerdict.Authentic, ok.verdict)
    }

    @Test fun replayLongAfterCountsNoTag() {
        val r = listen(Galileo(), delayS = 600.0)
        assertTrue(r.krootVerified)
        assertEquals(0, r.tagsOk)
        assertTrue(r.tagsLate > 100)
        r.satellites.forEach { assertEquals(0, it.navOk + it.timeOk) }
        assertEquals(OsnmaVerdict.Unverified, r.verdict)
    }

    @Test fun unknownPhoneTimeIsNotAuthentic() {
        val r = listen(Galileo(), delayS = null)
        assertTrue(r.krootVerified)
        assertEquals(0, r.tagsOk)
        assertFalse(r.clockSynced)
        assertEquals(OsnmaVerdict.Unverified, r.verdict)
    }

    @Test fun slightlyOffClockStillAuthentic() {
        // A phone clock 8 s off stays within the tolerance.
        val r = listen(Galileo(), delayS = 8.0)
        assertTrue(r.clockSynced)
        assertTrue("tags ${r.tagsOk}", r.tagsOk > 100)
        assertEquals(OsnmaVerdict.Authentic, r.verdict)
        // A chip handing each subframe over whole, once it ended: the clocks' gap is read on the freshest page.
        val b = listen(Galileo(), delayS = 1.0, bursts = true)
        assertTrue("offset ${b.clockOffsetS}", b.clockSynced)
        assertTrue("tags ${b.tagsOk}", b.tagsOk > 100)
        assertEquals(OsnmaVerdict.Authentic, b.verdict)
    }

    @Test fun pagesHandedOverInBurstsAreTimedByTheirOrder() {
        val r = listen(Galileo(), bursts = true)
        assertTrue(r.krootVerified)
        assertEquals(0, r.keysFailed)
        assertTrue("tags ${r.tagsOk}", r.tagsOk > 100)
        assertEquals(0, r.tagsFailed)
    }

    @Test fun alteredEphemerisFailsItsTags() {
        val g = Galileo()
        // A spoofer moves satellite 24: its broadcast orbit no longer matches what Galileo's tags vouch for.
        g.sent[24]!![3] = g.sent[24]!![3]!!.sub(0, 60) + Bits.uint(1 - g.sent[24]!![3]!!.int(60, 1).toLong(), 1) + g.sent[24]!![3]!!.sub(61)
        val r = listen(g, layout = Layout.Padded)
        assertTrue(r.krootVerified)
        val e24 = r.satellites.first { it.svid == 24 }
        assertTrue(e24.fails > 0)
        assertEquals(0, e24.navOk)
        // Its time parameters were not touched, and the other satellites stay clean.
        assertTrue(e24.timeOk > 0)
        r.satellites.filter { it.svid != 24 }.forEach { assertEquals(0, it.fails) }
    }

    @Test fun forgedKeyRootIsRejected() {
        val g = Galileo()
        // The receiver trusts another Merkle tree: the chain's signature cannot be checked, nothing gets authenticated.
        val other = keyPair("secp256r1")
        val pk = OsnmaPublicKey(1, 1, compressed(other.public as ECPublicKey))
        val siblings = List(4) { ByteArray(32) }
        val r = listen(g, Osnma(TrustAnchors(OsnmaCrypto.merkleRoot(pk.leaf, 0, siblings), listOf(pk to (0 to siblings)))))
        assertFalse(r.krootVerified)
        assertEquals(1, r.krootFailed)
        assertEquals(0, r.tagsOk)
    }

    @Test fun galileoTrustAnchorsHold() {
        // The two published Galileo keys climb their Merkle paths up to the published root.
        assertEquals(listOf(1, 2), TrustAnchors.Galileo.keys.map { it.id })
        // A key with a single bit changed does not.
        val bad = OsnmaPublicKey(2, 1, TrustAnchors.Galileo.keys[1].point.copyOf().also { it[5] = (it[5].toInt() xor 1).toByte() })
        assertTrue(TrustAnchors(TrustAnchors.Galileo.merkleRoot, listOf(bad to (1 to List(4) { ByteArray(32) }))).keys.isEmpty())
    }

    @Test fun cryptographicBuildingBlocks() {
        assertEquals(0xCDE703, Crc24q.of(Bits.of("123456789".toByteArray()), 0, 72))
        // RFC 4493.
        val k = hex("2b7e151628aed2a6abf7158809cf4f3c")
        assertArrayEquals(hex("bb1d6929e95937287fa37d129b756746"), OsnmaCrypto.cmacAes(k, ByteArray(0)))
        assertArrayEquals(hex("070a16b46b4d4144f79bdd9dd04a287c"), OsnmaCrypto.cmacAes(k, hex("6bc1bee22e409f96e93d7e117393172a")))
        // P-521 keys arrive compressed too.
        val kp = keyPair("secp521r1")
        val msg = "Galileo".toByteArray()
        val der = Signature.getInstance("SHA512withECDSA").run { initSign(kp.private); update(msg); sign() }
        val point = compressed(kp.public as ECPublicKey)
        assertEquals(67, point.size)
        assertTrue(OsnmaCrypto.ecdsaVerify(3, point, msg, raw(der, 66)))
        assertFalse(OsnmaCrypto.ecdsaVerify(3, point, "Galileo!".toByteArray(), raw(der, 66)))
        assertNotNull(OsnmaCrypto.publicKey("secp256r1", TrustAnchors.Galileo.keys[0].point))
    }

    @Test fun androidPageLayouts() {
        val g = Galileo()
        val p = g.page(11, g.gst0 + 90, 12)
        assertTrue(p.crcOk)
        assertEquals(5, p.wordType)
        assertEquals(1300 to g.gst0.tow + 90 + 25, p.time)
        val android = (p.bits.sub(0, 114) + p.bits.sub(120, 114)).bytes()
        assertEquals(29, android.size)
        assertEquals(p.bits, InavPage.fromAndroid(android, 0)!!.bits)
        assertEquals(p.bits, InavPage.fromAndroid((Bits.uint(0, 4) + p.bits.sub(0, 114) + p.bits.sub(120, 114)).bytes(), 4)!!.bits)
        // Odd part first, or a corrupted bit: the first is put right, the second refused.
        assertEquals(p.bits, InavPage.fromAndroid((p.bits.sub(120, 114) + p.bits.sub(0, 114)).bytes(), 0)!!.bits)
        android[7] = (android[7].toInt() xor 0x10).toByte()
        assertEquals(null, InavPage.fromAndroid(android, 0))
    }
}
