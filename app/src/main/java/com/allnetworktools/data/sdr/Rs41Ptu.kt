// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Kristijonas Adomaitis and OnAir contributors
// Ported to Kotlin from OnAir SDR (https://on-air.dev) and changed for All Radio Tools, 2026.

package com.allnetworktools.data.sdr

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow

/**
 * Temperature, humidity and pressure of a Vaisala RS41, with the formulas of rs1729/RS (rs41mod.c: get_T, get_P, Ph, and
 * get_RH2adv from the work of DF9DQ). The sonde sends raw counts and, 16 bytes a frame, the calibration of its own sensors:
 * 51 pieces, kept here as they come. The temperature needs four of them, the humidity and the pressure all of theirs, so
 * that every value shown is the exact one; the whole set takes 51 frames, one a second.
 */
class Rs41Calibration {
    internal val bytes = ByteArray(PIECES * 16)
    private val got = BooleanArray(PIECES)

    /** One piece as the status block carries it, 16 bytes of [b] from [at]. The first copy received stays. */
    fun put(piece: Int, b: ByteArray, at: Int) {
        if (piece !in 0 until PIECES || got[piece] || at + 16 > b.size) return
        System.arraycopy(b, at, bytes, 16 * piece, 16)
        got[piece] = true
    }

    private fun have(pieces: IntRange) = pieces.all { got[it] }

    /** "RS41-SG", "RS41-SGP", "RS41-SGPE" or "RS41-SGM" once its piece has come. */
    val type: String? get() {
        if (!got[0x21]) return null
        val end = if (got[0x22]) TYPE_AT + 10 else TYPE_AT + 8
        val s = StringBuilder()
        for (i in TYPE_AT until end) { val c = bytes[i].toInt().toChar(); if (c !in '!'..'~') break; s.append(c) }
        return s.toString().takeIf { it.startsWith("RS41-") }
    }

    class Weather(val tempC: Double?, val humidity: Double?, val pressureHpa: Double?)

    /**
     * The weather of one measurement block ([n] bytes of [b] from [at]: 0x7A, or 0x7F without the pressure); [altitudeM] stands in for the
     * pressure in the humidity of the sondes that do not measure it. Null while the temperature's calibration is missing.
     */
    fun weather(b: ByteArray, at: Int, n: Int, altitudeM: Double?): Weather? {
        if (n < 27 || !have(3..6)) return null
        fun u8(i: Int) = b[at + i].toInt() and 0xFF
        val m = LongArray(12) { if (3 * it + 3 <= n) (u8(3 * it) or (u8(3 * it + 1) shl 8) or (u8(3 * it + 2) shl 16)).toLong() else 0L }
        val withPressure = n >= 40 && type?.startsWith("RS41-SGP") == true && have(0x25..0x2A)
        val pressureSensorT = if (n >= 40) (u8(38) or (u8(39) shl 8)).toShort().toInt() else 0
        return compute(m, pressureSensorT, have(0x07..0x13) && have(0x2A..0x2E), withPressure, altitudeM)
    }

    private fun f(at: Int): Double {
        var v = 0
        for (k in 3 downTo 0) v = (v shl 8) or (bytes[at + k].toInt() and 0xFF)
        return Float.fromBits(v).toDouble()
    }

    /** The counts of the temperature, humidity, heated sensor and pressure, each followed by those of its two references. */
    internal fun compute(m: LongArray, pressureSensorT: Int, withHumidity: Boolean, withPressure: Boolean, altitudeM: Double?): Weather {
        val temp = temperature(CO1, CAL_T1, m[0], m[1], m[2])
        var p: Double? = null
        var shown: Double? = null
        if (withPressure) { p = pressure(m[9], m[10], m[11], pressureSensorT); shown = p?.takeIf { it > 0 && it < 1200 } }
        else if (altitudeM != null) p = standardPressure(altitudeM)
        var rh: Double? = null
        if (withHumidity && temp != null && m[4] > 0 && m[5] > m[4] && f(CAL_H) > 1) {
            val sensorT = temperature(CO2, CAL_T2, m[6], m[7], m[8])
            if (sensorT != null) rh = humidity(m[3], m[4], m[5], temp, sensorT, p?.takeIf { it > 0 }).takeIf { it.isFinite() }?.coerceIn(0.0, 100.0)
        }
        return Weather(temp, rh, shown)
    }

    /** A platinum resistance between two reference resistors. */
    private fun temperature(co: Int, ca: Int, v: Long, v1: Long, v2: Long): Double? {
        val rf1 = f(RF1); val rf2 = f(RF2)
        if (v <= 0 || v1 <= 0 || v2 <= v1 || !(rf2 > rf1)) return null
        val g = (v2 - v1) / (rf2 - rf1)
        val rb = (v1 * rf2 - v2 * rf1) / (v2 - v1)
        val r = (v / g - rb) * f(ca)
        val t = (f(co) + f(co + 4) * r + f(co + 8) * r * r + f(ca + 4)) * (1 + f(ca + 8))
        return t.takeIf { it.isFinite() && it > -150 && it < 100 }
    }

