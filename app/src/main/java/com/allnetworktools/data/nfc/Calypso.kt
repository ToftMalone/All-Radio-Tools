package com.allnetworktools.data.nfc

import java.time.LocalDate
import java.time.LocalDateTime

/** How a trip was made, from the high nibble of an Intercode event code. */
enum class TransportMode { Bus, Coach, Metro, Tram, Train, Ferry, Parking, Taxi, TopUp, Other }

/** What a validation was, from the low nibble of the event code. */
enum class TransportEventKind { Entry, Exit, TransferEntry, TransferExit, Inspection, TopUp, Cancelled, Other }

data class TransportEvent(
    val at: LocalDateTime?,
    val mode: TransportMode?,
    val kind: TransportEventKind,
    /** Line (route) number as the network numbers it. */
    val line: Int?,
    /** Stop or station id; for the Paris metro and RER, "sector/station". */
    val location: String?,
    val vehicle: Int?,
    /** The contract (1…4) the trip was paid with. */
    val contract: Int?,
    /** A special event (an anomaly the gate recorded, such as a refused entry). */
    val special: Boolean = false,
)

data class TransportContract(
    /** Record (1…4) in the contracts file. */
    val slot: Int,
    val tariff: Int,
    /** The product's name when the network is known ("Navigo Mois"). */
    val name: String?,
    val start: LocalDate?,
    val end: LocalDate?,
    val sold: LocalDate?,
    /** In cents. */
    val price: Int?,
    val journeysLeft: Int?,
    val journeysTotal: Int?,
    val zones: String?,
    val status: Int?,
) {
    fun validOn(day: LocalDate): Boolean? = end?.let { !day.isAfter(it) && (start == null || !day.isBefore(start)) }
}

/**
 * A Calypso transit card read without keys, as Metrodroid does: its Intercode environment (network, validity), the
 * contracts (passes, ticket books) with their counters, and the last validations. The holder's name and birth date,
 * when the card carries them, are never kept: only whether it is personalised.
 */
data class TransportCard(
    val network: Int,
    /** "Navigo", "KorriGo"…, or null for a network this app does not name. */
    val networkName: String?,
    val region: String?,
    /** An Intercode (French) card: its fields are decoded; other Calypso cards only show what is generic. */
    val intercode: Boolean,
    val serial: String?,
    val validUntil: LocalDate?,
    val personalised: Boolean,
    /** Navigo Découverte (card type 1) and the like. */
    val cardType: Int?,
    val contracts: List<TransportContract>,
    val events: List<TransportEvent>,
) {
    val networkHex: String get() = "%06X".format(network)
}

/**
 * EN 1545 fields, as Intercode packs them: big-endian bit fields, presence bitmaps (bit 0 for the first field),
 * repeat counters and 5-bit letters. Only reading.
 */
internal object En1545 {
    sealed interface F
    class I(val name: String, val bits: Int) : F
    class Str(val name: String, val bits: Int) : F
    class Bitmap(vararg val fields: F) : F
    class Seq(vararg val fields: F) : F
    class Repeat(val counterBits: Int, val field: F) : F

    class Parsed {
        val ints = HashMap<String, Long>()
        val strings = HashMap<String, String>()
        fun int(name: String, i: Int? = null): Int? = ints[if (i == null) name else "$name/$i"]?.toInt()
        fun has(name: String) = ints.containsKey(name) || strings.containsKey(name)
    }

    fun bits(b: ByteArray, off: Int, len: Int): Long {
        require(len in 0..62 && off >= 0 && off + len <= b.size * 8)
        var v = 0L
        for (k in 0 until len) {
            val bit = off + k
            v = (v shl 1) or ((b[bit shr 3].toInt() shr (7 - (bit and 7))) and 1).toLong()
        }
        return v
    }

    fun parse(b: ByteArray, f: F): Parsed = Parsed().also { parse(b, 0, f, "", it) }

