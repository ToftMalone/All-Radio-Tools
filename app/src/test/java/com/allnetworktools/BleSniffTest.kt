package com.allnetworktools

import com.allnetworktools.data.Ad
import com.allnetworktools.data.AdStructure
import com.allnetworktools.data.BleAddrKind
import com.allnetworktools.data.sdr.BleAlert
import com.allnetworktools.data.sdr.BleLink
import com.allnetworktools.data.sdr.BlePacket
import com.allnetworktools.data.sdr.BleReceiver
import com.allnetworktools.data.sdr.BleWatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt

class BleSniffTest {
    private fun erf(x: Double): Double {
        val t = 1.0 / (1.0 + 0.3275911 * abs(x))
        val y = 1 - ((((1.061405429 * t - 1.453152027) * t + 1.421413741) * t - 0.284496736) * t + 0.254829592) * t * exp(-x * x)
        return if (x >= 0) y else -y
    }

    /**
     * A BLE transmitter: GFSK with BT = 0.5 and modulation index [h] (250 kHz for long runs at 0.5), at 4 MS/s, its bits
     * [delay] bit periods late, [cfoHz] off, a 4 µs ramp at both ends.
     */
    internal fun gfsk(bits: ByteArray, cfoHz: Double = 0.0, h: Double = 0.5, delay: Double = 0.0, phase0: Double = 0.3, amp: Double = 0.3): Pair<FloatArray, FloatArray> {
        val fs = BleReceiver.SAMPLE_RATE
        val sps = fs / 1_000_000.0
        val n = ((bits.size + 2) * sps).toInt()
        val re = FloatArray(n)
        val im = FloatArray(n)
        val sigma = sqrt(Math.log(2.0)) / (2 * Math.PI * 0.5)
        val k = sigma * sqrt(2.0)
        fun pulse(t: Double) = 0.5 * (erf((t + 0.5) / k) - erf((t - 0.5) / k))
        var ph = phase0
        for (i in 0 until n) {
            val t = i / sps - delay
            var f = 0.0
            val b0 = floor(t).toInt()
            for (b in b0 - 3..b0 + 3) if (b in bits.indices) f += (2 * bits[b] - 1) * pulse(t - (b + 0.5))
            ph += Math.PI * h * f / sps + 2 * Math.PI * cfoHz / fs
            val ramp = minOf(1.0, i / (4 * sps), (n - 1 - i) / (4 * sps))
            re[i] = (amp * ramp * cos(ph)).toFloat()
            im[i] = (amp * ramp * sin(ph)).toFloat()
        }
        return re to im
    }

    /** [parts] one after the other, each after its gap in µs, then noise for an SNR of [snrDb] (over the 4 MHz, full scale 1). */
    internal fun air(parts: List<Pair<Int, Pair<FloatArray, FloatArray>>>, snrDb: Double, ampRef: Double = 0.3, tailUs: Int = 100, seed: Int = 1): Pair<FloatArray, FloatArray> {
        val fs = BleReceiver.SAMPLE_RATE / 1_000_000
        val total = parts.sumOf { it.first * fs + it.second.first.size } + tailUs * fs
        val re = FloatArray(total)
        val im = FloatArray(total)
        var at = 0
        for ((gap, s) in parts) {
            at += gap * fs
            for (i in s.first.indices) { re[at + i] += s.first[i]; im[at + i] += s.second[i] }
            at += s.first.size
        }
        val rnd = java.util.Random(seed.toLong())
        val sd = ampRef / sqrt(2.0) * Math.pow(10.0, -snrDb / 20)
        for (i in 0 until total) { re[i] += (rnd.nextGaussian() * sd).toFloat(); im[i] += (rnd.nextGaussian() * sd).toFloat() }
        return re to im
    }

    internal fun receive(sig: Pair<FloatArray, FloatArray>, channel: Int = 39): Pair<List<BlePacket>, BleReceiver> {
        val got = ArrayList<BlePacket>()
        val rx = BleReceiver(channel) { got += it }
        // In blocks, as the radio gives them.
        var o = 0
        while (o < sig.first.size) {
            val n = minOf(65_536, sig.first.size - o)
            rx.feed(sig.first.copyOfRange(o, o + n), sig.second.copyOfRange(o, o + n), n)
            o += n
        }
        return got to rx
    }

    private val advA = 0xC1_22_33_44_55_66L
    private val phone = 0x5A_BC_DE_F0_12_34L

