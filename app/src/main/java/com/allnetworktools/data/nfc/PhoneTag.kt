package com.allnetworktools.data.nfc

import android.nfc.NdefMessage
import android.nfc.cardemulation.HostApduService
import android.os.Bundle

/**
 * A read-only NFC Forum type 4 tag holding one NDEF message, as another phone reads it: SELECT the NDEF application,
 * SELECT and READ the capability container, then the NDEF file (two length bytes, the message). No Android service in
 * here: commands in, answers out.
 */
class Type4Tag(message: ByteArray) {
    init { require(message.size <= MAX_MESSAGE) { "message too long" } }

    private val ndefFile = byteArrayOf((message.size shr 8).toByte(), message.size.toByte()) + message
    private val ccFile = byteArrayOf(
        0x00, 0x0F, // length of this file
        0x20, // mapping version 2.0
        0x00, 0xF0.toByte(), // longest answer to a READ
        0x00, 0x34, // longest UPDATE (none is accepted)
        0x04, 0x06, (NDEF_ID shr 8).toByte(), NDEF_ID.toByte(),
        (ndefFile.size shr 8).toByte(), ndefFile.size.toByte(),
        0x00, 0xFF.toByte(), // read by anyone, written by no one
    )

    private var appSelected = false
    private var file: ByteArray? = null
    private var counted = false

    /** The reader left, or chose another application. */
    fun reset() { appSelected = false; file = null; counted = false }

    /** The answer to [c]; [onRead] once per contact, when the reader has been given the end of the message. */
    fun answer(c: ByteArray, onRead: () -> Unit = {}): ByteArray {
        if (c.size < 4) return WRONG_LENGTH
        if (c[0].toInt() != 0) return BAD_CLASS
        val p1 = c[2].toInt() and 0xFF
        val p2 = c[3].toInt() and 0xFF
        return when (c[1].toInt() and 0xFF) {
            0xA4 -> select(p1, c)
            0xB0 -> read(p1, p2, c, onRead)
            0xD6 -> NOT_ALLOWED
            else -> BAD_INSTRUCTION
        }
    }

    private fun select(p1: Int, c: ByteArray): ByteArray {
        val n = if (c.size > 4) c[4].toInt() and 0xFF else 0
        if (n == 0 || c.size < 5 + n) return WRONG_LENGTH
        val data = c.copyOfRange(5, 5 + n)
        if (p1 == 0x04) {
            file = null
            appSelected = data.contentEquals(AID)
            return if (appSelected) OK else NOT_FOUND
        }
        if (p1 != 0x00 || !appSelected || n != 2) return NOT_FOUND
        val found = when (((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)) {
            CC_ID -> ccFile
            NDEF_ID -> ndefFile
            else -> return NOT_FOUND
        }
        file = found
        return OK
    }

    private fun read(p1: Int, p2: Int, c: ByteArray, onRead: () -> Unit): ByteArray {
        val f = file ?: return NOT_ALLOWED
        if (p1 and 0x80 != 0) return WRONG_PARAMETERS
        val want = when {
            c.size == 5 -> (c[4].toInt() and 0xFF).let { if (it == 0) 256 else it }
            c.size == 7 && c[4].toInt() == 0 -> (((c[5].toInt() and 0xFF) shl 8) or (c[6].toInt() and 0xFF)).let { if (it == 0) 256 else it }
            else -> return WRONG_LENGTH
        }.coerceAtMost(256)
        val from = (p1 shl 8) or p2
        if (from >= f.size) return WRONG_OFFSET
        val to = minOf(f.size, from + want)
        if (f === ndefFile && to == f.size && !counted) { counted = true; onRead() }
        return f.copyOfRange(from, to) + OK
    }

    companion object {
        /** The NFC Forum's NDEF tag application, as declared in res/xml/nfc_phone_tag.xml. */
        val AID = NfcChips.parseHex("D2760000850101")
        private const val CC_ID = 0xE103
        private const val NDEF_ID = 0xE104
        /** The whole file must be reachable by a plain READ (15-bit offset), its two length bytes included. */
        const val MAX_MESSAGE = 0x7FFF - 2

        private fun sw(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())
        private val OK = sw(0x9000)
        val NOT_FOUND = sw(0x6A82)
        private val WRONG_LENGTH = sw(0x6700)
        private val NOT_ALLOWED = sw(0x6986)
        private val WRONG_PARAMETERS = sw(0x6A86)
        private val WRONG_OFFSET = sw(0x6B00)
        private val BAD_INSTRUCTION = sw(0x6D00)
        private val BAD_CLASS = sw(0x6E00)
    }
}

/**
 * What the phone answers readers with right now. Empty unless the "Phone as a tag" page is sharing in front of the
 * user: Android may start [PhoneTagService] at any time, and it then has nothing to say.
 */
object PhoneTag {
    @Volatile private var tag: Type4Tag? = null
    @Volatile private var onRead: () -> Unit = {}

    fun show(message: NdefMessage, onRead: () -> Unit) {
        this.onRead = onRead
        tag = Type4Tag(message.toByteArray())
    }

    fun clear() { tag = null; onRead = {} }

    fun answer(command: ByteArray): ByteArray = tag?.answer(command, onRead) ?: Type4Tag.NOT_FOUND
    fun left() { tag?.reset() }
}

/** Android's card emulation: hands the commands of the reader touching the phone to [PhoneTag]. */
class PhoneTagService : HostApduService() {
    override fun processCommandApdu(commandApdu: ByteArray?, extras: Bundle?): ByteArray = PhoneTag.answer(commandApdu ?: ByteArray(0))
    override fun onDeactivated(reason: Int) = PhoneTag.left()
}
