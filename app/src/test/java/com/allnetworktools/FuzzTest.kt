package com.allnetworktools

import com.allnetworktools.data.Ad
import com.allnetworktools.data.AdStructure
import com.allnetworktools.data.Beacons
import com.allnetworktools.data.BleDevice
import com.allnetworktools.data.BleIdentify
import com.allnetworktools.data.BleKind
import com.allnetworktools.data.BleSpam
import com.allnetworktools.data.Earbuds
import com.allnetworktools.data.Glasses
import com.allnetworktools.data.TrackerDetect
import com.allnetworktools.data.net.DnsClient
import com.allnetworktools.data.net.Stun
import com.allnetworktools.data.nfc.Emv
import com.allnetworktools.data.nfc.NfcChips
import com.allnetworktools.data.nfc.Wsc
import com.allnetworktools.data.remoteid.RemoteId
import com.allnetworktools.data.sdr.Acars
import com.allnetworktools.data.sdr.Ais
import com.allnetworktools.data.sdr.Ant
import com.allnetworktools.data.sdr.Aprs
import com.allnetworktools.data.sdr.Ax25
import com.allnetworktools.data.sdr.Horus
import com.allnetworktools.data.sdr.LoraAprs
import com.allnetworktools.data.sdr.LoraWan
import com.allnetworktools.data.sdr.MeshCore
import com.allnetworktools.data.sdr.Meshtastic
import com.allnetworktools.data.sdr.Zigbee
import com.allnetworktools.data.sdr.Zwave
import java.util.Random
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the radios hear is written by strangers: every parser of received bytes must give an answer or nothing, never
 * throw. Random and half-plausible inputs are thrown at them; any exception fails the test with the input that did it.
 */
class FuzzTest {
    private val rnd = Random(20261115)
    private fun bytes(max: Int = 80): ByteArray = ByteArray(rnd.nextInt(max + 1)).also(rnd::nextBytes)
    private fun hex(b: ByteArray) = b.joinToString("") { "%02X".format(it) }

    private val failures = LinkedHashMap<String, String>()
    private inline fun probe(name: String, input: () -> String, block: () -> Unit) {
        if (name in failures) return
        try { block() } catch (e: Throwable) {
            failures[name] = "${e.javaClass.simpleName}: ${e.message} at ${e.stackTrace.firstOrNull { it.className.startsWith("com.allnetworktools") }} input=${input()}"
        }
    }

    private val companies = intArrayOf(0x004C, 0x0075, 0x0006, 0x00E0, 0x0D53, 0x03C2, 0x058E, 0x01AB, 0x060C, 0x10F9, 0x0157, 0x038F, 0x0087, 0x0059, 0x02E5, 0x0499, 0x0001)
    private val services = intArrayOf(0xFE2C, 0xFD6F, 0xFEAA, 0xFFFA, 0xFD5A, 0xFEED, 0xFE33, 0xFE45, 0xFD5F, 0xFEB7, 0xFEB8, 0xFCB2, 0xFD84, 0xFEEC, 0x3081, 0x3082, 0x3083, 0xFE9F, 0xFDF0, 0xFE78, 0xFD44, 0x181A, 0xFCD2, 0xFE95)
    private val types = intArrayOf(0xFF, 0xFF, 0xFF, 0x16, 0x16, 0x16, 0x03, 0x02, 0x07, 0x06, 0x09, 0x08, 0x01, 0x0A, 0x19, 0x1A, 0x20, 0x21, 0x0D, 0x14, 0x15, 0x2A, 0x2B, 0x29)

