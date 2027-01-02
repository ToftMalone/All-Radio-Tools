package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * One HFDL burst read as a whole. HF brings it over by two or more paths some milliseconds (several symbols) apart,
 * each fading and turning about once a second: an equaliser that learns on the way is always late. Here all that is
 * known of the burst serves every part of it:
 * - the channel, up to [MAX_TAPS] taps half a symbol apart, is followed forwards and back (a Kalman smoother) from the
 *   preamble, the probes and what is known of the data so far;
 * - each block of 30 data symbols is solved at once for the least error, the known symbols on both sides taken out;
 * - where a static crash covers it, samples far stronger than the burst explains count for less;
 * - the code is read with soft outputs ([HfdlCode]), from which the next round knows the symbols better.
 * A clear burst is read in the first round, one at the limit in [ROUNDS] at most.
 */
internal class HfdlBurst {
    private val code = HfdlCode()
    private var syms = 0
    private var pieces = 0

    // The samples every half symbol, the first symbol of A1 at [y0].
    private var yr = DoubleArray(0); private var yi = DoubleArray(0); private var y0 = 0
    // The symbols as far as they are known, [EDGE] more on both sides: their mean, and how far they may be from it.
    private var sr = DoubleArray(0); private var si = DoubleArray(0); private var sv = DoubleArray(0)
    // The waveform they make, every half symbol.
    private var wr = DoubleArray(0); private var wi = DoubleArray(0); private var wv = DoubleArray(0)

    private var k = 0
    private val lag = IntArray(MAX_TAPS)
    private val power = DoubleArray(MAX_TAPS)
    private var noise = 1.0
    // What a static crash adds to the noise of each sample from the first symbol of A1 on, 0 nearly everywhere.
    private var extra = DoubleArray(0)
    // What of each sample is left unexplained, and how much of it is expected.
    private var left = DoubleArray(0); private var due = DoubleArray(0)
    private val seen = DoubleArray(2 * REACH + 1)
    // The taps piece by piece: expected from the piece before, then with its samples; the lower half of each covariance
    // (of the first its inverse).
    private var er = DoubleArray(0); private var ei = DoubleArray(0)
    private var mr = DoubleArray(0); private var mi = DoubleArray(0)
    private var pr = DoubleArray(0); private var pi = DoubleArray(0)
    private var cr = DoubleArray(0); private var ci = DoubleArray(0)
    private val gr = DoubleArray(MAX_TAPS); private val gi = DoubleArray(MAX_TAPS)
    private val vr = DoubleArray(MAX_TAPS); private val vi = DoubleArray(MAX_TAPS)
    private val ur = DoubleArray(MAX_TAPS); private val ui = DoubleArray(MAX_TAPS)

    // One block of data: the channel's autocorrelation by half symbols, then by symbols; the system and its solution.
    private val acr = DoubleArray(4 * REACH + 1); private val aci = DoubleArray(4 * REACH + 1)
    private val hr = DoubleArray(SPAN + 1); private val hi = DoubleArray(SPAN + 1)
    private val lr = DoubleArray(N * N); private val li = DoubleArray(N * N)
    private val qr = DoubleArray(N * N); private val qi = DoubleArray(N * N)
    private val br = DoubleArray(N); private val bi = DoubleArray(N)
    private var energy = 0.0

    private var xr = 0.0; private var xi = 0.0; private var xv = 1.0

    /** The signal over the noise of the burst read last, dB for one symbol. */
    var snrDb = Double.NaN; private set

