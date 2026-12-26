package com.allnetworktools.data.sdr

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Plays DAB+ access units: Android's own AAC decoder (FDK-AAC, which knows the 960-sample frame of DAB+ and decodes
 * HE-AAC with SBR and PS), then an AudioTrack. Called on the receiver's DSP thread; nothing in it waits long.
 */
class DabAacPlayer(private val sound: RadioSound, private val onFailure: (String) -> Unit) {
    /** 0 to 1. */
    @Volatile var volume = 0.8f
    private var applied = -1f
    private var codec: MediaCodec? = null
    private var format: DabAacFormat? = null
    private var track: AudioTrack? = null
    /** From the first sound to [quiet] or [close], through the changes of programme. */
    private var voice: RadioSound.Voice? = null
    private var trackRate = 0
    private var trackChannels = 0
    private var written = 0L
    private var playing = false
    private val info = MediaCodec.BufferInfo()
    private var pts = 0L
    private var faults = 0
    private var gaveUp = false
    private var pcm = ShortArray(0)

    fun au(data: ByteArray, off: Int, len: Int, f: DabAacFormat) {
        if (gaveUp) return
        if (f != format) open(f)
        val c = codec ?: return
        try {
            val i = c.dequeueInputBuffer(20_000)
            if (i >= 0) {
                val b = c.getInputBuffer(i)
                if (b != null) {
                    b.clear()
                    b.put(data, off, len)
                    c.queueInputBuffer(i, 0, len, pts, 0)
                    pts += auMicros(f)
                }
            }
            drain(c)
            faults = 0
        } catch (e: Exception) {
            fault(e)
        }
    }

    /** One access unit lasts 960 samples at the AAC core's rate. */
    private fun auMicros(f: DabAacFormat): Long = (if (f.sampleRate == 48_000) (if (f.sbr) 40_000L else 20_000L) else (if (f.sbr) 60_000L else 30_000L))

    private fun drain(c: MediaCodec) {
        while (true) {
            val o = c.dequeueOutputBuffer(info, 0)
            when {
                o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val of = c.outputFormat
                    openTrack(of.getInteger(MediaFormat.KEY_SAMPLE_RATE), of.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
                }
                o >= 0 -> {
                    val b = c.getOutputBuffer(o)
                    if (b != null && info.size > 0) {
                        b.position(info.offset)
                        b.limit(info.offset + info.size)
                        val n = info.size / 2
                        if (pcm.size < n) pcm = ShortArray(n)
                        b.order(ByteOrder.nativeOrder()).asShortBuffer().get(pcm, 0, n)
                        write(n)
                    }
                    c.releaseOutputBuffer(o, false)
                }
                else -> return
            }
        }
    }

    private fun write(n: Int) {
        val t = track ?: return
        val out = voice ?: sound.open().also { voice = it; follow(it, t) }
        val v = volume * out.gain
        if (v != applied) { applied = v; t.setVolume(v) }
        t.write(pcm, 0, n, AudioTrack.WRITE_NON_BLOCKING)
        written += n
        // A third of a second in the buffer before playing: AUs come in bursts of a superframe (120 ms).
        if (!playing && written >= trackRate.toLong() * trackChannels / 3) { t.play(); playing = true }
    }

    /** Muted or lowered at once, not with the next sound written. */
    private fun follow(out: RadioSound.Voice, t: AudioTrack) = out.attach { t.setVolume(volume * it) }

    private fun open(f: DabAacFormat) {
        closeCodec()
        format = f
        try {
            val mf = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, f.sampleRate, f.channels)
            mf.setByteBuffer("csd-0", ByteBuffer.wrap(f.audioSpecificConfig()))
            mf.setInteger(MediaFormat.KEY_IS_ADTS, 0)
            val c = decoderName()?.let { MediaCodec.createByCodecName(it) } ?: MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            c.configure(mf, null, null, 0)
            c.start()
            codec = c
            pts = 0
        } catch (e: Exception) {
            fault(e)
        }
    }

    /** Android's own AAC decoder (FDK) rather than a vendor one: it is the one that takes DAB+'s frame length. */
    private fun decoderName(): String? = runCatching {
        val all = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
            !info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_AUDIO_AAC, ignoreCase = true) }
        }.map { it.name }
        all.firstOrNull { it == "c2.android.aac.decoder" } ?: all.firstOrNull { it == "OMX.google.aac.decoder" } ?: all.firstOrNull()
    }.getOrNull()

    private fun openTrack(rate: Int, channels: Int) {
        if (track != null && rate == trackRate && channels == trackChannels) return
        closeTrack()
        val mask = if (channels >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val min = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(4096)
        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate).setChannelMask(mask).build())
            .setBufferSizeInBytes(maxOf(min, rate * channels * 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track = t
        trackRate = rate
        trackChannels = channels.coerceIn(1, 2)
        written = 0
        playing = false
        applied = -1f
        voice?.let { follow(it, t) }
    }

    private fun fault(e: Exception) {
        com.allnetworktools.util.DebugLog.e("DAB", "AAC decoder", e)
        if (++faults >= 8) {
            gaveUp = true
            closeCodec()
            hush()
            onFailure(e.javaClass.simpleName)
        } else {
            // Start the decoder afresh on the next access unit.
            closeCodec()
            format = null
        }
    }

    private fun closeCodec() {
        codec?.let { runCatching { it.stop() }; runCatching { it.release() } }
        codec = null
    }

    private fun closeTrack() {
        voice?.detach()
        track?.let { runCatching { it.pause(); it.flush() }; runCatching { it.release() } }
        track = null
        playing = false
    }

    /** Silence at once (another programme is starting); the decoder stays ready. */
    fun flush() {
        track?.let { runCatching { it.pause(); it.flush() } }
        playing = false
        written = 0
        runCatching { codec?.flush() }
    }

    /** No programme is played any more: silence, and the phone's other apps may have the sound. */
    fun quiet() {
        if (voice == null) return
        flush()
        hush()
    }

    private fun hush() { voice?.close(); voice = null }

    fun close() {
        hush()
        closeCodec()
        closeTrack()
        format = null
    }
}
