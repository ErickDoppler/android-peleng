package com.example.peleng

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** One bearing line: origin, effective bearing (offset already applied) and 1-sigma in degrees. */
class Ray(val id: String, val lat: Double, val lon: Double, val brg: Double, val sigma: Double)

/** Where two rays cross, and how far along each ray that is. */
class Xing(val a: Int, val b: Int, val lat: Double, val lon: Double, val ta: Double, val tb: Double)

/** Several lines agreeing on one spot, with the fit's own uncertainty ellipse. */
class Fix(
    val lat: Double, val lon: Double, val members: Int,
    val semiMajor: Double, val semiMinor: Double, val angleDeg: Double,
)

class Solution(
    val ext: DoubleArray,        // drawn length of each ray, metres
    val xings: List<Xing>,
    val fixes: List<Fix>,
)

object Solver {
    private const val MIN_CROSS_DEG = 4.0

    fun solve(rays: List<Ray>, baseLen: Double, maxRange: Double): Solution {
        val ext = DoubleArray(rays.size) { baseLen }
        val xs = ArrayList<Xing>()
        for (i in rays.indices) for (j in i + 1 until rays.size) {
            val x = cross(rays, i, j, maxRange) ?: continue
            xs.add(x)
            ext[i] = max(ext[i], x.ta)
            ext[j] = max(ext[j], x.tb)
        }
        return Solution(ext, xs, fixes(rays, xs))
    }

    private fun cross(rays: List<Ray>, i: Int, j: Int, maxRange: Double): Xing? {
        val a = rays[i]
        val b = rays[j]
        val pb = Geo.toEn(a.lat, a.lon, b.lat, b.lon)
        val ra = Geo.rad(a.brg)
        val rb = Geo.rad(b.brg)
        val dax = sin(ra); val day = cos(ra)
        val dbx = sin(rb); val dby = cos(rb)
        val den = dax * dby - day * dbx
        if (abs(den) < sin(Geo.rad(MIN_CROSS_DEG))) return null
        val ta = (pb[0] * dby - pb[1] * dbx) / den
        val tb = (pb[0] * day - pb[1] * dax) / den
        if (ta <= 0 || tb <= 0 || ta > maxRange || tb > maxRange) return null
        val p = Geo.fromEn(a.lat, a.lon, dax * ta, day * ta)
        return Xing(i, j, p[0], p[1], ta, tb)
    }

    /** Weighted least squares over every ray passing near a crossing; needs 3 or more rays. */
    private fun fixes(rays: List<Ray>, xs: List<Xing>): List<Fix> {
        val out = ArrayList<Fix>()
        for (seed in xs) {
            val members = ArrayList<Int>()
            for (k in rays.indices) {
                val e = Geo.toEn(seed.lat, seed.lon, rays[k].lat, rays[k].lon)
                val r = sqrt(e[0] * e[0] + e[1] * e[1])
                val rb = Geo.rad(rays[k].brg)
                // distance from the seed to the ray, and it must be ahead of the origin
                val along = -(e[0] * sin(rb) + e[1] * cos(rb))
                val perp = abs(-e[0] * cos(rb) + e[1] * sin(rb))
                val gate = max(250.0, 2.5 * Geo.rad(rays[k].sigma) * r)
                if (along > 0 && perp <= gate) members.add(k)
            }
            if (members.size < 3) continue
            val fix = lsq(rays, members, seed.lat, seed.lon) ?: continue
            if (out.none { Geo.distance(it.lat, it.lon, fix.lat, fix.lon) < 300.0 && it.members >= fix.members }) {
                out.removeAll { Geo.distance(it.lat, it.lon, fix.lat, fix.lon) < 300.0 }
                out.add(fix)
            }
        }
        return out
    }

