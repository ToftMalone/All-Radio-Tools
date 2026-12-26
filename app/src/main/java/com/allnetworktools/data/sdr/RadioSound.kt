package com.allnetworktools.data.sdr

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.allnetworktools.util.DebugLog
import com.allnetworktools.util.Res

/** Why a radio's sound is muted. */
enum class SoundMute {
    /** A call or the assistant: the sound comes back by itself. */
    Pause,
    /** Another app plays: it stays muted until the user turns it on again, as for the ones below. */
    OtherApp,
    /** The headphones were unplugged, or Bluetooth went. */
    Unplugged,
    /** Android did not give the sound (a call going on, or the app out of sight). */
    Refused,
}

/** Android's answer to a request for the audio focus. */
enum class FocusAnswer { Granted, Later, Refused }

/** What [RadioSound] needs from Android; the tests put their own. Callbacks may come on any thread. */
interface SoundSystem {
    /** Asks for the audio focus, in place of the one held before if any; [onChange] gets the AudioManager.AUDIOFOCUS_ changes. */
    fun request(onChange: (Int) -> Unit): FocusAnswer
    fun abandon()
    /** [onUnplug]: the sound is about to come out of the speaker instead of the headphones. */
    fun watchUnplug(onUnplug: () -> Unit)
    fun unwatch()
}

/**
 * The manners of an audio app for a tool's live sound: the audio focus is asked for when the sound starts and given back
 * when it stops; the sound is muted during a call or while another app plays, lowered under a short prompt, and muted
 * when the headphones go. Only the volume of the track changes: reception, decoding and the writing of the sound go on.
 *
 * One per tool. Each time its sound starts, [open] gives a [Voice], to close when it stops; every method may be called
 * from any thread.
 */
class RadioSound(private val system: SoundSystem) {
    /** [speech]: as the tool's track is declared. Android lowers music under a prompt by itself, and speech never. */
    constructor(speech: Boolean) : this(AndroidSound(speech))

    /** Why the sound playing now is muted, for the screen; null when it is heard, or when there is none. */
    var muted by mutableStateOf<SoundMute?>(null)
        private set

    private val lock = Any()
    private var current: Voice? = null
    /** Kept after the sound stops, for an [open] that carries on. */
    private var mute: SoundMute? = null
    private var ducked = false
    private var held = false
    /** Which request the callbacks are for: those of an earlier one, still on their way, are dropped. */
    private var asked = 0

    /** Muted until the user asks. */
    private val lasting get() = mute != null && mute != SoundMute.Pause

    /**
     * The sound starts, in place of the one playing before if any. [carryOn]: nobody asked for it anew (the radio
     * restarts for another setting): muted by another app or by the headphones, it stays so.
     */
    fun open(carryOn: Boolean = false): Voice = synchronized(lock) {
        val before = current
        before?.end()
        val v = Voice()
        current = v
        if (before == null) system.watchUnplug(::unplugged)
        ducked = false
        if (!(carryOn && lasting)) ask()
        publish()
        v
    }

    /** The user wants the sound back: asks for the focus again. Nothing when it is heard already. */
    fun turnOn() {
        synchronized(lock) {
            if (current == null || mute == null) return
            ask()
            publish()
        }
    }

    /** Silent while [on] (the microphone is on the air), whatever the rest; the focus is kept. */
    fun hold(on: Boolean) {
        synchronized(lock) { held = on; publish() }
    }

    private fun ask() {
        val n = ++asked
        ducked = false
        mute = when (system.request { changed(n, it) }) {
            FocusAnswer.Granted -> null
            FocusAnswer.Later -> SoundMute.Pause
            FocusAnswer.Refused -> SoundMute.Refused
        }
    }

    private fun changed(n: Int, change: Int) {
        synchronized(lock) {
            if (n != asked || current == null || lasting) return
            when (change) {
                AudioManager.AUDIOFOCUS_GAIN -> { mute = null; ducked = false }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> { mute = SoundMute.Pause; ducked = false }
                // Only comes when Android does not lower the sound by itself: never lowered twice.
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> if (mute == null) ducked = true
                AudioManager.AUDIOFOCUS_LOSS -> letGo(SoundMute.OtherApp)
                else -> return
            }
            publish()
        }
    }

