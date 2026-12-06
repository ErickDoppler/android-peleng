package com.example.peleng

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * True-north heading of the direction the antenna points, with a short history
 * so a power reading can be paired with the heading at the moment it was
 * actually measured rather than the moment it was processed.
 *
 * The antenna is assumed to point out of the top edge of a phone held flat, or
 * out of the back of a phone held upright, and the choice follows the tilt.
 */
class Heading(ctx: Context) : SensorEventListener {
    private val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val rot = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val m = FloatArray(9)

    private val cap = 256
    private val ts = LongArray(cap)
    private val hd = DoubleArray(cap)   // unwrapped, so interpolation never jumps at north
    private var head = 0
    private var count = 0
    private var unwrapped = 0.0
    private var lastRaw = Double.NaN

    @Volatile var declination = 0.0
    @Volatile var available = rot != null
    @Volatile var latest = 0.0
        private set
    @Volatile var upright = false
        private set

    fun start() {
        rot?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
    }

    fun stop() {
        sm.unregisterListener(this)
    }

    fun updateDeclination(lat: Double, lon: Double, alt: Double) {
        declination = GeomagneticField(lat.toFloat(), lon.toFloat(), alt.toFloat(), System.currentTimeMillis()).declination.toDouble()
    }

    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

    override fun onSensorChanged(e: SensorEvent) {
        SensorManager.getRotationMatrixFromVector(m, e.values)
        // device axes in world (east, north, up): X = m[0],m[3],m[6]  Y = m[1],m[4],m[7]  Z = m[2],m[5],m[8]
        val flat = kotlin.math.abs(m[8]) > 0.7
        val east: Float
        val north: Float
        if (flat) { east = m[1]; north = m[4] } else { east = -m[2]; north = -m[5] }
        upright = !flat
        if (sqrt(east * east + north * north) < 0.05f) return
        val raw = Math.toDegrees(atan2(east.toDouble(), north.toDouble())) + declination
        val h = Geo.norm360(raw)
        latest = h
        synchronized(this) {
            if (!lastRaw.isNaN()) unwrapped += Geo.angDiff(h, lastRaw) else unwrapped = h
            lastRaw = h
            ts[head] = e.timestamp
            hd[head] = unwrapped
            head = (head + 1) % cap
            if (count < cap) count++
        }
    }

    /** Heading at a timestamp in SystemClock.elapsedRealtimeNanos terms. */
    @Synchronized
    fun at(t: Long): Double {
        if (count < 2) return latest
        var newer = (head - 1 + cap) % cap
        if (t >= ts[newer]) return Geo.norm360(hd[newer])
        for (k in 1 until count) {
            val older = (head - 1 - k + cap * 2) % cap
            if (ts[older] <= t) {
                val span = (ts[newer] - ts[older]).toDouble()
                val f = if (span > 0) (t - ts[older]) / span else 1.0
                return Geo.norm360(hd[older] + (hd[newer] - hd[older]) * f)
            }
            newer = older
        }
        return Geo.norm360(hd[(head - count + cap) % cap])
    }
}

class Gps(private val ctx: Context, private val onFix: (Location) -> Unit) : LocationListener {
    private val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    @Volatile var last: Location? = null
        private set
    private var started = false

    @SuppressLint("MissingPermission")
    fun start() {
        if (started) return
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper())
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 3000L, 0f, this, Looper.getMainLooper())
            }
            lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)?.let { onLocationChanged(it) }
            started = true
        } catch (_: SecurityException) {
        } catch (_: IllegalArgumentException) {
        }
    }

    fun stop() {
        try { lm.removeUpdates(this) } catch (_: Exception) {}
        started = false
    }

    val enabled: Boolean get() = try { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) } catch (_: Exception) { false }

    override fun onLocationChanged(l: Location) {
        val p = last
        // Keep a better or newer fix; a coarse network fix never replaces a recent GPS one.
        if (p != null && l.provider != LocationManager.GPS_PROVIDER && p.provider == LocationManager.GPS_PROVIDER &&
            SystemClock.elapsedRealtime() - p.elapsedRealtimeNanos / 1_000_000L < 15_000L) return
        last = l
        onFix(l)
    }

    @Deprecated("old API", ReplaceWith(""))
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}
}
