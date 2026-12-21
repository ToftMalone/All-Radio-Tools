package com.allnetworktools

import android.app.Application
import android.content.ComponentName
import android.content.pm.PackageManager
import android.nfc.NdefMessage
import com.allnetworktools.data.nfc.Ndef
import com.allnetworktools.data.nfc.NdefContent
import com.allnetworktools.data.nfc.NfcChips
import com.allnetworktools.data.nfc.PhoneTag
import com.allnetworktools.data.nfc.PhoneTagService
import com.allnetworktools.data.nfc.Type4Tag
import com.allnetworktools.data.nfc.WifiAuth
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The phone as an NFC tag, read by a simulated reader that follows the NFC Forum's type 4 tag procedure. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PhoneTagTest {
    private fun hex(s: String) = NfcChips.parseHex(s)
    private val selectApp = hex("00A4040007D276000085010100")
    private val selectCc = hex("00A4000C02E103")
    private val selectNdef = hex("00A4000C02E104")
    private fun read(at: Int, n: Int) = byteArrayOf(0, 0xB0.toByte(), (at shr 8).toByte(), at.toByte(), n.toByte())
    private fun sw(r: ByteArray) = ((r[r.size - 2].toInt() and 0xFF) shl 8) or (r[r.size - 1].toInt() and 0xFF)

    @After fun clear() = PhoneTag.clear()

    /** Reads as a phone does: capability container, length, then the message in pieces of the size the tag allows. */
    private fun readTag(send: (ByteArray) -> ByteArray): NdefMessage {
        fun ok(c: ByteArray) = send(c).let { assertEquals(0x9000, sw(it)); it.copyOf(it.size - 2) }
        ok(selectApp); ok(selectCc)
        val cc = ok(read(0, 15))
        assertEquals(15, cc.size)
        assertArrayEquals(hex("0406E104"), cc.copyOfRange(7, 11))
        assertEquals("written by no one", 0xFF, cc[14].toInt() and 0xFF)
        val le = ((cc[3].toInt() and 0xFF) shl 8) or (cc[4].toInt() and 0xFF)
        val max = ((cc[11].toInt() and 0xFF) shl 8) or (cc[12].toInt() and 0xFF)
        ok(selectNdef)
        val len = ok(read(0, 2)).let { ((it[0].toInt() and 0xFF) shl 8) or (it[1].toInt() and 0xFF) }
        assertEquals(max, len + 2)
        var out = ByteArray(0)
        while (out.size < len) out += ok(read(2 + out.size, minOf(le, len - out.size)))
        return NdefMessage(out)
    }

    @Test
    fun everyContentComesBackWhole() {
        listOf(
            NdefContent.Url("https://example.org/page"),
            NdefContent.Wifi("Maison", "motdepasse", WifiAuth.Wpa2),
            NdefContent.Contact("Léa Martin", "+33612345678", "lea@example.org", "Radio"),
            NdefContent.Text("é".repeat(2000), "fr"),
        ).forEach { c ->
            var reads = 0
            PhoneTag.show(Ndef.build(c)) { reads++ }
            assertEquals(c, Ndef.parse(readTag(PhoneTag::answer)).single())
            // The same contact reads it again (Android does): still one. A new contact counts.
            readTag(PhoneTag::answer)
            assertEquals(1, reads)
            PhoneTag.left()
            readTag(PhoneTag::answer)
            assertEquals(2, reads)
        }
    }

    @Test
    fun theLongestMessage() {
        val m = ByteArray(Type4Tag.MAX_MESSAGE) { it.toByte() }
        val t = Type4Tag(m)
        t.answer(selectApp); t.answer(selectNdef)
        val last = t.answer(read(0x7FFF - 1, 1))
        assertEquals(0x9000, sw(last)); assertEquals(m.last(), last[0])
        assertThrows(IllegalArgumentException::class.java) { Type4Tag(ByteArray(Type4Tag.MAX_MESSAGE + 1)) }
    }

    @Test
    fun refusesTheRest() {
        val t = Type4Tag(Ndef.build(NdefContent.Url("https://example.org")).toByteArray())
        assertEquals("file before the application", 0x6A82, sw(t.answer(selectNdef)))
        assertEquals("another application", 0x6A82, sw(t.answer(hex("00A4040007A0000000041010"))))
        assertEquals(0x9000, sw(t.answer(selectApp)))
        assertEquals("nothing selected to read", 0x6986, sw(t.answer(read(0, 2))))
        assertEquals(0x6A82, sw(t.answer(hex("00A4000C02E105"))))
        assertEquals(0x9000, sw(t.answer(selectNdef)))
        assertEquals("no writing", 0x6986, sw(t.answer(hex("00D60000020000"))))
        assertEquals("past the end", 0x6B00, sw(t.answer(read(0x1000, 16))))
        assertEquals(0x6D00, sw(t.answer(hex("00CA0000"))))
        assertEquals(0x6E00, sw(t.answer(hex("9060000000"))))
        // Whatever comes in, an answer goes out.
        val r = java.util.Random(4)
        repeat(20_000) { val c = ByteArray(r.nextInt(12)).also(r::nextBytes); if (c.isNotEmpty() && r.nextBoolean()) c[0] = 0; t.answer(c) }
    }

    @Test
    fun silentUnlessSharing() {
        assertEquals(0x6A82, sw(PhoneTag.answer(selectApp)))
        PhoneTag.show(Ndef.build(NdefContent.Url("https://example.org"))) {}
        assertEquals(0x9000, sw(PhoneTag.answer(selectApp)))
        PhoneTag.clear()
        assertEquals(0x6A82, sw(PhoneTag.answer(selectNdef)))
    }

    @Test
    fun onlyTheSystemReachesTheService() {
        val app = RuntimeEnvironment.getApplication()
        val s = app.packageManager.getServiceInfo(ComponentName(app, PhoneTagService::class.java), PackageManager.GET_META_DATA)
        assertEquals("android.permission.BIND_NFC_SERVICE", s.permission)
        assertEquals(R.xml.nfc_phone_tag, s.metaData.getInt("android.nfc.cardemulation.host_apdu_service"))
    }
}