    /** Returns the offset after [f]; a field running past the end stops the parse there (what was read stays). */
    private fun parse(b: ByteArray, off: Int, f: F, suffix: String, out: Parsed): Int {
        val total = b.size * 8
        return when (f) {
            is I -> { if (off + f.bits <= total && f.bits > 0) out.ints[f.name + suffix] = bits(b, off, f.bits); off + f.bits }
            is Str -> {
                if (off + f.bits <= total) {
                    val sb = StringBuilder()
                    var i = off
                    while (i + 5 <= off + f.bits) {
                        val c = bits(b, i, 5).toInt()
                        sb.append(if (c in 1..26) 'A' + c - 1 else ' ')
                        i += 5
                    }
                    out.strings[f.name + suffix] = sb.toString().trim()
                }
                off + f.bits
            }
            is Bitmap -> {
                val n = f.fields.size
                if (off + n > total) return total
                val mask = bits(b, off, n)
                var o = off + n
                f.fields.forEachIndexed { k, sub -> if (o < total && (mask shr k) and 1L == 1L) o = parse(b, o, sub, suffix, out) }
                o
            }
            is Seq -> f.fields.fold(off) { o, sub -> if (o < total) parse(b, o, sub, suffix, out) else o }
            is Repeat -> {
                if (off + f.counterBits > total) return total
                val n = bits(b, off, f.counterBits).toInt()
                var o = off + f.counterBits
                for (k in 0 until n) if (o < total) o = parse(b, o, f.field, "$suffix/$k", out)
                o
            }
        }
    }

    private val EPOCH: LocalDate = LocalDate.of(1997, 1, 1)
    fun date(days: Int?): LocalDate? = days?.takeIf { it > 0 }?.let { EPOCH.plusDays(it.toLong()) }
    fun dateTime(days: Int?, minutes: Int?): LocalDateTime? = date(days)?.atStartOfDay()?.plusMinutes((minutes ?: 0).toLong())
}

object Calypso {
    val AIDS = listOf("1TIC.ICA".toByteArray(), "3MTR.ICA".toByteArray())

    // Short file ids (Calypso specification and those Metrodroid found on cards).
    const val SFI_ICC = 0x02
    const val SFI_ENVIRONMENT = 0x07
    const val SFI_EVENTS = 0x08
    const val SFI_CONTRACTS = 0x09
    const val SFI_CONTRACTS_2 = 0x06
    const val SFI_SPECIAL_EVENTS = 0x1D
    const val SFI_CONTRACT_LIST = 0x1E
    const val SFI_COUNTERS = 0x19
    val SFI_OWN_COUNTERS = intArrayOf(0x0A, 0x0B, 0x0C, 0x0D)

    const val NAVIGO = 0x250901

    private data class Net(val name: String, val region: String)

    private val NETWORKS = mapOf(
        0x250000 to Net("Pass Pass", "Hauts-de-France"),
        0x250064 to Net("TaM", "Montpellier"),
        0x250502 to Net("OùRA!", "Auvergne-Rhône-Alpes"),
        NAVIGO to Net("Navigo", "Île-de-France"),
        0x250908 to Net("KorriGo", "Bretagne"),
        0x250916 to Net("Tisséo", "Toulouse"),
        0x250920 to Net("Envibus", "Sophia Antipolis"),
        0x250921 to Net("TransGironde", "Gironde"),
    )

    /** Navigo products by tariff (Île-de-France Mobilités' numbering). */
    private val NAVIGO_PRODUCTS = mapOf(
        0 to "Navigo Mois", 1 to "Navigo Semaine", 2 to "Navigo Annuel", 3 to "Navigo Jour", 5 to "Imagine R Étudiant",
        4096 to "Liberté+", 16384 to "Navigo Mois 75 %", 16385 to "Navigo Semaine 75 %", 20480 to "Ticket t+",
        20488 to "Métro-Train-RER", 32771 to "Navigo Solidarité gratuité",
    )

    private val ENV = En1545.Seq(
        En1545.I("EnvVersion", 6),
        En1545.Bitmap(
            En1545.I("EnvNetworkId", 24),
            En1545.I("EnvIssuer", 8),
            En1545.I("EnvValidityEndDate", 14),
            En1545.I("EnvPayMethod", 11),
            En1545.I("EnvAuthenticator", 16),
            En1545.I("EnvSelectList", 32),
            En1545.Seq(En1545.I("EnvCardStatus", 1), En1545.I("EnvExtra", 0)),
        ),
    )