    /**
     * The messages of the burst sent at rate [m1], from its samples every half symbol, [re] and [im] (turned a little on
     * the way), its first symbol at [at]; null when no check sequence is right.
     */
    fun read(m1: Int, re: DoubleArray, im: DoubleArray, at: Int, base: HfdlMessage): List<HfdlMessage>? {
        val rate = Hfdl.rate(m1); val bps = rate.bitsPerSym; val data = rate.blocks * Hfdl.DATA_LEN
        yr = re; yi = im; y0 = at
        syms = Hfdl.burstSyms(m1); pieces = HEAD + 2 * rate.blocks
        known(m1, rate.blocks)
        loud()
        if (!paths()) return null
        waveform()
        // First what the known symbols tell: the channel, how much it still turns, the noise, the power of each tap.
        room()
        follow(); unturn(); follow(); noise = residue(); powers(); crashes()
        val scr = Hfdl.scrambler(data)
        val soft = FloatArray(data * bps); val all = FloatArray(soft.size)
        val ar = DoubleArray(data); val ai = DoubleArray(data); val av = DoubleArray(data) { 1.0 }
        var best: List<HfdlMessage>? = null; var most = -1
        for (round in 0 until ROUNDS) {
            follow(); noise = residue(); crashes()
            energy = 0.0
            for (b in 0 until rate.blocks) solve(b, bps, scr, ar, ai, av, soft)
            snrDb = 10 * log10(energy / rate.blocks / noise)
            val msgs = Hfdl.parse(code.decode(m1, soft, all), base.copy(snrDb = snrDb))
            val good = msgs?.count { it.kind != HfdlMessage.Kind.Bad } ?: -1
            if (good > most) { most = good; best = msgs }
            if (msgs != null && good == msgs.size || round == ROUNDS - 1) break
            // What the code says of each symbol: for the blocks without what they said of it themselves.
            for (s in 0 until data) {
                symbol(bps, all, soft, s * bps)
                ar[s] = xr * scr[s]; ai[s] = xi * scr[s]; av[s] = xv
                symbol(bps, all, null, s * bps)
                val i = EDGE + Hfdl.PRE_LEN + Hfdl.BLOCK_LEN * (s / N) + s % N
                sr[i] = xr * scr[s]; si[i] = xi * scr[s]; sv[i] = xv
            }
            waveform()
        }
        return best
    }

    /** The symbols nobody has to guess: the end of the prekey, the preamble, the probes, nothing after the burst. */
    private fun known(m1: Int, blocks: Int) {
        val n = syms + 2 * EDGE
        if (sr.size < n) {
            sr = DoubleArray(n); si = DoubleArray(n); sv = DoubleArray(n)
            wr = DoubleArray(2 * n); wi = DoubleArray(2 * n); wv = DoubleArray(2 * n)
            extra = DoubleArray(2 * n); left = DoubleArray(2 * n); due = DoubleArray(2 * n)
        }
        sr.fill(0.0); si.fill(0.0); sv.fill(0.0)
        for (i in -EDGE until 0) sr[EDGE + i] = Hfdl.T[(Hfdl.PREKEY + i) % Hfdl.T_LEN].toDouble()
        val pre = Hfdl.preamble(m1)
        for (i in pre.indices) sr[EDGE + i] = pre[i].toDouble()
        for (b in 0 until blocks) {
            val i = EDGE + Hfdl.PRE_LEN + Hfdl.BLOCK_LEN * b
            sv.fill(1.0, i, i + N)
            for (j in 0 until Hfdl.T_LEN) sr[i + N + j] = Hfdl.T[j].toDouble()
        }
    }

    private fun waveform() {
        val n = syms + 2 * EDGE
        for (i in 0 until n) {
            wr[2 * i] = sr[i]; wi[2 * i] = si[i]; wv[2 * i] = sv[i]
            var a = 0.0; var b = 0.0; var v = 0.0
            for (j in max(0, i - 2)..min(n - 1, i + 3)) {
                val h = RC[abs(2 * (j - i) - 1)]
                a += h * sr[j]; b += h * si[j]; v += h * h * sv[j]
            }
            wr[2 * i + 1] = a; wi[2 * i + 1] = b; wv[2 * i + 1] = v
        }
    }