    /** A few AD structures as a hostile advertiser would send: known types, known companies and services, any length. */
    private fun ads(): List<AdStructure> = List(1 + rnd.nextInt(4)) {
        val type = if (rnd.nextInt(8) == 0) rnd.nextInt(256) else types[rnd.nextInt(types.size)]
        val body = bytes(if (rnd.nextInt(6) == 0) 3 else 31)
        if (body.size >= 2 && rnd.nextInt(4) != 0) {
            val id = if (type == 0xFF) companies[rnd.nextInt(companies.size)] else services[rnd.nextInt(services.size)]
            body[0] = id.toByte(); body[1] = (id shr 8).toByte()
            // Apple and Microsoft continuity types, Samsung and Google frames: the first bytes pick the branch.
            if (body.size >= 3 && rnd.nextBoolean()) body[2] = intArrayOf(0x02, 0x05, 0x07, 0x09, 0x0A, 0x0C, 0x0F, 0x10, 0x12, 0x19, 0x01, 0x03, 0x00, 0x42, 0x04, 0x15)[rnd.nextInt(16)].toByte()
            if (body.size >= 4 && rnd.nextBoolean()) body[3] = rnd.nextInt(40).toByte()
        }
        AdStructure(type, body)
    }

    @Test fun bluetoothAdvertisements() {
        repeat(150_000) {
            val a = ads()
            val name = if (rnd.nextInt(3) == 0) listOf("Flipper Abc", "Ray-Ban", "Galaxy Buds2", "AirPods", "", "Quest 3", "\u0000", "Tile")[rnd.nextInt(8)] else null
            val raw = Ad.hex(a)
            probe("Ad.parse", { raw }) { Ad.parse(bytes(70)) }
            probe("Ad.parseHex", { raw }) { Ad.parseHex(raw) }
            probe("Ad.describe", { raw }) { a.forEach { Ad.describe(it) } }
            probe("Ad.accessors", { raw }) { Ad.name(a); Ad.flags(a); Ad.txPower(a); Ad.appearance(a); Ad.classOfDevice(a); Ad.advertisedIntervalMs(a); Ad.manufacturer(a); Ad.serviceData(a); Ad.uuids16(a); Ad.uuids128(a) }
            probe("BleIdentify.identify", { raw }) { BleIdentify.identify(name, a, "C4:7C:8D:1E:2B:3F") }
            probe("Beacons.parse", { raw }) { Beacons.parse(a); Beacons.telemetry(a) }
            probe("Earbuds.parse", { raw }) { Earbuds.parse(a) }
            probe("BleSpam.classify", { raw }) { BleSpam.classify(a); BleSpam.flipper(a, name, "80:E1:26:00:11:22") }
            probe("TrackerDetect.classify", { raw }) { TrackerDetect.classify(a, "C4:7C:8D:1E:2B:3F") }
            probe("Glasses.match", { raw }) { Glasses.match(BleDevice("C4:7C:8D:1E:2B:3F", name, -60, null, BleKind.Unknown, null, true, 0L, raw = raw)) }
            probe("RemoteId.ble", { raw }) { a.forEach { RemoteId.parseServiceData(it.data); RemoteId.parseMessage(it.data) } }
            probe("BleSensors.parse", { raw }) { com.allnetworktools.data.BleSensors.parse(a, name) }
            probe("Auracast.parse", { raw }) { com.allnetworktools.data.Auracast.parse(a) }
            probe("Skimmers.assess", { raw }) { com.allnetworktools.data.Skimmers.assess(name, "98:D3:32:11:22:33", if (rnd.nextBoolean()) rnd.nextInt(1 shl 24) else null, rnd.nextBoolean()) }
        }
        report()
    }

