package com.example.peleng

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.sqrt

/** Result of fitting the antenna beam to a sweep. Bearings are raw (true north, no offset). */
class BearingFit(
    val bearing: Double,
    val sigma: Double,
    /** Half-power beamwidth in degrees, or NaN when the sweep did not cover both flanks. */
    val hpbw: Double,
    val peakSnr: Double,
    /** True when one flank was never swept, so the centre is a guess. */
    val partial: Boolean,
    /** Compass/processing lag seen as the CW-vs-CCW disagreement, degrees (0 if unknown). */
    val lag: Double,
)

/**
 * The record of one point: the strongest SNR seen in each 2-degree bin of
 * heading, kept separately for clockwise and counter-clockwise turning so the
 * lag between the compass and the receiver can be measured and cancelled.
 */
class Sweep(val nb: Int = 180) {
    val all = FloatArray(nb) { Float.NaN }
    val cw = FloatArray(nb) { Float.NaN }
    val ccw = FloatArray(nb) { Float.NaN }
    val step = 360.0 / nb

    private var lastHeading = Double.NaN
    private var lastT = 0L
    var rate = 0.0       // smoothed turn rate, deg/s, + = clockwise
        private set
    var samples = 0
        private set

    @Synchronized
    fun add(tNanos: Long, heading: Double, snr: Float) {
        if (!lastHeading.isNaN()) {
            val dt = (tNanos - lastT) / 1e9
            if (dt > 0.001 && dt < 2.0) {
                val r = Geo.angDiff(heading, lastHeading) / dt
                rate = rate * 0.6 + r * 0.4
            }
        }
        lastHeading = heading
        lastT = tNanos
        val i = floor(Geo.norm360(heading) / step).toInt().coerceIn(0, nb - 1)
        samples++
        put(all, i, snr)
        if (rate > 4.0) put(cw, i, snr) else if (rate < -4.0) put(ccw, i, snr)
    }

    private fun put(a: FloatArray, i: Int, v: Float) {
        if (a[i].isNaN() || v > a[i]) a[i] = v
    }

    @Synchronized
    fun copy(): Sweep {
        val s = Sweep(nb)
        System.arraycopy(all, 0, s.all, 0, nb)
        System.arraycopy(cw, 0, s.cw, 0, nb)
        System.arraycopy(ccw, 0, s.ccw, 0, nb)
        s.rate = rate
        s.samples = samples
        return s
    }

    @Synchronized
    fun clear() {
        all.fill(Float.NaN); cw.fill(Float.NaN); ccw.fill(Float.NaN)
        lastHeading = Double.NaN
        rate = 0.0
        samples = 0
    }

    fun fit(): BearingFit? {
        val a = Fit.fit(all, step) ?: return null
        val c = Fit.fit(cw, step)
        val w = Fit.fit(ccw, step)
        if (c != null && w != null && abs(Geo.angDiff(c.bearing, w.bearing)) < 25.0) {
            // Turning one way the peak appears late, turning the other way it appears
            // early, by the same amount. The mean of the two is the lag-free bearing.
            val d = Geo.angDiff(c.bearing, w.bearing)
            val mid = Geo.norm360(w.bearing + d / 2)
            val sg = sqrt(c.sigma * c.sigma + w.sigma * w.sigma) / 2.0
            return BearingFit(mid, max(1.5, sg), a.hpbw, a.peakSnr, a.partial && c.partial && w.partial, d / 2)
        }
        return a
    }

    companion object {
        fun fromArrays(all: FloatArray, cw: FloatArray, ccw: FloatArray): Sweep {
            val s = Sweep(all.size)
            System.arraycopy(all, 0, s.all, 0, all.size)
            System.arraycopy(cw, 0, s.cw, 0, cw.size)
            System.arraycopy(ccw, 0, s.ccw, 0, ccw.size)
            return s
        }
    }
}

object Fit {
    private const val MIN_SNR = 3.0