    /**
     * Before anything is known of the channel: a crash is what stands 8 dB over the burst's usual power for 2.5 ms.
     * [due] holds what brings it down to that power, for [paths].
     */
    private fun loud() {
        val n = 2 * syms
        for (i in 0 until n) { val x = yr[y0 + i]; val y = yi[y0 + i]; left[i] = x * x + y * y }
        around(left, n)
        val usual = left.copyOf(n).also { it.sort() }[n / 2]
        for (i in 0 until n) extra[i] = if (left[i] > 6 * usual) left[i] - usual else 0.0
        for (i in 0 until n) due[i] = if (extra[i] > 0) usual / left[i] else 1.0
    }

    /** Then from what the channel and the symbols, as far as they are known, leave unexplained. */
    private fun crashes() {
        val n = 2 * syms
        for (t in 0 until pieces) {
            val m = t * k; val o = t * k * k
            var sure = noise
            for (a in 0 until k) sure += cr[o + a * k + a]
            for (i in 2 * start(t) until 2 * start(t + 1)) {
                var x = -yr[y0 + i]; var y = -yi[y0 + i]; var v = sure
                for (a in 0 until k) {
                    val j = 2 * EDGE + i - lag[a]; val p = mr[m + a]; val q = mi[m + a]
                    x += p * wr[j] - q * wi[j]; y += p * wi[j] + q * wr[j]; v += (p * p + q * q) * wv[j]
                }
                left[i] = x * x + y * y; due[i] = v
            }
        }
        around(left, n); around(due, n)
        for (i in 0 until n) extra[i] = if (left[i] > 3 * due[i]) left[i] - due[i] else 0.0
    }

    /** Each of the [n] values of [a] becomes the mean of the nine around it. */
    private fun around(a: DoubleArray, n: Int) {
        val last = DoubleArray(9); var sum = 0.0
        for (i in 0 until n + 4) {
            val v = if (i < n) a[i] else 0.0
            sum += v - last[i % 9]; last[i % 9] = v
            if (i >= 4) a[i - 4] = max(0.0, sum) / 9
        }
    }

    /** The power of the samples [l] half symbols behind the [n] known symbols from [from], taken against those. */
    private fun met(from: Int, n: Int, l: Int): Double {
        var a = 0.0; var b = 0.0
        for (i in from until from + n) { val s = sr[EDGE + i]; val n = 2 * i + l; a += s * due[n] * yr[y0 + n]; b += s * due[n] * yi[y0 + n] }
        return (a * a + b * b) / (n.toDouble() * n)
    }

    /**
     * The taps: the four sequences of the preamble against the samples, every half symbol up to 4.4 ms either way. Kept
     * over a hundredth of the strongest and twice what noise gives; the noise, where no path comes any more. Crashes are
     * brought down to the usual power first.
     */
    private fun paths(): Boolean {
        var far = 0.0
        for (l in REACH + 2..REACH + 24) far += met(Hfdl.A_LEN, Hfdl.A_LEN, l) + met(Hfdl.A_LEN, Hfdl.A_LEN, -l)
        far /= 46
        var top = 0.0
        for (l in -REACH..REACH) {
            val v = (met(13, 114, l) + met(127, 127, l) + met(262, 127, l) + met(411, 120, l)) / 4 - far
            seen[l + REACH] = v; top = max(top, v)
        }
        k = 0
        val least = max(0.01 * top, 2 * far)
        for (l in -REACH..REACH) {
            val v = 1.5 * seen[l + REACH]
            if (v <= 1.5 * least) continue
            if (k == MAX_TAPS) { // the weakest makes room
                var w = 0
                for (a in 1 until k) if (power[a] < power[w]) w = a
                if (power[w] >= v) continue
                for (a in w until k - 1) { lag[a] = lag[a + 1]; power[a] = power[a + 1] }
                k--
            }
            lag[k] = l; power[k++] = v
        }
        noise = max(far * Hfdl.A_LEN, 0.005 * top)
        return k > 0
    }

