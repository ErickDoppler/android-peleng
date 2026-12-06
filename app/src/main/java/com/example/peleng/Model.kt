package com.example.peleng

import android.content.Context
import android.content.SharedPreferences
import com.example.peleng.sdr.SdrConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** All user settings, in SharedPreferences. */
class Prefs(ctx: Context) {
    private val sp: SharedPreferences = ctx.getSharedPreferences("peleng", Context.MODE_PRIVATE)

    companion object {
        val RATES = intArrayOf(250_000, 1_024_000, 1_400_000, 1_920_000, 2_048_000, 2_400_000)
        val BWS = floatArrayOf(3000f, 6250f, 12500f, 25000f, 50000f, 100000f)
        val AVGS = intArrayOf(30, 60, 120, 250)
        val VEC_KM = floatArrayOf(1f, 2f, 3f, 5f, 10f)
        val MAX_KM = floatArrayOf(20f, 50f, 100f)
    }

    var freqMhz: Double
        get() = sp.getFloat("freq", 145.5f).toDouble()
        set(v) = sp.edit().putFloat("freq", v.toFloat()).apply()
    var night: Boolean
        get() = sp.getBoolean("night", true)
        set(v) = sp.edit().putBoolean("night", v).apply()
    var rateIdx: Int
        get() = sp.getInt("rate", 1)
        set(v) = sp.edit().putInt("rate", v).apply()
    var gainIdx: Int
        get() = sp.getInt("gain", 20)
        set(v) = sp.edit().putInt("gain", v).apply()
    var bwIdx: Int
        get() = sp.getInt("bw", 2)
        set(v) = sp.edit().putInt("bw", v).apply()
    var avgIdx: Int
        get() = sp.getInt("avg", 1)
        set(v) = sp.edit().putInt("avg", v).apply()
    var ppm: Int
        get() = sp.getInt("ppm", 0)
        set(v) = sp.edit().putInt("ppm", v).apply()
    var vecIdx: Int
        get() = sp.getInt("vec", 2)
        set(v) = sp.edit().putInt("vec", v).apply()
    var maxIdx: Int
        get() = sp.getInt("maxkm", 1)
        set(v) = sp.edit().putInt("maxkm", v).apply()
    /** Added to every raw bearing, degrees: the phone compass is rarely right. */
    var hdgOffset: Float
        get() = sp.getFloat("hdgoff", 0f)
        set(v) = sp.edit().putFloat("hdgoff", v).apply()
    var sim: Boolean
        get() = sp.getBoolean("sim", false)
        set(v) = sp.edit().putBoolean("sim", v).apply()
    var simLat: Double
        get() = java.lang.Double.longBitsToDouble(sp.getLong("simlat", java.lang.Double.doubleToLongBits(Double.NaN)))
        set(v) = sp.edit().putLong("simlat", java.lang.Double.doubleToLongBits(v)).apply()
    var simLon: Double
        get() = java.lang.Double.longBitsToDouble(sp.getLong("simlon", java.lang.Double.doubleToLongBits(Double.NaN)))
        set(v) = sp.edit().putLong("simlon", java.lang.Double.doubleToLongBits(v)).apply()

    val vecLenM: Double get() = VEC_KM[vecIdx.coerceIn(0, VEC_KM.size - 1)] * 1000.0
    val maxRangeM: Double get() = MAX_KM[maxIdx.coerceIn(0, MAX_KM.size - 1)] * 1000.0

    fun sdrConfig(): SdrConfig = SdrConfig(
        rateHz = RATES[rateIdx.coerceIn(0, RATES.size - 1)],
        freqHz = Math.round(freqMhz * 1e6),
        gainTenths = com.example.peleng.sdr.GAINS[gainIdx.coerceIn(0, com.example.peleng.sdr.GAINS.size - 1)],
        ppm = ppm,
        bwHz = BWS[bwIdx.coerceIn(0, BWS.size - 1)],
        avgMs = AVGS[avgIdx.coerceIn(0, AVGS.size - 1)],
    )
}

/** A finished measurement. Bearing is raw: the compass offset is applied when drawing. */
class Point(
    val id: String,
    val lat: Double,
    val lon: Double,
    val time: Long,
    val freqMhz: Double,
    val bearing: Double,
    val sigma: Double,
    val hpbw: Double,
    val snr: Double,
    val simulated: Boolean,
    val bins: FloatArray,   // strongest SNR per heading bin, NaN = never swept
)

