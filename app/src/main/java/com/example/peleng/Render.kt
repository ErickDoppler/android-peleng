package com.example.peleng

import java.util.Locale
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/** Tiny GeoJSON writer, so nothing allocates a JSON tree per frame. */
class Fc {
    private val sb = StringBuilder(4096).append("{\"type\":\"FeatureCollection\",\"features\":[")
    private var first = true

    private fun f(v: Double) = String.format(Locale.US, "%.6f", v)

    private fun props(p: Array<out Pair<String, Any>>): String {
        val s = StringBuilder("{")
        for ((i, kv) in p.withIndex()) {
            if (i > 0) s.append(',')
            s.append('"').append(kv.first).append("\":")
            val v = kv.second
            if (v is String) s.append('"').append(v).append('"')
            else if (v is Double || v is Float) s.append(String.format(Locale.US, "%.3f", (v as Number).toDouble()))
            else s.append(v)
        }
        return s.append('}').toString()
    }

    private fun open() {
        if (!first) sb.append(',')
        first = false
    }

    fun line(lat1: Double, lon1: Double, lat2: Double, lon2: Double, vararg p: Pair<String, Any>) {
        open()
        sb.append("{\"type\":\"Feature\",\"properties\":").append(props(p))
            .append(",\"geometry\":{\"type\":\"LineString\",\"coordinates\":[[")
            .append(f(lon1)).append(',').append(f(lat1)).append("],[")
            .append(f(lon2)).append(',').append(f(lat2)).append("]]}}")
    }

    fun point(lat: Double, lon: Double, vararg p: Pair<String, Any>) {
        open()
        sb.append("{\"type\":\"Feature\",\"properties\":").append(props(p))
            .append(",\"geometry\":{\"type\":\"Point\",\"coordinates\":[")
            .append(f(lon)).append(',').append(f(lat)).append("]}}")
    }

    fun polygon(ring: List<DoubleArray>, vararg p: Pair<String, Any>) {
        open()
        sb.append("{\"type\":\"Feature\",\"properties\":").append(props(p))
            .append(",\"geometry\":{\"type\":\"Polygon\",\"coordinates\":[[")
        for ((i, c) in ring.withIndex()) {
            if (i > 0) sb.append(',')
            sb.append('[').append(f(c[1])).append(',').append(f(c[0])).append(']')
        }
        sb.append("]]}}")
    }

    override fun toString(): String = sb.toString() + "]}"
}

object Render {
    const val EMPTY = "{\"type\":\"FeatureCollection\",\"features\":[]}"

    private fun lerp(a: Int, b: Int, t: Double) = (a + (b - a) * t).toInt().coerceIn(0, 255)

    private fun mix(c0: Int, c1: Int, t: Double): Int {
        val r = lerp((c0 shr 16) and 255, (c1 shr 16) and 255, t)
        val g = lerp((c0 shr 8) and 255, (c1 shr 8) and 255, t)
        val b = lerp(c0 and 255, c1 and 255, t)
        return (r shl 16) or (g shl 8) or b
    }

    private fun hex(c: Int) = String.format("#%06x", c and 0xffffff)

    /** Dim heat tones for night, grey ramping into red for day. t is 0..1 relative strength. */
    fun heat(night: Boolean, t: Double): String {
        if (night) {
            val stops = intArrayOf(0x2a0a24, 0x7a1010, 0xff5a00, 0xffd23f)
            val x = t.coerceIn(0.0, 1.0) * 3
            val i = min(2, x.toInt())
            return hex(mix(stops[i], stops[i + 1], x - i))
        }
        return if (t < 0.7) hex(mix(0xc8c8c8, 0x4a4a4a, t / 0.7))
        else hex(mix(0x4a4a4a, 0xd00000, (t - 0.7) / 0.3))
    }

