package com.allnetworktools

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.location.Location
import android.os.Looper
import androidx.compose.runtime.snapshots.Snapshot
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.allnetworktools.data.sdr.ManagedRadio
import com.allnetworktools.data.sdr.SdrCaps
import com.allnetworktools.data.sdr.SdrDevice
import com.allnetworktools.data.sdr.SdrKind
import com.allnetworktools.data.sdr.SdrLostNotice
import com.allnetworktools.data.sdr.SdrRadio
import com.allnetworktools.data.sdr.SdrRepository
import com.allnetworktools.data.sdr.SdrSession
import com.allnetworktools.data.sdr.SdrSettings
import com.allnetworktools.data.sdr.TxSettings
import com.allnetworktools.ui.tools.ToolsHub
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/** A radio that works, seen from the outside: what it is doing, and its USB link to cut. */
class SessionRadio : SdrRadio {
    override val caps = SdrCaps("fake", 0, 7_000_000_000L, 20_000_000)
    @Volatile var receiving = false
    @Volatile var sending = false
    @Volatile var closed = false
    @Volatile var closedOn: Thread? = null
    @Volatile private var samples: ((ByteArray, Int) -> Unit)? = null
    @Volatile private var error: ((String) -> Unit)? = null
    override fun setSampleRate(hz: Int, filterHz: Int) = true
    override fun setFrequency(hz: Long) = true
    override fun setLnaGain(db: Int) = true
    override fun setVgaGain(db: Int) = true
    override fun setAmp(on: Boolean) = true
    override fun setAntennaPower(on: Boolean) = true
    override fun startRx(onSamples: (ByteArray, Int) -> Unit, onError: (String) -> Unit) { samples = onSamples; error = onError; receiving = true }
    override val canTransmit = true
    override fun setTxGain(db: Int) = true
    override fun startTx(fill: (ByteArray) -> Unit, onError: (String) -> Unit): Boolean { sending = true; return true }
    override fun stopStreaming() { receiving = false; sending = false }
    override fun close() { receiving = false; sending = false; closedOn = Thread.currentThread(); closed = true }

    fun hear() = samples!!(ByteArray(4_096), 4_096)
    fun cut() = error!!("USB link lost")
}

/** The app with a radio that always opens (or never, with [radio] null). */
class SessionApp : AntApplication() {
    @Volatile var radio: SessionRadio? = SessionRadio()
    @Volatile var openMs = 0L
    override val sdr: SdrRepository by lazy {
        object : SdrRepository(this@SessionApp) {
            override fun hasPermission(d: SdrDevice) = true
            override fun open(d: SdrDevice): SdrRadio? {
                Thread.sleep(openMs)
                return radio?.let { r -> ManagedRadio(r, SdrKind.HackRf).also { SdrSettings.active = it } }
            }
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = SessionApp::class)
class SdrSessionTest {
    private val app get() = ApplicationProvider.getApplicationContext<SessionApp>()
    private val device = SdrDevice("fake", null)
    private val realInFront = SdrSession.inFront
    private lateinit var screen: CoroutineScope

    @Before fun setUp() {
        reset()
        SdrSettings.kind = SdrKind.HackRf
        SdrSession.inFront = { false }
        shadowOf(ApplicationProvider.getApplicationContext<Application>()).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        screen = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    }

    @After fun reset() {
        SdrSession.stopAll = null
        SdrSession.end(ApplicationProvider.getApplicationContext())
        SdrSession.inFront = realInFront
        SdrSettings.active = null
        SdrSettings.kind = null
        TxSettings.setForTest("", false)
    }

    private fun until(cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + 4_000
        while (!cond() && System.currentTimeMillis() < end) {
            Snapshot.sendApplyNotifications()
            // The main thread's clock only moves when told to, and a transmission waits on it.
            ShadowLooper.idleMainLooper(20, TimeUnit.MILLISECONDS)
            Thread.sleep(10)
        }
        return cond()
    }

    private fun receiving(hub: ToolsHub): SessionRadio {
        hub.dsc.start(device)
        assertTrue(until { hub.dsc.running && SdrSession.toolName != null })
        return app.radio!!.also { it.hear() }
    }

    private fun notice(): Notification? = shadowOf(app.getSystemService(NotificationManager::class.java)).getNotification(SdrLostNotice.NOTIFICATION_ID)

    // ---- the app swiped away

    @Test fun aSwipedAppStopsTheToolAndClosesTheRadio() {
        val hub = ToolsHub(app, screen)
        val radio = receiving(hub)
        // What the system does: the ViewModel's scope goes, then onCleared.
        screen.cancel()
        hub.release()
        assertFalse(hub.dsc.running)
        assertTrue(until { radio.closed })
        assertNotEquals("closing waits for the USB thread", Looper.getMainLooper().thread, radio.closedOn)
        assertNull(SdrSession.toolName)
        assertNull(SdrSession.stopAll)
        assertNull("nothing was lost", notice())
    }

    @Test fun aToolStillStartingWhenTheAppGoesNeverReceives() {
        app.openMs = 300
        val hub = ToolsHub(app, screen)
        hub.dsc.start(device)
        screen.cancel()
        hub.release()
        val radio = app.radio!!
        assertTrue(until { radio.closed && !hub.dsc.starting })
        assertFalse(hub.dsc.running)
        assertFalse(radio.receiving)
    }

    @Test fun stopInTheNotificationWorksWithTheScreenGone() {
        val hub = ToolsHub(app, screen)
        val radio = receiving(hub)
        screen.cancel()
        SdrSession.stop()
        assertTrue(until { radio.closed })
        assertFalse(hub.dsc.running)
    }

    @Test fun stopWithNoScreenAtAllClosesTheRadioLeftOpen() {
        val radio = app.radio!!
        SdrSettings.active = ManagedRadio(radio, SdrKind.HackRf)
        SdrSession.stop()
        assertTrue(until { radio.closed })
    }

    @Test fun aRepeatedBeaconAndItsTransmissionStopWithTheApp() {
        TxSettings.setForTest("F4ABC", true)
        val hub = ToolsHub(app, screen)
        hub.aprs.fix = Location("gps").apply { latitude = 48.0; longitude = 2.0 }
        hub.aprs.setAuto(1, device)
        val radio = app.radio!!
        assertTrue(until { radio.sending })
        screen.cancel()
        hub.release()
        assertTrue(until { radio.closed && !hub.aprs.tx.transmitting })
        assertEquals(0, hub.aprs.autoMinutes)
        assertFalse(radio.sending)
    }

    @Test fun theToolsOfAnAppOpenedAgainAreLeftAlone() {
        val old = ToolsHub(app, screen)
        val new = ToolsHub(app, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))
        val mine = SdrSession.stopAll
        receiving(new)
        old.release()
        assertTrue(mine === SdrSession.stopAll)
        assertTrue(new.dsc.running)
        assertNotNull(SdrSession.toolName)
        new.release()
    }

    @Test @Config(sdk = [35], application = FakeApp::class)
    fun theViewModelReleasesTheToolsWhenItIsCleared() {
        val fake = ApplicationProvider.getApplicationContext<FakeApp>()
        val store = ViewModelStore()
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = MainViewModel(fake) as T
        }
        ViewModelProvider(store, factory)[MainViewModel::class.java]
        assertNotNull(SdrSession.stopAll)
        store.clear()
        assertNull(SdrSession.stopAll)
    }

