package com.allnetworktools.data.sdr

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import com.allnetworktools.R
import com.allnetworktools.util.DebugLog
import com.allnetworktools.util.S

/**
 * The text protocol of iiod (libiio, LGPL-2.1+) over some byte pipe: commands end in "\r\n" and are answered by an
 * integer line (a length, or a negative errno), followed by the payload when there is one. The pipe delivers the bytes in
 * whatever pieces the USB transfers come in; this class puts them back together.
 */
class IiodClient(private val read: (ByteArray, Int) -> Int, private val write: (ByteArray, Int) -> Int) {
    private var buf = ByteArray(1 shl 16)
    private var start = 0
    private var end = 0

    private fun fill(): Boolean {
        if (start == end) { start = 0; end = 0 }
        if (end + 16384 > buf.size) {
            if (start > 0) { System.arraycopy(buf, start, buf, 0, end - start); end -= start; start = 0 }
            if (end + 16384 > buf.size) buf = buf.copyOf(buf.size * 2)
        }
        val tmp = ByteArray(16384)
        val n = read(tmp, tmp.size)
        if (n <= 0) return false
        System.arraycopy(tmp, 0, buf, end, n)
        end += n
        return true
    }

    private fun send(bytes: ByteArray): Boolean {
        var off = 0
        while (off < bytes.size) {
            val chunk = bytes.copyOfRange(off, minOf(bytes.size, off + 16384))
            val n = write(chunk, chunk.size)
            if (n <= 0) return false
            off += n
        }
        return true
    }

    /** The next integer line, skipping blank lines; null when the pipe fails or sends an overlong line. */
    private fun readInteger(): Int? {
        while (true) {
            var i = start
            while (i < end && (buf[i] == '\n'.code.toByte() || buf[i] == '\r'.code.toByte())) i++
            start = i
            var j = start
            while (j < end && buf[j] != '\n'.code.toByte()) j++
            if (j < end) {
                val s = String(buf, start, j - start, Charsets.US_ASCII).trim()
                start = j + 1
                return s.toIntOrNull()
            }
            // A device that never ends its line must not make the buffer grow without end.
            if (end - start > MAX_LINE) return null
            if (!fill()) return null
        }
    }

    /** Exactly [n] bytes of payload. */
    fun readBytes(n: Int, dst: ByteArray, off: Int): Boolean {
        var got = 0
        while (got < n) {
            if (start == end && !fill()) return false
            val c = minOf(n - got, end - start)
            System.arraycopy(buf, start, dst, off + got, c)
            start += c
            got += c
        }
        return true
    }

    /** Sends [command] and returns the integer answer, or null when the pipe fails. */
    fun exec(command: String): Int? = if (send((command + "\r\n").toByteArray())) readInteger() else null

    /** `WRITE <device> [INPUT|OUTPUT <channel>] <attr> <len>` then the value; true when the device accepted it. */
    fun writeAttr(device: String, channelKind: String?, channel: String?, attr: String, value: String): Boolean =
        (writeAttrCode(device, channelKind, channel, attr, value) ?: -1) >= 0

    /** [writeAttr]'s answer: the bytes taken, a negative errno when the device refuses, null when the pipe fails. */
    fun writeAttrCode(device: String, channelKind: String?, channel: String?, attr: String, value: String): Int? {
        val v = value.toByteArray()
        val head = if (channel != null) "WRITE $device $channelKind $channel $attr ${v.size}\r\n" else "WRITE $device $attr ${v.size}\r\n"
        if (!send(head.toByteArray()) || !send(v)) return null
        return readInteger()
    }

    /**
     * The XML description of the context (`PRINT`), its closing line feed read too: iiod sends it in a transfer of its
     * own and, over USB, takes no other command until that transfer is read (issue #45).
     */
    fun print(): String? {
        val n = exec("PRINT") ?: return null
        // The size comes from the device: a Pluto's context is some 30 KB, anything past the cap is not one.
        if (n <= 0 || n > MAX_XML) return null
        val b = ByteArray(n + 1)
        return if (readBytes(n + 1, b, 0)) String(b, 0, n, Charsets.UTF_8) else null
    }

    /** `OPEN <device> <samples> <mask>`; true when the buffer is open. */
    fun open(device: String, samples: Int, mask: Int): Boolean =
        exec("OPEN $device $samples ${"%08x".format(mask)}") == 0