    private fun ad(type: Int, vararg b: Int) = AdStructure(type, ByteArray(b.size) { b[it].toByte() })
    private fun ads(vararg s: AdStructure) = s.flatMap { it.encode().toList() }.toByteArray()
    private fun name(n: String) = AdStructure(Ad.NAME, n.toByteArray())

    private fun advInd(a: Long = advA, data: ByteArray = ads(ad(Ad.FLAGS, 0x06), name("Capteur 12"), ad(Ad.MANUFACTURER, 0x59, 0x00, 0x01, 0x02)), random: Boolean = true) =
        BleLink.pdu(BleLink.ADV_IND, BleLink.addrBytes(a) + data, txRandom = random)

    @Test
    fun channelsAreWhereTheSpecPutsThem() {
        assertEquals(2_402_000_000L, BleLink.channelHz(37))
        assertEquals(2_426_000_000L, BleLink.channelHz(38))
        assertEquals(2_480_000_000L, BleLink.channelHz(39))
        assertEquals(2_404_000_000L, BleLink.channelHz(0))
        assertEquals(2_424_000_000L, BleLink.channelHz(10))
        assertEquals(2_428_000_000L, BleLink.channelHz(11))
        assertEquals(2_478_000_000L, BleLink.channelHz(36))
    }

    @Test
    fun whiteningFollowsTheSpecRegister() {
        // The register as the spec draws it: positions 0 to 6, position 0 preset to 1, the channel in 1 to 6 (MSB first).
        for (ch in 0..39) {
            val p = IntArray(7)
            p[0] = 1
            for (i in 1..6) p[i] = (ch ushr (6 - i)) and 1
            val want = ByteArray(300) {
                val out = p[6]
                for (i in 6 downTo 1) p[i] = p[i - 1]
                p[0] = out
                p[4] = p[4] xor out
                out.toByte()
            }
            assertTrue("channel $ch", want.contentEquals(BleLink.whitening(ch, 300)))
        }
        // A 7-bit maximal sequence: it repeats every 127 bits.
        val w = BleLink.whitening(37, 254)
        assertTrue((0 until 127).all { w[it] == w[it + 127] })
        assertTrue((1 until 127).none { s -> (0 until 127).all { w[it] == w[(it + s) % 127] } })
    }

    @Test
    fun crcAgreesWithTheReversedRegisterAndClearsItself() {
        fun swap8(v: Int) = Integer.reverse(v) ushr 24
        // The CRC as Bluetooth sniffers write it: the register reversed, shifted right, sent as its three low bytes.
        fun reversedForm(pdu: ByteArray, init: Int): ByteArray {
            var s = swap8(init and 0xFF) or (swap8((init ushr 8) and 0xFF) shl 8) or (swap8((init ushr 16) and 0xFF) shl 16)
            for (b in pdu) {
                var d = b.toInt() and 0xFF
                repeat(8) {
                    val next = (s xor d) and 1
                    d = d ushr 1
                    s = s ushr 1
                    if (next != 0) { s = s or (1 shl 23); s = s xor 0x5A6000 }
                }
            }
            return byteArrayOf(s.toByte(), (s ushr 8).toByte(), (s ushr 16).toByte())
        }
        val rnd = java.util.Random(7)
        repeat(200) {
            val pdu = ByteArray(2 + rnd.nextInt(40)).also { rnd.nextBytes(it) }
            val c = BleLink.crc24(pdu)
            assertTrue(reversedForm(pdu, BleLink.ADV_CRC_INIT).contentEquals(BleLink.crcBytes(c)))
            // The CRC sent after the PDU, run through the register, leaves nothing.
            assertEquals(0, BleLink.crc24(pdu + BleLink.crcBytes(c)))
        }
    }

    @Test
    fun preambleAlternatesUpToTheAccessAddress() {
        val s = BleLink.syncBits()
        assertEquals(listOf<Byte>(0, 1, 0, 1, 0, 1, 0, 1), s.take(8))
        // 0x8E89BED6 least significant bit first.
        assertEquals("01101011011111011001000101110001", s.drop(8).joinToString(""))
    }