    private val HOLDER = En1545.Bitmap(
        En1545.Bitmap(En1545.Str("HolderSurname", 85), En1545.Str("HolderForename", 85)),
        En1545.Bitmap(En1545.I("HolderBirthDate", 32), En1545.Str("HolderBirthPlace", 115)),
        En1545.Str("HolderBirthName", 85),
        En1545.I("HolderIdNumber", 32),
        En1545.I("HolderCountryAlpha", 24),
        En1545.I("HolderCompany", 32),
        En1545.Repeat(2, En1545.Bitmap(En1545.I("HolderProfileNetworkId", 24), En1545.I("HolderProfileNumber", 8), En1545.I("HolderProfileDate", 14))),
        En1545.Bitmap(
            En1545.I("HolderCardType", 4), En1545.I("HolderTeleReglement", 4), En1545.I("HolderResidence", 17), En1545.I("HolderCommercialId", 6),
            En1545.I("HolderWorkPlace", 17), En1545.I("HolderStudyPlace", 17), En1545.I("HolderSaleDevice", 16), En1545.I("HolderAuthenticator", 16),
            En1545.I("HolderProfileStart1", 14), En1545.I("HolderProfileStart2", 14), En1545.I("HolderProfileStart3", 14), En1545.I("HolderProfileStart4", 14),
        ),
    )

    internal val ENV_HOLDER = En1545.Seq(ENV, HOLDER)

    private val CONTRACT_LIST = En1545.Repeat(4, En1545.Bitmap(En1545.I("ListNetworkId", 24), En1545.I("ListTariff", 16), En1545.I("ListPointer", 5)))

    private val EVENT = En1545.Seq(
        En1545.I("EventDate", 14),
        En1545.I("EventTime", 11),
        En1545.Bitmap(
            En1545.I("EventDisplayData", 8), En1545.I("EventNetworkId", 24), En1545.I("EventCode", 8), En1545.I("EventResult", 8),
            En1545.I("EventServiceProvider", 8), En1545.I("EventNotOkCounter", 8), En1545.I("EventSerialNumber", 24), En1545.I("EventDestination", 16),
            En1545.I("EventLocationId", 16), En1545.I("EventLocationGate", 8), En1545.I("EventDevice", 16), En1545.I("EventRouteNumber", 16),
            En1545.I("EventRouteVariant", 8), En1545.I("EventJourneyRun", 16), En1545.I("EventVehicleId", 16), En1545.I("EventVehicleClass", 8),
            En1545.I("EventLocationType", 5), En1545.Str("EventEmployee", 240), En1545.I("EventLocationReference", 16), En1545.I("EventJourneyInterchanges", 8),
            En1545.I("EventPeriodJourneys", 16), En1545.I("EventTotalJourneys", 16), En1545.I("EventJourneyDistance", 16), En1545.I("EventPriceAmount", 16),
            En1545.I("EventPriceUnit", 16), En1545.I("EventContractPointer", 5), En1545.I("EventAuthenticator", 16),
            En1545.Bitmap(
                En1545.I("EventFirstStampDate", 14), En1545.I("EventFirstStampTime", 11), En1545.I("EventDataSimulation", 1),
                En1545.I("EventDataTrip", 2), En1545.I("EventDataRouteDirection", 2),
            ),
        ),
    )

    private val CONTRACT_FF = En1545.Bitmap(
        En1545.I("ContractNetworkId", 24), En1545.I("ContractProvider", 8), En1545.I("ContractTariff", 16), En1545.I("ContractSerialNumber", 32),
        En1545.Bitmap(En1545.I("ContractCustomerProfile", 6), En1545.I("ContractCustomerNumber", 32)),
        En1545.Bitmap(En1545.I("ContractPassengerClass", 8), En1545.I("ContractPassengerTotal", 8)),
        En1545.I("ContractVehicleClassAllowed", 6), En1545.I("ContractPaymentPointer", 32), En1545.I("ContractPayMethod", 11),
        En1545.I("ContractServices", 16), En1545.I("ContractPriceAmount", 16), En1545.I("ContractPriceUnit", 16),
        En1545.Bitmap(
            En1545.I("ContractRestrictStart", 11), En1545.I("ContractRestrictEnd", 11), En1545.I("ContractRestrictDay", 8), En1545.I("ContractRestrictTimeCode", 8),
            En1545.I("ContractRestrictCode", 8), En1545.I("ContractRestrictProduct", 16), En1545.I("ContractRestrictLocation", 16),
        ),
        En1545.Bitmap(
            En1545.I("ContractStartDate", 14), En1545.I("ContractStartTime", 11), En1545.I("ContractEndDate", 14), En1545.I("ContractEndTime", 11),
            En1545.I("ContractDuration", 8), En1545.I("ContractLimitDate", 14), En1545.I("ContractZones", 8), En1545.I("ContractJourneys", 16),
            En1545.I("ContractPeriodJourneys", 16),
        ),
        En1545.Bitmap(
            En1545.I("ContractOrigin1", 16), En1545.I("ContractDestination1", 16), En1545.I("ContractRouteNumbers", 16), En1545.I("ContractRouteVariants", 8),
            En1545.I("ContractRun", 16), En1545.I("ContractVia1", 16), En1545.I("ContractDistance", 16), En1545.I("ContractInterchange", 8),
        ),
        En1545.Bitmap(En1545.I("ContractSaleDate", 14), En1545.I("ContractSaleTime", 11), En1545.I("ContractSaleAgent", 8), En1545.I("ContractSaleDevice", 16)),
        En1545.I("ContractStatus", 8), En1545.I("ContractLoyaltyPoints", 16), En1545.I("ContractAuthenticator", 16), En1545.I("ContractExtra", 0),
    )