    /** The beam picture used both live and in a saved point's detail view. */
    fun fan(
        lat: Double, lon: Double, bins: FloatArray, offset: Double,
        bearing: Double, sigma: Double, peak: Double,
        baseLen: Double, mainLen: Double, night: Boolean, shortLen: Double = baseLen,
    ): String {
        val fc = Fc()
        val step = 360.0 / bins.size
        for (i in bins.indices) {
            val v = bins[i]
            if (v.isNaN()) continue
            // Relative to the strongest bin, and dimmed further when the strongest is itself
            // barely above the noise, so a sweep with no signal in it stays pale and short.
            val rel = ((v - (peak - 20.0)) / 20.0).coerceIn(0.0, 1.0)
            val t = rel * (peak / 10.0).coerceIn(0.25, 1.0)
            if (t < 0.06) continue
            val brg = (i + 0.5) * step + offset
            val len = shortLen * (0.25 + 0.75 * t)
            val e = Geo.dest(lat, lon, brg, len)
            // Only the main vector reaches the hot end of the ramp; these carry half its weight.
            fc.line(lat, lon, e[0], e[1],
                "c" to heat(night, t * 0.6), "w" to (1.0 + 1.4 * t), "o" to (0.15 + 0.3 * t), "z" to t, "g" to 0)
        }
        // With no fit yet (no bin 3 dB above the noise) the strongest bin is still the
        // strongest: it gets the full-length vector, so it is never shorter than set.
        var brgMain = bearing
        var lenMain = mainLen
        var sg = sigma
        if (brgMain.isNaN()) {
            var best = -1
            for (i in bins.indices) if (!bins[i].isNaN() && (best < 0 || bins[i] > bins[best])) best = i
            if (best >= 0) { brgMain = (best + 0.5) * step + offset; lenMain = baseLen; sg = 0.0 }
        }
        if (!brgMain.isNaN()) {
            if (sg > 0.0) {
                val s = Math.max(sg, 1.0)
                for (d in doubleArrayOf(-s, s)) {
                    val e = Geo.dest(lat, lon, brgMain + d, shortLen)
                    fc.line(lat, lon, e[0], e[1],
                        "c" to (if (night) "#ffd9a0" else "#222222"), "w" to 1.0, "o" to 0.55, "z" to 1.5, "g" to 0)
                }
            }
            val end = Geo.dest(lat, lon, brgMain, lenMain)
            fc.line(lat, lon, end[0], end[1],
                "c" to (if (night) "#ffb300" else "#ffffff"), "w" to (if (night) 9.0 else 7.2),
                "o" to (if (night) 0.35 else 0.85), "z" to 1.9, "g" to 1)
            fc.line(lat, lon, end[0], end[1],
                "c" to (if (night) "#fffbe6" else "#000000"), "w" to (if (night) 3.0 else 3.6),
                "o" to 1.0, "z" to 2.0, "g" to 0)
        }
        return fc.toString()
    }

    fun saved(
        points: List<Point>, rays: List<Ray>, ext: DoubleArray, selected: String?, night: Boolean,
    ): String {
        val fc = Fc()
        for ((i, p) in points.withIndex()) {
            val r = rays[i]
            val e = Geo.dest(p.lat, p.lon, r.brg, ext[i])
            val sel = p.id == selected
            val col = if (p.simulated) (if (night) "#c79bff" else "#6a3dbd") else (if (night) "#6fe3ff" else "#1b1b1b")
            fc.line(p.lat, p.lon, e[0], e[1], "id" to p.id, "c" to col, "w" to (if (sel) 3.0 else 2.0))
            fc.point(p.lat, p.lon, "id" to p.id, "c" to col)
        }
        return fc.toString()
    }

    fun cross(sol: Solution): String {
        val fc = Fc()
        for (x in sol.xings) fc.point(x.lat, x.lon, "k" to "xhair")
        for (f in sol.fixes) {
            fc.point(f.lat, f.lon, "k" to "fix")
            val ring = ArrayList<DoubleArray>()
            val a = Geo.rad(f.angleDeg)
            for (i in 0..36) {
                val t = i * 2 * Math.PI / 36
                val ex = f.semiMajor * cos(t)
                val ey = f.semiMinor * sin(t)
                val x = ex * cos(a) - ey * sin(a)
                val y = ex * sin(a) + ey * cos(a)
                ring.add(Geo.fromEn(f.lat, f.lon, x, y))
            }
            fc.polygon(ring, "k" to "ell")
        }
        return fc.toString()
    }

    fun me(lat: Double, lon: Double, aim: Double, aimLen: Double, simTx: DoubleArray?): String {
        val fc = Fc()
        if (!lat.isNaN()) {
            fc.point(lat, lon, "k" to "me")
            if (!aim.isNaN() && aimLen > 0) {
                val e = Geo.dest(lat, lon, aim, aimLen)
                fc.line(lat, lon, e[0], e[1], "k" to "aim")
            }
        }
        if (simTx != null) fc.point(simTx[0], simTx[1], "k" to "sim")
        return fc.toString()
    }

    @Suppress("unused")
    private fun unused() = max(0, 0)
}
