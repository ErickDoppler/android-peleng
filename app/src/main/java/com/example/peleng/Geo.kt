package com.example.peleng

import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

object Geo {
    const val R = 6371008.8

    fun rad(d: Double) = d * PI / 180.0
    fun deg(r: Double) = r * 180.0 / PI

    fun norm360(a: Double): Double {
        var x = a % 360.0
        if (x < 0) x += 360.0
        return x
    }

    /** a - b folded into -180..180. */
    fun angDiff(a: Double, b: Double): Double {
        var d = (a - b) % 360.0
        if (d > 180) d -= 360.0
        if (d < -180) d += 360.0
        return d
    }

    fun distance(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = rad(lat1)
        val p2 = rad(lat2)
        val dp = p2 - p1
        val dl = rad(lon2 - lon1)
        val a = sin(dp / 2) * sin(dp / 2) + cos(p1) * cos(p2) * sin(dl / 2) * sin(dl / 2)
        return 2 * R * asin(sqrt(a))
    }

    fun bearing(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = rad(lat1)
        val p2 = rad(lat2)
        val dl = rad(lon2 - lon1)
        val y = sin(dl) * cos(p2)
        val x = cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dl)
        return norm360(deg(atan2(y, x)))
    }

    /** Destination of a great-circle leg; returns (lat, lon). */
    fun dest(lat: Double, lon: Double, brg: Double, distM: Double): DoubleArray {
        val d = distM / R
        val b = rad(brg)
        val p1 = rad(lat)
        val l1 = rad(lon)
        val p2 = asin(sin(p1) * cos(d) + cos(p1) * sin(d) * cos(b))
        val l2 = l1 + atan2(sin(b) * sin(d) * cos(p1), cos(d) - sin(p1) * sin(p2))
        return doubleArrayOf(deg(p2), ((deg(l2) + 540.0) % 360.0) - 180.0)
    }

    /** Flat east/north metres of (lat, lon) about an origin; fine to ~100 km. */
    fun toEn(lat0: Double, lon0: Double, lat: Double, lon: Double): DoubleArray {
        val x = rad(lon - lon0) * cos(rad(lat0)) * R
        val y = rad(lat - lat0) * R
        return doubleArrayOf(x, y)
    }

    fun fromEn(lat0: Double, lon0: Double, x: Double, y: Double): DoubleArray {
        val lat = lat0 + deg(y / R)
        val lon = lon0 + deg(x / (R * cos(rad(lat0))))
        return doubleArrayOf(lat, lon)
    }
}
