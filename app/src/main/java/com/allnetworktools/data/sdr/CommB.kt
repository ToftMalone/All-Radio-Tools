// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Kristijonas Adomaitis and OnAir contributors
// Ported to Kotlin from OnAir SDR (https://on-air.dev) and changed for All Radio Tools, 2026.

package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.tan

/** What a Comm-B reply's 56-bit MB field holds, once its register is known; null fields were not sent. */
data class CommB(
    /** 0x20, 0x40, 0x44, 0x50 or 0x60 (and 0x10, 0x17, 0x30, 0x45, found but not shown). */
    val bds: Int,
    /** 2,0: the aircraft identification. */
    val callsign: String? = null,
    // 4,0: selected vertical intention
    val selAltMcpFt: Int? = null,
    val selAltFmsFt: Int? = null,
    val baroHpa: Double? = null,
    // 5,0: track and turn
    val rollDeg: Double? = null,
    val trackDeg: Double? = null,
    val groundSpeedKt: Int? = null,
    val trackRateDps: Double? = null,
    val tasKt: Int? = null,
    // 6,0: heading and speed
    val headingDeg: Double? = null,
    val iasKt: Int? = null,
    val mach: Double? = null,
    val baroRateFpm: Int? = null,
    val inertialRateFpm: Int? = null,
    // 4,4: routine weather report
    val windKt: Int? = null,
    val windFromDeg: Double? = null,
    val satC: Double? = null,
)

/**
 * Comm-B register inference (DF20 / DF21 replies to the radars' interrogations), ported from OnAir
 * (rust/onair_adsb/src/commb.rs, GPL-3.0-or-later): which BDS register the MB field is, after the checks of the BDS inference
 * chapter of "The 1090 MHz Riddle" (reserved bits zero, status bits consistent with their values, values in a plausible
 * range); a field that passes for two formats is not decoded. Register layouts: ICAO Doc 9871 appendix A.
 */
object CommBDecode {
    private const val CHARS = "#ABCDEFGHIJKLMNOPQRSTUVWXYZ##### ###############0123456789######"

    /** Bits [first, first + n) of the 7 bytes, numbered from 1 as the register tables do, MSB first. */
    private fun g(mb: IntArray, first: Int, n: Int): Int {
        var v = 0
        for (i in 0 until n) {
            val b = first - 1 + i
            v = (v shl 1) or ((mb[b shr 3] shr (7 - (b and 7))) and 1)
        }
        return v
    }

    /** The same, as a two's complement number of [n] bits. */
    private fun gs(mb: IntArray, first: Int, n: Int): Int = g(mb, first, n).let { if (it >= 1 shl (n - 1)) it - (1 shl n) else it }

    /** A status bit followed by a value of [n] bits: when the status is 0 the value must be 0. */
    private fun statusOk(mb: IntArray, status: Int, first: Int, n: Int) = g(mb, status, 1) != 0 || g(mb, first, n) == 0

    /** ISA temperature and static pressure at a pressure altitude. */
    private fun isaTempC(altFt: Double) = if (altFt < 36089.0) 15.0 - 1.98120 * altFt / 1000.0 else -56.5
    private fun isaPressureHpa(altFt: Double): Double {
        val h = altFt * 0.3048
        return if (h < 11000.0) 1013.25 * (1.0 - 2.25577e-5 * h).pow(5.25588) else 226.32 * exp(-(h - 11000.0) / 6341.62)
    }

    /** A weather report's temperature and pressure against the reply's altitude: ISA ± 35 °C, the pressure within 10 hPa + 4 %. */
    private fun weatherFits(altFt: Int?, satC: Double, hasP: Boolean, hpa: Double): Boolean {
        if (altFt == null) return false
        if (abs(satC - isaTempC(altFt.toDouble())) > 35.0) return false
        if (hasP) {
            val p = isaPressureHpa(altFt.toDouble())
            if (abs(hpa - p) > 10.0 + 0.04 * p) return false
        }
        return true
    }

