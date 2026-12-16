package com.allnetworktools.data.osnma

import kotlin.math.abs
import kotlin.math.roundToLong

/** Navigation Message Authentication Status, from the NMA header. */
enum class NmaStatus { Reserved, Test, Operational, DontUse }

/** Chain and Public Key Status, from the NMA header. */
enum class ChainStatus { Reserved, Nominal, EndOfChain, ChainRevoked, NewPublicKey, PublicKeyRevoked, NewMerkleTree, AlertMessage }

/**
 * A DSM-KROOT: the root key of a TESLA chain and how the chain works, signed with the Galileo public key [pkid].
 * [raw] is the whole message, its blocks put back together.
 */
class DsmKroot(val raw: Bits) {
    val pkid = raw.int(4, 4)
    val cid = raw.int(8, 2)
    val hf = raw.int(12, 2)
    val mf = raw.int(14, 2)
    val ks = KeySizes.getOrElse(raw.int(16, 4)) { 0 }
    val ts = TagSizes.getOrElse(raw.int(20, 4)) { 0 }
    val maclt = raw.int(24, 8)
    val gst0 = Gst(raw.int(36, 12), raw.int(48, 8) * 3600)
    val alpha: Bits = raw.sub(56, 48)
    val kroot: Bits? = if (ks > 0 && 104 + ks <= raw.size) raw.sub(104, ks) else null

    /** Checks the padding and the ECDSA signature over the NMA header and the chain's fields. */
    fun verify(nmaHeader: Bits, key: OsnmaPublicKey): Boolean {
        if (kroot == null || ts == 0) return false
        val dsLen = if (key.type == 3) 1056 else 512
        val padLen = raw.size - 104 - ks - dsLen
        if (padLen !in 0..256) return false
        val m = nmaHeader + raw.sub(8, 96 + ks)
        val ds = raw.sub(104 + ks, dsLen)
        if (Bits.of(OsnmaCrypto.sha256((m + ds).bytes()), 0, padLen) != raw.sub(104 + ks + dsLen, padLen)) return false
        return OsnmaCrypto.ecdsaVerify(key.type, key.point, m.bytes(), ds.bytes())
    }

    companion object {
        val KeySizes = listOf(96, 104, 112, 120, 128, 160, 192, 224, 256)
        val TagSizes = listOf(10, 12, 14, 16, 18, 20, 24, 28, 32, 40)
        /** Blocks of a DSM-KROOT and of a DSM-PKR, from the first 4 bits of block 0. */
        val KrootBlocks = mapOf(1 to 7, 2 to 8, 3 to 9, 4 to 10, 5 to 11, 6 to 12, 7 to 13, 8 to 14)
        val PkrBlocks = mapOf(5 to 11, 7 to 13, 8 to 14, 9 to 15, 10 to 16)
    }
}

/** The MAC look-up tables of the current ICD (one MACK per subframe, two sections: even and odd minute). */
object Maclt {
    private val tables = mapOf(
        27 to ("00S 00E 00E 00E 12S 00E" to "00S 00E 00E 04S 12S 00E"),
        28 to ("00S 00E 00E 00E 00S 00E 00E 12S 00E 00E" to "00S 00E 00E 00S 00E 00E 04S 12S 00E 00E"),
        29 to ("00S 00E 12E 00G 12S 00E" to "00S 00G 00E 04S 12S 00E"),
        31 to ("00S 00E 00E 12S 00E" to "00S 00E 00E 12S 04S"),
        32 to ("00S 00E 00G 00S 00G 05S 12S 00E 12E 00E" to "00S 00G 00E 00G 05S 00S 05E 04S 12S 00E"),
        33 to ("00S 00E 04S 00E 12S 00E" to "00S 00E 00E 12S 00E 12E"),
        34 to ("00S FLX 04S FLX 12S 00E" to "00S FLX 00E 12S 00E 12E"),
        35 to ("00S FLX 04S FLX 12S FLX" to "00S FLX FLX 12S FLX FLX"),
        36 to ("00S FLX 04S FLX 12S" to "00S FLX 00E 12S 12E"),
        37 to ("00S 00E 04S 00E 12S" to "00S 00E 00E 12S 12E"),
        38 to ("00S FLX 04S FLX 12S" to "00S FLX FLX 12S FLX"),
        39 to ("00S FLX 04S FLX" to "00S FLX 00E 12S"),
        40 to ("00S 00E 04S 12S" to "00S 00E 00E 12E"),
        41 to ("00S FLX 04S FLX" to "00S FLX FLX 12S"),
    )

    /** The slots of a MACK sent at [tow] (subframe start), or null for an unknown table. */
    fun slots(id: Int, tow: Int): List<String>? = tables[id]?.let { (even, odd) -> (if (tow % 60 == 0) even else odd).split(' ') }

