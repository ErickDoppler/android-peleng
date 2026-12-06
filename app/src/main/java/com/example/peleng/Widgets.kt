package com.example.peleng

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View

/** The two looks of the native overlay; the map has its own matching styles. */
class Pal(val night: Boolean) {
    val panel = if (night) 0xE60A0F14.toInt() else 0xF2FFFFFF.toInt()
    val stroke = if (night) 0xFF00E5FF.toInt() else 0xFF111111.toInt()
    val fg = if (night) 0xFFE6FBFF.toInt() else 0xFF101010.toInt()
    val dim = if (night) 0xFF7FA3B3.toInt() else 0xFF666666.toInt()
    val accent = if (night) 0xFF00E5FF.toInt() else 0xFF111111.toInt()
    val onAccent = if (night) 0xFF001418.toInt() else 0xFFFFFFFF.toInt()
    val danger = if (night) 0xFFFF2D55.toInt() else 0xFFD00000.toInt()
    val ok = if (night) 0xFF21E6A1.toInt() else 0xFF0A7A3E.toInt()
}

enum class Glyph { MENU, LOCK, COMPASS, LOCATE }

class GlyphButton(ctx: Context, private val glyph: Glyph) : View(ctx) {
    var pal = Pal(true)
        set(v) { field = v; invalidate() }
    /** Lock: closed when true. Compass: filled when following the heading. */
    var on = false
        set(v) { field = v; invalidate() }
    /** Compass: map rotation, so the needle keeps pointing at north. */
    var mapBearing = 0f
        set(v) { field = v; invalidate() }
    /** Lock: 0..1 progress of the unlock hold. */
    var hold = 0f
        set(v) { field = v; invalidate() }

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val rect = RectF()
    private val d = resources.displayMetrics.density

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val cx = w / 2
        val cy = height / 2f
        val r = w / 2 - 2 * d

        p.style = Paint.Style.FILL
        p.color = if (glyph == Glyph.LOCK && on) (if (pal.night) 0xE62A0A12.toInt() else 0xF2FFE9E9.toInt()) else pal.panel
        c.drawCircle(cx, cy, r, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = 2 * d
        p.color = if (glyph == Glyph.LOCK && on) pal.danger else pal.stroke
        c.drawCircle(cx, cy, r, p)

        if (hold > 0f) {
            p.strokeWidth = 4 * d
            p.color = pal.ok
            p.strokeCap = Paint.Cap.ROUND
            rect.set(cx - r, cy - r, cx + r, cy + r)
            c.drawArc(rect, -90f, 360f * hold, false, p)
            p.strokeCap = Paint.Cap.BUTT
        }

        p.strokeWidth = 2.4f * d
        p.color = pal.fg
        val u = w / 100f
        when (glyph) {
            Glyph.MENU -> {
                for (i in -1..1) c.drawLine(cx - 16 * u, cy + i * 11 * u, cx + 16 * u, cy + i * 11 * u, p.apply { strokeCap = Paint.Cap.ROUND })
            }
            Glyph.LOCK -> {
                p.style = Paint.Style.FILL
                p.color = if (on) pal.danger else pal.fg
                rect.set(cx - 16 * u, cy - 2 * u, cx + 16 * u, cy + 20 * u)
                c.drawRoundRect(rect, 4 * u, 4 * u, p)
                p.style = Paint.Style.STROKE
                p.strokeWidth = 4.5f * u
                path.reset()
                if (on) {
                    rect.set(cx - 10 * u, cy - 22 * u, cx + 10 * u, cy + 2 * u)
                    path.addArc(rect, 180f, 180f)
                    path.lineTo(cx + 10 * u, cy - 2 * u)
                    path.moveTo(cx - 10 * u, cy - 10 * u)
                    path.lineTo(cx - 10 * u, cy - 2 * u)
                } else {
                    rect.set(cx - 10 * u, cy - 26 * u, cx + 10 * u, cy - 2 * u)
                    path.addArc(rect, 180f, 180f)
                    path.moveTo(cx - 10 * u, cy - 14 * u)
                    path.lineTo(cx - 10 * u, cy - 6 * u)
                }
                c.drawPath(path, p)
            }
            Glyph.COMPASS -> {
                c.save()
                c.rotate(-mapBearing, cx, cy)
                p.style = Paint.Style.FILL
                path.reset()
                path.moveTo(cx, cy - 30 * u); path.lineTo(cx + 11 * u, cy); path.lineTo(cx - 11 * u, cy); path.close()
                p.color = pal.danger
                c.drawPath(path, p)
                path.reset()
                path.moveTo(cx, cy + 30 * u); path.lineTo(cx + 11 * u, cy); path.lineTo(cx - 11 * u, cy); path.close()
                p.color = if (on) pal.accent else pal.fg
                c.drawPath(path, p)
                c.restore()
                p.style = Paint.Style.FILL
                p.color = pal.dim
                p.textSize = 11 * d
                p.typeface = Typeface.DEFAULT_BOLD
                p.textAlign = Paint.Align.CENTER
                c.drawText(if (on) "HDG" else "N", cx, cy + r - 5 * d, p)
            }
            Glyph.LOCATE -> {
                p.style = Paint.Style.STROKE
                c.drawCircle(cx, cy, 15 * u, p)
                p.style = Paint.Style.FILL
                c.drawCircle(cx, cy, 6 * u, p)
                p.style = Paint.Style.STROKE
                for (a in 0 until 4) {
                    val dx = if (a == 0) -1 else if (a == 1) 1 else 0
                    val dy = if (a == 2) -1 else if (a == 3) 1 else 0
                    c.drawLine(cx + dx * 15 * u, cy + dy * 15 * u, cx + dx * 27 * u, cy + dy * 27 * u, p)
                }
            }
        }
    }
}

