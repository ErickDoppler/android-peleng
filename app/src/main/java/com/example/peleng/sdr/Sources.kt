package com.example.peleng.sdr

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.SystemClock
import com.example.peleng.Geo
import java.util.Random
import kotlin.math.log10
import kotlin.math.max

data class SdrConfig(
    val rateHz: Int,
    val freqHz: Long,
    val gainTenths: Int,
    val ppm: Int,
    val bwHz: Float,
    val avgMs: Int,
)

enum class SrcState { OPENING, STREAMING, ERROR }

interface MeasSource {
    /** Replace the configuration; takes effect within a moment. */
    var config: SdrConfig
    fun start()
    fun stop()
}

/** The real dongle: reads IQ on its own thread and reports narrow-channel SNR. */
class RtlSource(
    private val mgr: UsbManager,
    private val dev: UsbDevice,
    cfg: SdrConfig,
    private val onMeas: (Meas) -> Unit,
    private val onState: (SrcState, String) -> Unit,
) : MeasSource {
    @Volatile override var config: SdrConfig = cfg
    @Volatile private var run = false
    private var thread: Thread? = null

    override fun start() {
        run = true
        thread = Thread({ loop() }, "rtl-source").also { it.start() }
    }

    override fun stop() {
        run = false
        thread?.join(2500)
        thread = null
    }

    private fun loop() {
        var d: RtlDevice? = null
        try {
            onState(SrcState.OPENING, "opening dongle")
            d = RtlDevice.open(mgr, dev)
            var applied: SdrConfig? = null
            var meter: PowerMeter? = null
            val buf = ByteArray(16384)
            var failures = 0
            while (run) {
                val cfg = config
                if (cfg !== applied) {
                    d.configure(cfg.rateHz, cfg.freqHz, cfg.gainTenths, cfg.ppm)
                    meter = PowerMeter(d.sampleRate, cfg.bwHz, cfg.avgMs)
                    applied = cfg
                    onState(SrcState.STREAMING, "${d.tunerName}  %.3f MS/s".format(java.util.Locale.US, d.sampleRate / 1e6))
                }
                val n = d.read(buf, buf.size)
                if (n <= 0) {
                    if (++failures > 8) throw java.io.IOException("USB read failed (unplugged?)")
                    continue
                }
                failures = 0
                meter!!.feed(buf, n, SystemClock.elapsedRealtimeNanos())?.let(onMeas)
            }
        } catch (e: Exception) {
            if (run) onState(SrcState.ERROR, e.message ?: e.toString())
        } finally {
            try { d?.close() } catch (_: Exception) {}
        }
    }
}

/**
 * A stand-in transmitter for working at a desk. It is only ever used when the
 * user switches simulation on, and everything it feeds is captioned SIMULATED.
 * It uses the real compass: turn the phone and the "signal" follows a Yagi
 * pattern around a fixed virtual transmitter.
 */
class SimSource(
    cfg: SdrConfig,
    private val position: () -> DoubleArray,   // lat, lon of the measurement origin
    private val heading: (Long) -> Double,     // true heading at a timestamp
    private val txLat: Double,
    private val txLon: Double,
    private val onMeas: (Meas) -> Unit,
    private val onState: (SrcState, String) -> Unit,
) : MeasSource {
    @Volatile override var config: SdrConfig = cfg
    @Volatile private var run = false
    private var thread: Thread? = null
    private val rnd = Random()

    override fun start() {
        run = true
        thread = Thread({ loop() }, "sim-source").also { it.start() }
    }

    override fun stop() {
        run = false
        thread?.join(1000)
        thread = null
    }

    private fun loop() {
        onState(SrcState.STREAMING, "SIMULATED  virtual transmitter")
        while (run) {
            val cfg = config
            Thread.sleep(max(20, cfg.avgMs).toLong())
            val t = SystemClock.elapsedRealtimeNanos()
            val p = position()
            val brgToTx = Geo.bearing(p[0], p[1], txLat, txLon)
            val dist = Geo.distance(p[0], p[1], txLat, txLon) / 1000.0
            val delta = Geo.angDiff(heading(t), brgToTx)
            val hpbw = 50.0
            val pattern = max(-28.0, -3.0 * (delta / (hpbw / 2)) * (delta / (hpbw / 2)))
            val base = 30.0 - 12.0 * log10(max(dist, 0.3) / 0.3)
            val snr = max(-5.0, base + pattern) + rnd.nextGaussian() * 0.8
            // A synthetic spectrum with a narrow carrier at the tuned frequency.
            val spec = FloatArray(SPEC_COLS)
            val mid = SPEC_COLS / 2
            for (c in 0 until SPEC_COLS) {
                val off = (c - mid) / 3.0
                val bump = snr - 2.0 * off * off
                spec[c] = max(3.0 + rnd.nextGaussian() * 1.2, bump + rnd.nextGaussian() * 0.8).toFloat()
            }
            onMeas(Meas(t, snr.toFloat(), (-40.0 + snr * 0.3).toFloat(), 0f, spec, 200_000f))
        }
    }
}

/** Tuner gain steps in tenths of a dB, for the settings screen. */
val GAINS: IntArray get() = R82xx.GAINS