    /** Where piece [t] starts: [HEAD] in the preamble, then the data and the probe of each block. */
    private fun start(t: Int) = if (t < HEAD) t * Hfdl.PRE_LEN / HEAD
        else Hfdl.PRE_LEN + Hfdl.BLOCK_LEN * ((t - HEAD) / 2) + (if ((t - HEAD) and 1 == 0) 0 else Hfdl.DATA_LEN)

    private fun room() {
        val a = pieces * k; val b = a * k
        if (er.size < a) { er = DoubleArray(a); ei = DoubleArray(a); mr = DoubleArray(a); mi = DoubleArray(a) }
        if (pr.size < b) { pr = DoubleArray(b); pi = DoubleArray(b); cr = DoubleArray(b); ci = DoubleArray(b) }
    }

    /**
     * The taps in every piece of some 22 symbols (12 ms), from the samples of all of them. Each sample weighs by the
     * noise and by what is not known of the symbols it holds; neighbours share part of their noise (hence 0.675).
     */
    private fun follow() {
        val kk = k * k
        for (t in 0 until pieces) {
            val o = t * kk; val m = t * k
            for (a in 0 until k) {
                for (b in 0..a) {
                    val c = o + a * k + b
                    if (t == 0) { pr[c] = 0.0; pi[c] = 0.0 } else { pr[c] = (1 - DRIFT) * cr[c - kk]; pi[c] = (1 - DRIFT) * ci[c - kk] }
                }
                pr[o + a * k + a] += if (t == 0) power[a] else DRIFT * power[a]
                er[m + a] = if (t == 0) 0.0 else KEEP * mr[m - k + a]
                ei[m + a] = if (t == 0) 0.0 else KEEP * mi[m - k + a]
            }
            invert(pr, pi, o)
            System.arraycopy(pr, o, cr, o, kk); System.arraycopy(pi, o, ci, o, kk)
            times(pr, pi, o, er, ei, m, vr, vi, 0)
            for (n in 2 * start(t) until 2 * start(t + 1)) {
                var unknown = 0.0
                for (a in 0 until k) { val j = 2 * EDGE + n - lag[a]; gr[a] = wr[j]; gi[a] = wi[j]; unknown += power[a] * wv[j] }
                val w = 0.675 / (noise + extra[n] + unknown); val x = yr[y0 + n]; val y = yi[y0 + n]
                for (a in 0 until k) {
                    val p = gr[a] * w; val q = gi[a] * w
                    if (p == 0.0 && q == 0.0) continue
                    vr[a] += p * x + q * y; vi[a] += p * y - q * x
                    val row = o + a * k
                    for (b in 0..a) { cr[row + b] += p * gr[b] + q * gi[b]; ci[row + b] += p * gi[b] - q * gr[b] }
                }
            }
            invert(cr, ci, o)
            times(cr, ci, o, vr, vi, 0, mr, mi, m)
        }
        for (t in pieces - 2 downTo 0) {
            val m = t * k
            for (a in 0 until k) { vr[a] = mr[m + k + a] - er[m + k + a]; vi[a] = mi[m + k + a] - ei[m + k + a] }
            times(pr, pi, (t + 1) * kk, vr, vi, 0, ur, ui, 0)
            times(cr, ci, t * kk, ur, ui, 0, vr, vi, 0)
            for (a in 0 until k) { mr[m + a] += KEEP * vr[a]; mi[m + a] += KEEP * vi[a] }
        }
    }

    /** The turn of the whole channel from piece to piece: what was left of the carrier's offset, taken out. */
    private fun unturn() {
        var a = 0.0; var b = 0.0; var far = 0.0
        for (t in 0 until pieces - 1) {
            for (i in t * k until t * k + k) {
                a += mr[i + k] * mr[i] + mi[i + k] * mi[i]; b += mi[i + k] * mr[i] - mr[i + k] * mi[i]
            }
            far += start(t + 2) - start(t) // twice the way from the middle of one to the middle of the next, in symbols
        }
        val f = atan2(b, a) / (far / (pieces - 1))
        for (n in 0 until y0 + 2 * syms) {
            val c = cos(f * (n - y0)); val s = sin(f * (n - y0)); val x = yr[n]; val y = yi[n]
            yr[n] = x * c + y * s; yi[n] = y * c - x * s
        }
    }