    /** Whether a tag fits a fixed slot: its ADKD, and whose data it covers (S: the sender, E: Galileo, G: GPS). */
    fun fits(slot: String, prnD: Int, prnA: Int, adkd: Int): Boolean {
        if (slot.substring(0, 2).toInt() != adkd) return false
        return when (slot[2]) {
            'S' -> prnD == prnA || prnD == 255
            'E' -> prnD in 1..36 || prnD == 255
            'G' -> prnD in 64..95
            else -> false
        }
    }
}

/** How far one satellite got: whether it sends OSNMA, and what was authenticated about it. */
data class OsnmaSat(
    val svid: Int,
    val sendsOsnma: Boolean?,
    /** Tags that authenticated this satellite's ephemeris and clock (ADKD 0 and 12) and its time parameters (ADKD 4). */
    val navOk: Int,
    val timeOk: Int,
    val fails: Int,
    val lastOk: Gst?,
    /** Satellites whose tags vouched for this one, itself included. */
    val vouchedBy: Set<Int>,
)

/** The overall verdict, most serious first. */
enum class OsnmaVerdict { Alert, Suspect, Unverified, Authentic, KeyOk, Collecting, Waiting }

/** Where the authentication stands, step by step. */
data class OsnmaReport(
    val pages: Int = 0,
    val badPages: Int = 0,
    val gst: Gst? = null,
    /** Signal time minus the phone's clock, s; OSNMA needs them within [Osnma.ClockToleranceS] of each other. */
    val clockOffsetS: Double? = null,
    /**
     * [clockOffsetS] was read on keys the TESLA chain has just verified, whose time a spoofer cannot move ahead,
     * rather than on the time the pages claim, which anyone can forge.
     */
    val clockChecked: Boolean = false,
    val nmaStatus: NmaStatus? = null,
    val chainId: Int? = null,
    val chainStatus: ChainStatus? = null,
    /** The public key in use, and whether it came over the air (checked against the Merkle root) or built in. */
    val publicKeyId: Int? = null,
    val publicKeyFromSignal: Boolean = false,
    val publicKeyMissing: Int? = null,
    /** DSM-KROOT blocks gathered so far (of how many), and its signature. */
    val krootBlocks: Int = 0,
    val krootTotal: Int? = null,
    val krootVerified: Boolean = false,
    val krootFailed: Int = 0,
    val keySize: Int? = null,
    val tagSize: Int? = null,
    val maclt: Int? = null,
    val keysOk: Int = 0,
    val keysFailed: Int = 0,
    val lastKey: Gst? = null,
    val tagsOk: Int = 0,
    val tagsFailed: Int = 0,
    /** Tags that matched but reached the phone when their key may already have been out: they prove nothing. */
    val tagsLate: Int = 0,
    val macseqFailed: Int = 0,
    val alert: Boolean = false,
    val satellites: List<OsnmaSat> = emptyList(),
) {
    val started: Boolean get() = pages > 0
    /**
     * The phone's clock agrees with the signal's: without it, genuine signals replayed later than the keys'
     * disclosure would pass every check, so nothing can be called authentic.
     */
    val clockSynced: Boolean get() = clockChecked && clockOffsetS.let { it != null && abs(it) <= Osnma.ClockToleranceS }

    val verdict: OsnmaVerdict get() = when {
        alert -> OsnmaVerdict.Alert
        tagsFailed > 0 -> OsnmaVerdict.Suspect
        tagsOk + tagsLate > 0 && !clockSynced -> OsnmaVerdict.Unverified
        tagsOk > 0 -> OsnmaVerdict.Authentic
        krootVerified -> OsnmaVerdict.KeyOk
        started -> OsnmaVerdict.Collecting
        else -> OsnmaVerdict.Waiting
    }
}

/**
 * Galileo OSNMA, the authentication of the navigation message: checks that the ephemerides, clocks and time the
 * Galileo satellites broadcast really come from Galileo, not from a spoofer.
 *
 * Four links: a public key known in advance (or sent over the air and checked against the Merkle root) signs the
 * root key of a TESLA chain (DSM-KROOT, spread over the HKROOT bits of many subframes); each subframe then discloses
 * the next key of the chain, which hashes down to the root; and each key, once disclosed, checks the tags (truncated
 * MACs) sent 30 s earlier over the navigation data. A spoofer cannot forge a tag before the key that makes it is out,
 * so a tag only counts when the phone's own clock shows it arrived before that key was disclosed (the loose time
 * synchronisation of TESLA): a replay of the genuine signal a while later would otherwise pass.
 */
