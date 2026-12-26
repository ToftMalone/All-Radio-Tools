package com.allnetworktools

import android.app.Application
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import com.allnetworktools.data.sdr.FocusAnswer
import com.allnetworktools.data.sdr.RadioSound
import com.allnetworktools.data.sdr.SoundMute
import com.allnetworktools.data.sdr.SoundSystem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/** A tool's live sound beside the phone's other sounds: calls, players, prompts, headphones. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = FakeApp::class)
class RadioSoundTest {
    /** Android, as the test wants it. */
    private class Phone(var answer: FocusAnswer = FocusAnswer.Granted) : SoundSystem {
        val callbacks = ArrayList<(Int) -> Unit>()
        var focus = false
        var unplug: (() -> Unit)? = null
        override fun request(onChange: (Int) -> Unit): FocusAnswer { callbacks += onChange; focus = answer != FocusAnswer.Refused; return answer }
        override fun abandon() { focus = false }
        override fun watchUnplug(onUnplug: () -> Unit) { unplug = onUnplug }
        override fun unwatch() { unplug = null }
        fun say(change: Int) = callbacks.last()(change)
    }

    private val phone = Phone()
    private val sound = RadioSound(phone)
    /** The volume of the track. */
    private var heard = -1f
    private fun open(carryOn: Boolean = false) = sound.open(carryOn).also { v -> v.attach { heard = it } }

    @Test fun theFocusLastsAsLongAsTheSound() {
        assertNull(phone.unplug)
        val v = open()
        assertTrue(phone.focus)
        assertNotNull(phone.unplug)
        assertEquals(1f, heard, 0f)
        assertNull(sound.muted)
        v.close()
        assertFalse(phone.focus)
        assertNull(phone.unplug)
        // Twice does no harm.
        v.close()
        assertEquals(1, phone.callbacks.size)
    }

    @Test fun aCallMutesAndTheSoundComesBackByItself() {
        open()
        phone.say(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertEquals(0f, heard, 0f)
        assertEquals(SoundMute.Pause, sound.muted)
        assertTrue("the focus is waited for", phone.focus)
        phone.say(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(1f, heard, 0f)
        assertNull(sound.muted)
    }

    @Test fun aPromptLowersTheSound() {
        open()
        phone.say(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertEquals(RadioSound.DUCKED, heard, 0f)
        assertNull("lowered, not muted", sound.muted)
        // A call in the middle of it, then another prompt: silent until the end.
        phone.say(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertEquals(0f, heard, 0f)
        phone.say(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertEquals(0f, heard, 0f)
        phone.say(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(1f, heard, 0f)
    }

    @Test fun anotherPlayerMutesUntilTheUserAsks() {
        open()
        phone.say(AudioManager.AUDIOFOCUS_LOSS)
        assertEquals(0f, heard, 0f)
        assertEquals(SoundMute.OtherApp, sound.muted)
        assertFalse(phone.focus)
        phone.say(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals("a late gain", 0f, heard, 0f)
        sound.turnOn()
        assertEquals(2, phone.callbacks.size)
        assertTrue(phone.focus)
        assertEquals(1f, heard, 0f)
        assertNull(sound.muted)
        // What was still on its way for the first request changes nothing.
        phone.callbacks.first()(AudioManager.AUDIOFOCUS_LOSS)
        assertEquals(1f, heard, 0f)
        // Heard already: nothing is asked for.
        sound.turnOn()
        assertEquals(2, phone.callbacks.size)
    }

    @Test fun headphonesGoneMuteEvenDuringACall() {
        open()
        phone.unplug!!()
        assertEquals(SoundMute.Unplugged, sound.muted)
        assertEquals(0f, heard, 0f)
        sound.turnOn()
        assertEquals(1f, heard, 0f)
        phone.say(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        phone.unplug!!()
        phone.say(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals("the end of the call must not play out of the speaker", 0f, heard, 0f)
        assertEquals(SoundMute.Unplugged, sound.muted)
    }

    @Test fun startedDuringACall() {
        phone.answer = FocusAnswer.Later
        val v = open()
        assertEquals(0f, heard, 0f)
        assertEquals(SoundMute.Pause, sound.muted)
        phone.say(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(1f, heard, 0f)
        v.close()
        // Refused outright: said, and a tap tries again.
        phone.answer = FocusAnswer.Refused
        open()
        assertEquals(SoundMute.Refused, sound.muted)
        sound.turnOn()
        assertEquals(SoundMute.Refused, sound.muted)
        phone.answer = FocusAnswer.Granted
        sound.turnOn()
        assertNull(sound.muted)
        assertEquals(1f, heard, 0f)
    }

    @Test fun aRestartForASettingStaysMutedAndAStartByHandDoesNot() {
        open().let { phone.say(AudioManager.AUDIOFOCUS_LOSS); it.close() }
        assertNull("nothing plays: nothing to say", sound.muted)
        val again = open(carryOn = true)
        assertEquals(SoundMute.OtherApp, sound.muted)
        assertEquals(0f, heard, 0f)
        assertEquals(1, phone.callbacks.size)
        sound.turnOn()
        assertEquals(1f, heard, 0f)
        phone.say(AudioManager.AUDIOFOCUS_LOSS)
        again.close()
        open()
        assertNull(sound.muted)
        assertEquals(1f, heard, 0f)
    }

    /** The thread of the start before may end after the new one has begun. */
    @Test fun theOldRunClosingLateLeavesTheNewOneAlone() {
        var old = -1f
        val first = sound.open().also { v -> v.attach { old = it } }
        val second = open()
        assertEquals(0f, old, 0f)
        first.close()
        assertTrue(phone.focus)
        assertNotNull(phone.unplug)
        assertEquals(1f, heard, 0f)
        phone.say(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertEquals(0f, heard, 0f)
        second.close()
        assertFalse(phone.focus)
        assertNull(phone.unplug)
    }

    @Test fun silentWhileTalking() {
        open()
        sound.hold(true)
        assertEquals(0f, heard, 0f)
        assertNull("not a mute to tell about", sound.muted)
        assertTrue(phone.focus)
        // A call comes and goes meanwhile.
        phone.say(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        phone.say(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(0f, heard, 0f)
        sound.hold(false)
        assertEquals(1f, heard, 0f)
    }

    @Test fun aTrackLetGoIsNotTouched() {
        val v = open()
        v.detach()
        phone.say(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertEquals(1f, heard, 0f)
        // The next one gets the volume of now.
        v.attach { heard = it }
        assertEquals(0f, heard, 0f)
        assertEquals(0f, v.gain, 0f)
    }

    /** With Android's own audio manager, as a tool uses it. */
    @Test fun throughAndroid() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val am = shadowOf(app.getSystemService(AudioManager::class.java))
        am.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        val real = RadioSound(speech = true)
        val v = real.open()
        val first = am.lastAudioFocusRequest.audioFocusRequest
        assertEquals(AudioManager.AUDIOFOCUS_GAIN, first.focusGain)
        assertEquals(AudioAttributes.CONTENT_TYPE_SPEECH, first.audioAttributes.contentType)
        assertEquals(1f, v.gain, 0f)
        app.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        ShadowLooper.idleMainLooper()
        assertEquals(SoundMute.Unplugged, real.muted)
        assertSame(first, am.lastAbandonedAudioFocusRequest)
        am.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_DELAYED)
        real.turnOn()
        assertEquals(SoundMute.Pause, real.muted)
        val second = am.lastAudioFocusRequest.audioFocusRequest
        v.close()
        assertSame(second, am.lastAbandonedAudioFocusRequest)
        // No longer listening.
        app.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        ShadowLooper.idleMainLooper()
        assertNull(real.muted)
    }
}
