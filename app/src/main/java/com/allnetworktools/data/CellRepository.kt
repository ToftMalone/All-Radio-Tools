package com.allnetworktools.data

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.TelephonyNetworkSpecifier
import android.os.Build
import android.telephony.CellIdentityGsm
import android.telephony.CellIdentityNr
import android.telephony.CellIdentityWcdma
import android.telephony.CellInfo
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoWcdma
import android.telephony.CellSignalStrengthNr
import android.telephony.ServiceState
import android.telephony.SignalStrength
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyDisplayInfo
import android.telephony.TelephonyManager
import com.allnetworktools.ui.theme.Sym
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import com.allnetworktools.R
import com.allnetworktools.util.S

enum class RadioTech(val short: String) { NR("NR"), LTE("LTE"), WCDMA("3G"), GSM("2G") }

data class CellMeasure(
    val tech: RadioTech,
    val registered: Boolean,
    val band: String?,
    val arfcnLabel: String?,
    val arfcn: Int?,
    val pci: Int?,
    val tac: Int?,
    val cellId: Long?,
    val nodeId: Long?,
    val sector: Int?,
    val mcc: String?,
    val mnc: String?,
    val rsrp: Int?,
    val rsrq: Int?,
    val sinr: Int?,
    val rssi: Int?,
    val cqi: Int?,
    val timingAdvance: Int?,
    val bandwidthKhz: Int?,
    val downlinkMhz: Double?,
    /** True when [rssi] is computed from RSRP and RSRQ because the modem does not report it (5G NR). */
    val rssiEstimated: Boolean = false,
    /** Closed subscriber group the cell announces: a femtocell (home relay box); null for a public cell. */
    val csg: Int? = null,
    /** The name a femtocell gives itself (home NodeB name), when it gives one. */
    val csgName: String? = null,
) {
    /** Key identifying the same physical cell across updates. */
    val key: String get() = "${tech.name}-$arfcn-$pci"

    /** Primary level, dBm: RSRP for NR/LTE, RSCP/RSSI otherwise. */
    val level: Int? get() = rsrp ?: rssi
}

data class SimInfo(
    val slot: Int,
    val subId: Int,
    val operator: String,
    val roles: List<String>,
    val embedded: Boolean,
    val tech: String,
    val bars: Int,
    val isDefaultData: Boolean,
)

data class CellState(
    val operator: String?,
    val simSlot: Int?,
    val techLabel: String,
    val techLong: String,
    val techBig: String,
    val roaming: Boolean,
    val voiceAndData: Boolean,
    val serving: CellMeasure?,
    val neighbors: List<CellMeasure>,
    val servingBandwidthsKhz: List<Int>,
    val signalLevel: Int,
    val hasService: Boolean,
    /** The radio is off (airplane mode): no service is expected. */
    val radioOff: Boolean = false,
    /** Why the network refused to register the SIM (3GPP cause, Android 15+); null when it did not refuse. */
    val rejectCause: Int? = null,
    /** A SIM is inserted and unlocked. */
    val simReady: Boolean = true,
    /** The network calls go over ([android.telephony.TelephonyManager] network type); null when unknown. */
    val voiceNetworkType: Int? = null,
)

/** RSSI (dBm) from SS-RSRP and SS-RSRQ, or null when either is missing. */
internal fun nrRssi(rsrp: Int?, rsrq: Int?): Int? =
    if (rsrp == null || rsrq == null) null else Math.round(rsrp + 10 * Math.log10(20.0) - rsrq).toInt()

/**
 * The mobile data link: the modem's own estimate of the uplink and downlink rates (kb/s), and the addresses of the
 * cellular network. Null rates when the modem gives no estimate.
 */
data class CellLink(
    val upKbps: Int?,
    val downKbps: Int?,
    val ipv4: String?,
    val prefix: Int?,
    val gateway: String?,
    val dns: List<String>,
    val ipv6: String?,
    /** The interface the default route goes out of when it has no gateway address (a point-to-point modem link). */
    val gatewayInterface: String? = null,
)

/**
 * [clatV4] is the IPv4 address and prefix of the 464XLAT interface (v4-<interface>) of an IPv6-only network: Android
 * keeps it on a stacked link that [LinkProperties.getLinkAddresses] leaves out.
 */