class Osnma(private val anchors: TrustAnchors = TrustAnchors.Galileo) {
    /** [phoneS]: when the page reached the phone, by the phone's own clock (GST seconds), null if unknown. */
    private class Arrival(val svid: Int, val page: InavPage, val atMs: Long, val phoneS: Double?)
    private class Anchor(val gst: Gst, val atMs: Long)
    private class Subframe(val svid: Int, val gst: Gst) {
        val fields = arrayOfNulls<Bits>(15)
        val phoneS = arrayOfNulls<Double>(15)
    }
    private class Collect {
        val blocks = HashMap<Int, Bits>()
        var total: Int? = null
        val headers = LinkedHashSet<Bits>()
    }
    private class Tag(
        val prnD: Int, val prnA: Int, val adkd: Int, val cop: Int, val ctr: Int, val tag: Bits, val sf: Gst, val nmas: Bits,
        val tag0: Boolean, val keyIndex: Int, val receivedS: Double?,
    )
    private class Macseq(val prnA: Int, val sf: Gst, val value: Int, val flx: List<Tag>, val keyIndex: Int)
    private class StoredMack(val prnA: Int, val sf: Gst, val chunks: List<Bits?>, val phoneS: List<Double?>, val nmas: Bits?, val cid: Int?)
    private class SatState {
        var sendsOsnma: Boolean? = null
        var navOk = 0
        var timeOk = 0
        var fails = 0
        var lastOk: Gst? = null
        val vouchedBy = HashSet<Int>()
        val nav = SatNav()
    }

    private class TeslaChain(val d: DsmKroot) {
        private val alpha = d.alpha.bytes()
        var lastIndex = 0
            private set
        private var lastKey: ByteArray = d.kroot!!.bytes()
        val tags = ArrayList<Tag>()
        val macseqs = ArrayList<Macseq>()

        fun gstOf(index: Int) = d.gst0 + (30L * index - 30)
        fun indexOf(sf: Gst) = Math.floorDiv(sf - d.gst0, 30L).toInt() + 1
        /** Where a MACK's tags end and its key begins, in bits. */
        val keyFrom = (480 - d.ks) / (d.ts + 16) * (d.ts + 16)
        /** When key [index] starts going out (GST seconds): the start of the page that carries its first bits. */
        fun disclosedAt(index: Int) = gstOf(index).seconds + 2L * (keyFrom / 32)
        private fun previous(key: ByteArray, index: Int): ByteArray? =
            OsnmaCrypto.hash(d.hf, key + gstOf(index - 1).bits.bytes() + alpha)?.copyOf(d.ks / 8)

        /** True when [key] hashes down to the last checked key, false when it does not, null when it cannot be told. */
        fun add(index: Int, key: ByteArray): Boolean? {
            if (index < 1) return null
            if (index <= lastIndex) return keyAt(index)?.contentEquals(key)
            if (index - lastIndex > MaxHashes) return null
            var k = key
            var i = index
            while (i > lastIndex) {
                k = previous(k, i) ?: return null
                i--
            }
            if (!k.contentEquals(lastKey)) return false
            lastIndex = index
            lastKey = key
            return true
        }

        fun keyAt(index: Int): ByteArray? {
            if (index !in 0..lastIndex || lastIndex - index > MaxHashes) return null
            var k = lastKey
            var i = lastIndex
            while (i > index) {
                k = previous(k, i) ?: return null
                i--
            }
            return k
        }
    }

    private var anchor: Anchor? = null
    private val lastOf = HashMap<Int, Pair<Gst, Long>>()
    private val pending = HashMap<Int, ArrayList<Arrival>>()
    private val padVotes = IntArray(2)
    private val waiting = ArrayDeque<Arrival>()
    private val open = HashMap<Int, Subframe>()
    private val sats = HashMap<Int, SatState>()
    private val dsms = HashMap<Int, Collect>()
    private val doneDsms = HashSet<Bits>()
    private val publicKeys = HashMap<Int, OsnmaPublicKey>().apply { anchors.keys.forEach { put(it.id, it) } }
    private val keysFromSignal = HashSet<Int>()
    private val waitingKroots = ArrayList<Pair<Bits, List<Bits>>>()
    private val chains = HashMap<Int, TeslaChain>()
    private val storedMacks = ArrayDeque<StoredMack>()
    private var lastHeader: Bits? = null