    /** The noise: what the channel leaves of the samples that hold known symbols only, away from the crashes. */
    private fun residue(): Double {
        var left = 0.0; var heard = 0.0; var c = 0; var all = 0; var total = 0.0
        for (a in 0 until k) total += power[a]
        for (t in 0 until pieces) {
            if (t >= HEAD && (t - HEAD) and 1 == 0) continue
            val m = t * k
            for (n in 2 * start(t) until 2 * start(t + 1)) {
                var unknown = 0.0; var x = 0.0; var y = 0.0
                for (a in 0 until k) {
                    val j = 2 * EDGE + n - lag[a]; val p = mr[m + a]; val q = mi[m + a]
                    unknown += power[a] * wv[j]
                    x += p * wr[j] - q * wi[j]; y += p * wi[j] + q * wr[j]
                }
                heard += x * x + y * y; all++
                if (unknown < 0.05 * total && extra[n] == 0.0) { x -= yr[y0 + n]; y -= yi[y0 + n]; left += x * x + y * y; c++ }
            }
        }
        return max(1.1 * left / max(1, c), 1e-3 * heard / all)
    }

    /** Each tap's mean power over the burst. */
    private fun powers() {
        var top = 0.0
        for (a in 0 until k) {
            var p = 0.0
            for (t in 0 until pieces) { val x = mr[t * k + a]; val y = mi[t * k + a]; p += x * x + y * y + 0.5 * cr[t * k * k + a * k + a] }
            power[a] = p / pieces; top = max(top, power[a])
        }
        for (a in 0 until k) power[a] = max(power[a], 1e-4 * top)
    }