    /** Saturation vapour pressure of water in Pa (Hyland and Wexler). */
    private fun saturation(tc: Double): Double {
        val t = tc + 273.15
        return exp(-5800.2206 / t + 1.3914993 + 6.5459673 * ln(t) - 4.8640239e-2 * t + 4.1764768e-5 * t * t - 1.4452093e-8 * t * t * t)
    }

    /**
     * The capacitance of the humidity sensor through its calibration matrix, at its own temperature [sensorT] and corrected for
     * the air pressure [p] (hPa; null: an empirical correction below -40 °C), then brought to the air temperature [t].
     */
    private fun humidity(v: Long, v1: Long, v2: Long, t: Double, sensorT: Double, p: Double?): Double {
        val cap = f(CF1) + (f(CF2) - f(CF1)) * (v - v1) / (v2 - v1)
        var cp = (cap / f(CAL_H) - 1) * f(CAL_H + 4)
        val b = DoubleArray(6)
        b[0] = 1.0
        for (i in 1 until 6) b[i] = b[i - 1] * (sensorT - 20) / 180
        if (p != null) {
            val bar = p / 1000
            var cpj = 1.0
            var corr = 0.0
            for (j in 0 until 3) {
                val h = f(COR_HP + 4 * j)
                val bp = h * (bar / (1 + h * bar) - cpj / (1 + h))
                cpj *= cp
                var bt = 0.0
                for (i in 0 until 4) bt += f(COR_HT + 4 * (4 * j + i)) * b[i]
                corr += bp * bt
            }
            cp -= corr
        }
        var rh = 0.0
        var aj = 1.0
        for (j in 0 until 7) {
            for (i in 0 until 6) rh += aj * b[i] * f(MTX_H + 4 * (6 * j + i))
            aj *= cp
        }
        if (p == null && t < -40) rh += (t + 40) / 12
        return rh * saturation(sensorT) / saturation(t)
    }

    /** The pressure sensor's, in hPa; [tp] is that sensor's temperature in 0.01 °C. */
    private fun pressure(v: Long, v1: Long, v2: Long, tp: Int): Double? {
        if (v1 == v2 || v == v1) return null
        val c = DoubleArray(25)
        CAL_P_INDEX.forEachIndexed { i, k -> c[k] = f(CAL_P + 4 * i) }
        val a0 = c[24] * (v2 - v1) / (v - v1).toDouble()
        val a1 = tp * 0.01
        var p = 0.0
        var a0j = 1.0
        for (j in 0 until 6) {
            var a1k = 1.0
            for (i in 0 until 4) { p += a0j * a1k * c[4 * j + i]; a1k *= a1 }
            a0j *= a0
        }
        return p.takeIf { it.isFinite() }
    }

    private companion object {
        const val PIECES = 51
        const val RF1 = 61; const val RF2 = 65; const val CF1 = 69; const val CF2 = 73
        const val CO1 = 77; const val CAL_T1 = 89; const val CAL_H = 117; const val MTX_H = 125
        const val CO2 = 293; const val CAL_T2 = 305
        const val CAL_P = 606; const val COR_HP = 678; const val COR_HT = 698
        const val TYPE_AT = 0x218
        /** Where each of the 18 pressure coefficients goes: a0^j a1^k at 4 j + k, the scale of the ratio at 24. */
        val CAL_P_INDEX = intArrayOf(0, 4, 8, 12, 16, 20, 24, 1, 5, 9, 13, 2, 6, 10, 14, 3, 7, 11)

        /** Pressure (hPa) of the standard atmosphere at [h] metres. */
        fun standardPressure(h: Double): Double {
            val gmr = 9.80665 * 0.0289644 / 8.31446
            fun layer(pb: Double, tb: Double, lapse: Double, hb: Double) =
                if (lapse == 0.0) pb * exp(-gmr * (h - hb) / tb) else pb * (1 + lapse * (h - hb) / tb).pow(-gmr / lapse)
            return when {
                h > 32_000 -> layer(8.6802, 228.65, 0.0028, 32_000.0)
                h > 20_000 -> layer(54.7489, 216.65, 0.001, 20_000.0)
                h > 11_000 -> layer(226.321, 216.65, 0.0, 11_000.0)
                else -> layer(1013.25, 288.15, -0.0065, 0.0)
            }
        }
    }
}

/** Reads RS41 frames one after the other, keeping what each sonde says of its calibration, by serial number. */
class Rs41Reader {
    private val sondes = object : LinkedHashMap<String, Rs41Calibration>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Rs41Calibration>) = size > 8
    }

    fun parse(raw: ByteArray): SondeFrame? = Rs41.parse(raw) { sondes.getOrPut(it) { Rs41Calibration() } }
}