    private var pages = 0
    private var badPages = 0
    private var clockOffsetS: Double? = null
    /** Recent (steady time, clock offset) readings: a page the chip held back looks late, the freshest tells. */
    private val offsets = ArrayDeque<Pair<Long, Double>>()
    /**
     * (phone time, offset) read on each verified key: the end of its last page, by the authenticated time of its
     * subframe, minus when that page reached the phone. A key only exists once Galileo discloses it, so no forged
     * or replayed page can make the signal look earlier than it is; a page the chip held back only looks later.
     */
    private val keyOffsets = ArrayDeque<Pair<Double, Double>>()
    /** The phone's time on the latest page, GST seconds, null when it is unknown. */
    private var phoneNowS: Double? = null
    private var krootFailed = 0
    private var publicKeyMissing: Int? = null
    private var keysOk = 0
    private var keysFailed = 0
    private var lastKey: Gst? = null
    private var tagsOk = 0
    private var tagsFailed = 0
    private var tagsLate = 0
    private var macseqFailed = 0
    private var alertMessage = false
    private var lastGst: Gst? = null

    /**
     * A Galileo I/NAV page as Android gives it; false when it cannot be read. Pages that check in one layout only
     * tell which padding the chip uses; once that is clear, only pages read that way are kept.
     */
    fun androidPage(svid: Int, data: ByteArray, atMs: Long, phoneUtcMs: Long? = null): Boolean {
        val all = InavPage.androidLayouts(data)
        if (all.size == 1) padVotes[all[0].first / 4]++
        val pad = when {
            padVotes[0] >= 5 && padVotes[0] > 3 * padVotes[1] -> 0
            padVotes[1] >= 5 && padVotes[1] > 3 * padVotes[0] -> 4
            else -> null
        }
        val p = (if (pad != null) all.firstOrNull { it.first == pad } else all.singleOrNull())?.second ?: run { badPages++; return false }
        page(svid, p, atMs, phoneUtcMs)
        return true
    }

    /** A page received at [atMs] (a steady clock, ms) from satellite [svid]; [phoneUtcMs] is the phone's own time. */
    fun page(svid: Int, page: InavPage, atMs: Long, phoneUtcMs: Long? = null) {
        if (!page.crcOk) { badPages++; return }
        if (page.isAlert) return
        pages++
        page.time?.let { anchorWith(it, atMs, phoneUtcMs) }
        val arrival = Arrival(svid, page, atMs, phoneUtcMs?.let { phoneGstSeconds(it) })
        phoneNowS = arrival.phoneS
        if (anchor == null) {
            waiting.addLast(arrival)
            while (waiting.size > 600) waiting.removeFirst()
            return
        }
        while (waiting.isNotEmpty()) arrive(waiting.removeFirst())
        arrive(arrival)
    }

    // ---- Time ---------------------------------------------------------------------------------------------------

    /** Pages last 2 s and are sent in step by every satellite: a page's time follows from the last one that told it. */
    private fun gstAt(atMs: Long): Gst {
        val a = anchor!!
        return a.gst + 2 * ((atMs - a.atMs) / 2000.0).roundToLong()
    }

    /**
     * Times one satellite's pages. Most carry their own time; the few in between wait for the next one that does,
     * and when they came page after page, take the times just before it (a chip may hand pages over in bursts,
     * when their arrival tells little). Pages that came apart are timed from when they arrived.
     */
    private fun arrive(a: Arrival) {
        val run = pending.getOrPut(a.svid) { ArrayList() }
        val own = a.page.time?.let { (wn, tow) -> Gst(wn ?: gstAt(a.atMs).wn, tow) }
        if (own == null) {
            val prevAt = run.lastOrNull()?.atMs ?: lastOf[a.svid]?.second
            if (run.isNotEmpty() && (prevAt == null || a.atMs - prevAt !in 0..Steady)) flush(a.svid)
            run += a
            if (run.size > 6) flush(a.svid)
            return
        }
        val n = run.size
        val steady = n > 0 && (run + a).zipWithNext().all { (x, y) -> y.atMs - x.atMs in 0..Steady } &&
            run.withIndex().all { (i, p) -> abs(gstAt(p.atMs) - (own + -2L * (n - i))) <= 64 }
        if (steady) {
            run.forEachIndexed { i, p -> timedAt(p, own + -2L * (n - i)) }
            run.clear()
        } else {
            flush(a.svid)
        }
        timedAt(a, own)
    }

    /** Times the waiting pages of a satellite: after its last timed page when they follow it closely, else by arrival. */
    private fun flush(svid: Int) {
        val run = pending[svid] ?: return
        run.forEach { p ->
            val prev = lastOf[svid]
            val est = gstAt(p.atMs)
            timedAt(p, if (prev != null && p.atMs - prev.second in 0..Steady && abs(est - (prev.first + 2)) <= 64) prev.first + 2 else est)
        }
        run.clear()
    }

    private fun timedAt(p: Arrival, gst: Gst) {
        lastOf[p.svid] = gst to p.atMs
        timed(p.svid, p.page, gst, p.phoneS)
    }