    private fun unplugged() {
        synchronized(lock) {
            if (current == null || lasting) return
            // During a call too: its end must not bring the radio out of the speaker.
            letGo(SoundMute.Unplugged)
            publish()
        }
    }

    private fun letGo(why: SoundMute) {
        asked++
        mute = why
        ducked = false
        system.abandon()
    }

    private fun publish() {
        current?.set(if (mute != null || held) 0f else if (ducked) DUCKED else 1f)
        muted = if (current != null) mute else null
    }

    /** One run of the sound, from its start to its stop. */
    inner class Voice internal constructor() {
        /** What the volume is multiplied by: 0 when muted. */
        @Volatile var gain = 0f
            private set
        private var apply: ((Float) -> Unit)? = null

        /** [volume] gets the gain now and at each change, in place of the one attached before. */
        fun attach(volume: (Float) -> Unit) {
            synchronized(lock) { apply = volume; runCatching { volume(gain) } }
        }

        /** To call before the track goes: nothing touches it once this returns. */
        fun detach() { synchronized(lock) { apply = null } }

        /** The sound stops: the focus is given back, unless another run took over. Harmless twice. */
        fun close() {
            synchronized(lock) {
                end()
                if (current !== this) return
                current = null
                asked++
                ducked = false
                system.abandon()
                system.unwatch()
                publish()
            }
        }

        internal fun set(g: Float) { gain = g; apply?.let { runCatching { it(g) } } }

        internal fun end() { set(0f); apply = null }
    }

    companion object {
        /** The volume under a prompt, about 14 dB lower, as Android's own. */
        const val DUCKED = 0.2f
    }
}

/** The audio focus and the headphones, from Android. Without a context (tests), the sound just plays. */
private class AndroidSound(private val speech: Boolean) : SoundSystem {
    private var focus: AudioFocusRequest? = null
    private var receiver: BroadcastReceiver? = null

    private fun manager(): AudioManager? = Res.context?.getSystemService(AudioManager::class.java)

    override fun request(onChange: (Int) -> Unit): FocusAnswer {
        val am = manager() ?: return FocusAnswer.Granted
        val before = focus
        focus = null
        val answer = try {
            val r = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(if (speech) AudioAttributes.CONTENT_TYPE_SPEECH else AudioAttributes.CONTENT_TYPE_MUSIC).build(),
                )
                // During a call: the focus comes by itself once it ends.
                .setAcceptsDelayedFocusGain(true)
                .setOnAudioFocusChangeListener(AudioManager.OnAudioFocusChangeListener { onChange(it) }, Handler(Looper.getMainLooper()))
                .build()
            when (am.requestAudioFocus(r)) {
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> { focus = r; FocusAnswer.Granted }
                AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> { focus = r; FocusAnswer.Later }
                else -> FocusAnswer.Refused
            }
        } catch (e: Exception) {
            DebugLog.e("Sound", "Audio focus request failed", e)
            FocusAnswer.Granted
        }
        DebugLog.i("Sound", "Audio focus: $answer")
        // After the new one, so that no other app gets the focus in between.
        if (before != null) runCatching { am.abandonAudioFocusRequest(before) }
        return answer
    }

    override fun abandon() {
        val r = focus ?: return
        focus = null
        runCatching { manager()?.abandonAudioFocusRequest(r) }
    }

    override fun watchUnplug(onUnplug: () -> Unit) {
        unwatch()
        val c = Res.context ?: return
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) onUnplug()
            }
        }
        runCatching {
            ContextCompat.registerReceiver(c, r, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED)
            receiver = r
        }.onFailure { DebugLog.w("Sound", "Headphones not watched: ${it.message}") }
    }

    override fun unwatch() {
        val r = receiver ?: return
        receiver = null
        runCatching { Res.context?.unregisterReceiver(r) }
    }
}