    @Test
    fun decodesAdvertsThroughNoiseAndCarrierOffset() {
        val rnd = java.util.Random(3)
        val pdu = advInd()
        val parts = (0 until 20).map { 300 to gfsk(BleLink.airBits(pdu, 39), cfoHz = 120_000.0, delay = rnd.nextDouble(), phase0 = rnd.nextDouble() * 6) }
        val (got, rx) = receive(air(parts, snrDb = 8.0))
        assertTrue("${got.size} of 20", got.size >= 19)
        val p = BleLink.parse(got[0].pdu)!!
        assertEquals(BleLink.ADV_IND, p.type)
        assertEquals(advA, p.sender)
        assertTrue(p.senderRandom)
        assertEquals("Capteur 12", Ad.name(p.ads))
        assertEquals(0x0201, Ad.manufacturer(p.ads)[0x0059]!!.let { (it[0].toInt() and 0xFF) or ((it[1].toInt() and 0xFF) shl 8) })
        assertTrue(got.all { abs(it.cfoHz - 120_000) < 25_000 })
        assertTrue("${rx.syncs} syncs", rx.syncs < 90)
    }

    @Test
    fun decodesAScanRequestAndItsResponseRightAfterTheAdvert() {
        val adv = gfsk(BleLink.airBits(advInd(), 39), cfoHz = 40_000.0, delay = 0.3)
        val req = gfsk(BleLink.airBits(BleLink.pdu(BleLink.SCAN_REQ, BleLink.addrBytes(phone) + BleLink.addrBytes(advA), txRandom = true, rxRandom = true), 39), cfoHz = -60_000.0, delay = 0.7, amp = 0.15)
        val rsp = gfsk(BleLink.airBits(BleLink.pdu(BleLink.SCAN_RSP, BleLink.addrBytes(advA) + ads(name("Capteur 12 salon")), txRandom = true), 39), cfoHz = 40_000.0, delay = 0.1)
        // 150 µs between packets (T_IFS).
        val (got, _) = receive(air(listOf(200 to adv, 150 to req, 150 to rsp), snrDb = 14.0))
        assertEquals(listOf(BleLink.ADV_IND, BleLink.SCAN_REQ, BleLink.SCAN_RSP), got.map { it.pdu[0].toInt() and 0x0F })
        val w = BleWatch()
        got.forEach { w.packet(BleLink.parse(it.pdu)!!, it.levelDb, it.atUs, 1_000) }
        val s = w.scanners().single()
        assertEquals(phone, s.address)
        assertEquals(BleAddrKind.Resolvable, s.kind)
        assertEquals(1, s.requests)
        val d = w.devices().single()
        assertEquals("Capteur 12 salon", d.name)
        assertEquals(1, d.scanners)
        assertTrue(d.connectable)
        // The phone further away: a weaker level.
        assertTrue(got[1].levelDb < got[0].levelDb - 4)
    }

    @Test
    fun readsAConnectionRequest() {
        val ll = ByteArray(22)
        fun put(at: Int, v: Long, n: Int) { for (i in 0 until n) ll[at + i] = (v ushr (8 * i)).toByte() }
        put(0, 0x50654A3BL, 4); put(4, 0x123456L, 3); ll[7] = 2; put(8, 5, 2); put(10, 24, 2); put(12, 0, 2); put(14, 72, 2)
        put(16, 0x1F_FFFF_FFFFL, 5); ll[21] = (7 or (1 shl 5)).toByte()
        val pdu = BleLink.pdu(BleLink.CONNECT_IND, BleLink.addrBytes(phone) + BleLink.addrBytes(advA) + ll, txRandom = true, rxRandom = true)
        val (got, _) = receive(air(listOf(100 to gfsk(BleLink.airBits(pdu, 37), cfoHz = -90_000.0, delay = 0.5)), snrDb = 12.0), channel = 37)
        val p = BleLink.parse(got.single().pdu)!!
        assertEquals(phone, p.sender)
        assertEquals(advA, p.peer)
        val c = p.connect!!
        assertEquals(0x50654A3B, c.accessAddress)
        assertEquals(0x123456, c.crcInit)
        assertEquals(30.0, c.intervalMs, 1e-9)
        assertEquals(720, c.timeoutMs)
        assertEquals(37, c.channels)
        assertEquals(7, c.hop)
        assertEquals(1, c.sca)
        val w = BleWatch()
        w.packet(p, -40f, 0, 5_000)
        assertEquals(advA, w.connections().single().advertiser)
    }

