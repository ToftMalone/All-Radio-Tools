package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The surest way to tell what a signal is: read it. The app's own receivers are run on the samples kept around the
 * marker, those that make sense at that frequency and for what [SignalScope] measured; a message whose check sum agrees
 * settles the matter.
 */
object SignalProof {
    /** What was read: the [SignalId.Kind] it proves and a word on what the message held. */
    data class Proof(val key: String, val detail: String)

    private class Reader(val name: String, val wants: (Double, SignalTraits, IqCapture) -> Boolean, val read: (IqCapture, Double, SignalTraits) -> Proof?)

    private const val M = 1e6
    private infix fun Double.within(mhz: ClosedFloatingPointRange<Double>) = this / M in mhz

    /** The first reader that makes sense of the signal at [t]'s centre, else null. */
    fun prove(cap: IqCapture, t: SignalTraits, stop: () -> Boolean = { false }): Proof? {
        for (r in Readers) {
            if (stop()) return null
            if (!r.wants(t.centreHz, t, cap)) continue
            // A reader that stumbles on a cut transmission proves nothing, and must not take the analysis down.
            val p = try { r.read(cap, t.centreHz, t) } catch (_: Exception) { null }
            if (p != null) return p
        }
        return null
    }

    /** The channel ±[halfHz] around [hz] alone, moved [shiftHz] up, at [rate]: the bytes a receiver of one channel takes. */
    private fun channel(cap: IqCapture, hz: Double, rate: Double, halfHz: Double, shiftHz: Double = 0.0): ByteArray {
        val b = cap.band(hz, rate, halfHz)
        var top = 1e-6f
        for (i in b.re.indices) top = max(top, max(abs(b.re[i]), abs(b.im[i])))
        val g = 85f / top
        val out = ByteArray(2 * b.size)
        val w = 2 * PI * shiftHz / rate
        for (i in 0 until b.size) {
            val a = (w * i) % (2 * PI)
            val c = cos(a).toFloat(); val s = sin(a).toFloat()
            out[2 * i] = ((b.re[i] * c - b.im[i] * s) * g).roundToInt().coerceIn(-127, 127).toByte()
            out[2 * i + 1] = ((b.re[i] * s + b.im[i] * c) * g).roundToInt().coerceIn(-127, 127).toByte()
        }
        return out
    }

    /** [b] in the pieces a radio hands over, then a little silence so that what is held back comes out. */
    private inline fun pieces(b: ByteArray, tail: Int = 0, feed: (ByteArray, Int) -> Unit) {
        val size = 65_536
        val buf = ByteArray(size)
        var at = 0
        while (at < b.size) { val n = minOf(size, b.size - at); System.arraycopy(b, at, buf, 0, n); feed(buf, n); at += n }
        buf.fill(0)
        var left = tail
        while (left > 0) { val n = minOf(size, left); feed(buf, n); left -= n }
    }

    private fun MutableList<Proof>.add(key: String, detail: String) { add(Proof(key, detail)) }