    // ---- the USB link lost

    @Test fun aLostLinkLeavesANotificationNamingTheTool() {
        val hub = ToolsHub(app, screen)
        val radio = receiving(hub)
        val tool = SdrSession.toolName!!
        radio.cut()
        assertTrue(until { SdrSession.toolName == null })
        val n = notice()!!
        assertEquals("$tool · USB link lost", n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertNotNull(n.contentIntent)
        assertEquals("dismissible", 0, n.flags and Notification.FLAG_ONGOING_EVENT)
        // Receiving again: the old news goes.
        app.radio = SessionRadio()
        receiving(hub)
        assertNull(notice())
        hub.release()
    }

    @Test fun aRadioGoneFromTheBusCountsEvenWhenTheToolIsStoppedFirst() {
        val hub = ToolsHub(app, screen)
        receiving(hub)
        // Unplugged: the app stops the tool before the driver has said anything.
        SdrSettings.kind = null
        hub.dsc.stop()
        assertTrue(until { SdrSession.toolName == null })
        assertNotNull(notice())
        hub.release()
    }

    @Test fun aStopAskedForLeavesNoNotification() {
        val hub = ToolsHub(app, screen)
        receiving(hub)
        hub.dsc.stop()
        assertTrue(until { SdrSession.toolName == null })
        assertNull(notice())
        hub.release()
    }

    @Test fun nothingIsNotifiedWithTheAppInFront() {
        SdrSession.inFront = { true }
        val hub = ToolsHub(app, screen)
        val radio = receiving(hub)
        radio.cut()
        assertTrue(until { SdrSession.toolName == null })
        assertNull(notice())
        assertEquals("USB link lost", hub.dsc.error)
        hub.release()
    }

    @Test fun aRadioThatNeverReceivedIsNotAReceptionThatStopped() {
        SdrSession.update(app, "Dsc")
        SdrSession.linkLost("USB link lost")
        SdrSettings.kind = null
        SdrSession.update(app, null)
        assertNull(notice())
    }

    @Test fun theOldErrorGoesWhenARadioIsPluggedInAgain() {
        val hub = ToolsHub(app, screen)
        val radio = receiving(hub)
        radio.cut()
        assertTrue(until { hub.dsc.error != null })
        SdrSettings.kind = null
        repeat(5) { Snapshot.sendApplyNotifications(); ShadowLooper.idleMainLooper() }
        assertNotNull("still unplugged: the error stays", hub.dsc.error)
        SdrSettings.kind = SdrKind.HackRf
        assertTrue(until { hub.dsc.error == null })
        assertFalse("no automatic restart", hub.dsc.running || hub.dsc.starting)
        hub.release()
    }
}