    /**
     * The 30 data symbols of block [b] at once, for the least error: matched to the channel, the known symbols taken
     * out, then solved with what the last round knew of them ([ar], [ai], [av]). At 300 and 600 bit/s only the real part
     * holds data: the other half of the noise and of the neighbours' echoes is left out. The bits' odds go to [soft].
     */
    private fun solve(b: Int, bps: Int, scr: IntArray, ar: DoubleArray, ai: DoubleArray, av: DoubleArray, soft: FloatArray) {
        val t = HEAD + 2 * b; val m = t * k; val o = t * k * k
        val i0 = Hfdl.PRE_LEN + Hfdl.BLOCK_LEN * b; val s0 = b * N
        val span = min(SPAN, (lag[k - 1] - lag[0]) / 2 + 3)
        // Half of what the channel may still be off by going forwards: what is left once it was followed back too.
        var off = 0.0
        acr.fill(0.0); aci.fill(0.0)
        for (p in 0 until k) for (s in 0 until k) {
            val l = 2 * REACH + lag[p] - lag[s]
            acr[l] += mr[m + p] * mr[m + s] + mi[m + p] * mi[m + s]
            aci[l] += mr[m + p] * mi[m + s] - mi[m + p] * mr[m + s]
            off += 0.5 * (if (p >= s) cr[o + p * k + s] else cr[o + s * k + p]) * RC[abs(lag[p] - lag[s])]
        }
        for (d in 0..span) {
            var x = 0.0; var y = 0.0
            for (l in acr.indices) { val h = RC[abs(2 * d + l - 2 * REACH)]; x += h * acr[l]; y += h * aci[l] }
            hr[d] = x; hi[d] = y
        }
        energy += hr[0]
        // A crash on the block counts for all of it: the interleaver has spread what is lost.
        var loss = 0.0; var heard = 1e-30
        for (p in 0 until k) {
            val v = mr[m + p] * mr[m + p] + mi[m + p] * mi[m + p]; heard += v
            for (i in 0 until N) loss += v * extra[2 * (i0 + i) + lag[p]] / N
        }
        val real = bps == 1
        val w = (if (real) 2 else 1) / (noise + loss / heard + max(0.0, off))
        for (i in 0 until N) {
            var x = 0.0; var y = 0.0
            for (p in 0 until k) {
                val j = y0 + 2 * (i0 + i) + lag[p]
                x += mr[m + p] * yr[j] + mi[m + p] * yi[j]; y += mr[m + p] * yi[j] - mi[m + p] * yr[j]
            }
            for (j in i - span..i + span) {
                if (j in 0 until N) continue
                val s = sr[EDGE + i0 + j]; val d = i - j
                x -= hr[abs(d)] * s; y -= (if (d >= 0) hi[d] else -hi[-d]) * s
            }
            br[i] = x * w + ar[s0 + i] / av[s0 + i]; bi[i] = if (real) 0.0 else y * w + ai[s0 + i] / av[s0 + i]
        }
        // L L* = the channel's autocorrelation over the noise, and what is known of each symbol; then both ways.
        for (i in 0 until N) for (j in max(0, i - span)..i) {
            val d = i - j
            var x = hr[d] * w; var y = if (real) 0.0 else hi[d] * w
            if (d == 0) x += 1 / av[s0 + i]
            for (e in max(0, i - span) until j) {
                val p = lr[N * i + e]; val q = li[N * i + e]; val f = lr[N * j + e]; val g = li[N * j + e]
                x -= p * f + q * g; y -= q * f - p * g
            }
            if (d == 0) { lr[N * i + i] = 1 / sqrt(max(x, 1e-12)); li[N * i + i] = 0.0 }
            else { val v = lr[N * j + j]; lr[N * i + j] = x * v; li[N * i + j] = y * v }
        }
        for (i in 0 until N) {
            var x = br[i]; var y = bi[i]
            for (e in max(0, i - span) until i) { val p = lr[N * i + e]; val q = li[N * i + e]; x -= p * br[e] - q * bi[e]; y -= p * bi[e] + q * br[e] }
            br[i] = x * lr[N * i + i]; bi[i] = y * lr[N * i + i]
        }
        for (i in N - 1 downTo 0) {
            var x = br[i]; var y = bi[i]
            for (e in i + 1..min(N - 1, i + span)) { val p = lr[N * e + i]; val q = li[N * e + i]; x -= p * br[e] + q * bi[e]; y -= p * bi[e] - q * br[e] }
            br[i] = x * lr[N * i + i]; bi[i] = y * lr[N * i + i]
        }
        // The error left on each symbol, from the inverse of L; without what was known of it before, its bits.
        for (j in 0 until N) {
            qr[N * j + j] = lr[N * j + j]; qi[N * j + j] = 0.0
            var v = qr[N * j + j] * qr[N * j + j]
            for (i in j + 1 until N) {
                var x = 0.0; var y = 0.0
                for (e in max(j, i - span) until i) {
                    val p = lr[N * i + e]; val q = li[N * i + e]; val f = qr[N * e + j]; val g = qi[N * e + j]
                    x -= p * f - q * g; y -= p * g + q * f
                }
                x *= lr[N * i + i]; y *= lr[N * i + i]
                qr[N * i + j] = x; qi[N * i + j] = y; v += x * x + y * y
            }
            val s = s0 + j
            val sure = max(1 / v - 1 / av[s], 1e-9)
            val x = (br[j] / v - ar[s] / av[s]) / sure * scr[s]; val y = (bi[j] / v - ai[s] / av[s]) / sure * scr[s]
            Hfdl.softBits(bps, Z(x.toFloat(), y.toFloat()), (if (real) 0.5 * sure else sure).toFloat(), soft, s * bps)
        }
    }

    /** What the odds of its bits, [all] less [own], make of a symbol: its mean and how far it may be from it. */
    private fun symbol(bps: Int, all: FloatArray, own: FloatArray?, at: Int) {
        xr = 0.0; xi = 0.0
        if (bps == 1) xr = half(all, own, at)
        else for (v in 0 until (1 shl bps)) {
            var p = 1.0
            for (q in 0 until bps) { val h = 0.5 * half(all, own, at + q); p *= if ((v shr q) and 1 == 0) 0.5 + h else 0.5 - h }
            val z = Hfdl.psk(bps, v)
            xr += p * z.re; xi += p * z.im
        }
        xv = (1 - xr * xr - xi * xi).coerceIn(1e-3, 1.0)
    }