    private fun anchorWith(time: Pair<Int?, Int>, atMs: Long, phoneUtcMs: Long?) {
        val (wnField, tow) = time
        val prev = anchor
        val wn = wnField ?: prev?.let { p ->
            val guess = p.gst + ((atMs - p.atMs) / 1000.0).roundToLong()
            when {
                guess.tow - tow > Gst.Week / 2 -> guess.wn + 1
                tow - guess.tow > Gst.Week / 2 -> guess.wn - 1
                else -> guess.wn
            }
        } ?: return
        val gst = Gst(wn, tow)
        anchor = Anchor(gst, atMs)
        lastGst = maxOf(lastGst ?: gst, gst)
        // The page ends about a second after the time it carries. A chip may hand pages over up to a subframe late:
        // the least late of the last half minute shows the clocks' gap. Nothing authenticates that time: it is only
        // shown until verified keys give the gap (keyOffsets), and never decides the verdict.
        if (phoneUtcMs == null) {
            offsets.clear()
            clockOffsetS = null
            return
        }
        offsets.addLast(atMs to (gst.seconds + 1) - phoneGstSeconds(phoneUtcMs))
        while (offsets.first().first < atMs - 32_000 || offsets.first().first > atMs) offsets.removeFirst()
        clockOffsetS = offsets.maxOf { it.second }
    }

    // ---- Pages into subframes -----------------------------------------------------------------------------------

    private fun timed(svid: Int, page: InavPage, gst: Gst, phoneS: Double?) {
        lastGst = maxOf(lastGst ?: gst, gst)
        val sat = sats.getOrPut(svid) { SatState() }
        sat.nav.add(page.wordType, page.word, gst.seconds)
        val sf = gst.subframe
        val cur = open[svid]
        // A late page from a subframe already left behind is not put back.
        if (cur != null && sf < cur.gst) return
        if (cur != null && sf > cur.gst) {
            open.remove(svid)
            process(cur)
        }
        val buf = open.getOrPut(svid) { Subframe(svid, sf) }
        val index = (gst.tow % 30) / 2
        buf.fields[index] = page.osnma
        buf.phoneS[index] = phoneS
        if (index == 14) {
            open.remove(svid)
            process(buf)
        }
        expire()
    }

    private fun process(sf: Subframe) {
        val f = sf.fields
        val present = f.filterNotNull()
        if (present.isEmpty()) return
        val sat = sats.getOrPut(sf.svid) { SatState() }
        if (present.all { it.isZero }) {
            if (sat.sendsOsnma == null) sat.sendsOsnma = false
            return
        }
        sat.sendsOsnma = true
        val header = f[0]?.sub(0, 8)
        if (header != null) lastHeader = header
        val dsmHeader = f[1]?.sub(0, 8)
        if (dsmHeader != null && (2..14).all { f[it] != null }) {
            dsmBlock(dsmHeader.int(0, 4), dsmHeader.int(4, 4), Bits.concat((2..14).map { f[it]!!.sub(0, 8) }), header ?: lastHeader)
        }
        val h = header ?: lastHeader
        mack(StoredMack(sf.svid, sf.gst, f.map { it?.sub(8, 32) }, sf.phoneS.toList(), h?.sub(0, 2), h?.int(2, 2)))
    }

    // ---- Digital signature messages -----------------------------------------------------------------------------

    private fun dsmBlock(id: Int, bid: Int, block: Bits, header: Bits?) {
        val d = dsms.getOrPut(id) { Collect() }
        if (d.blocks[bid]?.let { it != block } == true) {
            d.blocks.clear(); d.total = null; d.headers.clear()
        }
        d.blocks[bid] = block
        header?.let { d.headers += it }
        if (bid == 0) d.total = (if (id < 12) DsmKroot.KrootBlocks else DsmKroot.PkrBlocks)[block.int(0, 4)]
        val total = d.total ?: return
        if ((0 until total).any { it !in d.blocks }) return
        val raw = Bits.concat((0 until total).map { d.blocks[it]!! })
        if (!doneDsms.add(raw)) return
        if (id < 12) kroot(raw, d.headers.toList()) else pkr(raw)
    }

    private fun kroot(raw: Bits, headers: List<Bits>) {
        val d = DsmKroot(raw)
        val key = publicKeys[d.pkid]
        if (key == null) {
            publicKeyMissing = d.pkid
            waitingKroots += raw to headers
            doneDsms.remove(raw)
            return
        }
        if (headers.none { d.verify(it, key) }) {
            krootFailed++
            return
        }
        val old = chains[d.cid]
        if (old != null && old.d.kroot == d.kroot && old.d.gst0 == d.gst0) return
        chains[d.cid] = TeslaChain(d)
        // MACKs heard before the chain was known can now be checked.
        storedMacks.toList().also { storedMacks.clear() }.forEach { mack(it) }
    }

