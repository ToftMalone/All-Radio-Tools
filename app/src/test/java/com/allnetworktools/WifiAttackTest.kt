package com.allnetworktools

import com.allnetworktools.data.sdr.DsssFrame
import com.allnetworktools.data.sdr.DsssReceiver
import com.allnetworktools.data.sdr.Wifi80211
import com.allnetworktools.data.sdr.WifiAlert
import com.allnetworktools.data.sdr.WifiSec
import com.allnetworktools.data.sdr.WifiWatch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 802.11b frames built and modulated as a Wi-Fi chip sends them, then received through the whole DSSS chain. */
class WifiAttackTest {
    private val ap = 0x00_11_22_33_44_55L
    private val client = 0x5C_AA_BB_CC_DD_EEL

    // ---- Frames ----

    private fun le16(v: Int) = byteArrayOf(v.toByte(), (v ushr 8).toByte())
    private fun mac(v: Long) = ByteArray(6) { ((v ushr (8 * (5 - it))) and 0xFF).toByte() }

    private fun withFcs(b: ByteArray): ByteArray {
        val c = Wifi80211.crc32(b, 0, b.size)
        return b + byteArrayOf(c.toByte(), (c ushr 8).toByte(), (c ushr 16).toByte(), (c ushr 24).toByte())
    }

    private fun mgmt(subtype: Int, a1: Long, a2: Long, a3: Long, seq: Int, body: ByteArray) =
        withFcs(le16(subtype shl 4) + le16(0) + mac(a1) + mac(a2) + mac(a3) + le16(seq shl 4) + body)

    private fun ie(id: Int, data: ByteArray) = byteArrayOf(id.toByte(), data.size.toByte()) + data

    /** RSN for WPA2-PSK with CCMP, PMF capable or required. */
    private fun rsn(pmfCapable: Boolean = false, pmfRequired: Boolean = false, akm: Int = 2): ByteArray {
        val caps = (if (pmfRequired) 0x40 else 0) or (if (pmfCapable) 0x80 else 0)
        return ie(48, le16(1) + byteArrayOf(0x00, 0x0F, 0xAC.toByte(), 4) + le16(1) + byteArrayOf(0x00, 0x0F, 0xAC.toByte(), 4) +
            le16(1) + byteArrayOf(0x00, 0x0F, 0xAC.toByte(), akm.toByte()) + le16(caps))
    }

    internal fun beacon(bssid: Long, ssid: String, seq: Int, tsf: Long, secure: Boolean = true, channel: Int = 6, pmf: Boolean = false, probeResponse: Boolean = false, to: Long = Wifi80211.BROADCAST): ByteArray {
        val fixed = ByteArray(8) { ((tsf ushr (8 * it)) and 0xFF).toByte() } + le16(100) + le16(0x0401 or (if (secure) 0x10 else 0))
        val ies = ie(0, ssid.toByteArray()) + ie(1, byteArrayOf(0x82.toByte(), 0x84.toByte(), 0x8B.toByte(), 0x96.toByte())) + ie(3, byteArrayOf(channel.toByte())) +
            (if (secure) rsn(pmfCapable = pmf, pmfRequired = pmf) else ByteArray(0))
        return mgmt(if (probeResponse) 5 else 8, to, bssid, bssid, seq, fixed + ies)
    }

    internal fun deauth(from: Long, to: Long, bssid: Long, seq: Int, reason: Int = 7) = mgmt(12, to, from, bssid, seq, le16(reason))

    // ---- The PHY, the other way round ----

    private fun bitsLsbFirst(b: ByteArray) = IntArray(b.size * 8) { (b[it / 8].toInt() ushr (it % 8)) and 1 }

    /** The bits of a PPDU before scrambling: preamble, header (with its CRC), PSDU. */
    private fun ppduBits(psdu: ByteArray, rate: Int, short: Boolean): Pair<IntArray, Int> {
        val out = ArrayList<Int>()
        if (short) repeat(56) { out += 0 } else repeat(128) { out += 1 }
        val sfd = if (short) 0x05CF else 0xF3A0
        for (i in 0 until 16) out += (sfd ushr i) and 1
        val head = ArrayList<Int>()
        val signal = if (rate == 1) 0x0A else 0x14
        val length = psdu.size * 8 / rate
        for (i in 0 until 8) head += (signal ushr i) and 1
        for (i in 0 until 8) head += (0x04 ushr i) and 1
        for (i in 0 until 16) head += (length ushr i) and 1
        val crc = DsssReceiver.crc(head.toIntArray(), 32)
        for (i in 15 downTo 0) head += (crc ushr i) and 1
        val headerStart = out.size
        out += head
        out += bitsLsbFirst(psdu).toList()
        return out.toIntArray() to headerStart
    }