    fun close(device: String) { exec("CLOSE $device") }

    /**
     * `READBUF <device> <bytes>`: the device answers with chunks, each preceded by its length, and the channel mask
     * once. Fills [dst] with [len] bytes; false on error.
     */
    fun readBuffer(device: String, len: Int, dst: ByteArray): Boolean {
        if (!send("READBUF $device $len\r\n".toByteArray())) return false
        var got = 0
        var maskRead = false
        while (got < len) {
            val toRead = readInteger() ?: return false
            if (toRead < 0) return false
            if (toRead == 0) break
            if (!maskRead) {
                // 8 hex digits for the mask of up to 32 channels, and a newline.
                val m = ByteArray(9)
                if (!readBytes(9, m, 0)) return false
                maskRead = true
            }
            if (!readBytes(minOf(toRead, len - got), dst, got)) return false
            got += minOf(toRead, len - got)
        }
        return got == len
    }

    companion object {
        /** The longest context XML taken from a device (a real PlutoSDR's is a few tens of KB). */
        const val MAX_XML = 1 shl 20
        /** The longest integer line taken from a device. */
        const val MAX_LINE = 4096

        /** Device ids and names from the XML of `PRINT`. */
        fun devices(xml: String): Map<String, String> =
            Regex("""<device id="([^"]+)" name="([^"]+)"""").findAll(xml).associate { it.groupValues[2] to it.groupValues[1] }
    }
}

/**
 * An ADALM-Pluto (PlutoSDR, AD9363), receive only, reached through its USB "IIO" interface with the iiod text protocol:
 * no network is needed. The radio samples at 2.1 MS/s or more, so the tool's rate is made by resampling a multiple of it.
 */
class PlutoSdr private constructor(
    private val conn: UsbDeviceConnection,
    private val iface: UsbInterface,
    epIn: UsbEndpoint,
    epOut: UsbEndpoint,
    private val phy: String,
    private val rx: String,
) : SdrRadio {
    override val caps = SdrCaps("PlutoSDR", 70_000_000L, 6_000_000_000L, 5_000_000)

    private val lock = Any()
    private val iiod = IiodClient(
        read = { b, n -> conn.bulkTransfer(epIn, b, n, READ_TIMEOUT_MS) },
        write = { b, n -> conn.bulkTransfer(epOut, b, n, 2000) },
    )
    @Volatile private var running = false
    private var thread: Thread? = null
    private var resampler: IqResampler? = null
    private var lna = 0
    private var vga = 0
    /** The tuned frequency: the AD9361's highest gain depends on the band. 0 until the first tune (lowest band). */
    private var freqHz = 0L
    /** The last gain asked for: LNA + VGA (null) or a native value in dB; re-sent when a retune lowers the band's maximum. */
    private var nativeDb: Int? = null
    private var gainSet = false
    // iiod says itself whether it refused or never answered: nothing to ask the radio after a failure.
    private val failures = SettingFailures("PlutoSDR") { true }
    override val lastFailure: SdrFailure? get() = failures.last

    private fun attr(channel: String, kind: String, name: String, value: String): Boolean {
        val r = synchronized(lock) { iiod.writeAttrCode(phy, kind, channel, name, value) }
        val why = failureOf(r) ?: return true
        return failures.fail("$name = $value${r?.let { " (errno $it)" } ?: ""}", why)
    }

    override fun setSampleRate(hz: Int, filterHz: Int): Boolean {
        // The lowest multiple of the tool's rate that the AD9363 can make.
        var k = 1
        while (hz * k < 2_100_000) k++
        val radioRate = hz * k
        if (radioRate > 5_000_000 || !IqResampler.possible(radioRate, hz)) return failures.check("sample rate $hz", false, inRange = false)
        resampler = IqResampler(radioRate, hz)
        return attr("voltage0", "INPUT", "sampling_frequency", radioRate.toString()) &&
            attr("voltage0", "INPUT", "rf_bandwidth", minOf(radioRate, maxOf(hz, 200_000)).toString())
    }

    /** Tunes; when the new band has another highest gain, the gain is spread again over it (the driver refuses more). */
    override fun setFrequency(hz: Long): Boolean {
        if (hz !in caps.minHz..caps.maxHz) return failures.check("frequency $hz", false, inRange = false)
        if (!attr("altvoltage0", "OUTPUT", "frequency", hz.toString())) return false
        val bandChanged = maxGainDb(hz) != maxGainDb(freqHz)
        freqHz = hz
        return !bandChanged || !gainSet || writeGain()
    }

    private fun writeGain(): Boolean {
        val max = maxGainDb(freqHz)
        val db = nativeDb?.coerceIn(0, max) ?: gainDb(lna, vga, max)
        return attr("voltage0", "INPUT", "gain_control_mode", "manual") && attr("voltage0", "INPUT", "hardwaregain", db.toString())
    }

    /** The HackRF gain scale (LNA + VGA, 0 to 102 dB; the Pluto has no amplifier) spread over the band's 0 to 62-73 dB; manual gain. */
    private fun applyGain(): Boolean { nativeDb = null; gainSet = true; return writeGain() }

    /** [value] in dB, 0 to the band's highest (73, 71 or 62), manual. */
    override fun setNativeGain(value: Int): Boolean { nativeDb = value; gainSet = true; return writeGain() }

    override fun setLnaGain(db: Int): Boolean { lna = db.coerceIn(0, 40); return applyGain() }
    override fun setVgaGain(db: Int): Boolean { vga = db.coerceIn(0, 62); return applyGain() }
    /** No amplifier to switch: the whole gain range is reached through the LNA and VGA values. */
    override fun setAmp(on: Boolean): Boolean = true

    /** libiio's four kernel buffers and the one being read, as the 8-bit I/Q they become after the resampler. */
    override val pipelineBytes: Long get() = resampler?.let { 5L * SAMPLES * 2 * it.up / it.down } ?: super.pipelineBytes
    override fun setAntennaPower(on: Boolean): Boolean = false

    override fun startRx(onSamples: (ByteArray, Int) -> Unit, onError: (String) -> Unit) {
        if (running) return
        val rs = resampler ?: run { onError(sdrFailureText(lastFailure)); return }
        val opened = synchronized(lock) { iiod.open(rx, SAMPLES, 0x3) }
        if (!opened) { onError(S(R.string.usb_error)); return }
        running = true
        thread = Thread({
            val raw = ByteArray(SAMPLES * 4)
            val shorts = ShortArray(SAMPLES * 2)
            val resampled = ShortArray(SAMPLES * 2 * (rs.up + rs.down) / rs.down + 64)
            val out = ByteArray(resampled.size)
            try {
                while (running) {
                    val ok = synchronized(lock) { iiod.readBuffer(rx, raw.size, raw) }
                    if (!ok) { if (running) onError(S(R.string.usb_link_lost)); break }
                    for (i in shorts.indices) shorts[i] = ((raw[2 * i].toInt() and 0xff) or (raw[2 * i + 1].toInt() shl 8)).toShort()
                    val m = rs.process(shorts, shorts.size, resampled)
                    // 12-bit samples in 16 bits: 4 bits down to the signed 8-bit range of the other radios.
                    for (i in 0 until m) out[i] = (resampled[i].toInt() shr 4).coerceIn(-128, 127).toByte()
                    if (m > 0) deliverInChunks(out, m, onSamples)
                }
            } catch (e: Exception) {
                if (running) onError(e.message ?: S(R.string.usb_error))
            }
        }, "pluto-rx").apply { priority = Thread.MAX_PRIORITY; start() }
    }

    override fun close() {
        running = false
        runCatching { thread?.join(3000) }
        runCatching { synchronized(lock) { iiod.close(rx) } }
        runCatching { conn.controlTransfer(TYPE_PIPE, CMD_CLOSE_PIPE, 0, iface.id, null, 0, 1000) }
        runCatching { conn.releaseInterface(iface) }
        runCatching { conn.close() }
    }

    companion object {
        const val VID = 0x0456

        /** What iiod's answer to a write means: null when taken (the bytes written), else why not (an errno, or silence). */
        internal fun failureOf(answer: Int?): SdrFailure? = when {
            answer == null -> SdrFailure.NoAnswer
            answer < 0 -> SdrFailure.Refused
            else -> null
        }

        /**
         * The AD9361 driver's highest manual gain at [hz] (its full gain tables): 73 dB below 1.3 GHz, 71 dB below
         * 4 GHz, 62 dB above. It refuses a higher hardwaregain with -EINVAL.
         */
        fun maxGainDb(hz: Long): Int = when {
            hz < 1_300_000_000L -> 73
            hz < 4_000_000_000L -> 71
            else -> 62
        }

        /** The manual gain, 0 to [max] dB (the band's highest), for HackRF-scale [lna] + [vga]. */
        fun gainDb(lna: Int, vga: Int, max: Int = 73): Int = Math.round(nativeGainShare(lna, vga) * max).toInt().coerceIn(0, max)
        private const val SAMPLES = 32768
        private const val READ_TIMEOUT_MS = 5000
        private const val TYPE_PIPE = UsbConstants.USB_TYPE_VENDOR or 0x01 // recipient: interface
        private const val CMD_RESET_PIPES = 0
        private const val CMD_OPEN_PIPE = 1
        private const val CMD_CLOSE_PIPE = 2

        /** The PlutoSDR's own product id; the same on ADI's firmware and on Tezuka (F5OEO) and its clones. */
        const val PID = 0xb673

        /**
         * The libiio pipe. Its name is "IIO", but Android does not always read the interface strings (before USB access
         * is granted, or on some firmware), so the vendor-specific interface with a bulk pair stands in for it.
         */
        private fun iioInterface(d: UsbDevice): UsbInterface? {
            val all = (0 until d.interfaceCount).map(d::getInterface)
            return all.firstOrNull { it.name == "IIO" } ?: all.firstOrNull { i ->
                i.interfaceClass == UsbConstants.USB_CLASS_VENDOR_SPEC && i.endpointCount >= 2 &&
                    i.getEndpoint(0).type == UsbConstants.USB_ENDPOINT_XFER_BULK && i.getEndpoint(0).direction == UsbConstants.USB_DIR_IN &&
                    i.getEndpoint(1).type == UsbConstants.USB_ENDPOINT_XFER_BULK && i.getEndpoint(1).direction == UsbConstants.USB_DIR_OUT
            }
        }

        /** By its USB ids, so it is found (and USB access asked for) even when the interface names cannot be read yet. */
        fun isPluto(d: UsbDevice) = d.vendorId == VID && (d.productId == PID || iioInterface(d) != null)

        fun open(manager: UsbManager, device: UsbDevice): PlutoSdr? {
            fun log(m: String) = DebugLog.i("SDR", "PlutoSDR: $m")
            log((0 until device.interfaceCount).map(device::getInterface).joinToString { i ->
                "#${i.id} '${i.name}' class ${i.interfaceClass}/${i.interfaceSubclass} ${i.endpointCount} ep"
            })
            val iface = iioInterface(device) ?: return null.also { log("no IIO interface") }
            // The endpoints come in pairs, input then output: the first pair is pipe 0.
            val eps = (0 until iface.endpointCount).map(iface::getEndpoint)
            if (eps.size < 2 || eps[0].direction != UsbConstants.USB_DIR_IN || eps[1].direction != UsbConstants.USB_DIR_OUT) return null.also { log("unexpected endpoints") }
            val conn = manager.openDevice(device) ?: return null.also { log("openDevice refused") }
            if (!conn.claimInterface(iface, true)) { conn.close(); return null.also { log("claimInterface #${iface.id} refused") } }
            fun fail(why: String): PlutoSdr? { log(why); conn.releaseInterface(iface); conn.close(); return null }
            if (conn.controlTransfer(TYPE_PIPE, CMD_RESET_PIPES, 0, iface.id, null, 0, 1000) < 0) return fail("pipe reset failed")
            if (conn.controlTransfer(TYPE_PIPE, CMD_OPEN_PIPE, 0, iface.id, null, 0, 1000) < 0) return fail("pipe open failed")
            val epIn = eps[0]
            val epOut = eps[1]
            val c = IiodClient({ b, n -> conn.bulkTransfer(epIn, b, n, READ_TIMEOUT_MS) }, { b, n -> conn.bulkTransfer(epOut, b, n, 2000) })
            c.exec("TIMEOUT 10000")
            val devs = c.print()?.let(IiodClient::devices) ?: return fail("no IIO context from iiod")
            val phy = devs["ad9361-phy"] ?: return fail("no ad9361-phy in ${devs.keys}")
            val rx = devs["cf-ad9361-lpc"] ?: return fail("no cf-ad9361-lpc in ${devs.keys}")
            // The probing client has read the context; the radio's own client starts from a clean stream.
            return PlutoSdr(conn, iface, epIn, epOut, phy, rx)
        }
    }
}