    private val Readers = listOf(
        Reader("adsb", { hz, _, c -> abs(hz - 1090 * M) < 1.5 * M && c.covers(1090 * M, 0.8 * M) }) { c, _, _ ->
            val got = ArrayList<Proof>()
            val d = AdsbDemodulator { m, _ -> 
                // Only an extended squitter (DF17/18) carries the address in these bytes.
                got.add("adsb", if (m.size >= 14 && (m[0].toInt() and 0xFF) shr 3 in 17..18) "%02X%02X%02X".format(m[1], m[2], m[3]) else "Mode S") }
            pieces(c.bytes(1090 * M, 2 * M, 0.95 * M)) { b, n -> d.feed(b, n) }
            (got.lastOrNull { it.detail != "Mode S" } ?: got.lastOrNull()).takeIf { got.size > d.mended || got.size > 2 }
        },
        Reader("ais", { hz, _, c -> (hz within 161.955..162.045) && c.covers(162 * M, 40e3) }) { c, _, _ ->
            var p: Proof? = null
            val rx = AisReceiver { m, _ -> if (!m.doubtful) p = Proof("ais", "MMSI ${m.mmsi}") }
            // AisReceiver wants 162 MHz a quarter of its rate above the centre.
            pieces(channel(c, 162.0 * M, AisReceiver.SAMPLE_RATE, 60e3, AisReceiver.SAMPLE_RATE / 4), 200_000) { b, n -> rx.feed(b, n) }
            p
        },
        Reader("aprs", { hz, t, _ -> ((hz within 144.0..148.0) || (hz within 430.0..440.0)) && narrow(t) }) { c, hz, _ ->
            var p: Proof? = null
            val rx = AprsReceiver { r -> p = Proof("aprs", r.src) }
            pieces(channel(c, hz, 2 * M, 12e3, 0.5 * M), 600_000) { b, n -> rx.feed(b, n) }
            p
        },
        Reader("dsc", { hz, _, _ -> abs(hz - 156.525 * M) < 12e3 }) { c, _, _ ->
            var p: Proof? = null
            val rx = DscReceiver { r -> p = Proof("dsc", listOfNotNull(r.from?.let { "MMSI $it" }).joinToString()) }
            pieces(channel(c, DscReceiver.CHANNEL_70_HZ.toDouble(), 2 * M, 12e3, 0.5 * M), 600_000) { b, n -> rx.feed(b, n) }
            p
        },
        Reader("vdl2", { hz, t, _ -> (hz within 136.6..137.0) && t.widthHz < 30e3 }) { c, hz, _ ->
            var p: Proof? = null
            val at = (hz / 25_000).roundToInt() * 25_000L
            val rx = Vdl2Receiver(listOf(at), at) { p = Proof("vdl2", "") }
            pieces(channel(c, at.toDouble(), 2 * M, 14e3, 0.5 * M), 200_000) { b, n -> rx.feed(b, n) }
            p
        },
        Reader("acars", { hz, t, _ -> (hz within 129.0..137.0) && t.widthHz < 15e3 }) { c, hz, _ ->
            var p: Proof? = null
            val rx = AcarsReceiver(listOf(hz.toLong()), hz.toLong()) { m -> p = Proof("acars", m.registration.trim()) }
            pieces(channel(c, hz, AcarsReceiver.SAMPLE_RATE.toDouble(), 9e3), 200_000) { b, n -> rx.feed(b, n) }
            p
        },
        // Radios: every digital voice system on one narrow channel.
        Reader("dv", { hz, t, _ -> hz > 26 * M && hz < 1_300 * M && narrow(t) && t.mod !in listOf(SignalMod.Am, SignalMod.Carrier, SignalMod.Keyed, SignalMod.Psk) }) { c, hz, _ ->
            var dmr = 0
            var said: Proof? = null
            val rx = ListenReceiver(2_000_000) { _, _ -> }
            rx.mode = ListenMode.Dv
            rx.offsetHz = 0.5 * M
            rx.dvEvent = { e ->
                when (e) {
                    is PmrEvent.Dmr -> { dmr += 2; val b = e.burst; if (b is Dmr.Burst.Header) said = Proof("dmr", if (b.lc.group) "TG ${b.lc.dst} ← ${b.lc.src}" else "${b.lc.dst} ← ${b.lc.src}") }
                    is PmrEvent.DmrVoice -> dmr++
                    is PmrEvent.DpmrHeader -> said = Proof("dpmr", "CC ${e.cc}")
                    is PmrEvent.DigitalCall -> VoiceKeys[e.system]?.let { k -> said = Proof(k, listOfNotNull(e.dst, e.src.ifBlank { null }).joinToString(" ← ")) }
                    is PmrEvent.FleetSyncId -> said = Proof("nfm", "FleetSync")
                    is PmrEvent.MdcId -> said = Proof("nfm", "MDC-1200")
                    else -> {}
                }
            }
            pieces(channel(c, hz, 2 * M, 12e3, 0.5 * M), 400_000) { b, n -> rx.feed(b, n) }
            said ?: Proof("dmr", "").takeIf { dmr >= 4 }
        },
        Reader("pocsag", { hz, t, _ -> hz within 137.0..1000.0 && t.widthHz < 30e3 && t.mod !in listOf(SignalMod.Am, SignalMod.Psk, SignalMod.Carrier) }) { c, hz, _ ->
            var p: Proof? = null
            val rx = PocsagReceiver(listOf(hz.toLong()), (hz - 0.5 * M).toLong()) { m -> if (m.corrected < 4) p = Proof("pocsag", "RIC ${m.ric} · ${m.baud} Bd") }
            pieces(channel(c, hz, 2 * M, 16e3, 0.5 * M), 200_000) { b, n -> rx.feed(b, n) }
            p
        },
        Reader("tetra", { hz, t, _ -> hz within 300.0..960.0 && t.widthHz in 12e3..40e3 }) { c, hz, _ ->
            var p: Proof? = null
            val rx = TetraReceiver { e -> if (e is TetraEvent.Cell) p = Proof("tetra", "${e.sync.mcc}-${e.sync.mnc}") }
            // As wide as the receiver's own filter, which finds the carrier in it and leaves its neighbours out; the
            // silence after brings a capture shorter than it looks for one in.
            pieces(channel(c, hz, TetraReceiver.SAMPLE_RATE.toDouble(), 27e3, TetraReceiver.SAMPLE_RATE / 4.0), TetraReceiver.SAMPLE_RATE / 2) { b, n -> rx.feed(b, n) }
            p
        },
        Reader("tetrapol", { hz, t, _ -> hz within 68.0..470.0 && t.widthHz in 4e3..14e3 && t.mod != SignalMod.Am }) { c, hz, _ ->
            var p: Proof? = null
            val b = channel(c, hz, TetrapolReceiver.SAMPLE_RATE.toDouble(), 16e3, TetrapolReceiver.SAMPLE_RATE / 4.0)
            val rx = TetrapolReceiver(short = b.size < 2 * TetrapolReceiver.LOOK_SECONDS * TetrapolReceiver.SAMPLE_RATE) { e -> if (e is TetrapolEvent.Cell || e is TetrapolEvent.Group) p = Proof("tetrapol", "") }
            pieces(b, 260_000) { d, n -> rx.feed(d, n) }
            p
        },
        Reader("gsm", { hz, t, c -> c.rate >= 1e6 && t.widthHz in 120e3..420e3 && (hz within 869.0..894.0 || hz within 921.0..960.0 || hz within 1805.0..1880.0 || hz within 1930.0..1990.0) }) { c, hz, _ ->
            val shift = 400e3
            val rail = hz within 921.0..925.0
            val at = (hz / 200e3).roundToInt() * 200e3
            val b = channel(c, at, GsmrReceiver.SAMPLE_RATE.toDouble(), 130e3, shift)
            GsmrReceiver((at - shift).toLong(), {}, false).process(b.copyOf(minOf(b.size, 2 * GsmrReceiver.CAPTURE))).firstOrNull()
                ?.let { cell -> Proof(if (rail) "gsmr" else "gsm", listOfNotNull(cell.lai?.let { "${it.mcc}-${it.mnc}" }, "BSIC ${cell.bsic}").joinToString(" · ")) }
        },
        Reader("lora", { _, t, _ -> t.mod == SignalMod.Chirp }) { c, hz, t ->
            var p: Proof? = null
            for (down in listOf(false, true)) {
                val x = c.band(hz, LoraReceiver.OS * t.loraBwHz, 0.56 * t.loraBwHz)
                if (down) for (i in x.im.indices) x.im[i] = -x.im[i]
                val rx = LoraReceiver(t.sf, t.loraBwHz, hz) { f ->
                    if (f.crcOk) p = when {
                        f.syncWord == 0x2B -> Proof("meshtastic", "")
                        f.syncWord == 0x34 -> Proof("lorawan", "")
                        abs(hz - 433.775 * M) < 30e3 || abs(hz - 439.9125 * M) < 30e3 -> Proof("lora_aprs", "")
                        t.loraBwHz == 62_500.0 -> Proof("meshcore", "")
                        else -> Proof("lora", "0x%02X".format(f.syncWord))
                    }
                }
                rx.feed(x.re, x.im, x.size)
                val z = FloatArray(4 * LoraReceiver.OS * (1 shl t.sf))
                rx.feed(z, z.copyOf(), z.size)
                if (p != null) break
            }
            p
        },
        Reader("sigfox", { hz, t, _ -> hz within 868.02..868.24 && t.widthHz < 3e3 }) { c, _, _ ->
            var p: Proof? = null
            val rx = SigfoxReceiver(200_000.0) { u, _ -> p = Proof("sigfox", u.idHex) }
            val x = c.band(868.13 * M, 200_000.0, 90e3)
            rx.feed(x.re, x.im, x.size)
            // A faint carrier is only seen to stop half a second later: a piece may end before.
            rx.feed(FloatArray(120_000), FloatArray(120_000), 120_000)
            p
        },
        Reader("flarm", { hz, t, c -> hz within 868.1..868.5 && t.widthHz > 20e3 && c.covers(868.3 * M, 150e3) }) { c, _, _ ->
            var n = 0
            val rx = FlarmReceiver { n++ }
            pieces(channel(c, 868.3 * M, 2 * M, 200e3, 0.5 * M), 200_000) { b, k -> rx.feed(b, k) }
            Proof("flarm", "").takeIf { n > 0 }
        },
        Reader("wmbus", { hz, t, _ -> (hz within 868.85..869.05) && t.widthHz > 20e3 }) { c, _, _ ->
            var p: Proof? = null
            val rx = WmbusReceiver { p = Proof("wmbus", it.mode.name) }
            pieces(channel(c, 868.95 * M, 2 * M, 150e3, 0.5 * M), 200_000) { b, k -> rx.feed(b, k) }
            p
        },
        Reader("zwave", { hz, _, _ -> hz within 868.3..868.5 || hz within 869.75..869.95 || hz within 908.3..908.5 || hz within 915.9..916.1 }) { c, hz, _ ->
            var p: Proof? = null
            val rx = ZwaveReceiver(2 * M, hz.toLong(), listOf(hz.toLong() to listOf(1, 2, 3))) { p = Proof("zwave", "") }
            val re = FloatArray(65_536); val im = FloatArray(65_536)
            pieces(channel(c, hz, 2 * M, 110e3), 400_000) { b, n -> rx.feedBytes(b, n, re, im) }
            p
        },
        Reader("tpms", { hz, t, _ -> (abs(hz - 433.92 * M) < 150e3 || abs(hz - 315 * M) < 150e3) && t.widthHz > 10e3 }) { c, hz, _ ->
            var p: Proof? = null
            val rx = TpmsReceiver { p = Proof("tpms", it.protocol) }
            pieces(channel(c, hz, 2 * M, 100e3, 0.5 * M), 400_000) { b, n -> rx.feed(b, n) }
            p
        },
        Reader("ism", { hz, _, _ -> hz within 433.0..434.8 || hz within 863.0..870.0 || hz within 314.5..315.5 || hz within 902.0..928.0 }) { c, hz, _ ->
            var p: Proof? = null
            val key = when { hz < 316 * M -> "keyfob"; hz < 500 * M -> "ism433"; hz < 900 * M -> "srd868"; else -> "ism915" }
            val rx = IsmReceiver({ r, _ -> p = Proof(key, r.model) }, {}, hz - 0.5 * M)
            pieces(channel(c, hz, 2 * M, 130e3, 0.5 * M), 600_000) { b, n -> rx.feed(b, n) }
            p
        },
        Reader("sonde", { hz, t, _ -> (hz within 400.0..406.1 || hz within 1668.0..1690.0) && t.widthHz < 40e3 }) { c, hz, _ ->
            var p: Proof? = null
            fun got(f: SondeFrame) { p = Proof("sonde", listOfNotNull(f.model, f.serial).joinToString(" ")) }
            val a = c.band(hz, 50_000.0, 8e3)
            Rs41Demodulator(50_000.0) { f -> Rs41.parse(f)?.let(::got) }.feedAll(a) { r, i, n -> feed(r, i, n) }
            if (p == null) { val dec = DfmDecoder { got(it) }; DfmDemodulator(50_000.0) { dec.frame(it) }.let { d -> d.feedAll(a) { r, i, n -> feed(r, i, n) }; d.end() } }
            if (p == null) MeteomodemDemodulator(100_000.0) { f -> Meteomodem.parse(f)?.let(::got) }.feedAll(c.band(hz, 100_000.0, 16e3)) { r, i, n -> feed(r, i, n) }
            p
        },
        Reader("sarsat", { hz, _, c -> hz within 405.99..406.11 && c.covers(406.05 * M, 50e3) }) { c, _, _ ->
            var p: Proof? = null
            val rx = SarsatReceiver(M) { p = Proof("sarsat", it.beacon.hexId) }
            rx.feedAll(c.band(406.05 * M, M, 60e3)) { r, i, n -> feed(r, i, n) }
            p
        },
        Reader("dab", { _, t, _ -> t.ofdm == "DAB" }) { c, hz, _ ->
            var label: String? = null
            var seen = false
            val rx = DabReceiver(object : DabListener { override fun ensemble(e: DabEnsemble) { seen = true; label = e.label?.trim() ?: label } })
            rx.feedAll(c.band(hz, 2.048 * M, 0.8 * M)) { r, i, n -> feed(r, i, n) }
            Proof("dab", label.orEmpty()).takeIf { seen }
        },
        Reader("dect", { hz, t, c -> (hz within 1880.0..1930.0) && c.rate >= 2e6 && t.widthHz > 400e3 }) { c, hz, _ ->
            var n = 0
            val rx = DectReceiver { n++ }
            pieces(channel(c, hz, DectReceiver.SAMPLE_RATE.toDouble(), 0.75 * M, DectReceiver.SAMPLE_RATE / 4.0)) { b, k -> rx.feed(b, k) }
            Proof("dect", "").takeIf { n >= 2 }
        },
        Reader("iridium", { hz, _, _ -> hz within 1616.0..1626.5 }) { c, hz, _ ->
            var p: Proof? = null
            // Bursts within ±20 kHz of the radio's own frequency are left out: it is put to the side.
            val at = hz - 200e3
            val rx = IridiumReceiver(at.toLong()) { p = Proof("iridium", "") }
            pieces(channel(c, hz, 2 * M, 30e3, 200e3), 200_000) { b, n -> rx.feed(b, n) }
            p
        },
        Reader("zigbee", { hz, t, c -> (hz within 2404.0..2481.0) && c.rate >= 2.5e6 && t.widthHz < 4e6 }) { c, hz, _ ->
            val ch = (((hz / M) - 2405) / 5).roundToInt() + 11
            val at = 2405.0 * M + 5 * M * (ch - 11)
            var p: Proof? = null
            if (abs(hz - at) < 1.2 * M) {
                val rx = ZigbeeReceiver(ch) { h -> p = Proof("zigbee", listOfNotNull(h.frame.pan?.let { "PAN $it" }).joinToString()) }
                val re = FloatArray(65_536); val im = FloatArray(65_536)
                pieces(channel(c, at, 4 * M, 1.4 * M)) { b, n -> rx.feedBytes(b, n, re, im) }
            }
            p
        },
        Reader("ble", { hz, _, c -> c.rate >= 2e6 && AdvHz.any { abs(hz - it.second) < 1.2 * M } }) { c, hz, _ ->
            val (ch, at) = AdvHz.minBy { abs(hz - it.second) }
            var n = 0
            val rx = BleReceiver(ch) { if (it.mended == 0) n++ }
            val re = FloatArray(65_536); val im = FloatArray(65_536)
            pieces(channel(c, at, 4 * M, 1.0 * M)) { b, k -> rx.feed(b, k, re, im) }
            Proof("ble", "").takeIf { n > 0 }
        },
        Reader("ant", { hz, _, c -> abs(hz - 2457 * M) < 1.2 * M && c.rate >= 2e6 }) { c, _, _ ->
            var n = 0
            val rx = AntReceiver { n++ }
            val re = FloatArray(65_536); val im = FloatArray(65_536)
            pieces(channel(c, 2457 * M, 4 * M, 1.0 * M)) { b, k -> rx.feedBytes(b, k, re, im) }
            Proof("ant", "").takeIf { n > 0 }
        },
        // The beacons of a Wi-Fi access point, still sent the old way at 1 Mbit/s on 2.4 GHz.
        Reader("wifi", { hz, _, c -> (hz within 2400.0..2484.0) && c.rate >= 10e6 }) { c, hz, _ ->
            val ch = (((hz / M) - 2407) / 5).roundToInt().coerceIn(1, 13)
            var ok = false
            val rx = DsssReceiver(20_000_000) { if (it.fcsOk) ok = true }
            pieces(channel(c, (2407 + 5 * ch) * M, 20 * M, 9.4 * M)) { b, n -> rx.feed(b, n) }
            Proof("wifi24", "").takeIf { ok }
        },
    )

    /** Hands [x] to a receiver of complex samples, in blocks it can hold. */
    private inline fun <T> T.feedAll(x: Iq, feed: T.(FloatArray, FloatArray, Int) -> Unit) {
        val size = 4096
        val r = FloatArray(size); val q = FloatArray(size)
        var at = 0
        while (at < x.size) {
            val n = minOf(size, x.size - at)
            System.arraycopy(x.re, at, r, 0, n); System.arraycopy(x.im, at, q, 0, n)
            feed(r, q, n)
            at += n
        }
    }

    private fun narrow(t: SignalTraits) = t.widthHz < 25e3 && t.mod != SignalMod.Ofdm && t.mod != SignalMod.Chirp

    private val VoiceKeys = mapOf("YSF" to "ysf", "D-STAR" to "dstar", "M17" to "m17", "P25" to "p25", "NXDN" to "nxdn")
    private val AdvHz = listOf(37 to 2402 * M, 38 to 2426 * M, 39 to 2480 * M)
}
