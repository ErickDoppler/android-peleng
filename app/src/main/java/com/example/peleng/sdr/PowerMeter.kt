package com.example.peleng.sdr

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** One averaged measurement: signal-to-noise in the chosen narrow channel. */
class Meas(
    val tNanos: Long,
    val snrDb: Float,
    /** Wideband level, dB relative to full scale. */
    val dbfs: Float,
    /** Fraction of ADC samples stuck at 0 or 255. */
    val clip: Float,
    /** Spectrum around the tuned frequency in dB above the noise floor, [SPEC_COLS] columns. */
    val spec: FloatArray? = null,
    /** Total frequency span the [spec] columns cover, Hz. */
    val spanHz: Float = 0f,
)

const val SPEC_COLS = 96

/** Radix-2 complex FFT, in place. */
class Fft(val n: Int) {
    private val cs = FloatArray(n / 2)
    private val sn = FloatArray(n / 2)
    private val rev = IntArray(n)

    init {
        for (i in 0 until n / 2) {
            val a = -2.0 * PI * i / n
            cs[i] = cos(a).toFloat()
            sn[i] = sin(a).toFloat()
        }
        val bits = Integer.numberOfTrailingZeros(n)
        for (i in 0 until n) rev[i] = Integer.reverse(i) ushr (32 - bits)
    }

    fun transform(re: FloatArray, im: FloatArray) {
        for (i in 0 until n) {
            val j = rev[i]
            if (j > i) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var size = 2
        while (size <= n) {
            val half = size / 2
            val step = n / size
            var i = 0
            while (i < n) {
                var k = 0
                for (j in i until i + half) {
                    val wr = cs[k]
                    val wi = sn[k]
                    val xr = re[j + half] * wr - im[j + half] * wi
                    val xi = re[j + half] * wi + im[j + half] * wr
                    re[j + half] = re[j] - xr
                    im[j + half] = im[j] - xi
                    re[j] += xr
                    im[j] += xi
                    k += step
                }
                i += size
            }
            size *= 2
        }
    }
}

/**
 * Turns raw IQ into SNR in a narrow channel at the tuned frequency.
 *
 * Wideband power is a poor bearing signal: a strong neighbour or a gain drift
 * looks exactly like the target. So the spectrum is averaged, the power in the
 * few bins around DC is the signal, and the median of the other bins is the
 * noise floor. Everything is expressed as SNR, which does not care how the
 * gain is set.
 */
class PowerMeter(private val rateHz: Int, var bwHz: Float, var avgMs: Int) {
    private val n = 2048
    private val fft = Fft(n)
    private val win = FloatArray(n) { (0.5 - 0.5 * cos(2.0 * PI * it / (n - 1))).toFloat() }
    private val re = FloatArray(n)
    private val im = FloatArray(n)
    private val acc = DoubleArray(n)
    private var frames = 0
    private var clipCount = 0L
    private var sampleCount = 0L
    private var powSum = 0.0
    private val binHz = rateHz.toDouble() / n
    private val scratch = FloatArray(n)

    fun reset() {
        acc.fill(0.0)
        frames = 0
        clipCount = 0
        sampleCount = 0
        powSum = 0.0
    }

    private val framesNeeded: Int
        get() = max(1, (avgMs / 1000.0 * rateHz / n).roundToInt())

    /** Feed a block of unsigned-8-bit IQ; returns a result when a window is complete. */
    fun feed(buf: ByteArray, len: Int, nowNanos: Long): Meas? {
        var off = 0
        var out: Meas? = null
        while (off + 2 * n <= len) {
            var mi = 0f
            var mq = 0f
            for (k in 0 until n) {
                val i = buf[off + 2 * k].toInt() and 0xff
                val q = buf[off + 2 * k + 1].toInt() and 0xff
                if (i == 0 || i == 255) clipCount++
                if (q == 0 || q == 255) clipCount++
                val fi = (i - 127.5f) / 127.5f
                val fq = (q - 127.5f) / 127.5f
                re[k] = fi
                im[k] = fq
                mi += fi
                mq += fq
                powSum += (fi * fi + fq * fq).toDouble()
            }
            mi /= n
            mq /= n
            for (k in 0 until n) {
                re[k] = (re[k] - mi) * win[k]
                im[k] = (im[k] - mq) * win[k]
            }
            fft.transform(re, im)
            for (k in 0 until n) acc[k] += (re[k] * re[k] + im[k] * im[k]).toDouble()
            frames++
            sampleCount += n
            off += 2 * n
            if (frames >= framesNeeded) {
                val dur = sampleCount.toDouble() / rateHz
                out = result(nowNanos - (dur * 0.5e9).toLong())
                reset()
            }
        }
        return out
    }

    private fun result(t: Long): Meas {
        val halfBins = max(1, min(n / 8, (bwHz / binHz / 2.0).roundToInt()))
        val bins = 2 * halfBins + 1
        var sig = 0.0
        for (k in -halfBins..halfBins) sig += acc[(k + n) % n]

        // Noise floor: median over the clean part of the passband.
        val guard = max(halfBins * 3, 8)
        val edge = (n * 0.4).toInt()
        var c = 0
        for (k in guard..edge) {
            scratch[c++] = acc[k].toFloat()
            scratch[c++] = acc[n - k].toFloat()
        }
        java.util.Arrays.sort(scratch, 0, c)
        var noise = scratch[c / 2].toDouble()
        // Median of a chi-square average sits a little below its mean.
        noise /= (1.0 - 1.0 / (3.0 * frames))
        val noiseSum = noise * bins
        val snrLin = max((sig - noiseSum) / max(noiseSum, 1e-12), 1e-3)
        val dbfs = 10.0 * log10(powSum / max(sampleCount, 1L) + 1e-12)
        val clip = clipCount.toFloat() / (2f * max(sampleCount, 1L))

        // A small spectrum for the on-screen window: peak of each group of bins,
        // in dB above the noise floor, over +/-100 kHz (or the usable band if narrower).
        val halfSpan = max(8, min((n * 0.4).toInt(), (100_000.0 / binHz).toInt()))
        val spec = FloatArray(SPEC_COLS)
        for (c in 0 until SPEC_COLS) {
            val lo = -halfSpan + (c * 2 * halfSpan) / SPEC_COLS
            val hi = max(lo + 1, -halfSpan + ((c + 1) * 2 * halfSpan) / SPEC_COLS)
            var v = 0.0
            for (k in lo until hi) v = max(v, acc[(k + n) % n])
            spec[c] = (10.0 * log10(max(v / max(noise, 1e-12), 1e-3))).toFloat()
        }
        return Meas(t, (10.0 * log10(snrLin)).toFloat(), dbfs.toFloat(), clip, spec, (2 * halfSpan * binHz).toFloat())
    }

}