internal fun cellLinkOf(caps: NetworkCapabilities?, lp: LinkProperties?, clatV4: Pair<String, Int>? = null): CellLink {
    val v4 = lp?.linkAddresses?.firstOrNull { it.address is java.net.Inet4Address }
    val v6 = lp?.linkAddresses?.firstOrNull { it.address is java.net.Inet6Address && !it.address.isLinkLocalAddress }
    val gateway = Gateways.of(lp)
    // rmnet links are point-to-point: their default route often has no gateway, which is not a fault.
    val iface = lp?.interfaceName?.takeIf { gateway == null && lp.routes.any { it.isDefaultRoute } }
    return CellLink(
        upKbps = caps?.linkUpstreamBandwidthKbps?.takeIf { it > 0 },
        downKbps = caps?.linkDownstreamBandwidthKbps?.takeIf { it > 0 },
        ipv4 = v4?.address?.hostAddress ?: clatV4?.first,
        prefix = v4?.prefixLength ?: clatV4?.second,
        gateway = gateway,
        gatewayInterface = iface?.let { if (v4 == null && clatV4 != null) "v4-$it" else it },
        dns = lp?.dnsServers?.mapNotNull { it.hostAddress?.substringBefore('%') }.orEmpty(),
        ipv6 = v6?.address?.hostAddress?.substringBefore('%'),
    )
}

/** LTE downlink bands of 3GPP TS 36.101: band, lowest downlink MHz, first EARFCN, last EARFCN. */
private val lteBands = listOf(
    intArrayOf(1, 21100, 0, 599), intArrayOf(2, 19300, 600, 1199), intArrayOf(3, 18050, 1200, 1949),
    intArrayOf(4, 21100, 1950, 2399), intArrayOf(5, 8690, 2400, 2649), intArrayOf(7, 26200, 2750, 3449),
    intArrayOf(8, 9250, 3450, 3799), intArrayOf(9, 18449, 3800, 4149), intArrayOf(10, 21100, 4150, 4749),
    intArrayOf(11, 14759, 4750, 4949), intArrayOf(12, 7290, 5010, 5179), intArrayOf(13, 7460, 5180, 5279),
    intArrayOf(14, 7580, 5280, 5379), intArrayOf(17, 7340, 5730, 5849), intArrayOf(18, 8600, 5850, 5999),
    intArrayOf(19, 8750, 6000, 6149), intArrayOf(20, 7910, 6150, 6449), intArrayOf(21, 14959, 6450, 6599),
    intArrayOf(22, 35100, 6600, 7399), intArrayOf(24, 15250, 7700, 8039), intArrayOf(25, 19300, 8040, 8689),
    intArrayOf(26, 8590, 8690, 9039), intArrayOf(27, 8520, 9040, 9209), intArrayOf(28, 7580, 9210, 9659),
    intArrayOf(29, 7170, 9660, 9769), intArrayOf(30, 23500, 9770, 9869), intArrayOf(31, 4625, 9870, 9919),
    intArrayOf(32, 14520, 9920, 10359), intArrayOf(33, 19000, 36000, 36199), intArrayOf(34, 20100, 36200, 36349),
    intArrayOf(35, 18500, 36350, 36949), intArrayOf(36, 19300, 36950, 37549), intArrayOf(37, 19100, 37550, 37749),
    intArrayOf(38, 25700, 37750, 38249), intArrayOf(39, 18800, 38250, 38649), intArrayOf(40, 23000, 38650, 39649),
    intArrayOf(41, 24960, 39650, 41589), intArrayOf(42, 34000, 41590, 43589), intArrayOf(43, 36000, 43590, 45589),
    intArrayOf(46, 51500, 46790, 54539), intArrayOf(48, 35500, 55240, 56739), intArrayOf(66, 21100, 66436, 67335),
    intArrayOf(71, 6170, 68586, 68935),
)

/** The LTE band and downlink frequency (MHz) of an EARFCN; null when it is in no known band. */
internal fun earfcnDownlink(earfcn: Int): Pair<Int, Double>? =
    lteBands.firstOrNull { earfcn in it[2]..it[3] }?.let { b -> b[0] to (b[1] + (earfcn - b[2])) / 10.0 }