    private fun pkr(raw: Bits) {
        if (raw.size < 1040) return
        val mid = raw.int(4, 4)
        val itn = (0 until 4).map { raw.sub(8 + it * 256, 256).bytes() }
        val type = raw.int(1032, 4)
        val id = raw.int(1036, 4)
        val len = when (type) {
            1 -> 264
            3 -> 536
            4 -> raw.size - 1040
            else -> return
        }
        if (1040 + len > raw.size) return
        val leaf = raw.sub(1032, 8 + len)
        val root = OsnmaCrypto.merkleRoot(leaf.bytes(), mid, itn)
        if (!root.contentEquals(anchors.merkleRoot)) return
        val padLen = raw.size - 1040 - len
        if (padLen > 256 || Bits.of(OsnmaCrypto.sha256(root + leaf.bytes()), 0, padLen) != raw.sub(1040 + len, padLen)) return
        if (type == 4) {
            // OSNMA Alert Message, signed by the Merkle tree: stop trusting OSNMA.
            alertMessage = true
            return
        }
        publicKeys[id] = OsnmaPublicKey(id, type, raw.sub(1040, len).bytes())
        keysFromSignal += id
        if (publicKeyMissing == id) publicKeyMissing = null
        waitingKroots.toList().also { waitingKroots.clear() }.forEach { (r, h) -> kroot(r, h) }
    }

    // ---- MACK: tags and keys ------------------------------------------------------------------------------------

    private fun mack(m: StoredMack) {
        val chain = m.cid?.let { chains[it] }
        if (chain == null) {
            storedMacks.addLast(m)
            while (storedMacks.size > 400) storedMacks.removeFirst()
            return
        }
        val ks = chain.d.ks
        val ts = chain.d.ts
        val unit = ts + 16
        val nt = (480 - ks) / unit
        fun bitsAt(from: Int, len: Int): Bits? {
            val first = from / 32
            val last = (from + len - 1) / 32
            if ((first..last).any { m.chunks[it] == null }) return null
            return Bits.concat((first..last).map { m.chunks[it]!! }).sub(from - first * 32, len)
        }
        /** When the pages carrying these bits had all reached the phone, by its clock. */
        fun receivedAt(from: Int, len: Int): Double? = (from / 32..(from + len - 1) / 32).map { m.phoneS[it] ?: return null }.max()
        bitsAt(nt * unit, ks)?.let { key ->
            val index = chain.indexOf(m.sf)
            when (chain.add(index, key.bytes())) {
                true -> {
                    keysOk++
                    lastKey = maxOf(lastKey ?: m.sf, m.sf)
                    receivedAt(nt * unit, ks)?.let { at ->
                        keyOffsets.addLast(at to chain.gstOf(index).seconds + 2.0 * ((nt * unit + ks - 1) / 32 + 1) - at)
                        while (keyOffsets.size > 200) keyOffsets.removeFirst()
                    }
                }
                false -> keysFailed++
                null -> Unit
            }
        }
        val nmas = m.nmas
        if (nmas != null) {
            val slots = Maclt.slots(chain.d.maclt, m.sf.tow)
            val flx = ArrayList<Tag?>()
            var macseq: Int? = null
            val base = chain.indexOf(m.sf)
            for (t in 0 until nt) {
                val slot = slots?.getOrNull(t)
                val b = bitsAt(t * unit, unit)
                if (b == null) {
                    if (slot == "FLX") flx += null
                    continue
                }
                val prnD = if (t == 0) m.prnA else b.int(ts, 8)
                val adkd = if (t == 0) 0 else b.int(ts + 8, 4)
                if (t == 0) macseq = b.int(ts, 12)
                val tag = Tag(
                    prnD, m.prnA, adkd, b.int(ts + 12, 4), t + 1, b.sub(0, ts), m.sf, nmas, t == 0, base + if (adkd == 12) 11 else 1,
                    receivedAt(t * unit, unit),
                )
                when {
                    slot == "FLX" -> flx += tag
                    slot != null && Maclt.fits(slot, prnD, m.prnA, adkd) -> schedule(chain, tag)
                    slots == null && t == 0 -> schedule(chain, tag)
                }
            }
            if (flx.isNotEmpty() && macseq != null && flx.all { it != null }) {
                chain.macseqs += Macseq(m.prnA, m.sf, macseq, flx.filterNotNull(), base + 1)
            }
        }
        resolve(chain)
    }

    /** Dummy tags (cut-off point 0) and tags for data this receiver cannot hold are skipped. */
    private fun schedule(chain: TeslaChain, tag: Tag) {
        if (tag.cop == 0 || tag.adkd !in setOf(0, 4, 12) || tag.prnD !in 1..36) return
        chain.tags += tag
    }