    private fun common(extra: En1545.F) = En1545.Bitmap(
        En1545.I("ContractProvider", 8), En1545.I("ContractTariff", 16), En1545.I("ContractSerialNumber", 32), En1545.I("ContractPassengerClass", 8),
        En1545.Bitmap(En1545.I("ContractStartDate", 14), En1545.I("ContractEndDate", 14)),
        En1545.I("ContractStatus", 8), extra,
    )

    private fun data(more: Boolean) = En1545.Bitmap(
        *(
            listOf(
                En1545.Seq(En1545.I("ContractOrigin1", 16), En1545.I("ContractVia1", 16), En1545.I("ContractDestination1", 16)),
                En1545.Seq(En1545.I("ContractOrigin2", 16), En1545.I("ContractDestination2", 16)),
                En1545.I("ContractZones", 16),
                En1545.Seq(En1545.I("ContractSaleDate", 14), En1545.I("ContractSaleDevice", 16), En1545.I("ContractSaleAgent", 8)),
                En1545.Seq(En1545.I("ContractPayMethod", 11), En1545.I("ContractPriceAmount", 16), En1545.I("ContractReceiptDelivered", 1)),
                En1545.I("ContractPassengerTotal", 6),
                En1545.Seq(En1545.I("ContractEndPeriod", 14), En1545.I("ContractSoldPeriod", 6)),
                En1545.Seq(En1545.I("ContractSold", 8), En1545.I("ContractDebitSold", 5)),
                En1545.I("ContractVehicleClassAllowed", 4),
                En1545.I("ContractLinked", 5),
            ) + if (more) listOf(
                En1545.I("ContractStartTime", 11), En1545.I("ContractEndTime", 11), En1545.I("ContractEndInhibitionDate", 14),
                En1545.I("ContractValidityLimitDate", 14), En1545.I("ContractGeoLine", 28), En1545.I("ContractJourneys", 16),
                En1545.I("ContractSaleSecureDevice", 32),
            ) else emptyList()
            ).toTypedArray(),
    )

    private val CONTRACT_20 = common(data(false))
    private val CONTRACT_46 = common(data(true))
    private val CONTRACT_OTHER = common(En1545.I("ContractData", 0))

    private fun contractFields(type: Int) = when (type) {
        0xFF -> CONTRACT_FF
        0x20 -> CONTRACT_20
        0x46 -> CONTRACT_46
        else -> CONTRACT_OTHER
    }

    fun networkName(id: Int): String? = NETWORKS[id]?.name
    fun isIntercode(env: ByteArray): Boolean = env.size >= 5 && (En1545.bits(env, 13, 24).toInt() shr 12) == 0x250

    fun mode(code: Int): TransportMode? = when (code shr 4) {
        1 -> TransportMode.Bus; 2 -> TransportMode.Coach; 3 -> TransportMode.Metro; 4 -> TransportMode.Tram; 5 -> TransportMode.Train
        6 -> TransportMode.Ferry; 8 -> TransportMode.Parking; 9 -> TransportMode.Taxi; 11 -> TransportMode.TopUp; 0 -> null
        else -> TransportMode.Other
    }