/** The downlink frequency (MHz) of a UMTS UARFCN in the common bands (I, II, III, V, VIII); null otherwise. */
internal fun uarfcnDownlinkMhz(n: Int): Double? = when (n) {
    in 10562..10838, in 9662..9938, in 4357..4458 -> n / 5.0
    in 1162..1513 -> 1575 + n / 5.0
    in 2937..3088 -> 340 + n / 5.0
    else -> null
}

/** The downlink frequency (MHz) of a GSM ARFCN; 512–810 is DCS 1800, or PCS 1900 in the Americas ([mcc] 3xx). */
internal fun gsmDownlinkMhz(n: Int, mcc: String?): Double? = when (n) {
    in 0..124 -> 935 + 0.2 * n
    in 975..1023 -> 935 + 0.2 * (n - 1024)
    in 512..810 -> if (mcc?.startsWith("3") == true) 1930.2 + 0.2 * (n - 512) else 1805.2 + 0.2 * (n - 512)
    in 811..885 -> 1805.2 + 0.2 * (n - 512)
    else -> null
}

private fun nrArfcnToMhz(n: Int): Double = when {
    n < 600000 -> 0.005 * n
    n < 2016667 -> 3000 + 0.015 * (n - 600000)
    else -> 24250.08 + 0.06 * (n - 2016667)
}

private fun Int.validOr(): Int? = takeIf { it != Int.MAX_VALUE && it != CellInfo.UNAVAILABLE }
private fun Long.validLong(): Long? = takeIf { it != CellInfo.UNAVAILABLE_LONG && it != Long.MAX_VALUE }

private fun measure(info: CellInfo): CellMeasure? = when (info) {
    is CellInfoNr -> {
        val id = info.cellIdentity as CellIdentityNr
        val ss = info.cellSignalStrength as CellSignalStrengthNr
        val nci = id.nci.validLong()
        val arfcn = id.nrarfcn.validOr()
        CellMeasure(
            tech = RadioTech.NR, registered = info.isRegistered,
            band = id.bands.firstOrNull()?.let { "n$it" },
            arfcnLabel = arfcn?.let { "NR-ARFCN" }, arfcn = arfcn,
            pci = id.pci.validOr(), tac = id.tac.validOr(), cellId = nci,
            nodeId = nci?.shr(12), sector = nci?.and(0xFFF)?.toInt(),
            mcc = id.mccString, mnc = id.mncString,
            rsrp = ss.ssRsrp.validOr() ?: ss.csiRsrp.validOr(),
            rsrq = ss.ssRsrq.validOr() ?: ss.csiRsrq.validOr(),
            sinr = ss.ssSinr.validOr() ?: ss.csiSinr.validOr(),
            // Android exposes no RSSI for NR: SS-RSRQ = N × SS-RSRP / RSSI with N = 20 RB (the SSB width),
            // hence RSSI ≈ RSRP + 10·log10(20) − RSRQ.
            rssi = nrRssi(ss.ssRsrp.validOr() ?: ss.csiRsrp.validOr(), ss.ssRsrq.validOr() ?: ss.csiRsrq.validOr()),
            cqi = ss.csiCqiReport.firstOrNull(),
            timingAdvance = if (Build.VERSION.SDK_INT >= 34) ss.timingAdvanceMicros.validOr() else null,
            bandwidthKhz = null,
            downlinkMhz = arfcn?.let(::nrArfcnToMhz),
            rssiEstimated = true,
        )
    }
    is CellInfoLte -> {
        val id = info.cellIdentity
        val ss = info.cellSignalStrength
        val ci = id.ci.validOr()?.toLong()
        val earfcn = id.earfcn.validOr()
        val dl = earfcn?.let(::earfcnDownlink)
        CellMeasure(
            tech = RadioTech.LTE, registered = info.isRegistered,
            band = (id.bands.firstOrNull() ?: dl?.first)?.let { "B$it" },
            arfcnLabel = "EARFCN", arfcn = earfcn,
            pci = id.pci.validOr(), tac = id.tac.validOr(), cellId = ci,
            nodeId = ci?.shr(8), sector = ci?.and(0xFF)?.toInt(),
            mcc = id.mccString, mnc = id.mncString,
            rsrp = ss.rsrp.validOr(), rsrq = ss.rsrq.validOr(),
            sinr = ss.rssnr.validOr()?.let { if (it > 60 || it < -30) it / 10 else it },
            rssi = ss.rssi.validOr(), cqi = ss.cqi.validOr(), timingAdvance = ss.timingAdvance.validOr(),
            bandwidthKhz = id.bandwidth.validOr(),
            downlinkMhz = dl?.second,
            csg = id.closedSubscriberGroupInfo?.csgIdentity,
            csgName = id.closedSubscriberGroupInfo?.homeNodebName?.takeIf { it.isNotBlank() },
        )
    }
    is CellInfoWcdma -> {
        val id: CellIdentityWcdma = info.cellIdentity
        val ss = info.cellSignalStrength
        CellMeasure(
            tech = RadioTech.WCDMA, registered = info.isRegistered, band = null,
            arfcnLabel = "UARFCN", arfcn = id.uarfcn.validOr(), pci = id.psc.validOr(), tac = id.lac.validOr(),
            cellId = id.cid.validOr()?.toLong(), nodeId = id.cid.validOr()?.toLong()?.shr(16), sector = null,
            mcc = id.mccString, mnc = id.mncString, rsrp = null, rsrq = ss.ecNo.validOr(),
            sinr = null, rssi = ss.dbm.validOr(), cqi = null, timingAdvance = null, bandwidthKhz = null,
            downlinkMhz = id.uarfcn.validOr()?.let(::uarfcnDownlinkMhz),
            csg = id.closedSubscriberGroupInfo?.csgIdentity,
            csgName = id.closedSubscriberGroupInfo?.homeNodebName?.takeIf { it.isNotBlank() },
        )
    }
    is CellInfoGsm -> {
        val id: CellIdentityGsm = info.cellIdentity
        val ss = info.cellSignalStrength
        CellMeasure(
            tech = RadioTech.GSM, registered = info.isRegistered, band = null,
            arfcnLabel = "ARFCN", arfcn = id.arfcn.validOr(), pci = id.bsic.validOr(), tac = id.lac.validOr(),
            cellId = id.cid.validOr()?.toLong(), nodeId = null, sector = null,
            mcc = id.mccString, mnc = id.mncString, rsrp = null, rsrq = null, sinr = null,
            rssi = ss.dbm.validOr(), cqi = null, timingAdvance = ss.timingAdvance.validOr(), bandwidthKhz = null,
            downlinkMhz = id.arfcn.validOr()?.let { gsmDownlinkMhz(it, id.mccString) },
        )
    }
    else -> null
}