/** The big ADD POINT / DONE button. */
class PillButton(ctx: Context) : View(ctx) {
    var pal = Pal(true)
        set(v) { field = v; invalidate() }
    var text = "ADD POINT"
        set(v) { field = v; invalidate() }
    var active = false
        set(v) { field = v; invalidate() }

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val d = resources.displayMetrics.density

    override fun onDraw(c: Canvas) {
        rect.set(2 * d, 2 * d, width - 2 * d, height - 2 * d)
        p.style = Paint.Style.FILL
        p.color = if (active) pal.danger else pal.accent
        c.drawRoundRect(rect, height / 2f, height / 2f, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = 2 * d
        p.color = if (pal.night) Color.WHITE else Color.BLACK
        p.alpha = 90
        c.drawRoundRect(rect, height / 2f, height / 2f, p)
        p.alpha = 255
        p.style = Paint.Style.FILL
        p.color = if (active) Color.WHITE else pal.onAccent
        p.textSize = 19 * d
        p.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        p.textAlign = Paint.Align.CENTER
        p.letterSpacing = 0.12f
        c.drawText(text, width / 2f, height / 2f + 7 * d, p)
    }
}

/**
 * The little spectrum window in the top bar: the tuned frequency, a live
 * spectrum around it, and an SNR read-out. The border turns green when a
 * signal stands clearly above the noise in the measurement channel.
 */
class SpectrumView(ctx: Context) : View(ctx) {
    var pal = Pal(true)
        set(v) { field = v; invalidate() }

    private var spec: FloatArray? = null
    private var snr = Float.NaN
    private var freq = 0.0
    private var status = ""
    private var sim = false
    private var bwFrac = 0.08f
    private var fresh = false

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val path = Path()
    private val d = resources.displayMetrics.density

    val hasSignal: Boolean get() = fresh && !snr.isNaN() && snr >= SIGNAL_DB

    fun set(spec: FloatArray?, snr: Float, freqMhz: Double, status: String, sim: Boolean, bwFrac: Float, fresh: Boolean) {
        this.spec = spec; this.snr = snr; this.freq = freqMhz; this.status = status
        this.sim = sim; this.bwFrac = bwFrac; this.fresh = fresh
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        rect.set(1.5f * d, 1.5f * d, width - 1.5f * d, height - 1.5f * d)
        val sig = hasSignal
        p.style = Paint.Style.FILL
        p.color = pal.panel
        c.drawRoundRect(rect, 12 * d, 12 * d, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = (if (sig) 3.5f else 1.5f) * d
        p.color = if (sig) pal.ok else pal.stroke
        c.drawRoundRect(rect, 12 * d, 12 * d, p)

        val l = rect.left + 8 * d
        val r = rect.right - 8 * d
        val top = rect.top + 21 * d
        val bot = rect.bottom - 5 * d
        val w = r - l

        // the measurement channel
        val bandW = Math.max(3 * d, w * bwFrac)
        p.style = Paint.Style.FILL
        p.color = (pal.accent and 0x00ffffff) or 0x33000000
        if (fresh) c.drawRect((l + r) / 2 - bandW / 2, top, (l + r) / 2 + bandW / 2, bot, p)

        val s = spec
        if (s != null && fresh) {
            path.reset()
            path.moveTo(l, bot)
            for (i in s.indices) {
                val x = l + w * (i + 0.5f) / s.size
                val h = (s[i] / 30f).coerceIn(0f, 1f) * (bot - top)
                path.lineTo(x, bot - h)
            }
            path.lineTo(r, bot)
            path.close()
            p.color = (pal.accent and 0x00ffffff) or (if (sig) 0xCC000000.toInt() else 0x88000000.toInt())
            c.drawPath(path, p)
        }
        // carrier tick
        p.style = Paint.Style.STROKE
        p.strokeWidth = 1 * d
        p.color = pal.dim
        c.drawLine((l + r) / 2, top - 2 * d, (l + r) / 2, top + 2 * d, p)

        p.style = Paint.Style.FILL
        p.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        p.textAlign = Paint.Align.LEFT
        p.textSize = 13 * d
        p.color = pal.fg
        val f = String.format(java.util.Locale.US, "%.3f", freq)
        c.drawText(f, l, rect.top + 16 * d, p)
        val fw = p.measureText(f)
        p.textSize = 9 * d
        p.color = pal.dim
        c.drawText("MHz", l + fw + 4 * d, rect.top + 16 * d, p)
        if (sim) {
            p.color = pal.danger
            c.drawText("SIM", l + fw + 4 * d + p.measureText("MHz") + 6 * d, rect.top + 16 * d, p)
        }

        p.textAlign = Paint.Align.RIGHT
        p.textSize = 12 * d
        if (fresh && !snr.isNaN()) {
            p.color = if (sig) pal.ok else pal.dim
            val t = String.format(java.util.Locale.US, if (sig) "SIGNAL %+.0f dB" else "SNR %+.0f dB", snr)
            c.drawText(t, r, rect.top + 16 * d, p)
        } else {
            p.color = pal.danger
            p.textSize = 10 * d
            c.drawText(status, r, rect.top + 15 * d, p)
        }
    }

    companion object {
        /** SNR in the channel above which the window says there is a signal. */
        const val SIGNAL_DB = 6f
    }
}
