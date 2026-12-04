package com.allnetworktools.data


/** The receiver clock of one measurement epoch (android.location.GnssClock, copied so the logic is testable). */
data class RawClock(
    val timeNanos: Long,
    val fullBiasNanos: Long?,
    val biasNanos: Double = 0.0,
    val biasUncertaintyNanos: Double? = null,
    val driftNanosPerSecond: Double? = null,
    val driftUncertaintyNanosPerSecond: Double? = null,
    val leapSecond: Int? = null,
    val hardwareDiscontinuityCount: Int = 0,
    /** SystemClock.elapsedRealtimeNanos() at [timeNanos], when the chip gives it. */
    val elapsedRealtimeNanos: Long? = null,
)

/** One satellite signal of an epoch (android.location.GnssMeasurement). */
data class RawMeasurement(
    val constellation: Constellation,
    val svid: Int,
    val carrierHz: Double?,
    val cn0: Double,
    val state: Int,
    val receivedSvTimeNanos: Long,
    val receivedSvTimeUncertaintyNanos: Long = 0,
    val timeOffsetNanos: Double = 0.0,
    val pseudorangeRateMps: Double = 0.0,
    val adrState: Int = 0,
    val adrMeters: Double = 0.0,
    /** 0 unknown, 1 multipath detected, 2 none. */
    val multipath: Int = 0,
    val codeType: String? = null,
    val agcDb: Double? = null,
)

/** Automatic gain control of one band: it drops when a jammer raises the noise the receiver hears. */
data class RawAgc(val constellation: Constellation, val carrierHz: Double, val levelDb: Double)

data class RawEpoch(val clock: RawClock, val measurements: List<RawMeasurement>, val agc: List<RawAgc>, val receivedAtMs: Long, val receivedAtElapsedNanos: Long)

/** What the phone's GNSS chip says it can do (LocationManager.getGnssCapabilities). */
data class GnssCaps(
    val measurements: Boolean,
    val navigationMessages: Boolean,
    val antennaInfo: Boolean,
    val measurementCorrections: Boolean?,
    val lowPowerMode: Boolean?,
    val satelliteBlocklist: Boolean?,
    val satellitePvt: Boolean?,
    val correlationVectors: Boolean?,
    val multibandTracking: Boolean?,
)

/** Time read from the raw GNSS clock: GPS week and seconds, UTC, leap seconds. */
object GnssRaw {
    const val C = 299_792_458.0
    const val WEEK_NS = 604_800L * 1_000_000_000L
    const val DAY_NS = 86_400L * 1_000_000_000L
    /** 1980-01-06T00:00:00Z, the GPS epoch, in Unix milliseconds. */
    const val GPS_EPOCH_MS = 315_964_800_000L
    const val DEFAULT_LEAP_SECONDS = 18

    // GnssMeasurement state bits.
    const val STATE_CODE_LOCK = 1
    const val STATE_TOW_DECODED = 8
    const val STATE_GLO_TOD_DECODED = 128
    const val STATE_GAL_E1C_2ND_CODE_LOCK = 2048
    const val STATE_TOW_KNOWN = 16384
    const val STATE_GLO_TOD_KNOWN = 32768

    /** GPS time of the epoch in nanoseconds since the GPS epoch, or null without a full bias. */
    fun gpsNanos(clock: RawClock): Long? {
        val full = clock.fullBiasNanos ?: return null
        return clock.timeNanos - full - clock.biasNanos.toLong()
    }

    fun leap(clock: RawClock) = clock.leapSecond ?: DEFAULT_LEAP_SECONDS

    /** UTC of the epoch in Unix milliseconds (fractional), from the GNSS clock alone. */
    fun utcMillis(clock: RawClock): Double? {
        val full = clock.fullBiasNanos ?: return null
        val gps = (clock.timeNanos - full).toDouble() - clock.biasNanos
        return GPS_EPOCH_MS + gps / 1e6 - leap(clock) * 1000.0
    }
}