/** Serving-cell levels without identities; available even without location access. */
private fun measureFromStrength(s: SignalStrength): CellMeasure? {
    val css = s.cellSignalStrengths
    val nr = css.filterIsInstance<CellSignalStrengthNr>().firstOrNull()
    val lte = css.filterIsInstance<android.telephony.CellSignalStrengthLte>().firstOrNull()
    fun empty(tech: RadioTech) = CellMeasure(
        tech = tech, registered = true, band = null, arfcnLabel = null, arfcn = null, pci = null, tac = null,
        cellId = null, nodeId = null, sector = null, mcc = null, mnc = null, rsrp = null, rsrq = null, sinr = null,
        rssi = null, cqi = null, timingAdvance = null, bandwidthKhz = null, downlinkMhz = null,
    )
    return when {
        nr != null && nr.ssRsrp.validOr() != null -> empty(RadioTech.NR).copy(rsrp = nr.ssRsrp.validOr(), rsrq = nr.ssRsrq.validOr(), sinr = nr.ssSinr.validOr())
        lte != null -> empty(RadioTech.LTE).copy(rsrp = lte.rsrp.validOr(), rsrq = lte.rsrq.validOr(), sinr = lte.rssnr.validOr(), rssi = lte.rssi.validOr(), cqi = lte.cqi.validOr())
        else -> null
    }
}

@SuppressLint("MissingPermission")
open class CellRepository(private val context: Context) {
    private val baseTm = context.getSystemService(TelephonyManager::class.java)
    private val subs = context.getSystemService(SubscriptionManager::class.java)

    open val hasTelephony: Boolean get() = baseTm != null && baseTm.phoneType != TelephonyManager.PHONE_TYPE_NONE