    /**
     * Complex samples at [fs] of the PPDU: scrambled (x^7 + x^4 + 1), DBPSK for the long preamble and header then
     * [rate], Barker-spread at 11 Mchip/s, through a low-pass filter like the radio's.
     */
    internal fun modulate(psdu: ByteArray, rate: Int, short: Boolean, fs: Int, cfoHz: Double, phase0: Double = 0.7, filter: Boolean = true): Pair<FloatArray, FloatArray> {
        val (raw, headerStart) = ppduBits(psdu, rate, short)
        var reg = 0x6C
        val bits = IntArray(raw.size) { i ->
            val o = raw[i] xor ((reg ushr 3) and 1) xor ((reg ushr 6) and 1)
            reg = ((reg shl 1) or o) and 0x7F
            o
        }
        // Symbols: one bit each at 1 Mbit/s, two at 2 Mbit/s (header too with the short preamble).
        val phases = ArrayList<Double>()
        var ph = phase0
        var i = 0
        val preamble = headerStart + 0
        while (i < bits.size) {
            val two = (i >= preamble + (if (short) 0 else 48) && (rate == 2 || short)) && i >= preamble
            if (!two) {
                ph += if (bits[i] == 1) PI else 0.0
                i++
            } else {
                val d = (bits[i] shl 1) or bits[i + 1]
                ph += when (d) { 0b00 -> 0.0; 0b01 -> PI / 2; 0b11 -> PI; else -> 3 * PI / 2 }
                i += 2
            }
            phases += ph
        }
        // Chips at 110 MS/s (ten samples a chip), averaged down to fs.
        val hi = 110_000_000
        val chips = phases.size * 11
        val hiN = chips * 10
        val outN = (hiN.toLong() * fs / hi).toInt()
        val oRe = FloatArray(outN)
        val oIm = FloatArray(outN)
        val per = hi.toDouble() / fs
        for (o in 0 until outN) {
            var ar = 0.0
            var ai = 0.0
            val a = o * per
            val b = (o + 1) * per
            var k = a.toInt()
            while (k < b && k < hiN) {
                val w = minOf(b, k + 1.0) - maxOf(a, k.toDouble())
                val chip = k / 10
                val s = phases[chip / 11]
                val c = DsssReceiver.BARKER[chip % 11]
                ar += w * c * cos(s); ai += w * c * sin(s)
                k++
            }
            oRe[o] = (ar / per).toFloat(); oIm[o] = (ai / per).toFloat()
        }
        // The radio's filter: ±0.375 fs.
        val taps = 31
        val h = DoubleArray(taps) { t -> val x = t - (taps - 1) / 2.0; (if (x == 0.0) 0.75 else sin(PI * 0.75 * x) / (PI * x)) * (0.54 - 0.46 * cos(2 * PI * t / (taps - 1))) }
        val g = h.sum()
        val fRe = FloatArray(outN)
        val fIm = FloatArray(outN)
        for (o in 0 until outN) {
            var r = 0.0; var q = 0.0
            if (filter) { for (t in 0 until taps) { val j = o - t + taps / 2; if (j in 0 until outN) { r += h[t] * oRe[j]; q += h[t] * oIm[j] } } }
            else { r = oRe[o] * g; q = oIm[o] * g }
            val p = 2 * PI * cfoHz * o / fs
            val rr = r / g; val qq = q / g
            fRe[o] = (rr * cos(p) - qq * sin(p)).toFloat(); fIm[o] = (rr * sin(p) + qq * cos(p)).toFloat()
        }
        return fRe to fIm
    }

    private fun Random.gauss(): Double = sqrt(-2 * ln(nextDouble().coerceAtLeast(1e-12))) * cos(2 * PI * nextDouble())

    /** Frames one after the other with gaps of [gapUs], in noise for an SNR of [snrDb] before despreading. */
    internal fun air(frames: List<Pair<FloatArray, FloatArray>>, fs: Int, snrDb: Double, gapUs: Int = 300, seed: Int = 1): Pair<FloatArray, FloatArray> {
        val rnd = Random(seed)
        val gap = (gapUs.toLong() * fs / 1_000_000).toInt()
        val total = frames.sumOf { it.first.size } + gap * (frames.size + 1)
        val re = FloatArray(total)
        val im = FloatArray(total)
        var at = gap
        val amp = 0.3
        for ((r, q) in frames) {
            for (k in r.indices) { re[at + k] = (amp * r[k]).toFloat(); im[at + k] = (amp * q[k]).toFloat() }
            at += r.size + gap
        }
        val sigma = amp / sqrt(2.0) / Math.pow(10.0, snrDb / 20)
        for (k in 0 until total) { re[k] += (sigma * rnd.gauss()).toFloat(); im[k] += (sigma * rnd.gauss()).toFloat() }
        return re to im
    }