    /** Solve for the point minimising the weighted perpendicular distance to [idx] rays. */
    private fun lsq(rays: List<Ray>, idx: List<Int>, lat0: Double, lon0: Double): Fix? {
        var x = 0.0
        var y = 0.0
        var cxx = 0.0; var cxy = 0.0; var cyy = 0.0
        var chi = 1.0
        for (iter in 0 until 4) {
            var axx = 0.0; var axy = 0.0; var ayy = 0.0; var bx = 0.0; var by = 0.0
            for (k in idx) {
                val r = rays[k]
                val p = Geo.toEn(lat0, lon0, r.lat, r.lon)
                val rb = Geo.rad(r.brg)
                val nx = cos(rb); val ny = -sin(rb)        // unit normal to the bearing
                val range = max(300.0, sqrt((x - p[0]) * (x - p[0]) + (y - p[1]) * (y - p[1])))
                val sd = max(Geo.rad(r.sigma), 0.005) * range
                val w = 1.0 / (sd * sd)
                val c = nx * p[0] + ny * p[1]
                axx += w * nx * nx; axy += w * nx * ny; ayy += w * ny * ny
                bx += w * nx * c; by += w * ny * c
            }
            val det = axx * ayy - axy * axy
            if (abs(det) < 1e-18) return null
            x = (ayy * bx - axy * by) / det
            y = (axx * by - axy * bx) / det
            cxx = ayy / det; cxy = -axy / det; cyy = axx / det
            // residual chi-square
            var s = 0.0
            for (k in idx) {
                val r = rays[k]
                val p = Geo.toEn(lat0, lon0, r.lat, r.lon)
                val rb = Geo.rad(r.brg)
                val nx = cos(rb); val ny = -sin(rb)
                val range = max(300.0, sqrt((x - p[0]) * (x - p[0]) + (y - p[1]) * (y - p[1])))
                val sd = max(Geo.rad(r.sigma), 0.005) * range
                val d = nx * (x - p[0]) + ny * (y - p[1])
                s += (d / sd) * (d / sd)
            }
            chi = max(1.0, s / max(1, idx.size - 2))
        }
        // Disagreeing lines inflate the ellipse instead of being hidden.
        cxx *= chi; cxy *= chi; cyy *= chi
        val tr = cxx + cyy
        val dt = sqrt(max(0.0, (cxx - cyy) * (cxx - cyy) / 4 + cxy * cxy))
        val l1 = max(tr / 2 + dt, 0.0)
        val l2 = max(tr / 2 - dt, 0.0)
        val ang = 0.5 * atan2(2 * cxy, cxx - cyy)       // radians from east, towards north
        val k = 2.45                                    // 95 % for two dimensions
        val p = Geo.fromEn(lat0, lon0, x, y)
        return Fix(p[0], p[1], idx.size, min(k * sqrt(l1), 50_000.0), min(k * sqrt(l2), 50_000.0), Geo.deg(ang))
    }

    /**
     * How far all the compass readings are off by a common amount, found by
     * trying offsets and keeping the one where the lines agree best. Uses the
     * largest group of 3+ rays that already point at roughly one place.
     * Returns the extra offset in degrees, or null if nothing is clear enough.
     */
    fun estimateOffset(rays: List<Ray>, baseLen: Double, maxRange: Double): Double? {
        val sol = solve(rays, baseLen, maxRange)
        var bestIdx: List<Int>? = null
        for (f in sol.fixes) {
            val idx = rays.indices.filter { k ->
                val e = Geo.toEn(f.lat, f.lon, rays[k].lat, rays[k].lon)
                val rb = Geo.rad(rays[k].brg)
                val along = -(e[0] * sin(rb) + e[1] * cos(rb))
                val perp = abs(-e[0] * cos(rb) + e[1] * sin(rb))
                along > 0 && perp < max(1500.0, f.semiMajor * 2)
            }
            if (idx.size >= 3 && (bestIdx == null || idx.size > bestIdx.size)) bestIdx = idx
        }
        val idx = bestIdx ?: return null
        fun cost(d: Double): Double {
            val sub = idx.map { Ray(rays[it].id, rays[it].lat, rays[it].lon, Geo.norm360(rays[it].brg + d), rays[it].sigma) }
            val lat0 = sub.map { it.lat }.average()
            val lon0 = sub.map { it.lon }.average()
            // unweighted perpendicular least squares around a centroid is enough for a 1-D search
            var best = Double.MAX_VALUE
            var axx = 0.0; var axy = 0.0; var ayy = 0.0; var bx = 0.0; var by = 0.0
            for (r in sub) {
                val p = Geo.toEn(lat0, lon0, r.lat, r.lon)
                val rb = Geo.rad(r.brg)
                val nx = cos(rb); val ny = -sin(rb)
                val c = nx * p[0] + ny * p[1]
                axx += nx * nx; axy += nx * ny; ayy += ny * ny; bx += nx * c; by += ny * c
            }
            val det = axx * ayy - axy * axy
            if (abs(det) < 1e-9) return best
            val x = (ayy * bx - axy * by) / det
            val y = (axx * by - axy * bx) / det
            var s = 0.0
            for (r in sub) {
                val p = Geo.toEn(lat0, lon0, r.lat, r.lon)
                val rb = Geo.rad(r.brg)
                val d2 = cos(rb) * (x - p[0]) + (-sin(rb)) * (y - p[1])
                s += d2 * d2
            }
            best = s
            return best
        }
        val c0 = cost(0.0)
        var bd = 0.0
        var bc = c0
        var d = -25.0
        while (d <= 25.0) {
            val c = cost(d)
            if (c < bc) { bc = c; bd = d }
            d += 0.25
        }
        if (abs(bd) < 0.5 || bc > c0 * 0.6) return null
        return bd
    }

    @Suppress("unused")
    private val pi = PI
}