    fun kind(code: Int): TransportEventKind = when (code and 0xF) {
        1 -> TransportEventKind.Entry; 2 -> TransportEventKind.Exit; 6 -> TransportEventKind.TransferEntry; 7 -> TransportEventKind.TransferExit
        4 -> TransportEventKind.Inspection; 13 -> TransportEventKind.TopUp; 9 -> TransportEventKind.Cancelled
        else -> TransportEventKind.Other
    }

    /** Paris metro and RER stations are numbered by sector: "sector/station", as the RATP writes them. */
    private fun location(network: Int, mode: TransportMode?, id: Int?): String? {
        if (id == null || id == 0) return null
        return if (network == NAVIGO && (mode == TransportMode.Metro || mode == TransportMode.Tram || mode == TransportMode.Train)) "${id shr 9}/${(id shr 4) and 0x1F}" else id.toString()
    }

    internal fun event(b: ByteArray, network: Int, special: Boolean): TransportEvent? {
        if (b.all { it == 0.toByte() }) return null
        val p = En1545.parse(b, EVENT)
        val at = En1545.dateTime(p.int("EventDate"), p.int("EventTime")) ?: return null
        val code = p.int("EventCode") ?: 0
        val mode = mode(code)
        return TransportEvent(
            at, mode, kind(code), p.int("EventRouteNumber"), location(p.int("EventNetworkId") ?: network, mode, p.int("EventLocationId")),
            p.int("EventVehicleId")?.takeIf { it != 0 }, p.int("EventContractPointer")?.takeIf { it != 0 }, special,
        )
    }

    internal fun contract(b: ByteArray, slot: Int, type: Int, network: Int, counter: Int?): TransportContract? {
        if (b.all { it == 0.toByte() }) return null
        val p = En1545.parse(b, contractFields(type))
        val net = p.int("ContractNetworkId") ?: network
        val tariff = p.int("ContractTariff") ?: 0
        val sold = p.int("ContractSold") ?: 0
        val debit = p.int("ContractDebitSold") ?: 0
        val journeys = p.int("ContractJourneys") ?: 0
        // Ticket books count down on the contract's counter: in units of one trip's debit, or in trips (Navigo keeps
        // them in the top bits).
        val (left, total) = when {
            sold != 0 && debit != 0 -> counter?.div(debit) to sold / debit
            journeys != 0 && net == NAVIGO -> counter?.shr(18) to (journeys and 0xFFF)
            journeys != 0 -> counter to journeys
            else -> null to null
        }
        val zones = p.int("ContractZones")?.takeIf { it != 0 }?.let { mask -> (0 until 16).filter { (mask shr it) and 1 == 1 }.map { it + 1 } }?.let { z ->
            if (z.size > 1 && z.last() - z.first() == z.size - 1) "${z.first()}–${z.last()}" else z.joinToString(", ")
        }
        return TransportContract(
            slot, tariff, if (net == NAVIGO) NAVIGO_PRODUCTS[tariff] else null,
            En1545.date(p.int("ContractStartDate")), En1545.date(p.int("ContractEndDate")), En1545.date(p.int("ContractSaleDate")),
            p.int("ContractPriceAmount")?.takeIf { it != 0 }, left, total, zones, p.int("ContractStatus"),
        )
    }

    private fun ok(r: ByteArray) = r.size >= 2 && r[r.size - 2] == 0x90.toByte() && r[r.size - 1] == 0x00.toByte()

    /** Record [rec] of short file [sfi], with the ISO class and, for first-generation cards, Calypso's 0x94. */
    private fun record(io: Apdu, sfi: Int, rec: Int, cla: IntArray): ByteArray? {
        for ((k, c) in cla.withIndex()) {
            val r = runCatching { io.send(byteArrayOf(c.toByte(), 0xB2.toByte(), rec.toByte(), ((sfi shl 3) or 4).toByte(), 0x1D)) }.getOrNull() ?: return null
            if (ok(r)) { if (k > 0) cla.reverse(); return r.copyOfRange(0, r.size - 2) }
            // Wrong length: the card says the right one.
            if (r.size == 2 && r[0] == 0x6C.toByte()) {
                val r2 = runCatching { io.send(byteArrayOf(c.toByte(), 0xB2.toByte(), rec.toByte(), ((sfi shl 3) or 4).toByte(), r[1])) }.getOrNull() ?: return null
                if (ok(r2)) return r2.copyOfRange(0, r2.size - 2)
            }
            // Class not supported: try the other one.
            if (!(r.size == 2 && r[0] == 0x6E.toByte())) return null
        }
        return null
    }