    internal fun receive(sig: Pair<FloatArray, FloatArray>, fs: Int): List<DsssFrame> {
        val out = ArrayList<DsssFrame>()
        val rx = DsssReceiver(fs) { out += it }
        val (r, q) = sig
        var p = 0
        while (p < r.size) { val n = minOf(32_768, r.size - p); rx.feed(r.copyOfRange(p, p + n), q.copyOfRange(p, p + n), n); p += n }
        return out
    }

    // ---- Tests ----

    @Test
    fun plcpCrcIsTheStandardsExample() {
        // 802.11-2016 §16.2.3.7: DBPSK, 192 µs PSDU → CRC 0101 1011 0101 0111, first bit first.
        val bits = "01010000" + "00000000" + "0000001100000000"
        assertEquals(0b0101101101010111, DsssReceiver.crc(bits.map { it - '0' }.toIntArray(), 32))
    }

    @Test
    fun beaconFieldsAndFcs() {
        val b = beacon(ap, "Maison", 42, 123_456_789L, pmf = true)
        assertTrue(Wifi80211.fcsOk(b))
        val f = Wifi80211.parse(b)!!
        assertTrue(f.isBeacon)
        assertEquals(42, f.seq)
        assertEquals(ap, f.addr3)
        val s = Wifi80211.bss(f)!!
        assertEquals("Maison", s.ssid)
        assertEquals(6, s.channel)
        assertEquals(WifiSec.Wpa2, s.security)
        assertTrue(s.pmfRequired && s.pmfCapable)
        assertEquals(123_456_789L, s.tsf)
        val bad = b.copyOf().also { it[30] = (it[30].toInt() xor 1).toByte() }
        assertTrue(!Wifi80211.fcsOk(bad))
        assertEquals(WifiSec.Wpa3, Wifi80211.bss(Wifi80211.parse(mgmt(8, Wifi80211.BROADCAST, ap, ap, 1, ByteArray(12) + ie(0, "X".toByteArray()) + rsn(akm = 8)))!!)!!.security)
        assertEquals("00:11:22:33:44:55", Wifi80211.macText(ap))
    }

    @Test
    fun receivesOneMegabitFramesThroughNoiseAndCarrierOffset() {
        val fs = 10_000_000
        val frames = listOf(beacon(ap, "Maison", 10, 1_000L), deauth(ap, client, ap, 11), beacon(ap, "Maison", 12, 103_400L))
        // About 4 dB over the noise before despreading (the Barker code gains 10 dB back).
        val sig = air(frames.map { modulate(it, 1, false, fs, 45_000.0) }, fs, snrDb = 4.0)
        val got = receive(sig, fs)
        assertEquals(3, got.count { it.fcsOk })
        for (k in frames.indices) assertArrayEquals(frames[k], got.filter { it.fcsOk }[k].mpdu)
        assertTrue(got.all { it.rateMbps == 1 && !it.shortPreamble })
    }

    @Test
    fun receivesTwoMegabitFramesWithTheShortPreamble() {
        val fs = 10_000_000
        val b = beacon(ap, "Bureau", 300, 5_000L)
        val got = receive(air(listOf(modulate(b, 2, true, fs, -30_000.0)), fs, snrDb = 10.0), fs)
        val f = got.single { it.fcsOk }
        assertEquals(2, f.rateMbps)
        assertTrue(f.shortPreamble)
        assertArrayEquals(b, f.mpdu)
    }

    @Test
    fun aPlutoAtFiveMegasamplesStillReadsThem() {
        val fs = 5_000_000
        val d = deauth(ap, Wifi80211.BROADCAST, ap, 2_000)
        val got = receive(air(listOf(modulate(d, 1, false, fs, 20_000.0)), fs, snrDb = 10.0), fs)
        assertArrayEquals(d, got.single { it.fcsOk }.mpdu)
    }

