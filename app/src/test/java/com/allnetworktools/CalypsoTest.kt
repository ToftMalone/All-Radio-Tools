package com.allnetworktools

import com.allnetworktools.data.nfc.Apdu
import com.allnetworktools.data.nfc.Calypso
import com.allnetworktools.data.nfc.TransportEventKind
import com.allnetworktools.data.nfc.TransportMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit

/** Big-endian bit packing, as EN 1545 lays fields out; records padded to 29 bytes like on the card. */
private class Bits {
    private val bits = ArrayList<Boolean>()
    fun put(v: Long, n: Int) = apply { for (k in n - 1 downTo 0) bits += (v shr k) and 1L == 1L }
    fun put(v: Int, n: Int) = put(v.toLong(), n)
    /** A presence bitmap of [n] fields: bit k (counted from the low end) for field k. */
    fun map(n: Int, vararg present: Int) = put(present.fold(0L) { m, k -> m or (1L shl k) }, n)
    fun text(s: String, n: Int) = apply {
        var used = 0
        s.forEach { c -> put(c - 'A' + 1, 5); used += 5 }
        put(0, n - used)
    }
    fun days(d: LocalDate) = put(ChronoUnit.DAYS.between(LocalDate.of(1997, 1, 1), d).toInt(), 14)
    fun bytes(size: Int = 29): ByteArray = ByteArray(size).also { out -> bits.forEachIndexed { i, b -> if (b) out[i shr 3] = (out[i shr 3].toInt() or (0x80 shr (i and 7))).toByte() } }
}

class CalypsoTest {
    private val today = LocalDate.of(2026, 11, 28)

    /** A Navigo card: personalised, valid until 2030, a monthly pass and a ten-trip book. */
    private fun env() = Bits()
        .put(1, 6).map(7, 0, 2).put(Calypso.NAVIGO, 24).days(LocalDate.of(2030, 6, 30))
        // Holder: the name, and the data bitmap with card type 0 (Navigo).
        .map(8, 0, 7).map(2, 0).text("DUPONT", 85).map(12, 0).put(0, 4)
        .bytes()

    private fun list() = Bits()
        .put(2, 4)
        .map(3, 0, 1, 2).put(Calypso.NAVIGO, 24).put(0xFF0, 16).put(1, 5)
        .map(3, 1, 2).put(0x200, 16).put(2, 5)
        .bytes()

    private fun monthly() = Bits()
        .map(20, 0, 2, 10, 13, 16)
        .put(Calypso.NAVIGO, 24).put(0, 16).put(8640, 16)
        .map(9, 0, 2, 6).days(LocalDate.of(2026, 11, 1)).days(LocalDate.of(2026, 11, 30)).put(0b11111, 8)
        .put(1, 8)
        .bytes()

    private fun book() = Bits()
        .map(7, 1, 4, 6).put(0x200, 16).map(2, 1).days(LocalDate.of(2027, 12, 31))
        .map(10, 7).put(10, 8).put(1, 5)
        .bytes()

    private fun event(at: LocalDateTime, code: Int, location: Int, route: Int, contract: Int) = Bits()
        .days(at.toLocalDate()).put(at.hour * 60 + at.minute, 11)
        .map(28, 2, 8, 11, 25).put(code, 8).put(location, 16).put(route, 16).put(contract, 5)
        .bytes()

    private val metro = event(LocalDateTime.of(2026, 11, 27, 8, 41), 0x31, (6 shl 9) or (3 shl 4), 14, 1)
    private val bus = event(LocalDateTime.of(2026, 11, 27, 18, 5), 0x16, 4321, 91, 2)

    private fun counters() = Bits().put(0, 24).put(7, 24).bytes()

    private fun icc() = ByteArray(29).also { b -> 123456789L.let { n -> for (k in 0 until 4) b[16 + k] = (n shr (24 - 8 * k)).toByte() } }

    @Test fun decodesANavigoCard() {
        val c = Calypso.decode(env(), icc(), list(), listOf(monthly(), book(), null, null), listOf(bus, metro), emptyList(), counters(), emptyList())
        assertTrue(c.intercode)
        assertEquals("Navigo", c.networkName); assertEquals("Île-de-France", c.region)
        assertEquals("123456789", c.serial)
        assertEquals(LocalDate.of(2030, 6, 30), c.validUntil)
        assertTrue(c.personalised); assertEquals(0, c.cardType)

        assertEquals(2, c.contracts.size)
        val m = c.contracts[0]
        assertEquals("Navigo Mois", m.name)
        assertEquals(LocalDate.of(2026, 11, 1), m.start); assertEquals(LocalDate.of(2026, 11, 30), m.end)
        assertEquals(8640, m.price); assertEquals("1–5", m.zones); assertEquals(1, m.status)
        assertEquals(true, m.validOn(today)); assertEquals(false, m.validOn(LocalDate.of(2026, 12, 1)))

        val b = c.contracts[1]
        assertEquals(2, b.slot); assertEquals(0x200, b.tariff); assertNull(b.name)
        assertEquals(7, b.journeysLeft); assertEquals(10, b.journeysTotal)
        assertEquals(LocalDate.of(2027, 12, 31), b.end)

        // Newest first.
        assertEquals(2, c.events.size)
        val e = c.events[1]
        assertEquals(LocalDateTime.of(2026, 11, 27, 8, 41), e.at)
        assertEquals(TransportMode.Metro, e.mode); assertEquals(TransportEventKind.Entry, e.kind)
        assertEquals("6/3", e.location); assertEquals(14, e.line); assertEquals(1, e.contract)
        val f = c.events[0]
        assertEquals(TransportMode.Bus, f.mode); assertEquals(TransportEventKind.TransferEntry, f.kind)
        assertEquals("4321", f.location); assertEquals(91, f.line)
    }

