package com.example.peleng

import android.Manifest
import android.animation.ValueAnimator
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.example.peleng.sdr.GAINS
import com.example.peleng.sdr.Meas
import com.example.peleng.sdr.MeasSource
import com.example.peleng.sdr.RtlDevice
import com.example.peleng.sdr.RtlSource
import com.example.peleng.sdr.SimSource
import com.example.peleng.sdr.SrcState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

class MainActivity : Activity() {

    private class Measure(
        val lat: Double, val lon: Double, val time: Long, val freq: Double,
        val sim: Boolean, val sweep: Sweep,
    ) {
        @Volatile var snr = Float.NaN
        @Volatile var clip = 0f
    }

    /** ScrollView that never grows past a given height, so a sheet stays on screen. */
    private class MaxHeightScroll(ctx: Context, val maxPx: Int) : ScrollView(ctx) {
        override fun onMeasure(w: Int, h: Int) {
            super.onMeasure(w, MeasureSpec.makeMeasureSpec(maxPx, MeasureSpec.AT_MOST))
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private lateinit var session: Session
    private lateinit var heading: Heading
    private lateinit var gps: Gps
    private lateinit var usb: UsbManager
    private lateinit var web: WebView

    private lateinit var root: FrameLayout
    private lateinit var overlay: FrameLayout
    private lateinit var menuBtn: GlyphButton
    private lateinit var lockBtn: GlyphButton
    private lateinit var compassBtn: GlyphButton
    private lateinit var locateBtn: GlyphButton
    private lateinit var addBtn: PillButton
    private lateinit var spectrum: SpectrumView
    private lateinit var hud: LinearLayout
    private lateinit var hudText: TextView
    private lateinit var hudClear: TextView
    private lateinit var hudDelete: TextView
    private lateinit var menuPanel: LinearLayout
    private lateinit var menuScrim: View
    private lateinit var sheetHost: FrameLayout
    private lateinit var sheetCard: LinearLayout
    private lateinit var lockShield: View
    private lateinit var lockHint: TextView
    private lateinit var menuMapItem: TextView

    private var pal = Pal(true)
    private var mapReady = false
    private var locked = false
    private var follow = false
    private var mapBearing = 0.0
    private var lastCam: Camera? = null
    private var camDirty = false
    private var firstFixDone = false

    private var meas: Measure? = null
    private var source: MeasSource? = null
    @Volatile private var srcState = SrcState.OPENING
    @Volatile private var srcMsg = "starting"
    @Volatile private var live: Meas? = null
    @Volatile private var liveAt = 0L
    private var srcTryAt = 0L
    private var waitingUsb = false
    private val permAsked = HashSet<String>()
    private var selectedId: String? = null
    private var rays: List<Ray> = emptyList()
    private var sol = Solution(DoubleArray(0), emptyList(), emptyList())
    private var tickN = 0
    private var holdAnim: ValueAnimator? = null
    private var smoothHdg = Double.NaN

    private val usbAction = "com.example.peleng.USB_PERMISSION"
    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action != usbAction) return
            waitingUsb = false
            if (i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) ensureSource()
            else { srcState = SrcState.ERROR; srcMsg = "USB permission refused" }
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun fmt(f: String, vararg a: Any) = String.format(Locale.US, f, *a)
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    // ------------------------------------------------------------------ life

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = Prefs(this)
        session = SessionStore.load(this)
        usb = getSystemService(Context.USB_SERVICE) as UsbManager
        heading = Heading(this)
        gps = Gps(this) { onFix(it) }
        pal = Pal(prefs.night)

        buildUi()
        applyTheme()

        val f = IntentFilter(usbAction)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(usbReceiver, f, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(usbReceiver, f)

        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 1)
        } else gps.start()