    /** The mean of one bit sent as ±1. The best path alone makes the code too sure of itself: three quarters are taken. */
    private fun half(all: FloatArray, own: FloatArray?, at: Int): Double =
        tanh(0.5 * ((all[at] - (own?.get(at) ?: 0f)) * 0.75f).coerceIn(-20f, 20f))

    /** [or], [oi] from [oo] on: the vector [x], [y] from [xo] on through the Hermitian matrix whose lower half is at [o]. */
    private fun times(a: DoubleArray, b: DoubleArray, o: Int, x: DoubleArray, y: DoubleArray, xo: Int, or: DoubleArray, oi: DoubleArray, oo: Int) {
        for (i in 0 until k) { or[oo + i] = 0.0; oi[oo + i] = 0.0 }
        for (i in 0 until k) {
            val p = x[xo + i]; val q = y[xo + i]; val row = o + i * k
            var s = a[row + i] * p; var t = a[row + i] * q
            for (j in 0 until i) {
                val c = a[row + j]; val d = b[row + j]; val f = x[xo + j]; val g = y[xo + j]
                s += c * f - d * g; t += c * g + d * f
                or[oo + j] += c * p + d * q; oi[oo + j] += c * q - d * p
            }
            or[oo + i] += s; oi[oo + i] += t
        }
    }

    /** The inverse of a Hermitian matrix in its place, the lower half of it at [o]: swept by each pivot in turn. */
    private fun invert(a: DoubleArray, b: DoubleArray, o: Int) {
        for (c in 0 until k) {
            val d = 1 / a[o + c * k + c]
            for (i in 0 until k) {
                if (i >= c) { gr[i] = a[o + i * k + c]; gi[i] = b[o + i * k + c] } else { gr[i] = a[o + c * k + i]; gi[i] = -b[o + c * k + i] }
            }
            for (i in 0 until k) {
                if (i == c) continue
                val x = gr[i] * d; val y = gi[i] * d; val row = o + i * k
                for (j in 0..i) { a[row + j] -= x * gr[j] + y * gi[j]; b[row + j] -= y * gr[j] - x * gi[j] }
                if (i > c) { a[row + c] = x; b[row + c] = y } else { a[o + c * k + i] = x; b[o + c * k + i] = -y }
            }
            a[o + c * k + c] = -d
        }
        for (i in 0 until k) for (j in 0..i) { a[o + i * k + j] = -a[o + i * k + j]; b[o + i * k + j] = -b[o + i * k + j] }
    }

    private companion object {
        const val ROUNDS = 5
        const val MAX_TAPS = 14
        /** Half symbols either way a path is looked for. */
        const val REACH = 16
        const val EDGE = 32
        const val HEAD = 24
        const val N = Hfdl.DATA_LEN
        /** Symbols two paths may mix: never past the 15 of a probe. */
        const val SPAN = 14
        /** How much of a tap's power is new from one piece to the next: fading of 1 to 2 Hz. */
        const val DRIFT = 0.01
        val KEEP = sqrt(1 - DRIFT)
        /** The raised cosine the two root-raised-cosine filters make, every half symbol. */
        val RC = DoubleArray(2 * SPAN + 2 * REACH + 1) { i ->
            val t = i / 2.0; val a = Hfdl.RRC_ALPHA
            if (i == 0) 1.0 else sin(PI * t) / (PI * t) * cos(PI * a * t) / (1 - 4 * a * a * t * t)
        }
    }
}

/**
 * HFDL's convolutional code read with soft outputs (the best path through each bit, forwards and back): the bits the
 * Viterbi algorithm would give, and for every bit sent how sure the code is of it.
 */
