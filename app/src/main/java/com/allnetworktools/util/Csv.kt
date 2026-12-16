package com.allnetworktools.util

import java.io.ByteArrayOutputStream
import java.io.OutputStream

/**
 * CSV files opened in a spreadsheet: a cell that starts with `=`, `+`, `-` or `@` is read as a formula, and much of what
 * the tools save is written by strangers (a node name, a pager message, an SSID). [Guard] puts an apostrophe in front of
 * such a cell, which the spreadsheet then shows as plain text. Numbers (`-12.5`) are left alone.
 *
 * A spreadsheet set to another list separator (`;` in French, a tab when pasted) cuts the line elsewhere: a cell also
 * starts after every `;` or tab, inside a quoted field too, since that reader does not see the same quotes.
 */
object Csv {
    private const val TRIGGERS = "=+-@\t\r"
    private const val CELL_TRIGGERS = "=+-@\r"
    private val Number = Regex("[+-]?[0-9]+([.,][0-9]+)*([eE][+-]?[0-9]+)?")
    private const val MAX_FIELD = 1 shl 16

    /** One field as written (quotes included), with an apostrophe before each cell in it that needs one. */
    internal fun guardField(f: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(f.size + 1)
        var start = 0
        while (start <= f.size) {
            var end = start
            while (end < f.size && f[end] != ';'.code.toByte() && f[end] != '\t'.code.toByte()) end++
            // The first cell keeps the old check (a leading tab included); the next ones start right after a ';' or tab.
            val at = if (start < f.size && f[start] == '"'.code.toByte()) start + 1 else start
            if (at < f.size && (at < end || start == 0) && f[at].toInt().toChar() in (if (start == 0) TRIGGERS else CELL_TRIGGERS)) {
                var stop = end
                while (stop > at && f[stop - 1] == '"'.code.toByte()) stop--
                // The first cell is also checked whole: a comma-only reader sees `-1;=1+1` as one cell, not a number.
                var whole = f.size
                while (whole > at && f[whole - 1] == '"'.code.toByte()) whole--
                if (!Number.matches(String(f, at, stop - at, Charsets.ISO_8859_1)) ||
                    (start == 0 && !Number.matches(String(f, at, whole - at, Charsets.ISO_8859_1)))
                ) {
                    out.write(f, start, at - start)
                    out.write('\''.code)
                    out.write(f, at, end - at)
                } else {
                    out.write(f, start, end - start)
                }
            } else {
                out.write(f, start, end - start)
            }
            if (end < f.size) out.write(f[end].toInt())
            start = end + 1
        }
        return out.toByteArray()
    }

    /** Wraps [out]: what is written through it comes out as CSV with the cells guarded. */
    class Guard(private val out: OutputStream) : OutputStream() {
        private val field = ByteArrayOutputStream()
        private var inQuotes = false
        private var atStart = true
        private var justClosed = false

        override fun write(b: Int) {
            val c = b.toByte()
            // As a spreadsheet reads it: a quote opens a quoted field only at its start ("" inside stands for one quote).
            val closed = justClosed
            justClosed = false
            when {
                c == '"'.code.toByte() && inQuotes -> { inQuotes = false; justClosed = true; field.write(b) }
                c == '"'.code.toByte() && (atStart || closed) -> { inQuotes = true; field.write(b) }
                !inQuotes && (c == ','.code.toByte() || c == '\n'.code.toByte() || c == '\r'.code.toByte()) -> { flushField(); out.write(b); atStart = true; return }
                else -> { field.write(b); if (field.size() > MAX_FIELD) flushField() }
            }
            atStart = false
        }

        override fun write(b: ByteArray, off: Int, len: Int) { for (i in off until off + len) write(b[i].toInt()) }

        private fun flushField() {
            if (field.size() > 0) out.write(guardField(field.toByteArray()))
            field.reset()
        }

        override fun flush() = out.flush()

        override fun close() {
            flushField()
            out.close()
        }
    }

    /** The same on a string, for the places that hold the whole text. */
    fun guard(text: String): String = String(ByteArrayOutputStream().also { Guard(it).use { g -> g.write(text.toByteArray(Charsets.UTF_8)) } }.toByteArray(), Charsets.UTF_8)
}
