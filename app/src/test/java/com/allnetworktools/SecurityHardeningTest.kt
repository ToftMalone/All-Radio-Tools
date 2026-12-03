package com.allnetworktools

import androidx.test.core.app.ApplicationProvider
import com.allnetworktools.data.Wardrive
import com.allnetworktools.util.DebugLog
import com.allnetworktools.util.Secrets
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import javax.crypto.KeyGenerator

/** The two hardenings of the security review: the WiGLE token sealed, the shared journal without identifying addresses. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = FakeApp::class)
class SecurityHardeningTest {
    private val keystore = Secrets.box

    // Robolectric has no Android Keystore: the same AES-GCM with a key in memory.
    @Before fun box() { val k = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey(); Secrets.box = Secrets.Gcm { k } }
    @After fun restore() { Secrets.box = keystore }

    @Test fun secretsSealAndOpen() {
        val sealed = Secrets.seal("AID1234567890abcdef")
        assertTrue(Secrets.isSealed(sealed))
        assertFalse(sealed.contains("AID1234567890abcdef"))
        assertEquals("AID1234567890abcdef", Secrets.open(sealed))
        // A fresh IV each time: the same token never gives the same stored text.
        assertNotEquals(sealed, Secrets.seal("AID1234567890abcdef"))
        // Older plain values are read as they are; a damaged sealed one gives nothing, not a crash.
        assertEquals("plain", Secrets.open("plain"))
        assertEquals("", Secrets.open(sealed.dropLast(4) + "AAAA"))
        assertEquals("", Secrets.open("ks1:%%%"))
        assertEquals("", Secrets.seal(""))
    }

    @Test fun wigleTokenIsStoredSealed() { runBlocking {
        val app = ApplicationProvider.getApplicationContext<FakeApp>()
        val repo = Wardrive.settings(app)
        repo.setAccount("AID1234", "f00dcafe0123456789", "toft")
        assertEquals("f00dcafe0123456789", repo.settings.first().apiToken)
        val stored = repo.storedTokenForTest()!!
        assertTrue(stored, Secrets.isSealed(stored))
        assertFalse("token never in clear", stored.contains("f00dcafe0123456789"))
        // A token left in clear by an older version is sealed at launch.
        repo.setAccount("AID1234", "", "toft")
        Secrets.box.let { b -> Secrets.box = object : Secrets.Box { override fun seal(plain: ByteArray) = throw IllegalStateException(); override fun open(sealed: ByteArray) = b.open(sealed) }
            repo.setAccount("AID1234", "legacytoken42", "toft"); Secrets.box = b }
        assertEquals("legacytoken42", repo.storedTokenForTest())
        repo.sealStoredToken()
        assertTrue(Secrets.isSealed(repo.storedTokenForTest()!!))
        assertEquals("legacytoken42", repo.settings.first().apiToken)
        repo.disconnect()
    } }

    @Test fun journalHidesIdentifyingAddresses() {
        assertEquals("BT 98:D3:32:xx:xx:xx found", DebugLog.redact("BT 98:D3:32:11:22:33 found"))
        assertEquals("ap aa-bb-cc:xx:xx:xx", DebugLog.redact("ap aa-bb-cc-dd-ee-ff"))
        assertEquals("public 90.12.x.x via 192.168.1.254", DebugLog.redact("public 90.12.34.56 via 192.168.1.254"))
        assertEquals("cgnat 100.72.1.2, lan 10.0.0.8, link 169.254.3.4", DebugLog.redact("cgnat 100.72.1.2, lan 10.0.0.8, link 169.254.3.4"))
        assertEquals("v6 2a01:xxxx:: ok", DebugLog.redact("v6 2a01:cb08:8a3:1200:1d2e:3f4a:5b6c:7d8e ok"))
        // What looks like an address but is not one stays: times, versions, counters, the app's own lines.
        val keep = listOf(
            "2026-11-29 01:36:52.747 I/DMR [sdr-listen] Listen · 2 s: voice syncs 5, B-F bursts read 25, voice frames 90 (84 clean)",
            "LC 11-29 01:36:34.934 27478 27478 I VRI[MainActivity]@851617d: ViewPostIme pointer 1",
            "Opened: SdrCaps(name=HackRF, minHz=1000000, maxHz=6000000000, maxRate=20000000), version 1.18.2",
            "robolectric 4.16.1 on 999.1.2.3",
        )
        keep.forEach { assertEquals(it, DebugLog.redact(it)) }
    }
}