/** The measurement in progress, kept so a restart picks it up again. */
class Draft(
    val lat: Double, val lon: Double, val time: Long, val freqMhz: Double,
    val simulated: Boolean, val sweep: Sweep,
)

class Camera(val lat: Double, val lon: Double, val zoom: Double, val bearing: Double)

class Session {
    val points = ArrayList<Point>()
    var draft: Draft? = null
    var camera: Camera? = null
}

object SessionStore {
    private fun file(ctx: Context) = File(ctx.filesDir, "session.json")

    private fun arr(a: FloatArray): JSONArray {
        val j = JSONArray()
        for (v in a) j.put(if (v.isNaN()) -99.0 else Math.round(v * 10.0) / 10.0)
        return j
    }

    private fun unarr(j: JSONArray?, n: Int): FloatArray {
        val a = FloatArray(n) { Float.NaN }
        if (j == null) return a
        for (i in 0 until minOf(n, j.length())) {
            val v = j.optDouble(i, -99.0)
            a[i] = if (v <= -98.0) Float.NaN else v.toFloat()
        }
        return a
    }

    fun save(ctx: Context, s: Session) {
        try {
            val o = JSONObject()
            o.put("v", 1)
            val pts = JSONArray()
            for (p in s.points) {
                pts.put(JSONObject().apply {
                    put("id", p.id); put("lat", p.lat); put("lon", p.lon); put("t", p.time)
                    put("f", p.freqMhz); put("b", p.bearing); put("s", p.sigma)
                    put("h", if (p.hpbw.isNaN()) JSONObject.NULL else p.hpbw)
                    put("snr", p.snr); put("sim", p.simulated); put("bins", arr(p.bins))
                })
            }
            o.put("points", pts)
            s.camera?.let {
                o.put("cam", JSONObject().apply {
                    put("lat", it.lat); put("lon", it.lon); put("z", it.zoom); put("b", it.bearing)
                })
            }
            s.draft?.let { d ->
                val sw = d.sweep.copy()
                o.put("draft", JSONObject().apply {
                    put("lat", d.lat); put("lon", d.lon); put("t", d.time); put("f", d.freqMhz)
                    put("sim", d.simulated)
                    put("all", arr(sw.all)); put("cw", arr(sw.cw)); put("ccw", arr(sw.ccw))
                })
            }
            val tmp = File(ctx.filesDir, "session.json.tmp")
            tmp.writeText(o.toString())
            if (!tmp.renameTo(file(ctx))) {
                file(ctx).writeText(o.toString())
                tmp.delete()
            }
        } catch (_: Exception) {
        }
    }

    fun load(ctx: Context): Session {
        val s = Session()
        try {
            val f = file(ctx)
            if (!f.exists()) return s
            val o = JSONObject(f.readText())
            val pts = o.optJSONArray("points")
            if (pts != null) for (i in 0 until pts.length()) {
                val p = pts.getJSONObject(i)
                s.points.add(Point(
                    p.getString("id"), p.getDouble("lat"), p.getDouble("lon"), p.optLong("t"),
                    p.optDouble("f", 145.5), p.getDouble("b"), p.optDouble("s", 5.0),
                    if (p.isNull("h")) Double.NaN else p.optDouble("h", Double.NaN),
                    p.optDouble("snr", 0.0), p.optBoolean("sim"), unarr(p.optJSONArray("bins"), 180),
                ))
            }
            o.optJSONObject("cam")?.let {
                s.camera = Camera(it.getDouble("lat"), it.getDouble("lon"), it.optDouble("z", 12.0), it.optDouble("b", 0.0))
            }
            o.optJSONObject("draft")?.let {
                s.draft = Draft(
                    it.getDouble("lat"), it.getDouble("lon"), it.optLong("t"), it.optDouble("f", 145.5),
                    it.optBoolean("sim"),
                    Sweep.fromArrays(unarr(it.optJSONArray("all"), 180), unarr(it.optJSONArray("cw"), 180), unarr(it.optJSONArray("ccw"), 180)),
                )
            }
        } catch (_: Exception) {
        }
        return s
    }

    fun clear(ctx: Context) {
        file(ctx).delete()
    }
}