    open fun simReady(): Boolean = baseTm?.simState == TelephonyManager.SIM_STATE_READY ||
        runCatching { (subs?.activeSubscriptionInfoCount ?: 0) > 0 }.getOrDefault(false)

    private fun defaultTm(): TelephonyManager? {
        val id = SubscriptionManager.getDefaultDataSubscriptionId()
        return if (id != SubscriptionManager.INVALID_SUBSCRIPTION_ID) baseTm?.createForSubscriptionId(id) else baseTm
    }

    /** MCC+MNC of the default data SIM and of the network it is registered on; null when unknown. */
    open fun plmns(): Pair<String?, String?> {
        val tm = defaultTm() ?: return null to null
        val sim = runCatching { tm.simOperator }.getOrNull()?.takeIf { it.length >= 5 }
        val net = runCatching { tm.networkOperator }.getOrNull()?.takeIf { it.length >= 5 }
        return sim to net
    }

    /**
     * Serving and neighbour cells of the default data SIM. Cell info needs READ_PHONE_STATE and
     * ACCESS_FINE_LOCATION; fresh measurements are requested every [refreshMs].
     */
    open fun cells(refreshMs: Long): Flow<CellState> = callbackFlow {
        val tm = defaultTm() ?: run { awaitClose { }; return@callbackFlow }
        var cells: List<CellInfo> = runCatching { tm.allCellInfo }.getOrNull().orEmpty()
        var display: TelephonyDisplayInfo? = null
        var service: ServiceState? = runCatching { tm.serviceState }.getOrNull()
        var strength: SignalStrength? = tm.signalStrength
        fun emit() = trySend(buildState(tm, cells, display, service, strength))

        val cb = object : TelephonyCallback(),
            TelephonyCallback.CellInfoListener,
            TelephonyCallback.DisplayInfoListener,
            TelephonyCallback.ServiceStateListener,
            TelephonyCallback.SignalStrengthsListener {
            override fun onCellInfoChanged(cellInfo: MutableList<CellInfo>) {
                cells = cellInfo; emit()
            }

            override fun onDisplayInfoChanged(info: TelephonyDisplayInfo) {
                display = info; emit()
            }

            override fun onServiceStateChanged(state: ServiceState) {
                service = state; emit()
            }

            override fun onSignalStrengthsChanged(s: SignalStrength) {
                strength = s; emit()
            }
        }
        runCatching { tm.registerTelephonyCallback(context.mainExecutor, cb) }
        emit()
        val poll = launch {
            while (true) {
                delay(refreshMs.coerceAtLeast(500))
                runCatching {
                    tm.requestCellInfoUpdate(context.mainExecutor, object : TelephonyManager.CellInfoCallback() {
                        override fun onCellInfo(cellInfo: MutableList<CellInfo>) {
                            cells = cellInfo; emit()
                        }
                    })
                }
            }
        }
        awaitClose {
            poll.cancel()
            runCatching { tm.unregisterTelephonyCallback(cb) }
        }
    }