    /** Reads the card; null when no Calypso application answers. */
    fun read(io: Apdu): TransportCard? {
        val selected = AIDS.any { aid ->
            runCatching { io.send(byteArrayOf(0x00, 0xA4.toByte(), 0x04, 0x00, aid.size.toByte()) + aid + byteArrayOf(0x00)) }.getOrNull()?.let(::ok) == true
        }
        if (!selected) return null
        val cla = intArrayOf(0x00, 0x94)
        val files = HashMap<Pair<Int, Int>, ByteArray>()
        fun rec(sfi: Int, n: Int) = files.getOrPut(sfi to n) { record(io, sfi, n, cla) ?: ByteArray(0) }.takeIf { it.isNotEmpty() }
        val env = rec(SFI_ENVIRONMENT, 1) ?: return null
        val icc = rec(SFI_ICC, 1)
        val contracts = (1..4).map { rec(SFI_CONTRACTS, it) }
        return decode(
            env, icc, rec(SFI_CONTRACT_LIST, 1), contracts, (1..3).mapNotNull { rec(SFI_EVENTS, it) }, (1..3).mapNotNull { rec(SFI_SPECIAL_EVENTS, it) },
            rec(SFI_COUNTERS, 1), SFI_OWN_COUNTERS.map { rec(it, 1) },
        )
    }

    /** The card from its records (split from [read] so it can be tested on recorded data). */
    fun decode(
        env: ByteArray, icc: ByteArray?, contractList: ByteArray?, contracts: List<ByteArray?>, events: List<ByteArray>, specials: List<ByteArray>,
        counters: ByteArray?, ownCounters: List<ByteArray?>,
    ): TransportCard {
        val intercode = isIntercode(env)
        val p = if (intercode) En1545.parse(env, ENV_HOLDER) else En1545.Parsed()
        val network = if (env.size >= 5) En1545.bits(env, 13, 24).toInt() else 0
        fun counter(slot: Int): Int? {
            counters?.takeIf { it.size >= 3 * slot }?.let { c -> return En1545.bits(c, 24 * (slot - 1), 24).toInt() }
            return ownCounters.getOrNull(slot - 1)?.takeIf { it.size >= 3 }?.let { En1545.bits(it, 0, 24).toInt() }
        }
        val out = ArrayList<TransportContract>()
        if (intercode) {
            val done = HashSet<Int>()
            val list = contractList?.let { En1545.parse(it, CONTRACT_LIST) }
            if (list != null) for (i in 0 until 4) {
                val ptr = list.int("ListPointer", i) ?: continue
                if (ptr == 0 || ptr > contracts.size) continue
                val type = ((list.int("ListTariff", i) ?: 0) shr 4) and 0xFF
                contracts[ptr - 1]?.let { b -> contract(b, ptr, type, network, counter(ptr))?.let { out += it; done += ptr } }
            }
            contracts.forEachIndexed { k, b ->
                // Without the list, a contract's format is guessed as the full one (0xFF), the most common.
                if (b != null && (k + 1) !in done) contract(b, k + 1, 0xFF, network, counter(k + 1))?.let { out += it }
            }
        }
        val serial = icc?.let { d ->
            fun long(off: Int) = if (d.size >= off + 4) En1545.bits(d, off * 8, 32) else 0L
            when {
                network == 0x250502 && d.size >= 26 -> NfcChips.hex(d.copyOfRange(20, 26), "").substring(1, 11)
                long(16) != 0L -> long(16).toString()
                long(0) != 0L -> long(0).toString()
                else -> null
            }
        }
        val ev = if (intercode) (events.mapNotNull { event(it, network, false) } + specials.mapNotNull { event(it, network, true) }).sortedByDescending { it.at } else emptyList()
        return TransportCard(
            network, NETWORKS[network]?.name, NETWORKS[network]?.region, intercode, serial,
            En1545.date(p.int("EnvValidityEndDate")),
            personalised = p.strings["HolderSurname"]?.isNotBlank() == true || (p.int("HolderBirthDate") ?: 0) != 0,
            cardType = p.int("HolderCardType"),
            contracts = out, events = ev,
        )
    }
}