    @Test fun framesAndPackets() {
        repeat(200_000) {
            val b = bytes(if (rnd.nextInt(5) == 0) 300 else 60)
            val h = { hex(b) }
            probe("RemoteId.wifi", h) { RemoteId.parseWifiVendorIe(b); RemoteId.parseNan(b); RemoteId.parseMessage(b); RemoteId.parseServiceData(b) }
            probe("DnsClient.parse", h) { runCatching { DnsClient.parse(b, 1f) }.onFailure { if (it !is java.io.IOException) throw it } }
            probe("Stun.decode", h) { Stun.decode(b) }
            probe("Emv.parse", h) { Emv.parse(b); Emv.dol(b) }
            probe("Wsc.parse", h) { Wsc.parse(b) }
            probe("NfcChips", h) { NfcChips.fromVersion(b); NfcChips.desfire(b); NfcChips.manufacturer(b); if (b.size >= 8) NfcChips.iso15693(b.copyOf(8), b) }
            probe("Meshtastic", h) {
                Meshtastic.decode(b); Meshtastic.position(b); Meshtastic.user(b); Meshtastic.telemetry(b); Meshtastic.route(b); Meshtastic.neighbors(b)
                Meshtastic.waypoint(b); Meshtastic.mapReport(b); Meshtastic.routingError(b); Meshtastic.data(b)
            }
            probe("MeshCore", h) {
                val p = MeshCore.parse(b)
                MeshCore.advert(b); MeshCore.groupText(b, listOf(MeshCore.PUBLIC))
                if (p != null) { MeshCore.advert(p.payload); MeshCore.groupText(p.payload, listOf(MeshCore.PUBLIC)); MeshCore.addressees(p.type, p.payload) }
            }
            probe("Ax25/Aprs", h) { Ax25.parse(b)?.let { Aprs.decode(it) } }
            probe("LoraAprs", h) { LoraAprs.parse(b)?.let { Aprs.decode(it) } }
            probe("LoraWan.parse", h) { LoraWan.parse(b) }
            probe("Zigbee.parse", h) { Zigbee.parse(b) }
            probe("Zwave.parse", h) { Zwave.parse(b, 0); Zwave.parse(b, 1); Zwave.parse(b, 2) }
            probe("Ant", h) { Ant.parse(b); if (b.size >= 8) Ant.decode(b[0].toInt() and 0xFF, b.copyOfRange(0, 8)) }
            probe("Ais.decode", h) {
                // One bit per byte, as the HDLC decoder hands them over, with a plausible message type in front.
                val bits = ByteArray(b.size * 8) { ((b[it / 8].toInt() shr (7 - it % 8)) and 1).toByte() }
                if (bits.size >= 6 && rnd.nextBoolean()) { val t = 1 + rnd.nextInt(27); for (k in 0 until 6) bits[k] = ((t shr (5 - k)) and 1).toByte() }
                Ais.decode(bits, bits.size); Ais.decode(bits, maxOf(0, bits.size - rnd.nextInt(40)))
            }
            probe("Rs41.parse", h) { com.allnetworktools.data.sdr.Rs41.parse(b.copyOf(maxOf(b.size, 520))) }
            probe("Wmbus", h) {
                val a = IntArray(b.size) { b[it].toInt() and 0xFF }
                com.allnetworktools.data.sdr.Wmbus.parse(a, false); com.allnetworktools.data.sdr.Wmbus.parse(a, true); com.allnetworktools.data.sdr.Wmbus.records(a)
            }
            probe("Vdl2.parse", h) { com.allnetworktools.data.sdr.Vdl2.parse(IntArray(b.size) { b[it].toInt() and 0xFF }, 136_975_000L, 0L, 10.0) }
            probe("Tle.parseAll", h) { com.allnetworktools.data.orbit.Tle.parseAll(String(b, Charsets.ISO_8859_1)) }
            probe("Horus.parse", h) { Horus.parse(b) }
            probe("Acars.parse", h) { Acars.parse(b, b.size, 131.725, 0L) }
        }
        report()
    }

    /** A transit card answers what it likes: any records, any lengths, into the Calypso and Intercode decoder. */
    @Test fun transitCards() {
        repeat(100_000) {
            fun rec() = bytes(if (rnd.nextInt(4) == 0) 6 else 29)
            val env = rec()
            // Half of them claim to be Intercode (the network's country code 250), so the deep branches are reached.
            if (env.size >= 5 && rnd.nextBoolean()) { env[1] = (env[1].toInt() and 0xF8 or 0x02).toByte(); env[2] = 0x50 }
            val h = { hex(env) }
            probe("Calypso.decode", h) {
                com.allnetworktools.data.nfc.Calypso.decode(
                    env, rec().takeIf { rnd.nextBoolean() }, rec().takeIf { rnd.nextBoolean() }, List(rnd.nextInt(5)) { rec().takeIf { rnd.nextInt(4) != 0 } },
                    List(rnd.nextInt(4)) { rec() }, List(rnd.nextInt(3)) { rec() }, rec().takeIf { rnd.nextBoolean() }, List(rnd.nextInt(5)) { rec().takeIf { rnd.nextBoolean() } },
                )
            }
        }
        report()
    }