    private fun buildState(
        tm: TelephonyManager,
        cells: List<CellInfo>,
        display: TelephonyDisplayInfo?,
        service: ServiceState?,
        strength: SignalStrength?,
    ): CellState {
        val all = cells.mapNotNull(::measure)
        val serving = all.firstOrNull { it.registered && it.tech == RadioTech.NR } ?: all.firstOrNull { it.registered }
            ?: strength?.let(::measureFromStrength)
        val nsa = display?.overrideNetworkType == TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA ||
            display?.overrideNetworkType == TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_ADVANCED
        val net = display?.networkType ?: runCatching { tm.dataNetworkType }.getOrDefault(TelephonyManager.NETWORK_TYPE_UNKNOWN)
        val (label, long, big) = when {
            net == TelephonyManager.NETWORK_TYPE_NR -> Triple("5G SA", "STANDALONE", "5G")
            display?.overrideNetworkType == TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_ADVANCED -> Triple("5G+", "NON-STANDALONE", "5G+")
            nsa -> Triple("5G NSA", "NON-STANDALONE", "5G")
            display?.overrideNetworkType == TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_LTE_ADVANCED_PRO -> Triple("4G+", "LTE ADVANCED PRO", "4G+")
            display?.overrideNetworkType == TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_LTE_CA -> Triple("4G+", S(R.string.aggregation), "4G+")
            net == TelephonyManager.NETWORK_TYPE_LTE || net == TelephonyManager.NETWORK_TYPE_IWLAN -> Triple("4G", "LTE", "4G")
            net in listOf(TelephonyManager.NETWORK_TYPE_HSPAP, TelephonyManager.NETWORK_TYPE_HSPA, TelephonyManager.NETWORK_TYPE_UMTS, TelephonyManager.NETWORK_TYPE_HSDPA, TelephonyManager.NETWORK_TYPE_HSUPA) -> Triple("3G", "UMTS", "3G")
            net in listOf(TelephonyManager.NETWORK_TYPE_EDGE, TelephonyManager.NETWORK_TYPE_GPRS, TelephonyManager.NETWORK_TYPE_GSM) -> Triple("2G", "GSM", "2G")
            else -> Triple("—", S(R.string.out_of_service), "—")
        }
        val inService = service?.state == ServiceState.STATE_IN_SERVICE
        val bandwidths = service?.cellBandwidths?.toList().orEmpty()
        val operator = service?.operatorAlphaShort?.takeIf { it.isNotBlank() } ?: tm.networkOperatorName?.takeIf { it.isNotBlank() }
        return CellState(
            operator = operator,
            simSlot = runCatching { subs?.getActiveSubscriptionInfo(SubscriptionManager.getDefaultDataSubscriptionId())?.simSlotIndex?.plus(1) }.getOrNull(),
            techLabel = label, techLong = long, techBig = big,
            roaming = service?.roaming == true,
            voiceAndData = runCatching { if (Build.VERSION.SDK_INT >= 35) tm.isDeviceVoiceCapable else @Suppress("DEPRECATION") tm.isVoiceCapable }.getOrDefault(true),
            serving = serving?.let { s -> if (s.bandwidthKhz == null && bandwidths.isNotEmpty()) s.copy(bandwidthKhz = bandwidths.first()) else s },
            neighbors = all.filter { it !== serving && !it.registered }.sortedByDescending { it.level ?: -200 },
            servingBandwidthsKhz = bandwidths,
            signalLevel = strength?.level ?: 0,
            hasService = inService,
            radioOff = service?.state == ServiceState.STATE_POWER_OFF,
            rejectCause = service?.let(::rejectCause),
            simReady = runCatching { tm.simState == TelephonyManager.SIM_STATE_READY }.getOrDefault(true),
            voiceNetworkType = runCatching { tm.voiceNetworkType }.getOrNull()?.takeIf { it != TelephonyManager.NETWORK_TYPE_UNKNOWN },
        )
    }