    @Test
    fun aRadioWithItsIqSwappedStillDecodes() {
        val (re, im) = gfsk(BleLink.airBits(advInd(), 38), cfoHz = 50_000.0, delay = 0.25)
        val (got, _) = receive(air(listOf(100 to (im to re)), snrDb = 12.0), channel = 38)
        assertEquals(advA, BleLink.parse(got.single().pdu)!!.sender)
        assertEquals(50_000.0, got.single().cfoHz.toDouble(), 25_000.0)
    }

    @Test
    fun theWrongChannelsWhiteningGivesNothing() {
        val (got, _) = receive(air(listOf(100 to gfsk(BleLink.airBits(advInd(), 37))), snrDb = 20.0), channel = 39)
        assertTrue(got.isEmpty())
    }

    @Test
    fun noiseAloneGivesNoPacket() {
        val (got, _) = receive(air(emptyList(), snrDb = 0.0, tailUs = 500_000, seed = 9))
        assertTrue(got.isEmpty())
    }

    @Test
    fun weakSignalsStillComeThrough() {
        // 6 dB over 4 MHz is 12 dB Eb/N0, about where a plain discriminator starts losing bits; ±100 kHz off.
        val rnd = java.util.Random(11)
        val parts = (0 until 40).map { 250 to gfsk(BleLink.airBits(advInd(), 39), cfoHz = -100_000.0 + rnd.nextInt(200_000), delay = rnd.nextDouble(), phase0 = rnd.nextDouble() * 6) }
        val (got, _) = receive(air(parts, snrDb = 6.0, seed = 4))
        assertTrue("${got.size} of 40", got.size >= 32)
    }

    @Test
    fun theAdvertisingIntervalIsTheShortestGap() {
        val w = BleWatch()
        val rnd = java.util.Random(5)
        var t = 0L
        val p = BleLink.parse(advInd())!!
        repeat(40) {
            w.packet(p, -50f, t, 1_000 + t / 1000)
            // 100 ms plus advDelay (0 to 10 ms); one advert in five missed.
            t += (100_000 + rnd.nextInt(10_000)) * (if (rnd.nextInt(5) == 0) 2 else 1)
        }
        val i = w.devices().single().intervalMs!!
        assertTrue("$i", i in 100..102)
    }

    @Test
    fun pairingPopUpsFromEverNewAddressesAreAFlood() {
        val w = BleWatch()
        // AirPods with the case open: one address, many times.
        val airpods = BleLink.parse(BleLink.pdu(BleLink.ADV_IND, BleLink.addrBytes(0x4A_00_00_00_00_01L) + ads(ad(Ad.MANUFACTURER, 0x4C, 0x00, 0x07, 0x19, 0x01, 0x0E, 0x20)), txRandom = true))!!
        repeat(50) { w.packet(airpods, -40f, it * 200_000L, 1_000L + it * 200) }
        assertTrue(w.alerts().isEmpty())
        // A Flipper Zero: the same pop-up from a new address every 300 ms.
        repeat(10) { i ->
            val a = 0x4A_00_00_00_10_00L + i
            w.packet(BleLink.parse(BleLink.pdu(BleLink.ADV_IND, BleLink.addrBytes(a) + ads(ad(Ad.MANUFACTURER, 0x4C, 0x00, 0x07, 0x19, 0x01, 0x14, 0x20)), txRandom = true))!!, -45f, 20_000_000L + i * 300_000L, 20_000L + i * 300)
        }
        val a = w.alerts().single()
        assertEquals(BleAlert.Kind.ApplePopups, a.kind)
        assertTrue(a.count >= BleWatch.POPUP_ADDRESSES)
        // Fast Pair's model id alone, from many addresses.
        repeat(8) { i -> w.packet(BleLink.parse(BleLink.pdu(BleLink.ADV_NONCONN_IND, BleLink.addrBytes(0x7B_00_00_00_20_00L + i) + ads(ad(Ad.SERVICE_DATA16, 0x2C, 0xFE, 0xCD, 0x82, 0x56)), txRandom = true))!!, -45f, 30_000_000L + i * 100_000L, 30_000L + i * 100) }
        assertTrue(w.alerts().any { it.kind == BleAlert.Kind.FastPairPopups })
    }