internal class HfdlCode {
    private var soft = FloatArray(0)
    private var said = FloatArray(0)
    /** The best path to each state before each bit. */
    private var ahead = FloatArray(0)
    private var back = FloatArray(64); private var next = FloatArray(64)

    /**
     * The octets of a burst of rate [m1] from the odds of its bits in the order they were sent ([chan], positive = 0);
     * [all]: what the code makes of the odds of each.
     */
    fun decode(m1: Int, chan: FloatArray, all: FloatArray): ByteArray {
        val pos = Hfdl.interleave(m1); val times = if (Hfdl.rate(m1).quarter) 2 else 1
        val bits = pos.size / times / 2
        if (soft.size < 2 * bits) { soft = FloatArray(2 * bits); said = FloatArray(2 * bits); ahead = FloatArray((bits + 1) * 64) }
        // Half of each, as the best path counts them once for and once against; at 300 bit/s every bit is sent twice.
        soft.fill(0f)
        for (j in pos.indices) soft[j / times] += 0.5f * chan[pos[j]]
        ahead.fill(-1e9f, 0, 64); ahead[0] = 0f
        for (t in 0 until bits) {
            val a = soft[2 * t]; val b = soft[2 * t + 1]; val o = 64 * t
            var top = -1e30f
            for (s in 0 until 64) {
                // The two states before differ by their oldest bit, which turns both outputs over.
                val g = SIGN0[s] * a + SIGN1[s] * b
                val x = ahead[o + (s shr 1)] + g; val y = ahead[o + (s shr 1) + 32] - g
                val v = if (x > y) x else y
                ahead[o + 64 + s] = v
                if (v > top) top = v
            }
            for (s in o + 64 until o + 128) ahead[s] -= top
        }
        val out = ByteArray(Hfdl.payloadOctets(m1))
        back.fill(0f)
        for (t in bits - 1 downTo 0) {
            val a = soft[2 * t]; val b = soft[2 * t + 1]; val o = 64 * t
            var p0 = -1e30f; var p1 = -1e30f; var q0 = -1e30f; var q1 = -1e30f; var b0 = -1e30f; var b1 = -1e30f
            for (i in 0 until 32) {
                var n0 = -1e30f; var n1 = -1e30f
                for (s in 2 * i..2 * i + 1) {
                    val g = SIGN0[s] * a + SIGN1[s] * b
                    val u = back[s] + g; val v = back[s] - g
                    if (u > n0) n0 = u
                    if (v > n1) n1 = v
                    val x = ahead[o + i] + u; val y = ahead[o + i + 32] + v
                    if (SIGN0[s] > 0) { if (x > p0) p0 = x; if (y > p1) p1 = y } else { if (x > p1) p1 = x; if (y > p0) p0 = y }
                    if (SIGN1[s] > 0) { if (x > q0) q0 = x; if (y > q1) q1 = y } else { if (x > q1) q1 = x; if (y > q0) q0 = y }
                    val z = if (x > y) x else y
                    if (s and 1 == 0) { if (z > b0) b0 = z } else if (z > b1) b1 = z
                }
                next[i] = n0; next[i + 32] = n1
            }
            said[2 * t] = p0 - p1; said[2 * t + 1] = q0 - q1
            if (b1 > b0 && t / 8 < out.size) out[t / 8] = (out[t / 8].toInt() or (1 shl (t and 7))).toByte()
            var top = -1e30f
            for (s in 0 until 64) if (next[s] > top) top = next[s]
            for (s in 0 until 64) next[s] -= top
            val x = back; back = next; next = x
        }
        for (j in pos.indices) all[pos[j]] = said[j / times]
        return out
    }

    private companion object {
        /** What a bit entering on each state makes of both outputs, as ±1 (positive = 0). */
        val SIGN0 = FloatArray(64) { if (Hfdl.OUT0[it] != 0) -1f else 1f }
        val SIGN1 = FloatArray(64) { if (Hfdl.OUT1[it] != 0) -1f else 1f }
    }
}