    /**
     * The cellular data network's link (modem rate estimates, addresses), while Android keeps it up: also when Wi-Fi is
     * the default network if mobile data stays on. Null when there is no cellular data network. Needs only
     * ACCESS_NETWORK_STATE; the callback is registered only while the flow is collected.
     */
    open fun dataLink(): Flow<CellLink?> = callbackFlow {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        if (cm == null) {
            trySend(null); awaitClose { }; return@callbackFlow
        }
        val caps = LinkedHashMap<Network, NetworkCapabilities>()
        val links = LinkedHashMap<Network, LinkProperties>()
        fun emit() = synchronized(caps) {
            // Only the default data SIM's network: the rest of the dashboard describes that SIM's cell. With automatic
            // data switching or data during a call, the other SIM's network is left out rather than shown as this one.
            val dataId = SubscriptionManager.getDefaultDataSubscriptionId()
            fun subOf(n: Network) = (caps[n]?.networkSpecifier as? TelephonyNetworkSpecifier)?.subscriptionId
            val mine = (caps.keys + links.keys).distinct().filter { n ->
                val sub = subOf(n)
                sub == null || dataId == SubscriptionManager.INVALID_SUBSCRIPTION_ID || sub == dataId
            }
            val n = mine.firstOrNull { it in caps && it in links } ?: mine.firstOrNull()
            trySend(n?.let { cellLinkOf(caps[it], links[it], clatV4(links[it])) })
        }
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, nc: NetworkCapabilities) {
                synchronized(caps) { caps[network] = nc }; emit()
            }

            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
                synchronized(caps) { links[network] = lp }; emit()
            }

            override fun onLost(network: Network) {
                synchronized(caps) { caps.remove(network); links.remove(network) }; emit()
            }
        }
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        trySend(null)
        val ok = runCatching { cm.registerNetworkCallback(request, cb) }.isSuccess
        awaitClose { if (ok) runCatching { cm.unregisterNetworkCallback(cb) } }
    }

    /** The IPv4 address and prefix of the 464XLAT interface of an IPv6-only network, when there is one. */
    private fun clatV4(lp: LinkProperties?): Pair<String, Int>? {
        val iface = lp?.interfaceName ?: return null
        if (lp.linkAddresses.any { it.address is java.net.Inet4Address }) return null
        return runCatching {
            java.net.NetworkInterface.getByName("v4-$iface")?.interfaceAddresses
                ?.firstOrNull { it.address is java.net.Inet4Address }
                ?.let { it.address.hostAddress!! to it.networkPrefixLength.toInt() }
        }.getOrNull()
    }

    /** The cause the mobile network gave for refusing the SIM (Android 15+ only): 0 and unknown are not refusals. */
    private fun rejectCause(service: ServiceState): Int? {
        if (Build.VERSION.SDK_INT < 35) return null
        return runCatching {
            service.networkRegistrationInfoList
                .filter { it.transportType == android.telephony.AccessNetworkConstants.TRANSPORT_TYPE_WWAN }
                .firstNotNullOfOrNull { it.rejectCause.takeIf { c -> c > 0 } }
        }.getOrNull()
    }

    /** The subscriptions in use (one per SIM or eSIM profile): a new id is a new card. Null when they cannot be read. */
    open fun simIds(): Set<Int>? {
        val sm = subs ?: return null
        return runCatching { sm.activeSubscriptionInfoList.orEmpty().map { it.subscriptionId }.toSet() }.getOrNull()
    }

    open fun sims(): List<SimInfo> {
        val list = runCatching { subs?.activeSubscriptionInfoList }.getOrNull().orEmpty()
        val dataId = SubscriptionManager.getDefaultDataSubscriptionId()
        val voiceId = SubscriptionManager.getDefaultVoiceSubscriptionId()
        val smsId = SubscriptionManager.getDefaultSmsSubscriptionId()
        return list.map { s ->
            val tm = baseTm?.createForSubscriptionId(s.subscriptionId)
            val roles = buildList {
                if (s.subscriptionId == dataId) add(S(R.string.mobile_data))
                if (s.subscriptionId == voiceId) add(S(R.string.calls))
                if (s.subscriptionId == smsId) add("SMS")
            }
            val type = runCatching { tm?.dataNetworkType }.getOrNull() ?: TelephonyManager.NETWORK_TYPE_UNKNOWN
            SimInfo(
                slot = s.simSlotIndex + 1,
                subId = s.subscriptionId,
                operator = s.carrierName?.toString()?.takeIf { it.isNotBlank() } ?: s.displayName?.toString() ?: "SIM ${s.simSlotIndex + 1}",
                roles = roles,
                embedded = s.isEmbedded,
                tech = techShort(type),
                bars = runCatching { tm?.signalStrength?.level }.getOrNull() ?: 0,
                isDefaultData = s.subscriptionId == dataId,
            )
        }.sortedBy { it.slot }
    }

    private fun techShort(type: Int) = when (type) {
        TelephonyManager.NETWORK_TYPE_NR -> "5G"
        TelephonyManager.NETWORK_TYPE_LTE -> "4G"
        TelephonyManager.NETWORK_TYPE_HSPAP, TelephonyManager.NETWORK_TYPE_HSPA, TelephonyManager.NETWORK_TYPE_UMTS,
        TelephonyManager.NETWORK_TYPE_HSDPA, TelephonyManager.NETWORK_TYPE_HSUPA -> "3G"
        TelephonyManager.NETWORK_TYPE_EDGE, TelephonyManager.NETWORK_TYPE_GPRS, TelephonyManager.NETWORK_TYPE_GSM -> "2G"
        TelephonyManager.NETWORK_TYPE_UNKNOWN -> S(R.string.idle)
        else -> "—"
    }

    companion object {
        fun barsIcon(level: Int): String = when {
            level >= 3 -> Sym.CellBars3
            level == 2 -> Sym.CellBars2
            else -> Sym.CellBars1
        }
    }
}