    @Test
    fun noiseAndOtherBurstsGiveNoFrame() {
        val fs = 10_000_000
        val rnd = Random(9)
        // An OFDM-like burst: random QPSK at the full rate, no Barker code.
        val n = 4_000
        val ofdm = FloatArray(n) { if (rnd.nextBoolean()) 1f else -1f } to FloatArray(n) { if (rnd.nextBoolean()) 1f else -1f }
        assertTrue(receive(air(listOf(ofdm, ofdm), fs, snrDb = 15.0), fs).isEmpty())
    }

    // ---- The detector ----

    private fun watch(frames: List<Pair<ByteArray, Long>>, atUs: (Int) -> Long = { it * 102_400L }): WifiWatch {
        val w = WifiWatch()
        frames.forEachIndexed { i, (b, ms) -> w.frame(Wifi80211.parse(b)!!, -40f, atUs(i), ms) }
        return w
    }

    @Test
    fun aForgedDeauthFloodIsFlagged() {
        val list = ArrayList<Pair<ByteArray, Long>>()
        for (k in 0 until 10) list += beacon(ap, "Maison", 100 + k, 1_000L + k * 102_400L) to 1_000L + k * 100
        // aireplay-ng: deauths "from" the access point with its own sequence counter.
        for (k in 0 until 8) list += deauth(ap, client, ap, 3_000 + k) to 2_100L + k * 20
        val a = watch(list).alerts().single { it.kind == WifiAlert.Kind.Deauth }
        assertTrue(a.forged)
        assertEquals(ap, a.bssid)
        assertEquals("Maison", a.ssid)
        assertEquals(client, a.other)
        assertTrue(a.count >= 6)
    }

    @Test
    fun oneOrdinaryDeauthIsNotAnAttack() {
        val list = ArrayList<Pair<ByteArray, Long>>()
        for (k in 0 until 5) list += beacon(ap, "Maison", 100 + k, 1_000L + k * 102_400L) to 1_000L + k * 100
        list += deauth(ap, client, ap, 106) to 1_600L
        assertTrue(watch(list).alerts().none { it.kind == WifiAlert.Kind.Deauth })
    }

    @Test
    fun anOpenTwinOfASecuredNetworkIsFlagged() {
        val twin = 0x02_DE_AD_BE_EF_01L
        val w = watch(listOf(beacon(ap, "Maison", 1, 1_000L) to 1_000L, beacon(twin, "Maison", 1, 7_000L, secure = false) to 1_050L))
        val a = w.alerts().single { it.kind == WifiAlert.Kind.EvilTwin }
        assertEquals("Maison", a.ssid)
        assertEquals(setOf(ap, twin), setOf(a.bssid, a.other))
        // Several access points of one secured network (a mesh) are not.
        assertTrue(watch(listOf(beacon(ap, "Maison", 1, 1_000L) to 1_000L, beacon(twin, "Maison", 1, 7_000L) to 1_050L)).alerts().isEmpty())
    }

    @Test
    fun aClonedBssidHasTwoClocks() {
        val list = ArrayList<Pair<ByteArray, Long>>()
        val times = ArrayList<Long>()
        // The real access point and an impostor with the same BSSID, their TSF counters unrelated.
        for (k in 0 until 8) {
            val t = k * 102_400L
            list += beacon(ap, "Maison", 10 + k, 5_000_000L + t) to 1_000L + k * 100; times += t
            list += beacon(ap, "Maison", 2_000 + k, 90_000_000L + t + 40_000) to 1_040L + k * 100; times += t + 40_000
        }
        val w = watch(list) { times[it] }
        assertNotNull(w.alerts().firstOrNull { it.kind == WifiAlert.Kind.ClonedBssid })
        // One access point alone keeps one clock.
        val one = list.filterIndexed { i, _ -> i % 2 == 0 }
        assertNull(watch(one) { times[it * 2] }.alerts().firstOrNull { it.kind == WifiAlert.Kind.ClonedBssid })
    }

    @Test
    fun karmaAnswersEveryName() {
        val pineapple = 0x00_C0_CA_00_00_01L
        val names = listOf("Livebox-1234", "FreeWifi", "SNCF_WIFI_INOUI", "Starbucks")
        val w = watch(names.mapIndexed { i, n -> beacon(pineapple, n, i, 0L, secure = false, probeResponse = true, to = client) to 1_000L + i })
        val a = w.alerts().single { it.kind == WifiAlert.Kind.Karma }
        assertEquals(pineapple, a.bssid)
        assertTrue(a.names.containsAll(names.take(3)))
    }