    @Test
    fun addressKindsComeFromTheTopBits() {
        assertEquals(BleAddrKind.Public, BleLink.addrKind(0x00_1A_7D_DA_71_13L, false))
        assertEquals(BleAddrKind.Static, BleLink.addrKind(0xC1_22_33_44_55_66L, true))
        assertEquals(BleAddrKind.Resolvable, BleLink.addrKind(0x5A_BC_DE_F0_12_34L, true))
        assertEquals(BleAddrKind.NonResolvable, BleLink.addrKind(0x1A_BC_DE_F0_12_34L, true))
        assertEquals("C1:22:33:44:55:66", BleLink.addrText(advA))
    }

    @Test
    fun anExtendedAdvertSaysWhereItsDataFollows() {
        // Header length 12, connectable: AdvA, ADI (SID 3, DID 0x123), AuxPtr (channel 17, 300 µs units, offset 40).
        val aux = 17 or 0x80 or (40 shl 8)
        val payload = byteArrayOf((12 or (1 shl 6)).toByte(), (0x01 or 0x08 or 0x10).toByte()) + BleLink.addrBytes(advA) +
            byteArrayOf(0x23, 0x31) + byteArrayOf(aux.toByte(), (aux ushr 8).toByte(), (aux ushr 16).toByte())
        val p = BleLink.parse(BleLink.pdu(BleLink.ADV_EXT_IND, payload, txRandom = true))!!
        assertEquals(advA, p.sender)
        val e = p.ext!!
        assertEquals(1, e.mode)
        assertEquals(0x3123, e.adi)
        assertEquals(17, e.auxChannel)
        assertEquals(12_000, e.auxOffsetUs)
        // Too short for what its flags announce: refused.
        assertNull(BleLink.parse(BleLink.pdu(BleLink.ADV_EXT_IND, byteArrayOf(3, 0x01, 0, 0), txRandom = true)))
        assertNotNull(BleLink.parse(BleLink.pdu(BleLink.ADV_EXT_IND, byteArrayOf(0))))
    }

    @Test
    fun aScanRequestSpamIsBounded() {
        val w = BleWatch()
        // Scan requests from ever new random addresses.
        repeat(5_000) { i ->
            val req = BleLink.parse(BleLink.pdu(BleLink.SCAN_REQ, BleLink.addrBytes(0x5A_00_00_00_00_00L + i) + BleLink.addrBytes(advA), txRandom = true, rxRandom = true))!!
            w.packet(req, -50f, i * 1_000L, 1_000L + i)
        }
        assertEquals(BleWatch.MAX_DEVICES, w.scanners().size)
        // The newest are kept.
        assertTrue(w.scanners().any { it.address == 0x5A_00_00_00_00_00L + 4_999 })
        // One scanner asking ever new targets: they are still counted.
        val one = BleWatch()
        repeat(1_000) { i ->
            val req = BleLink.parse(BleLink.pdu(BleLink.SCAN_REQ, BleLink.addrBytes(phone) + BleLink.addrBytes(0x4A_00_00_00_00_00L + i), txRandom = true, rxRandom = true))!!
            one.packet(req, -50f, i * 1_000L, 1_000L + i)
        }
        val s = one.scanners().single()
        assertEquals(1_000, s.requests)
        // Beyond the kept targets the count is an estimate, within a few percent.
        assertTrue("${s.targets}", s.targets in 970..1_030)
        // The same targets asked again are not counted twice.
        repeat(5) {
            repeat(1_000) { i ->
                val req = BleLink.parse(BleLink.pdu(BleLink.SCAN_REQ, BleLink.addrBytes(phone) + BleLink.addrBytes(0x4A_00_00_00_00_00L + i), txRandom = true, rxRandom = true))!!
                one.packet(req, -50f, i * 1_000L, 1_000L + i)
            }
        }
        val again = one.scanners().single()
        assertEquals(6_000, again.requests)
        assertEquals(s.targets, again.targets)
    }

    @Test
    fun aBusyPhoneScanningRepeatedlyKeepsItsDistinctTargetCount() {
        val w = BleWatch()
        // A real phone in a busy place asks 70 advertisers, again and again.
        repeat(50) {
            repeat(70) { i ->
                val req = BleLink.parse(BleLink.pdu(BleLink.SCAN_REQ, BleLink.addrBytes(phone) + BleLink.addrBytes(0x4A_00_00_00_00_00L + i), txRandom = true, rxRandom = true))!!
                w.packet(req, -50f, i * 1_000L, 1_000L + i)
            }
        }
        val s = w.scanners().single()
        assertEquals(3_500, s.requests)
        assertEquals(70, s.targets)
    }
}