    /** The decoders the first fuzz tests left out (the AMBE fault of issue #26 hid in one of those): bits, bytes, pulses. */
    @Test fun moreDecoders() {
        val sdr = "com.allnetworktools.data.sdr"
        fun bits(n: Int) = IntArray(n) { rnd.nextInt(2) }
        repeat(60_000) {
            val b = bytes(if (rnd.nextInt(5) == 0) 300 else 40)
            val h = { hex(b) }
            probe("AdsbDecode", h) { if (b.size >= 7) { val m = b.copyOf(14); if (rnd.nextBoolean()) m[0] = (17 shl 3).toByte(); com.allnetworktools.data.sdr.AdsbDecode.decode(m) } }
            probe("Dmr.readData", h) { com.allnetworktools.data.sdr.Dmr.readData(bits(264)) }
            probe("Dsc.parse", h) { com.allnetworktools.data.sdr.Dsc.parse(List(rnd.nextInt(40)) { rnd.nextInt(128) }, rnd.nextInt(128), rnd.nextBoolean()); com.allnetworktools.data.sdr.Dsc.decode(rnd.nextInt(1024)) }
            probe("FleetSync.decode", h) { com.allnetworktools.data.sdr.FleetSync.decode(bits(rnd.nextInt(200))); com.allnetworktools.data.sdr.FleetSync.decode(bits(com.allnetworktools.data.sdr.FleetSync.FS1_BITS)) }
            probe("Mdc1200.decode", h) { com.allnetworktools.data.sdr.Mdc1200.decode(bits(rnd.nextInt(240))); com.allnetworktools.data.sdr.Mdc1200.decode(bits(112)) }
            probe("Sarsat.decode", h) { com.allnetworktools.data.sdr.Sarsat.decode(bits(if (rnd.nextBoolean()) 144 else if (rnd.nextBoolean()) 112 else rnd.nextInt(200))) }
            probe("Sigfox.parse", h) { val x = bits(rnd.nextInt(500)); com.allnetworktools.data.sdr.Sigfox.parse(x, rnd.nextInt(x.size + 1)) }
            probe("Meteomodem.parse", h) { com.allnetworktools.data.sdr.Meteomodem.parse(b); com.allnetworktools.data.sdr.Meteomodem.parse(b.copyOf(maxOf(b.size, 120))) }
            probe("LoraPhy", h) {
                val sf = 7 + rnd.nextInt(6)
                val bins = List(rnd.nextInt(80)) { rnd.nextInt(1 shl sf) }
                com.allnetworktools.data.sdr.LoraPhy.readHeader(bins, sf); com.allnetworktools.data.sdr.LoraPhy.decode(bins, sf, rnd.nextBoolean())
            }
            probe("Tpms.decodeRow", h) { val row = ByteArray(rnd.nextInt(400)) { rnd.nextInt(2).toByte() }; com.allnetworktools.data.sdr.Tpms.decodeRow(row, 20 + rnd.nextInt(200)) }
            probe("Tpms.decodeOok", h) { val n = rnd.nextInt(120); com.allnetworktools.data.sdr.Tpms.decodeOok(IntArray(n) { 1 + rnd.nextInt(400) }, IntArray(n) { 1 + rnd.nextInt(400) }, 2_000_000.0) }
            probe("Ism.decode", h) {
                val widths = floatArrayOf(100f, 200f, 250f, 300f, 400f, 500f, 600f, 1000f, 1500f, 2000f, 4000f, 9000f)
                val p = List(rnd.nextInt(160)) { com.allnetworktools.data.sdr.IsmPulse(widths[rnd.nextInt(widths.size)] * (0.9f + rnd.nextFloat() * 0.2f), widths[rnd.nextInt(widths.size)] * (0.9f + rnd.nextFloat() * 0.2f)) }
                com.allnetworktools.data.sdr.Ism.decode(com.allnetworktools.data.sdr.IsmTrain(rnd.nextBoolean(), p))
            }
            probe("GattNames.decode", h) { com.allnetworktools.data.GattNames.decode(java.util.UUID.fromString("0000%04x-0000-1000-8000-00805f9b34fb".format(0x2A00 + rnd.nextInt(0x100))), b) }
            probe("Censor.parseOoni", h) { runCatching { com.allnetworktools.data.net.Censor.parseOoni(String(b, Charsets.ISO_8859_1)) }.onFailure { if (it !is org.json.JSONException) throw it } }
        }
        // Meteor LRPT: frames, packets and the JPEG inside, 20 000 of each.
        val frames = com.allnetworktools.data.sdr.FrameDecoder()
        val seg = com.allnetworktools.data.sdr.SegmentDecoder()
        var packets = ArrayList<com.allnetworktools.data.sdr.LrptPacket>()
        val asm = listOf(8, 10).map { z -> com.allnetworktools.data.sdr.PacketAssembler(z) { packets += it } }
        repeat(20_000) {
            val f = ByteArray(1020).also(rnd::nextBytes)
            val h = { "LRPT frame ${hex(f.copyOf(16))}…" }
            probe("Lrpt.FrameDecoder", h) { frames.decode(f) }
            val data = ByteArray(if (rnd.nextInt(4) == 0) 892 else 892 - rnd.nextInt(4)).also(rnd::nextBytes)
            // A pointer inside the zone most of the time, so packets are cut out and decoded.
            if (rnd.nextInt(3) != 0) for (z in listOf(8, 10)) { data[z - 2] = rnd.nextInt(4).toByte() }
            probe("Lrpt.PacketAssembler", h) { asm.forEach { it.frame(data) } }
            probe("Lrpt.SegmentDecoder", h) {
                packets.forEach { seg.decode(it) }
                seg.decode(com.allnetworktools.data.sdr.LrptPacket(64 + rnd.nextInt(6), rnd.nextInt(16384), bytes(300)))
            }
            packets = ArrayList()
            probe("Rs255.decode", h) { com.allnetworktools.data.sdr.Rs255.decode(ByteArray(255).also(rnd::nextBytes), rnd.nextBoolean()) }
            probe("LrptJpeg.decodeBlocks", h) { val d = bytes(400); com.allnetworktools.data.sdr.LrptJpeg.decodeBlocks(d, rnd.nextInt(d.size + 1), d.size, 14, com.allnetworktools.data.sdr.LrptJpeg.quantTable(rnd.nextInt(101))) }
        }
        report()
    }