    /**
     * Beam centre from the flanks, not the peak. A Yagi's top is flat and noisy,
     * its sides are steep: the midpoint of the -3 dB and -6 dB crossings and a
     * parabola through the top region are averaged (median), and their
     * disagreement feeds the uncertainty.
     */
    fun fit(v: FloatArray, step: Double): BearingFit? {
        val n = v.size
        fun at(i: Int) = v[((i % n) + n) % n]

        // 1-2-1 smoothing, skipping unswept bins.
        val s = FloatArray(n)
        for (i in 0 until n) {
            if (v[i].isNaN()) { s[i] = Float.NaN; continue }
            var sum = 2f * v[i]
            var w = 2f
            val l = at(i - 1)
            val r = at(i + 1)
            if (!l.isNaN()) { sum += l; w += 1f }
            if (!r.isNaN()) { sum += r; w += 1f }
            s[i] = sum / w
        }
        fun sm(i: Int) = s[((i % n) + n) % n]

        var p = -1
        for (i in 0 until n) if (!s[i].isNaN() && (p < 0 || s[i] > s[p])) p = i
        if (p < 0) return null
        val peak = s[p].toDouble()
        if (peak < MIN_SNR) return null

        val maxSteps = (50.0 / step).toInt()
        // Offset in bins from p to the crossing of (peak - drop) on one side, or NaN if unswept.
        fun cross(drop: Double, dir: Int): Double {
            val level = peak - drop
            for (j in 1..maxSteps) {
                val cur = sm(p + dir * j)
                if (cur.isNaN()) return Double.NaN
                if (cur < level) {
                    val prev = sm(p + dir * (j - 1)).toDouble()
                    val frac = (prev - level) / (prev - cur)
                    return dir * ((j - 1) + frac)
                }
            }
            return Double.NaN
        }

        val r3 = cross(3.0, +1)
        val l3 = cross(3.0, -1)
        val r6 = cross(6.0, +1)
        val l6 = cross(6.0, -1)
        val cands = ArrayList<Double>(3)
        if (!r3.isNaN() && !l3.isNaN()) cands.add((r3 + l3) / 2)
        if (!r6.isNaN() && !l6.isNaN()) cands.add((r6 + l6) / 2)

        // Parabola through the top region, in dB.
        val half = (if (!r6.isNaN() && !l6.isNaN()) (r6 - l6) / 2 else 5.0).coerceIn(3.0, 10.0).toInt()
        var sw = 0.0; var sx = 0.0; var sx2 = 0.0; var sx3 = 0.0; var sx4 = 0.0
        var sy = 0.0; var sxy = 0.0; var sx2y = 0.0
        var cnt = 0
        for (j in -half..half) {
            val y = at(p + j)
            if (y.isNaN() || y < peak - 7.0) continue
            val x = j.toDouble()
            sw += 1; sx += x; sx2 += x * x; sx3 += x * x * x; sx4 += x * x * x * x
            sy += y; sxy += x * y; sx2y += x * x * y
            cnt++
        }
        var k = Double.NaN // curvature in dB per bin^2
        if (cnt >= 5) {
            val sol = solve3(
                doubleArrayOf(sw, sx, sx2, sx, sx2, sx3, sx2, sx3, sx4),
                doubleArrayOf(sy, sxy, sx2y),
            )
            if (sol != null && sol[2] < 0) {
                val c = -sol[1] / (2 * sol[2])
                if (abs(c) <= 6.0) {
                    cands.add(c)
                    k = -sol[2]
                }
            }
        }

        val centre: Double
        var spread = 0.0
        if (cands.isEmpty()) {
            centre = 0.0
        } else {
            cands.sort()
            centre = if (cands.size == 2) (cands[0] + cands[1]) / 2 else cands[cands.size / 2]
            spread = cands.last() - cands.first()
        }

        val both = !r3.isNaN() && !l3.isNaN()
        val hpbw = when {
            both -> (r3 - l3) * step
            !k.isNaN() -> 2.0 * sqrt(3.0 / (k / (step * step)))
            else -> Double.NaN
        }
        val snrLin = Math.pow(10.0, peak / 10.0)
        val hp = if (hpbw.isNaN()) 60.0 else hpbw
        var sigma = max(1.5, hp / (2.3 * sqrt(2.0 * snrLin)))
        if (!both) sigma = max(5.0, sigma * 2.0)
        sigma = sqrt(sigma * sigma + (spread * step / 2).let { it * it })

        val bearing = Geo.norm360((p + centre + 0.5) * step)
        return BearingFit(bearing, sigma, hpbw, peak, !both, 0.0)
    }

    private fun solve3(a: DoubleArray, b: DoubleArray): DoubleArray? {
        val m = a.copyOf()
        val r = b.copyOf()
        for (c in 0 until 3) {
            var piv = c
            for (i in c + 1 until 3) if (abs(m[i * 3 + c]) > abs(m[piv * 3 + c])) piv = i
            if (abs(m[piv * 3 + c]) < 1e-9) return null
            if (piv != c) {
                for (j in 0 until 3) { val t = m[c * 3 + j]; m[c * 3 + j] = m[piv * 3 + j]; m[piv * 3 + j] = t }
                val t = r[c]; r[c] = r[piv]; r[piv] = t
            }
            for (i in c + 1 until 3) {
                val f = m[i * 3 + c] / m[c * 3 + c]
                for (j in c until 3) m[i * 3 + j] -= f * m[c * 3 + j]
                r[i] -= f * r[c]
            }
        }
        val x = DoubleArray(3)
        for (i in 2 downTo 0) {
            var sum = r[i]
            for (j in i + 1 until 3) sum -= m[i * 3 + j] * x[j]
            x[i] = sum / m[i * 3 + i]
        }
        return x
    }

    @Suppress("unused")
    private val pi = PI
}