    /** The 13-bit altitude of a DF20 reply (25 ft steps with the Q bit; Gillham and metric altitudes give null). */
    fun altitude13(ac: Int): Int? {
        val a = ac and 0x1FFF
        if (a == 0 || a and 0x0040 != 0 || a and 0x0010 == 0) return null
        val n = ((a and 0x1F80) shr 2) or ((a and 0x0020) shr 1) or (a and 0x000F)
        return n * 25 - 1000
    }

    /**
     * The register of the 7 bytes [mb] (message bits 33 to 88) and its content, or null. [altFt]: the altitude of the reply
     * (DF20), without which the weather registers are not taken (their temperature and pressure must fit it).
     */
    fun infer(mb: IntArray, altFt: Int?): CommB? {
        if (mb.size < 7 || (0 until 7).all { mb[it] == 0 }) return null
        // 2,0: the first byte is the code, the rest are eight characters.
        var is20 = mb[0] == 0x20
        val cs = CharArray(8) { CHARS[g(mb, 9 + 6 * it, 6)] }
        if (is20 && (cs.any { it == '#' } || cs.all { it == ' ' })) is20 = false
        // 4,0: selected vertical intention.
        var is40 = statusOk(mb, 1, 2, 12) && statusOk(mb, 14, 15, 12) && statusOk(mb, 27, 28, 12) && g(mb, 40, 8) == 0 &&
            g(mb, 52, 2) == 0 && statusOk(mb, 48, 49, 3) && statusOk(mb, 54, 55, 2)
        if (is40 && g(mb, 1, 1) + g(mb, 14, 1) + g(mb, 27, 1) < 2) is40 = false
        if (is40 && g(mb, 27, 1) != 0 && (800.0 + 0.1 * g(mb, 28, 12)) !in 900.0..1100.0) is40 = false
        // 5,0: track and turn.
        var is50 = statusOk(mb, 1, 2, 10) && statusOk(mb, 12, 13, 11) && statusOk(mb, 24, 25, 10) && statusOk(mb, 35, 36, 10) && statusOk(mb, 46, 47, 10)
        if (is50) {
            if (g(mb, 1, 1) + g(mb, 12, 1) + g(mb, 24, 1) + g(mb, 35, 1) + g(mb, 46, 1) < 4) is50 = false
            if (is50 && g(mb, 1, 1) != 0 && abs(gs(mb, 2, 10) * 45.0 / 256.0) > 50.0) is50 = false
            if (is50 && g(mb, 24, 1) != 0 && g(mb, 25, 10) * 2 > 600) is50 = false
            if (is50 && g(mb, 46, 1) != 0 && g(mb, 47, 10) * 2 > 500) is50 = false
            // A coordinated turn: rate = g tan(roll) / true airspeed.
            if (is50 && g(mb, 1, 1) != 0 && g(mb, 35, 1) != 0 && g(mb, 46, 1) != 0 && g(mb, 47, 10) > 20) {
                val tas = g(mb, 47, 10) * 2.0 * 0.514444
                val expect = 9.80665 * tan(gs(mb, 2, 10) * 45.0 / 256.0 * PI / 180.0) / tas * 180.0 / PI
                if (abs(expect - gs(mb, 36, 10) * 8.0 / 256.0) > 1.0) is50 = false
            }
            // Ground speed and true airspeed differ by the wind: not by more than 200 kt.
            if (is50 && g(mb, 24, 1) != 0 && g(mb, 46, 1) != 0 && abs(g(mb, 25, 10) - g(mb, 47, 10)) * 2 > 200) is50 = false
        }
        // 6,0: heading and speed.
        var is60 = statusOk(mb, 1, 2, 11) && statusOk(mb, 13, 14, 10) && statusOk(mb, 24, 25, 10) && statusOk(mb, 35, 36, 10) && statusOk(mb, 46, 47, 10)
        if (is60) {
            if (g(mb, 1, 1) + g(mb, 13, 1) + g(mb, 24, 1) + g(mb, 35, 1) + g(mb, 46, 1) < 4) is60 = false
            if (is60 && g(mb, 13, 1) != 0 && g(mb, 14, 10) > 500) is60 = false
            if (is60 && g(mb, 24, 1) != 0 && g(mb, 25, 10) * 0.004 > 1.0) is60 = false
            if (is60 && g(mb, 35, 1) != 0 && abs(gs(mb, 36, 10)) * 32 > 6000) is60 = false
            if (is60 && g(mb, 46, 1) != 0 && abs(gs(mb, 47, 10)) * 32 > 6000) is60 = false
            // The indicated airspeed cannot exceed Mach × the speed of sound at sea level, with room for the instrument error.
            if (is60 && g(mb, 13, 1) != 0 && g(mb, 24, 1) != 0 && g(mb, 14, 10) > g(mb, 25, 10) * 0.004 * 661.5 + 25.0) is60 = false
        }
        // 1,0 data link capability, 1,7 GICB capability, 3,0 ACAS resolution advisory: found so that they are not taken for the others.
        var is10 = mb[0] == 0x10 && g(mb, 10, 5) == 0 && g(mb, 17, 7) <= 5
        var is17 = g(mb, 25, 32) == 0 && g(mb, 7, 1) != 0 && g(mb, 1, 24) != 0
        var is30 = mb[0] == 0x30
        if (is30) {
            val tti = g(mb, 29, 2)
            if (tti == 3 || (tti == 1 && g(mb, 55, 2) != 0) || (tti == 0 && g(mb, 31, 26) != 0)) is30 = false
            if (g(mb, 9, 14) == 0 && g(mb, 27, 1) == 0) is30 = false
            if (tti == 1 && g(mb, 31, 24) == 0) is30 = false
            if (g(mb, 9, 1) != 0 && (g(mb, 16, 7) != 0 || g(mb, 28, 1) != 0)) is30 = false
            if (g(mb, 9, 1) == 0 && g(mb, 10, 13) != 0 && g(mb, 28, 1) == 0) is30 = false
            if (g(mb, 23, 2) == 3 || g(mb, 25, 2) != 0) is30 = false
            if (tti == 2 && (g(mb, 51, 6) > 60 || g(mb, 51, 6) == 0 || g(mb, 44, 7) == 0 || altitude13(g(mb, 31, 13)) == null)) is30 = false
        }
        // 4,4: routine weather report (wind, static air temperature, pressure, turbulence, humidity).
        var is44 = g(mb, 1, 4) <= 4 && statusOk(mb, 5, 6, 18) && statusOk(mb, 35, 36, 11) && statusOk(mb, 47, 48, 2) && statusOk(mb, 50, 51, 6)
        var sat44 = 0.0
        if (is44) {
            sat44 = (g(mb, 25, 10) - if (g(mb, 24, 1) != 0) 1024 else 0) * 0.25
            if (g(mb, 5, 1) == 0 || g(mb, 6, 9) > 250 || sat44 < -80.0 || sat44 > 60.0) is44 = false
            if (is44 && g(mb, 35, 1) != 0 && (g(mb, 36, 11) > 1100 || g(mb, 36, 11) < 100)) is44 = false
            if (is44 && g(mb, 50, 1) != 0 && g(mb, 51, 6) * 100.0 / 64.0 > 100.0) is44 = false
            if (is44 && g(mb, 25, 10) == 0 && g(mb, 24, 1) == 0) is44 = false
            if (is44 && g(mb, 1, 4) == 0) is44 = false
            if (is44 && !weatherFits(altFt, sat44, g(mb, 35, 1) != 0, g(mb, 36, 11).toDouble())) is44 = false
        }
        // 4,5: hazard weather report.
        var is45 = g(mb, 52, 5) == 0 && statusOk(mb, 1, 2, 2) && statusOk(mb, 4, 5, 2) && statusOk(mb, 7, 8, 2) && statusOk(mb, 10, 11, 2) &&
            statusOk(mb, 13, 14, 2) && statusOk(mb, 16, 17, 10) && statusOk(mb, 27, 28, 11) && statusOk(mb, 39, 40, 12)
        if (is45) {
            val sat45 = (g(mb, 18, 9) - if (g(mb, 17, 1) != 0) 512 else 0) * 0.25
            val hazards = (0 until 5).sumOf { g(mb, 1 + 3 * it, 1) }
            if (g(mb, 16, 1) == 0 || hazards == 0 || sat45 < -80.0 || sat45 > 60.0) is45 = false
            if (is45 && g(mb, 27, 1) != 0 && (g(mb, 28, 11) > 1100 || g(mb, 28, 11) < 100)) is45 = false
            if (is45 && g(mb, 39, 1) != 0 && g(mb, 40, 12) * 16 > 5000) is45 = false
            if (is45 && g(mb, 39, 1) != 0 && altFt != null && g(mb, 40, 12) * 16 > altFt + 2000) is45 = false
            if (is45 && !weatherFits(altFt, sat45, g(mb, 27, 1) != 0, g(mb, 28, 11).toDouble())) is45 = false
        }
        // The registers asked for most (2,0 4,0 5,0 6,0) win when one of them fits alone; two that fit decode as neither.
        val tier1 = listOf(is20, is40, is50, is60).count { it }
        if (tier1 > 1) return null
        if (tier1 == 1) {
            if (is40 && is17 && g(mb, 27, 1) == 0) return null
            if ((is10 || is30) && !is20) return null
            is10 = false; is17 = false; is30 = false; is44 = false; is45 = false
        } else if (listOf(is10, is17, is30, is44, is45).count { it } != 1) return null
        return when {
            is10 -> CommB(0x10)
            is17 -> CommB(0x17)
            is30 -> CommB(0x30)
            is45 -> CommB(0x45)
            is44 -> CommB(
                0x44, windKt = g(mb, 6, 9), windFromDeg = g(mb, 15, 9) * 180.0 / 256.0, satC = sat44,
            )
            is20 -> CommB(0x20, callsign = String(cs).trimEnd())
            is40 -> CommB(
                0x40,
                selAltMcpFt = if (g(mb, 1, 1) != 0) g(mb, 2, 12) * 16 else null,
                selAltFmsFt = if (g(mb, 14, 1) != 0) g(mb, 15, 12) * 16 else null,
                baroHpa = if (g(mb, 27, 1) != 0) 800.0 + 0.1 * g(mb, 28, 12) else null,
            )
            is50 -> CommB(
                0x50,
                rollDeg = if (g(mb, 1, 1) != 0) gs(mb, 2, 10) * 45.0 / 256.0 else null,
                trackDeg = if (g(mb, 12, 1) != 0) (gs(mb, 13, 11) * 90.0 / 512.0).let { if (it < 0) it + 360 else it } else null,
                groundSpeedKt = if (g(mb, 24, 1) != 0) g(mb, 25, 10) * 2 else null,
                trackRateDps = if (g(mb, 35, 1) != 0) gs(mb, 36, 10) * 8.0 / 256.0 else null,
                tasKt = if (g(mb, 46, 1) != 0) g(mb, 47, 10) * 2 else null,
            )
            else -> CommB(
                0x60,
                headingDeg = if (g(mb, 1, 1) != 0) (gs(mb, 2, 11) * 90.0 / 512.0).let { if (it < 0) it + 360 else it } else null,
                iasKt = if (g(mb, 13, 1) != 0) g(mb, 14, 10) else null,
                mach = if (g(mb, 24, 1) != 0) g(mb, 25, 10) * 0.004 else null,
                baroRateFpm = if (g(mb, 35, 1) != 0) gs(mb, 36, 10) * 32 else null,
                inertialRateFpm = if (g(mb, 46, 1) != 0) gs(mb, 47, 10) * 32 else null,
            )
        }
    }
}