        recompute()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        if (res.isNotEmpty() && res[0] == PackageManager.PERMISSION_GRANTED) gps.start()
        else toast("Location permission is needed to place points")
    }

    override fun onNewIntent(i: Intent) {
        super.onNewIntent(i)
        if (i.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            permAsked.clear()
            ensureSource()
        }
    }

    override fun onResume() {
        super.onResume()
        heading.start()
        main.post(tick)
        ensureSource()
        if (mapReady) resumeDraft()
    }

    override fun onPause() {
        main.removeCallbacks(tick)
        heading.stop()
        meas?.let { m ->
            session.draft = Draft(m.lat, m.lon, m.time, m.freq, m.sim, m.sweep.copy())
            meas = null
        }
        stopSource()
        saveSession()
        super.onPause()
    }

    override fun onDestroy() {
        try { unregisterReceiver(usbReceiver) } catch (_: Exception) {}
        gps.stop()
        web.destroy()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            sheetHost.visibility == View.VISIBLE -> closeSheet()
            menuPanel.visibility == View.VISIBLE -> closeMenu()
            selectedId != null -> { selectedId = null; pushAll(); updateHud() }
            else -> moveTaskToBack(true)
        }
    }

    private fun saveSession() {
        session.camera = lastCam ?: session.camera
        SessionStore.save(this, session)
        camDirty = false
    }

    // -------------------------------------------------------------------- UI

    @Suppress("SetJavaScriptEnabled")
    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        web = WebView(this).apply {
            setBackgroundColor(0xFF0B0D10.toInt())
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.setSupportZoom(false)
            overScrollMode = View.OVER_SCROLL_NEVER
            addJavascriptInterface(Bridge(), "Android")
            WebView.setWebContentsDebuggingEnabled(true)
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse? {
                    val u = r.url
                    if (u.host != "appassets.local") return null
                    val name = u.path?.trimStart('/') ?: return null
                    return try {
                        val mime = when {
                            name.endsWith(".html") -> "text/html"
                            name.endsWith(".js") -> "application/javascript"
                            name.endsWith(".css") -> "text/css"
                            else -> "application/octet-stream"
                        }
                        WebResourceResponse(mime, "utf-8", assets.open(name))
                    } catch (_: Exception) {
                        WebResourceResponse("text/plain", "utf-8", 404, "Not found", emptyMap(), "".byteInputStream())
                    }
                }

                override fun onPageFinished(v: WebView, url: String) {
                    val c = session.camera
                    val lat = c?.lat ?: 50.45
                    val lon = c?.lon ?: 30.52
                    val z = c?.zoom ?: 4.5
                    val b = c?.bearing ?: 0.0
                    js("PEL.init(${num(lat)},${num(lon)},${num(z)},${num(b)},${prefs.night})")
                }
            }
            loadUrl("https://appassets.local/map.html")
        }
        root.addView(web, FrameLayout.LayoutParams(-1, -1))

        overlay = FrameLayout(this)
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        root.setOnApplyWindowInsetsListener { _, ins ->
            val l: Int; val t: Int; val r: Int; val b: Int
            if (Build.VERSION.SDK_INT >= 30) {
                val i = ins.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                l = i.left; t = i.top; r = i.right; b = i.bottom
            } else {
                @Suppress("DEPRECATION") run {
                    l = ins.systemWindowInsetLeft; t = ins.systemWindowInsetTop
                    r = ins.systemWindowInsetRight; b = ins.systemWindowInsetBottom
                }
            }
            overlay.setPadding(l, t, r, b)
            ins
        }
        if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)
        else @Suppress("DEPRECATION") run {
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }

        val sz = dp(54)
        val m = dp(12)

        menuBtn = GlyphButton(this, Glyph.MENU).apply { setOnClickListener { toggleMenu() } }
        overlay.addView(menuBtn, FrameLayout.LayoutParams(sz, sz, Gravity.TOP or Gravity.START).apply { setMargins(m, m, 0, 0) })
        spectrum = SpectrumView(this).apply { setOnClickListener { if (!locked) frequencyDialog() } }
        overlay.addView(spectrum, FrameLayout.LayoutParams(-1, sz, Gravity.TOP).apply {
            setMargins(m + sz + dp(8), m, m + sz + dp(8), 0)
        })

        compassBtn = GlyphButton(this, Glyph.COMPASS).apply { setOnClickListener { onCompass() } }
        overlay.addView(compassBtn, FrameLayout.LayoutParams(sz, sz, Gravity.TOP or Gravity.END).apply { setMargins(0, m + sz + dp(10), m, 0) })

        locateBtn = GlyphButton(this, Glyph.LOCATE).apply { setOnClickListener { onLocate() } }
        overlay.addView(locateBtn, FrameLayout.LayoutParams(sz, sz, Gravity.TOP or Gravity.END).apply { setMargins(0, m + 2 * (sz + dp(10)), m, 0) })

        addBtn = PillButton(this).apply { setOnClickListener { onAddPoint() } }
        overlay.addView(addBtn, FrameLayout.LayoutParams(dp(230), dp(62), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { setMargins(0, 0, 0, dp(18)) })

        hudText = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 12.5f
            setLineSpacing(0f, 1.1f)
        }
        hudClear = hudButton("CLEAR SWEEP") {
            meas?.sweep?.clear()
            updateHud()
        }
        hudDelete = hudButton("DELETE POINT") { confirmDeleteSelected() }
        hud = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            addView(hudText)
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(hudClear)
                addView(hudDelete)
            })
            visibility = View.GONE
        }
        overlay.addView(hud, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(m, m + sz + dp(10), dp(80), 0) })

        menuScrim = View(this).apply { visibility = View.GONE; setOnClickListener { closeMenu() } }
        overlay.addView(menuScrim, FrameLayout.LayoutParams(-1, -1))
        menuPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(6), 0, dp(6))
        }
        fun item(text: String, act: () -> Unit): TextView {
            val t = TextView(this).apply {
                this.text = text
                textSize = 16f
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(18), 0, dp(26), 0)
                setOnClickListener { closeMenu(); act() }
            }
            menuPanel.addView(t, LinearLayout.LayoutParams(-1, dp(52)))
            return t
        }
        item("Reset session") { confirmReset() }
        item("Frequency") { frequencyDialog() }
        menuMapItem = item("Map mode") { toggleNight() }
        item("Settings") { settingsDialog() }
        item("Exit") { exitApp() }
        overlay.addView(menuPanel, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(m, m + sz + dp(6), 0, 0) })

        // Dialog host: a scrim and one card, rebuilt for every dialog, in the app's own theme.
        sheetHost = FrameLayout(this).apply { visibility = View.GONE }
        sheetHost.addView(View(this).apply {
            setBackgroundColor(0x99000000.toInt())
            setOnClickListener { closeSheet() }
        }, FrameLayout.LayoutParams(-1, -1))
        sheetCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            setPadding(dp(18), dp(16), dp(18), dp(10))
        }
        sheetHost.addView(sheetCard, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { setMargins(dp(14), dp(70), dp(14), 0) })
        overlay.addView(sheetHost, FrameLayout.LayoutParams(-1, -1))

        lockShield = View(this).apply {
            visibility = View.GONE
            isClickable = true
            setBackgroundColor(0x00000000)
        }
        overlay.addView(lockShield, FrameLayout.LayoutParams(-1, -1))
        lockHint = TextView(this).apply {
            text = "LOCKED\nhold 1 s to unlock"
            gravity = Gravity.CENTER
            textSize = 12f
            typeface = Typeface.MONOSPACE
            visibility = View.GONE
        }
        overlay.addView(lockHint, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { setMargins(0, m + sz + dp(4), m, 0) })

        lockBtn = GlyphButton(this, Glyph.LOCK)
        lockBtn.setOnTouchListener { _, e -> onLockTouch(e) }
        overlay.addView(lockBtn, FrameLayout.LayoutParams(sz, sz, Gravity.TOP or Gravity.END).apply { setMargins(0, m, m, 0) })

        setContentView(root)
    }

    private fun hudButton(label: String, act: () -> Unit) = TextView(this).apply {
        text = label
        textSize = 11.5f
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        setPadding(dp(4), dp(10), dp(16), dp(2))
        setOnClickListener { act() }
        visibility = View.GONE
    }

    private fun card(): GradientDrawable = GradientDrawable().apply {
        setColor(pal.panel)
        setStroke(dp(1), pal.stroke)
        cornerRadius = dp(14).toFloat()
    }

    private fun applyTheme() {
        pal = Pal(prefs.night)
        for (b in listOf(menuBtn, lockBtn, compassBtn, locateBtn)) b.pal = pal
        addBtn.pal = pal
        spectrum.pal = pal
        hud.background = card()
        hudText.setTextColor(pal.fg)
        hudClear.setTextColor(pal.accent)
        hudDelete.setTextColor(pal.danger)
        menuPanel.background = card()
        for (i in 0 until menuPanel.childCount) (menuPanel.getChildAt(i) as TextView).setTextColor(pal.fg)
        menuMapItem.text = if (prefs.night) "Map mode: NIGHT" else "Map mode: DAY"
        lockHint.setTextColor(pal.danger)
        lockHint.setShadowLayer(6f, 0f, 0f, if (prefs.night) Color.BLACK else Color.WHITE)
        sheetCard.background = card().apply { setColor(if (prefs.night) 0xFF0A0F14.toInt() else 0xFFFFFFFF.toInt()) }
    }

    private fun toggleMenu() {
        if (menuPanel.visibility == View.VISIBLE) closeMenu() else {
            menuPanel.visibility = View.VISIBLE
            menuScrim.visibility = View.VISIBLE
        }
    }

    private fun closeMenu() {
        menuPanel.visibility = View.GONE
        menuScrim.visibility = View.GONE
    }

    /** True when the current press began while unlocked, so its release may lock. */
    private var lockPressStartedUnlocked = false

    private fun onLockTouch(e: MotionEvent): Boolean {
        if (e.action == MotionEvent.ACTION_DOWN) lockPressStartedUnlocked = !locked
        if (!locked) {
            if (e.action == MotionEvent.ACTION_UP && lockPressStartedUnlocked && e.x in 0f..lockBtn.width.toFloat() && e.y in 0f..lockBtn.height.toFloat()) {
                locked = true
                closeMenu()
                closeSheet()
                lockShield.visibility = View.VISIBLE
                lockHint.visibility = View.VISIBLE
                lockBtn.on = true
            }
            return true
        }
        when (e.action) {
            MotionEvent.ACTION_DOWN -> {
                holdAnim?.cancel()
                holdAnim = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 1000
                    addUpdateListener { lockBtn.hold = it.animatedValue as Float }
                    addListener(object : android.animation.AnimatorListenerAdapter() {
                        var cancelled = false
                        override fun onAnimationCancel(a: android.animation.Animator) { cancelled = true }
                        override fun onAnimationEnd(a: android.animation.Animator) {
                            if (cancelled) return
                            locked = false
                            lockShield.visibility = View.GONE
                            lockHint.visibility = View.GONE
                            lockBtn.on = false
                            lockBtn.hold = 0f
                        }
                    })
                    start()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                holdAnim?.cancel()
                lockBtn.hold = 0f
            }
        }
        return true
    }

    private fun onCompass() {
        if (follow) {
            follow = false
            js("PEL.north()")
        } else if (abs(mapBearing) > 1.0) {
            js("PEL.north()")
        } else {
            follow = true
            smoothHdg = Double.NaN
        }
        compassBtn.on = follow
    }

    private fun onLocate() {
        val l = gps.last
        val lat: Double
        val lon: Double
        if (meas != null) { lat = meas!!.lat; lon = meas!!.lon }
        else if (l != null) { lat = l.latitude; lon = l.longitude }
        else { toast(if (gps.enabled) "Waiting for a GPS fix…" else "GPS is switched off"); return }
        val z = max(lastCam?.zoom ?: 0.0, 13.5)
        js("PEL.fly(${num(lat)},${num(lon)},${num(z)})")
    }

    // --------------------------------------------------------------- bridge

    private fun num(v: Double) = fmt("%.7f", v)

    private fun js(code: String) {
        if (isDestroyed) return
        web.evaluateJavascript(code, null)
    }

    private inner class Bridge {
        @JavascriptInterface fun onReady() = main.post {
            mapReady = true
            pushAll()
            resumeDraft()
            updateHud()
        }
        @JavascriptInterface fun onLine(id: String) = main.post {
            if (meas == null) { selectedId = id; recompute(); pushAll(); updateHud() }
        }
        @JavascriptInterface fun onMap() = main.post {
            if (selectedId != null) { selectedId = null; pushAll(); updateHud() }
            closeMenu()
        }
        @JavascriptInterface fun onBearing(b: Double) = main.post {
            mapBearing = b
            compassBtn.mapBearing = b.toFloat()
        }
        @JavascriptInterface fun onUserMove() = main.post {
            if (follow) { follow = false; compassBtn.on = false }
        }
        @JavascriptInterface fun onCamera(lat: Double, lon: Double, z: Double, b: Double) = main.post {
            lastCam = Camera(lat, lon, z, b)
            camDirty = true
        }
    }

    // ------------------------------------------------------------ location

    private fun onFix(l: android.location.Location) {
        heading.updateDeclination(l.latitude, l.longitude, if (l.hasAltitude()) l.altitude else 0.0)
        if (!firstFixDone && mapReady && session.camera == null) {
            firstFixDone = true
            js("PEL.fly(${num(l.latitude)},${num(l.longitude)},13.5)")
        }
    }

    // ------------------------------------------------------------ SDR source

    /**
     * The SDR streams whenever the app is in front, so the spectrum window shows
     * whether a signal is there before a point is started. Measuring only decides
     * whether the readings are also fed into a sweep.
     */
    private fun ensureSource() {
        if (source != null || waitingUsb) return
        srcTryAt = SystemClock.uptimeMillis()
        val cfg = prefs.sdrConfig()
        var created: MeasSource? = null
        val onMeas = { x: Meas ->
            live = x
            liveAt = SystemClock.uptimeMillis()
            val mm = meas
            if (mm != null) {
                mm.sweep.add(x.tNanos, heading.at(x.tNanos), x.snrDb)
                mm.snr = x.snrDb
                mm.clip = x.clip
            }
        }
        val onState = { s: SrcState, msg: String ->
            srcState = s
            srcMsg = msg
            if (s == SrcState.ERROR) main.post { if (source === created) source = null }
        }
        if (prefs.sim) {
            if (prefs.simLat.isNaN()) {
                val c = lastCam ?: session.camera
                val t = Geo.dest(c?.lat ?: 50.45, c?.lon ?: 30.52, 55.0, 4000.0)
                prefs.simLat = t[0]; prefs.simLon = t[1]
            }
            val pos = {
                val mm = meas
                val c = lastCam ?: session.camera
                if (mm != null) doubleArrayOf(mm.lat, mm.lon) else doubleArrayOf(c?.lat ?: 50.45, c?.lon ?: 30.52)
            }
            val s = SimSource(cfg, pos, { t -> heading.at(t) }, prefs.simLat, prefs.simLon, onMeas, onState)
            created = s
            source = s
            s.start()
            return
        }
        val devs = RtlDevice.find(usb)
        if (devs.isEmpty()) {
            srcState = SrcState.ERROR
            srcMsg = "NO SDR - plug the dongle in"
            return
        }
        val dev = devs[0]
        if (!usb.hasPermission(dev)) {
            srcState = SrcState.ERROR
            srcMsg = "tap OK on the USB prompt"
            if (permAsked.add(dev.deviceName)) {
                waitingUsb = true
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                val pi = PendingIntent.getBroadcast(this, 0, Intent(usbAction).setPackage(packageName), flags)
                usb.requestPermission(dev, pi)
            }
            return
        }
        srcState = SrcState.OPENING
        srcMsg = "opening dongle"
        val s = RtlSource(usb, dev, cfg, onMeas, onState)
        created = s
        source = s
        s.start()
    }

    private fun stopSource() {
        val s = source ?: return
        source = null
        live = null
        Thread { s.stop() }.start()
    }

    private fun restartSource() {
        stopSource()
        main.postDelayed({ ensureSource() }, 400)
    }

    private fun applyConfig() {
        source?.config = prefs.sdrConfig()
    }

    /** Null when readings are flowing, otherwise why not. */
    private fun sourceProblem(): String? {
        if (source == null || srcState == SrcState.ERROR) return srcMsg
        val lv = live
        if (lv == null || SystemClock.uptimeMillis() - liveAt > 1500) return "no data from the SDR yet - $srcMsg"
        return null
    }

    // ---------------------------------------------------------- measurement

    private fun onAddPoint() {
        if (meas != null) stopMeasure(true) else startMeasure()
    }

    private fun startMeasure() {
        if (meas != null) return
        selectedId = null
        val sim = prefs.sim
        sourceProblem()?.let { toast("SDR is not ready: $it"); return }
        val lat: Double
        val lon: Double
        if (sim) {
            val c = lastCam ?: session.camera
            if (c == null) { toast("Map is not ready yet"); return }
            lat = c.lat; lon = c.lon
        } else {
            val l = gps.last
            if (l == null) { toast(if (gps.enabled) "Waiting for a GPS fix…" else "Switch GPS on to place a point"); return }
            lat = l.latitude; lon = l.longitude
        }
        meas = Measure(lat, lon, System.currentTimeMillis(), prefs.freqMhz, sim, Sweep())
        session.draft = null
        recompute(); pushAll(); updateHud()
    }

    private fun resumeDraft() {
        val d = session.draft ?: return
        if (meas != null) return
        meas = Measure(d.lat, d.lon, d.time, d.freqMhz, d.simulated, d.sweep)
        session.draft = null
        recompute(); pushAll(); updateHud()
    }

    private fun cancelMeasure() {
        meas = null
        recompute(); pushAll(); updateHud()
    }

    private fun stopMeasure(save: Boolean) {
        val m = meas ?: return
        meas = null
        if (save) {
            val sw = m.sweep.copy()
            val fit = sw.fit()
            if (fit == null) {
                toast("No signal above 3 dB was found, so nothing was saved")
            } else {
                session.points.add(Point(
                    "p" + System.currentTimeMillis(), m.lat, m.lon, m.time, m.freq,
                    fit.bearing, fit.sigma, fit.hpbw, fit.peakSnr, m.sim, sw.all,
                ))
                if (fit.partial) toast("Saved, but the beam was only swept on one side: the bearing is a guess")
            }
        }
        session.draft = null
        recompute(); saveSession(); pushAll(); updateHud()
    }

    // ------------------------------------------------------------ solving

    private fun recompute() {
        val off = prefs.hdgOffset.toDouble()
        val list = ArrayList<Ray>()
        for (p in session.points) list.add(Ray(p.id, p.lat, p.lon, Geo.norm360(p.bearing + off), p.sigma))
        val m = meas
        if (m != null) {
            val f = m.sweep.fit()
            if (f != null) list.add(Ray("live", m.lat, m.lon, Geo.norm360(f.bearing + off), f.sigma))
        }
        rays = list
        sol = Solver.solve(list, prefs.vecLenM, prefs.maxRangeM)
    }

    private fun pushAll() {
        if (!mapReady) return
        val n = session.points.size
        js("PEL.set('saved'," + Render.saved(session.points, rays.take(n), sol.ext, selectedId, prefs.night) + ")")
        js("PEL.set('cross'," + Render.cross(sol) + ")")
        pushFan()
        pushMe()
    }

    private fun pushFan() {
        if (!mapReady) return
        val base = prefs.vecLenM
        val off = prefs.hdgOffset.toDouble()
        // The weaker vectors are a quarter of the screen width long, whatever the zoom.
        val cam = lastCam ?: session.camera
        val widthDp = resources.displayMetrics.widthPixels / resources.displayMetrics.density
        val mpp = 40075016.686 * Math.cos(Math.toRadians(cam?.lat ?: 50.0)) / (512.0 * Math.pow(2.0, cam?.zoom ?: 15.0))
        val shortLen = minOf(0.25 * widthDp * mpp, 0.5 * base)
        val m = meas
        val sel = selectedId?.let { id -> session.points.indexOfFirst { it.id == id } } ?: -1
        val json = when {
            m != null -> {
                val sw = m.sweep.copy()
                val f = sw.fit()
                val peak = f?.peakSnr ?: (sw.all.filter { !it.isNaN() }.maxOrNull()?.toDouble() ?: 0.0)
                val main = if (f != null && rays.isNotEmpty()) sol.ext[rays.size - 1] else base
                Render.fan(m.lat, m.lon, sw.all, off, if (f != null) f.bearing + off else Double.NaN,
                    f?.sigma ?: 0.0, peak, base, main, prefs.night, shortLen)
            }
            sel >= 0 -> {
                val p = session.points[sel]
                Render.fan(p.lat, p.lon, p.bins, off, p.bearing + off, p.sigma, p.snr, base, sol.ext[sel], prefs.night, shortLen)
            }
            else -> Render.EMPTY
        }
        js("PEL.set('fan',$json)")
    }

    private fun pushMe() {
        if (!mapReady) return
        val m = meas
        val l = gps.last
        val lat = m?.lat ?: l?.latitude ?: Double.NaN
        val lon = m?.lon ?: l?.longitude ?: Double.NaN
        val aim = if (m != null && heading.available) Geo.norm360(heading.latest + prefs.hdgOffset) else Double.NaN
        val tx = if (m?.sim == true && !prefs.simLat.isNaN()) doubleArrayOf(prefs.simLat, prefs.simLon) else null
        js("PEL.set('me'," + Render.me(lat, lon, aim, prefs.vecLenM * 0.4, tx) + ")")
    }

    // ------------------------------------------------------------- ticking

    private val tick = object : Runnable {
        override fun run() {
            tickN++
            updateSpectrum()
            if (source == null && !waitingUsb && SystemClock.uptimeMillis() - srcTryAt > 3000) ensureSource()

            if (tickN % 2 == 0) {
                val m = meas
                if (m != null) {
                    recompute()
                    if (mapReady) {
                        val n = session.points.size
                        js("PEL.set('saved'," + Render.saved(session.points, rays.take(n), sol.ext, selectedId, prefs.night) + ")")
                        js("PEL.set('cross'," + Render.cross(sol) + ")")
                        pushFan()
                        pushMe()
                    }
                    updateHud()
                } else if (tickN % 10 == 0) {
                    pushMe()
                    if (hud.visibility == View.VISIBLE) updateHud()
                }
                if (follow && mapReady && heading.available) {
                    val h = heading.latest
                    smoothHdg = if (smoothHdg.isNaN()) h else Geo.norm360(smoothHdg + Geo.angDiff(h, smoothHdg) * 0.4)
                    js("PEL.bearing(${num(smoothHdg)},250)")
                }
                if (camDirty && tickN % 20 == 0) saveSession()
            }
            main.postDelayed(this, 100)
        }
    }

    private fun updateSpectrum() {
        val lv = live
        val fresh = lv != null && source != null && SystemClock.uptimeMillis() - liveAt < 1500
        val cfg = prefs.sdrConfig()
        val span = lv?.spanHz ?: 200_000f
        val status = when {
            srcState == SrcState.ERROR -> srcMsg
            source == null -> "starting"
            else -> "waiting for data"
        }
        spectrum.set(lv?.spec, lv?.snrDb ?: Float.NaN, prefs.freqMhz, status, prefs.sim,
            (cfg.bwHz / span).coerceIn(0.01f, 0.5f), fresh)
    }

    // ----------------------------------------------------------------- HUD

    private fun updateHud() {
        val m = meas
        val sel = selectedId?.let { id -> session.points.firstOrNull { it.id == id } }
        addBtn.active = m != null
        addBtn.text = if (m != null) "DONE" else "ADD POINT"
        if (m == null && sel == null) { hud.visibility = View.GONE; return }
        hud.visibility = View.VISIBLE
        hudClear.visibility = if (m != null) View.VISIBLE else View.GONE
        hudDelete.visibility = if (m == null) View.VISIBLE else View.GONE
        val off = prefs.hdgOffset.toDouble()
        val sb = StringBuilder()
        if (m != null) {
            val sw = m.sweep.copy()
            val f = sw.fit()
            sb.append(fmt("POINT %d  %.3f MHz\n", session.points.size + 1, m.freq))
            sb.append(if (m.sim) "SIMULATED - not a real signal\n" else "RTL-SDR  $srcMsg\n")
            if (srcState == SrcState.ERROR) sb.append("ERROR: $srcMsg\n")
            sb.append(fmt("SNR %5.1f dB", if (m.snr.isNaN()) 0.0 else m.snr.toDouble()))
            if (f != null) sb.append(fmt("  peak %.1f", f.peakSnr))
            sb.append('\n')
            if (f != null) {
                sb.append(fmt("BRG %05.1f +/-%.1f", Geo.norm360(f.bearing + off), f.sigma))
                sb.append(if (f.hpbw.isNaN()) "\n" else fmt("  HPBW %.0f\n", f.hpbw))
                if (abs(f.lag) > 0.1) sb.append(fmt("lag cancelled %+.1f deg\n", f.lag))
            } else sb.append("BRG ---  (sweep until the SNR rises above 3 dB)\n")
            sb.append(fmt("HDG %05.1f  turning %+.0f deg/s\n", Geo.norm360(heading.latest + off), sw.rate))
            val acc = gps.last?.accuracy
            if (!m.sim) sb.append(if (acc != null) fmt("GPS +/-%.0f m\n", acc.toDouble()) else "GPS ---\n")
            if (!heading.available) sb.append("NO COMPASS SENSOR\n")
            if (m.clip > 0.01f) sb.append("OVERLOAD - lower the gain in Settings\n")
            else if (f != null && f.partial) sb.append("sweep wider: pass both sides of the beam\n")
            else if (abs(sw.rate) > 90) sb.append("turn slower\n")
        } else if (sel != null) {
            val idx = session.points.indexOf(sel)
            sb.append(fmt("POINT %d  %.3f MHz\n", idx + 1, sel.freqMhz))
            sb.append(SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(sel.time))).append('\n')
            if (sel.simulated) sb.append("SIMULATED - not a real signal\n")
            sb.append(fmt("BRG %05.1f +/-%.1f", Geo.norm360(sel.bearing + off), sel.sigma))
            sb.append(if (sel.hpbw.isNaN()) "\n" else fmt("  HPBW %.0f\n", sel.hpbw))
            sb.append(fmt("peak SNR %.1f dB\n", sel.snr))
            sb.append(fmt("%.5f, %.5f\n", sel.lat, sel.lon))
        }
        hudText.text = sb.toString().trimEnd()
    }

    // ------------------------------------------------------------- actions

    private fun toggleNight() {
        prefs.night = !prefs.night
        applyTheme()
        js("PEL.night(${prefs.night})")
        main.postDelayed({ pushAll() }, 300)
        updateHud()
    }

    private fun exitApp() {
        meas?.let { m ->
            session.draft = Draft(m.lat, m.lon, m.time, m.freq, m.sim, m.sweep.copy())
            meas = null
        }
        stopSource()
        saveSession()
        finishAndRemoveTask()
    }

    // ------------------------------------------------------- themed dialogs

    private fun closeSheet() {
        sheetHost.visibility = View.GONE
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(sheetHost.windowToken, 0)
    }

    private fun sheetText(t: String, sp: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = t
        textSize = sp
        setTextColor(color)
        typeface = if (bold) Typeface.create(Typeface.MONOSPACE, Typeface.BOLD) else Typeface.MONOSPACE
    }

    private fun sheetButton(label: String, color: Int, act: () -> Unit) = TextView(this).apply {
        text = label
        textSize = 14f
        setTextColor(color)
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        setPadding(dp(16), dp(12), dp(16), dp(12))
        setOnClickListener { act() }
    }

    /** Shows [body] in a themed card. [onOk] returns true to close. */
    private fun showSheet(title: String, body: View, ok: String?, danger: Boolean = false, onOk: (() -> Boolean)? = null) {
        applyTheme()
        sheetCard.removeAllViews()
        sheetCard.addView(sheetText(title, 17f, pal.fg, true))
        sheetCard.addView(MaxHeightScroll(this, (resources.displayMetrics.heightPixels * 0.66).toInt()).apply {
            isVerticalScrollBarEnabled = false
            addView(body)
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
        row.addView(sheetButton(if (ok == null) "CLOSE" else "CANCEL", pal.dim) { closeSheet() })
        if (ok != null) row.addView(sheetButton(ok, if (danger) pal.danger else pal.accent) {
            if (onOk == null || onOk()) closeSheet()
        })
        sheetCard.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        sheetHost.visibility = View.VISIBLE
    }

    private fun message(t: String): View = sheetText(t, 14f, pal.fg).apply { setPadding(0, dp(6), 0, dp(6)) }

    private fun confirmReset() {
        showSheet("Reset session?", message("All points and vectors will be deleted. This cannot be undone."), "RESET", true) {
            cancelMeasure()
            session.points.clear()
            session.draft = null
            selectedId = null
            SessionStore.clear(this)
            recompute(); pushAll(); updateHud()
            true
        }
    }

    private fun confirmDeleteSelected() {
        val id = selectedId ?: return
        showSheet("Delete this point?", message("The point and its vector will be removed."), "DELETE", true) {
            session.points.removeAll { it.id == id }
            selectedId = null
            recompute(); saveSession(); pushAll(); updateHud()
            true
        }
    }

    private fun field(text: String, type: Int, width: Int = 0): EditText = EditText(this).apply {
        inputType = type
        setText(text)
        setSelection(text.length)
        setTextColor(pal.fg)
        setHintTextColor(pal.dim)
        textSize = 15f
        typeface = Typeface.MONOSPACE
        gravity = Gravity.CENTER
        isSingleLine = true
        backgroundTintList = ColorStateList.valueOf(pal.accent)
        if (width > 0) minimumWidth = width
    }

    private fun frequencyDialog() {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(message("Centre of the channel the signal is measured in. The dongle tunes 24 - 1766 MHz."))
        val et = field(fmt("%.4f", prefs.freqMhz).trimEnd('0').trimEnd('.'),
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        col.addView(et, LinearLayout.LayoutParams(-1, -2))
        col.addView(sheetText("MHz", 11f, pal.dim).apply { gravity = Gravity.CENTER })
        showSheet("Monitored frequency", col, "SET") {
            val v = et.text.toString().replace(',', '.').toDoubleOrNull()
            if (v == null || v < 1.0 || v > 1766.0) {
                toast("Enter a frequency between 1 and 1766 MHz")
                false
            } else {
                prefs.freqMhz = v
                applyConfig()
                updateHud()
                true
            }
        }
    }

    private fun stepBtn(label: String, act: () -> Unit) = TextView(this).apply {
        text = label
        textSize = 20f
        gravity = Gravity.CENTER
        setTextColor(pal.accent)
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        background = GradientDrawable().apply { setStroke(dp(1), pal.stroke); cornerRadius = dp(10).toFloat() }
        setOnClickListener { act() }
    }

    /** One setting: its name, and  - value +  with the current value always showing. */
    private fun stepRow(label: String, items: List<String>, start: Int, onChange: (Int) -> Unit): View {
        var idx = start.coerceIn(0, items.size - 1)
        val value = sheetText(items[idx], 15f, pal.accent, true).apply { gravity = Gravity.CENTER }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        row.addView(sheetText(label, 12.5f, pal.dim), LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(stepBtn("-") {
            if (idx > 0) { idx--; value.text = items[idx]; onChange(idx) }
        }, LinearLayout.LayoutParams(dp(42), dp(42)))
        row.addView(value, LinearLayout.LayoutParams(dp(104), -2))
        row.addView(stepBtn("+") {
            if (idx < items.size - 1) { idx++; value.text = items[idx]; onChange(idx) }
        }, LinearLayout.LayoutParams(dp(42), dp(42)))
        row.setPadding(0, dp(5), 0, dp(5))
        return row
    }

    private fun fieldRow(label: String, e: EditText): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        row.addView(sheetText(label, 12.5f, pal.dim), LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(e, LinearLayout.LayoutParams(dp(188), -2))
        row.setPadding(0, dp(5), 0, dp(5))
        return row
    }

    private fun settingsDialog() {
        var rateI = prefs.rateIdx
        var gainI = prefs.gainIdx
        var bwI = prefs.bwIdx
        var avgI = prefs.avgIdx
        var vecI = prefs.vecIdx
        var maxI = prefs.maxIdx
        var simOn = prefs.sim

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(stepRow("Sample rate", Prefs.RATES.map { fmt("%.3f MS/s", it / 1e6) }, rateI) { rateI = it })

        val gainValue = sheetText("", 15f, pal.accent, true)
        fun gl() { gainValue.text = fmt("%.1f dB", GAINS[gainI] / 10.0) }
        gl()
        val gainHead = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8), 0, 0) }
        gainHead.addView(sheetText("Tuner gain (fixed, no AGC)", 12.5f, pal.dim), LinearLayout.LayoutParams(0, -2, 1f))
        gainHead.addView(gainValue)
        col.addView(gainHead)
        col.addView(SeekBar(this).apply {
            max = GAINS.size - 1
            progress = gainI
            progressTintList = ColorStateList.valueOf(pal.accent)
            thumbTintList = ColorStateList.valueOf(pal.accent)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) { gainI = p; gl() }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        })

        col.addView(stepRow("Channel width", Prefs.BWS.map { fmt("%.2f", it / 1000.0).trimEnd('0').trimEnd('.') + " kHz" }, bwI) { bwI = it })
        col.addView(stepRow("Averaging", Prefs.AVGS.map { "$it ms" }, avgI) { avgI = it })
        col.addView(stepRow("Vector length", Prefs.VEC_KM.map { fmt("%.0f km", it) }, vecI) { vecI = it })
        col.addView(stepRow("Extend up to", Prefs.MAX_KM.map { fmt("%.0f km", it) }, maxI) { maxI = it })

        val ppm = field(prefs.ppm.toString(), InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED)
        col.addView(fieldRow("Frequency correction, ppm", ppm))
        val offEt = field(fmt("%.1f", prefs.hdgOffset),
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED)
        col.addView(fieldRow("Compass offset, degrees", offEt))
        col.addView(sheetButton("ESTIMATE OFFSET FROM MY POINTS", pal.accent) {
            val cur = offEt.text.toString().replace(',', '.').toDoubleOrNull() ?: 0.0
            val rs = session.points.map { Ray(it.id, it.lat, it.lon, Geo.norm360(it.bearing + cur), it.sigma) }
            val d = Solver.estimateOffset(rs, prefs.vecLenM, prefs.maxRangeM)
            if (d == null) toast("Not enough agreeing lines (3+ pointing at one transmitter) to estimate it")
            else {
                offEt.setText(fmt("%.1f", cur + d))
                toast(fmt("Lines agree best with %+.1f deg more. Press OK to apply.", d))
            }
        })

        val simValue = sheetText(if (simOn) "ON" else "OFF", 15f, if (simOn) pal.ok else pal.dim, true).apply { gravity = Gravity.CENTER }
        val simRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(10), 0, dp(2)) }
        simRow.addView(sheetText("Simulation", 12.5f, pal.dim), LinearLayout.LayoutParams(0, -2, 1f))
        simRow.addView(simValue, LinearLayout.LayoutParams(dp(104), dp(42)).apply { }
        )
        simValue.background = GradientDrawable().apply { setStroke(dp(1), pal.stroke); cornerRadius = dp(10).toFloat() }
        simValue.setOnClickListener {
            simOn = !simOn
            simValue.text = if (simOn) "ON" else "OFF"
            simValue.setTextColor(if (simOn) pal.ok else pal.dim)
        }
        col.addView(simRow)
        col.addView(sheetText(
            "A virtual transmitter, no dongle needed. Points are placed at the map centre and everything is marked SIMULATED.",
            11f, pal.dim))
        col.addView(sheetText(
            "The antenna is taken to point out of the top edge of a phone held flat, or out of the back of a phone held upright.",
            11f, pal.dim).apply { setPadding(0, dp(10), 0, dp(4)) })

        showSheet("Settings", col, "OK") {
            val simChanged = simOn != prefs.sim
            prefs.rateIdx = rateI
            prefs.gainIdx = gainI
            prefs.bwIdx = bwI
            prefs.avgIdx = avgI
            prefs.ppm = ppm.text.toString().toIntOrNull() ?: 0
            prefs.vecIdx = vecI
            prefs.maxIdx = maxI
            prefs.hdgOffset = offEt.text.toString().replace(',', '.').toFloatOrNull() ?: 0f
            prefs.sim = simOn
            if (simChanged) {
                if (meas != null) cancelMeasure()
                restartSource()
            } else applyConfig()
            recompute(); pushAll(); updateHud()
            true
        }
    }
}