    @Test fun withoutTheListContractsAreStillRead() {
        val c = Calypso.decode(env(), null, null, listOf(monthly(), ByteArray(29), null, null), emptyList(), emptyList(), null, emptyList())
        assertEquals(listOf("Navigo Mois"), c.contracts.map { it.name })
        assertNull(c.serial)
    }

    @Test fun ownCountersWhenThereIsNoSharedOne() {
        val own = listOf(null, Bits().put(3, 24).bytes(3))
        val c = Calypso.decode(env(), null, list(), listOf(monthly(), book(), null, null), emptyList(), emptyList(), null, own)
        assertEquals(3, c.contracts[1].journeysLeft)
    }

    @Test fun anonymousAndForeignCards() {
        val anon = Bits().put(1, 6).map(7, 0).put(0x250908, 24).map(8).bytes()
        val k = Calypso.decode(anon, null, null, emptyList(), emptyList(), emptyList(), null, emptyList())
        assertEquals("KorriGo", k.networkName); assertFalse(k.personalised); assertNull(k.validUntil)
        // A Belgian MOBIB card is Calypso but not Intercode: nothing more is decoded.
        val mobib = Bits().put(1, 6).map(7, 0).put(0x056001, 24).bytes()
        val b = Calypso.decode(mobib, null, null, listOf(monthly()), listOf(metro), emptyList(), null, emptyList())
        assertFalse(b.intercode); assertTrue(b.contracts.isEmpty()); assertTrue(b.events.isEmpty()); assertEquals("056001", b.networkHex)
    }

    @Test fun truncatedRecordsDoNotCrash() {
        for (n in 0..29) {
            val e = env().copyOf(maxOf(n, 5))
            Calypso.decode(e, icc().copyOf(n), list().copyOf(n), listOf(monthly().copyOf(n)), listOf(metro.copyOf(n)), emptyList(), counters().copyOf(n), emptyList())
        }
    }

    /** A card answering only the old Calypso class 0x94 to Read Record, as first-generation Navigo cards do. */
    @Test fun readsThroughTheApdus() {
        val records = mapOf(
            Calypso.SFI_ENVIRONMENT to listOf(env()), Calypso.SFI_ICC to listOf(icc()), Calypso.SFI_CONTRACT_LIST to listOf(list()),
            Calypso.SFI_CONTRACTS to listOf(monthly(), book()), Calypso.SFI_EVENTS to listOf(metro), Calypso.SFI_COUNTERS to listOf(counters()),
        )
        val sent = ArrayList<ByteArray>()
        val io = Apdu { cmd ->
            sent += cmd
            val ins = cmd[1].toInt() and 0xFF
            when {
                ins == 0xA4 -> if (String(cmd.copyOfRange(5, 5 + cmd[4])) == "1TIC.ICA") byteArrayOf(0x6F, 0x00, 0x90.toByte(), 0x00) else byteArrayOf(0x6A, 0x82.toByte())
                ins == 0xB2 && cmd[0] == 0x00.toByte() -> byteArrayOf(0x6E, 0x00)
                ins == 0xB2 -> {
                    val sfi = (cmd[3].toInt() and 0xFF) shr 3
                    records[sfi]?.getOrNull(cmd[2] - 1)?.plus(byteArrayOf(0x90.toByte(), 0x00)) ?: byteArrayOf(0x6A, 0x83.toByte())
                }
                else -> byteArrayOf(0x6D, 0x00)
            }
        }
        val c = Calypso.read(io)!!
        assertEquals("Navigo", c.networkName)
        assertEquals(listOf("Navigo Mois", null), c.contracts.map { it.name })
        assertEquals(7, c.contracts[1].journeysLeft)
        assertEquals(1, c.events.size)
        // After the first refusal, the card is spoken to in its class straight away.
        assertEquals(1, sent.count { it[1] == 0xB2.toByte() && it[0] == 0x00.toByte() })
    }

    @Test fun notACalypsoCard() {
        assertNull(Calypso.read { byteArrayOf(0x6A, 0x82.toByte()) })
    }
}