    /** An APRS information field is free text: positions, objects, weather, messages, telemetry, Mic-E, compressed. */
    @Test fun aprsText() {
        val starts = "!=/@;)`':>_T<?}{$*,#%&+.-0123456789"
        val alphabet = "0123456789NSEW/\\.,-_ :;!=@#>*{}|^aBcZ"
        repeat(300_000) {
            val n = rnd.nextInt(70)
            val s = StringBuilder().append(starts[rnd.nextInt(starts.length)])
            repeat(n) { s.append(if (rnd.nextInt(6) == 0) (32 + rnd.nextInt(95)).toChar() else alphabet[rnd.nextInt(alphabet.length)]) }
            val info = s.toString().toByteArray(Charsets.ISO_8859_1)
            val dst = listOf("APRS", "T2SP0W", "S32U6T", "APDR16", "ZZZZZZ", "P0PPPP", "")[rnd.nextInt(7)]
            probe("Aprs.decode", { "$dst>$s" }) { Aprs.decode(com.allnetworktools.data.sdr.Ax25Frame("F4ABC-9", dst, listOf("WIDE1-1"), info)) }
        }
        report()
    }

    private fun report() {
        assertTrue(failures.entries.joinToString("\n", "\n") { "${it.key}: ${it.value}" }, failures.isEmpty())
    }
}