    @Test
    fun aHiddenNetworkGivesItsNameAway() {
        val hidden = 0x00_AA_00_00_00_02L
        val list = listOf(
            beacon(hidden, "", 1, 0L) to 1_000L,
            beacon(hidden, "Labo-secret", 2, 0L, probeResponse = true, to = client) to 1_200L,
        )
        val w = watch(list)
        val n = w.networks().single()
        assertTrue(n.hidden)
        assertEquals("Labo-secret", n.revealed)
        assertNotNull(w.alerts().firstOrNull { it.kind == WifiAlert.Kind.HiddenRevealed })
    }

    @Test
    fun aBeaconFloodIsFlagged() {
        val rnd = Random(4)
        val list = (0 until 40).map { k -> beacon(0x02_00_00_00_00_00L or rnd.nextLong(0, 0xFFFFFFFFFFL), "free-$k", k, 0L, secure = false) to 1_000L + k * 50 }
        assertNotNull(watch(list).alerts().firstOrNull { it.kind == WifiAlert.Kind.BeaconFlood })
    }

    @Test
    fun aBeaconSpamIsBoundedAndStillFlagged() {
        // An ESP32 beacon spammer: thousands of made-up access points, open and secured under a few names.
        val w = WifiWatch()
        for (k in 0 until 6_000) {
            val b = beacon(0x02_00_00_00_00_00L + k, "spam-${k % 50}", k and 0xFFF, 0L, secure = (k / 50) % 2 == 0)
            w.frame(Wifi80211.parse(b)!!, -40f, k * 1_000L, 1_000L + k)
        }
        assertTrue(w.networks().size <= WifiWatch.MAX_APS)
        val alerts = w.alerts()
        assertTrue(alerts.size <= WifiWatch.MAX_ALERTS)
        assertNotNull(alerts.firstOrNull { it.kind == WifiAlert.Kind.BeaconFlood })
        // One evil-twin alert per name, not one per open and secured pair.
        val twins = alerts.filter { it.kind == WifiAlert.Kind.EvilTwin }
        assertEquals(50, twins.size)
        assertEquals(twins.size, twins.map { it.ssid }.distinct().size)
    }

    @Test
    fun manyTwinNamesKeepTheAlertsBounded() {
        val w = WifiWatch()
        for (k in 0 until 1_000) {
            w.frame(Wifi80211.parse(beacon(0x02_00_00_00_00_00L + 2 * k, "n$k", 1, 0L))!!, -40f, 0L, 1_000L + k)
            w.frame(Wifi80211.parse(beacon(0x02_00_00_00_00_01L + 2 * k, "n$k", 1, 0L, secure = false))!!, -40f, 0L, 1_000L + k)
        }
        val alerts = w.alerts()
        assertEquals(WifiWatch.MAX_ALERTS, alerts.size)
        // The newest are kept.
        assertTrue(alerts.any { it.ssid == "n999" })
    }

    @Test
    fun accessPointsNotHeardForLongAreDropped() {
        val old = 0x00_AA_00_00_00_03L
        val w = WifiWatch()
        w.frame(Wifi80211.parse(beacon(old, "Ancien", 1, 0L))!!, -40f, 0L, 1_000L)
        w.frame(Wifi80211.parse(beacon(ap, "Maison", 1, 0L))!!, -40f, 0L, 1_000L + WifiWatch.AP_TTL_MS + 10_000)
        assertEquals(listOf(ap), w.networks().map { it.bssid })
        // A twin of a dropped access point is no twin.
        w.frame(Wifi80211.parse(beacon(old + 1, "Ancien", 1, 0L, secure = false))!!, -40f, 0L, 1_000L + WifiWatch.AP_TTL_MS + 11_000)
        assertTrue(w.alerts().none { it.kind == WifiAlert.Kind.EvilTwin })
    }

    @Test
    fun aMeshOfOneNameIsNoTwinUntilAnOpenOneComes() {
        val w = WifiWatch()
        for (k in 0 until 20) w.frame(Wifi80211.parse(beacon(0x00_AA_00_00_01_00L + k, "Bureau", 1, 0L))!!, -40f, 0L, 1_000L + k)
        assertTrue(w.alerts().isEmpty())
        val open = 0x02_DE_AD_BE_EF_02L
        w.frame(Wifi80211.parse(beacon(open, "Bureau", 1, 0L, secure = false))!!, -40f, 0L, 2_000L)
        val a = w.alerts().single()
        assertEquals(WifiAlert.Kind.EvilTwin, a.kind)
        assertTrue(open == a.bssid || open == a.other)
    }
}