    private fun resolve(chain: TeslaChain) {
        chain.macseqs.toList().forEach { ms ->
            val key = chain.keyAt(ms.keyIndex) ?: return@forEach
            chain.macseqs.remove(ms)
            val m = Bits.uint(ms.prnA.toLong(), 8) + ms.sf.bits +
                Bits.concat(ms.flx.map { Bits.uint(it.prnD.toLong(), 8) + Bits.uint(it.adkd.toLong(), 4) + Bits.uint(it.cop.toLong(), 4) })
            val mac = OsnmaCrypto.mac(chain.d.mf, key, m.bytes()) ?: return@forEach
            if (Bits.of(mac, 0, 12).int(0, 12) == ms.value) ms.flx.forEach { schedule(chain, it) } else macseqFailed++
        }
        val now = lastGst
        chain.tags.toList().forEach { t ->
            val key = chain.keyAt(t.keyIndex) ?: return@forEach
            when (check(chain, t, key)) {
                true -> {
                    chain.tags.remove(t)
                    // A tag that came in once its key may have been out could have been made by anyone: it proves nothing.
                    if (!timely(chain, t)) {
                        tagsLate++
                        return@forEach
                    }
                    tagsOk++
                    val s = sats.getOrPut(t.prnD) { SatState() }
                    if (t.adkd == 4) s.timeOk++ else s.navOk++
                    s.lastOk = maxOf(s.lastOk ?: t.sf, t.sf)
                    s.vouchedBy += t.prnA
                }
                false -> {
                    chain.tags.remove(t)
                    tagsFailed++
                    sats.getOrPut(t.prnD) { SatState() }.fails++
                }
                // No data yet for that satellite: wait a little for it.
                null -> if (now != null && now - t.sf > 120 + if (t.adkd == 12) 300 else 0) chain.tags.remove(t)
            }
        }
    }

    /**
     * Whether the tag reached the phone before its key started going out, by the phone's clock, with
     * [ClockToleranceS] to spare for that clock's own error. A genuine signal replayed later fails this.
     */
    private fun timely(chain: TeslaChain, t: Tag): Boolean {
        val received = t.receivedS ?: return false
        return received + ClockToleranceS < chain.disclosedAt(t.keyIndex)
    }

    private fun check(chain: TeslaChain, t: Tag, key: ByteArray): Boolean? {
        val data = sats[t.prnD]?.nav?.candidates(t.adkd, t.sf.seconds, t.cop).orEmpty()
        if (data.isEmpty()) return null
        val head = (if (t.tag0) Bits.uint(t.prnA.toLong(), 8) else Bits.uint(t.prnD.toLong(), 8) + Bits.uint(t.prnA.toLong(), 8)) +
            t.sf.bits + Bits.uint(t.ctr.toLong(), 8) + t.nmas
        return data.any { nav ->
            val mac = OsnmaCrypto.mac(chain.d.mf, key, (head + nav).bytes()) ?: return null
            Bits.of(mac, 0, t.tag.size) == t.tag
        }
    }

    /** Drops what can no longer be completed, so that memory stays bounded on a long session. */
    private fun expire() {
        val now = lastGst ?: return
        open.values.filter { now - it.gst > 60 }.forEach { open.remove(it.svid); process(it) }
        chains.values.forEach { c ->
            c.tags.removeAll { now - it.sf > 900 }
            c.macseqs.removeAll { now - it.sf > 900 }
        }
    }

    fun report(): OsnmaReport {
        val header = lastHeader
        val chain = header?.let { chains[it.int(2, 2)] } ?: chains.values.maxByOrNull { it.lastIndex }
        val krootCollect = dsms.filterKeys { it < 12 }.values.maxByOrNull { it.blocks.size }
        val pk = chain?.d?.pkid ?: publicKeys.keys.maxOrNull()
        // The least late verified key of the last subframe or so: every satellite discloses one each 30 s.
        val now = phoneNowS
        val keyOffset = now?.let { n -> keyOffsets.filter { it.first in n - KeyOffsetWindowS..n + 5.0 }.maxOfOrNull { it.second } }
        return OsnmaReport(
            pages = pages,
            badPages = badPages,
            gst = lastGst,
            clockOffsetS = keyOffset ?: clockOffsetS,
            clockChecked = keyOffset != null,
            nmaStatus = header?.let { NmaStatus.entries[it.int(0, 2)] },
            chainId = header?.int(2, 2),
            chainStatus = header?.let { ChainStatus.entries[it.int(4, 3)] },
            publicKeyId = pk,
            publicKeyFromSignal = pk in keysFromSignal,
            publicKeyMissing = publicKeyMissing,
            krootBlocks = if (chain != null) krootCollect?.total ?: 0 else krootCollect?.blocks?.size ?: 0,
            krootTotal = krootCollect?.total,
            krootVerified = chain != null,
            krootFailed = krootFailed,
            keySize = chain?.d?.ks,
            tagSize = chain?.d?.ts,
            maclt = chain?.d?.maclt,
            keysOk = keysOk,
            keysFailed = keysFailed,
            lastKey = lastKey,
            tagsOk = tagsOk,
            tagsFailed = tagsFailed,
            tagsLate = tagsLate,
            macseqFailed = macseqFailed,
            alert = alertMessage || header != null && (header.int(0, 2) == 3 || header.int(4, 3) == 7),
            satellites = sats.entries.filter { (_, s) -> s.sendsOsnma != null || s.navOk + s.timeOk + s.fails > 0 }
                .map { (id, s) -> OsnmaSat(id, s.sendsOsnma, s.navOk, s.timeOk, s.fails, s.lastOk, s.vouchedBy.toSet()) }
                .sortedBy { it.svid },
        )
    }

    companion object {
        /** Pages of a satellite delivered at most this far apart (ms) follow each other. */
        private const val Steady = 2_600L
        /** A month of keys: the longest stretch the chain is walked down in one go. */
        private const val MaxHashes = 90_000
        private const val GpsEpochMs = 315_964_800_000L
        private const val LeapSeconds = 18
        /**
         * The most the phone's clock may be off Galileo time for a tag to count: tags must arrive this long before
         * their key goes out, and beyond it the verdict cannot be "authentic".
         */
        const val ClockToleranceS = 15.0
        /** How long a clock reading on a verified key stands, s: a key comes from each satellite every 30 s. */
        private const val KeyOffsetWindowS = 40.0

        /** The phone's clock as Galileo System Time, s (GST counts weeks from GPS week 1024). */
        fun phoneGstSeconds(utcMs: Long): Double = (utcMs - GpsEpochMs) / 1000.0 + LeapSeconds - 1024 * Gst.Week
    }
}

/** The navigation data a satellite broadcast, as the tags cover it: ephemeris and clock (ADKD 0) and time (ADKD 4). */
internal class SatNav {
    private class Block(val words: Map<Int, Bits>, val start: Long, var last: Long, var completeAt: Long?)

    private val ephemeris = ArrayList<Block>()
    private val time = ArrayList<Block>()

    fun add(wordType: Int, word: Bits, at: Long) {
        when (wordType) {
            1, 2, 4 -> put(ephemeris, wordType, word.sub(6, 120), at, true)
            3 -> put(ephemeris, 3, word.sub(6, 122), at, true)
            5 -> put(ephemeris, 5, word.sub(6, 67), at, true)
            6 -> put(time, 6, word.sub(6, 99), at, false)
            10 -> put(time, 10, word.sub(86, 42), at, false)
        }
    }

    private fun put(list: ArrayList<Block>, wt: Int, data: Bits, at: Long, eph: Boolean) {
        val cur = list.lastOrNull()
        when {
            cur != null && cur.words[wt] == data -> cur.last = maxOf(cur.last, at)
            // A set still being gathered (or changing word by word to a new issue) is filled in place.
            cur != null && cur.completeAt == null -> list[list.size - 1] = Block(cur.words + (wt to data), cur.start, maxOf(cur.last, at), null)
            else -> {
                list += Block((cur?.words ?: emptyMap()) + (wt to data), at, at, null)
                if (list.size > 6) list.removeAt(0)
            }
        }
        val b = list.last()
        val complete = if (eph) (1..5).all { it in b.words } && (1..4).map { b.words[it]!!.int(0, 10) }.distinct().size == 1
        else 6 in b.words && 10 in b.words
        if (b.completeAt == null && complete) b.completeAt = at
    }

    /**
     * The data a tag sent at subframe [sf] may cover, newest first: already broadcast before that subframe (a tag
     * vouches for the data sent before it), complete before its key was disclosed, and still broadcast within the
     * [cop] subframes before the tag.
     */
    fun candidates(adkd: Int, sf: Long, cop: Int): List<Bits> {
        val list = if (adkd == 4) time else ephemeris
        val disclosed = sf + if (adkd == 12) 330 else 30
        val from = sf - 30L * cop - 30
        return list.asReversed().filter { b -> b.start < sf && b.completeAt.let { it != null && it < disclosed } && b.last >= from }.take(4).map { b ->
            if (adkd == 4) b.words[6]!! + b.words[10]!! else Bits.concat((1..5).map { b.words[it]!! })
        }
    }
}
