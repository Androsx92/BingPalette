package app.bingpalette

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.app.WallpaperManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import java.io.File
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * 1. Downloads today's Bing image and sets it as wallpaper (home / lock / both).
 * 2. Optionally opens Settings > Wallpaper and style > Colour palette and taps "Apply".
 *
 * Runs automatically once per day per screen (inner / cover on a foldable):
 * on unlock, or when the phone is folded / unfolded.
 */
class PaletteService : AccessibilityService() {

    companion object {
        const val PREFS = "cfg"
        const val TAG = "BingPalette"

        @Volatile
        var instance: PaletteService? = null

        /** Called on the main thread when a run starts (true) or ends (false); used by the progress line on Home. */
        var runListener: ((Boolean) -> Unit)? = null

        /** Short pause after folding / unfolding before touching the wallpaper (as before 3.1). */
        private const val SETTLE_MS = 2500L

        // Labels as they appear in Samsung One UI, one set per phone language.
        // "marker" = a text that only exists on the Colour palette page.
        private class Labels(
            val wallpaper: List<String>,
            val palette: List<String>,
            val marker: List<String>,
            val apply: List<String>
        )

        private val LANGS = listOf(
            Labels( // English
                listOf("Wallpaper and style"),
                listOf("Colour palette", "Color palette"),
                listOf("Apply palette to app icons"),
                listOf("Apply")
            ),
            Labels( // Deutsch
                listOf("Hintergrundbild und Stil"),
                listOf("Farbpalette"),
                listOf("Palette auf App-Symbole anwenden"),
                listOf("Anwenden")
            ),
            Labels( // Italiano
                listOf("Sfondo e stile"),
                listOf("Tavolozza dei colori"),
                listOf("Applica tavolozza a icone app"),
                listOf("Applica")
            )
        )
    }

    private val main = Handler(Looper.getMainLooper())
    private var running = false
        set(v) {
            val changed = field != v
            field = v
            if (changed) main.post { runListener?.invoke(v) }
        }
    val isRunning get() = running
    private var lastFoldAt = 0L
    private var lastScreen: String? = null
    private fun settled() = SystemClock.elapsedRealtime() - lastFoldAt >= SETTLE_MS
    private var lastAttemptAt = 0L
    private var runState = "cover"
    /** An image picked from "Last 7 days": used instead of today's on the next run. */
    @Volatile private var pickedInfo: Bing.Info? = null
    private var lastNight: Boolean? = null
    private var startedAt = 0L
    private var paletteSeenAt = 0L
    private var applied = false
    private var appliedAt = 0L

    private fun prefs() = getSharedPreferences(PREFS, MODE_PRIVATE)
    private fun today() = SimpleDateFormat("yyyyMMdd", Locale.US).format(Calendar.getInstance().time)

    /** "inner" = unfolded / large display, "cover" = folded or normal phone. */
    private fun screenState(): String {
        val dm = DisplayMetrics()
        val d = (getSystemService(DISPLAY_SERVICE) as DisplayManager).getDisplay(Display.DEFAULT_DISPLAY)
        @Suppress("DEPRECATION")
        d.getRealMetrics(dm)
        val minDp = minOf(dm.widthPixels, dm.heightPixels) / dm.density
        return if (minDp >= 500) "inner" else "cover"
    }

    private fun shouldRun(): Boolean {
        val p = prefs()
        if (!p.getBoolean("auto", true)) return false
        val state = screenState()
        when (p.getInt("screens", 0)) {
            1 -> if (state != "inner") return false
            2 -> if (state != "cover") return false
        }
        val cal = Calendar.getInstance()
        val minutes = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        if (minutes < p.getInt("hour", 5) * 60 + p.getInt("minute", 0)) return false
        if (p.getString("last_$state", "") == today()) return false
        if (p.getString("pause_day", "") == today()) return false
        // an image picked from the last 7 days stays for the rest of the day
        if (p.getString("picked_day", "") == today()) return false
        if (lastAttemptAt != 0L && SystemClock.elapsedRealtime() - lastAttemptAt < 10 * 60 * 1000) return false
        return true
    }

    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!settled()) {
                // just folded / unfolded: let the screen settle first, foldCheck does the rest
                main.removeCallbacks(foldCheck)
                main.postDelayed(foldCheck, SETTLE_MS - (SystemClock.elapsedRealtime() - lastFoldAt) + 100)
                return
            }
            if (shouldRun()) runNow(manual = false) else main.postDelayed({ checkDim() }, 1500)
        }
    }

    private val foldCheck: Runnable = object : Runnable {
        override fun run() {
            if (!settled()) {
                main.postDelayed(this, SETTLE_MS - (SystemClock.elapsedRealtime() - lastFoldAt) + 100)
                return
            }
            val km = getSystemService(KeyguardManager::class.java)
            val pm = getSystemService(PowerManager::class.java)
            if (!running && pm.isInteractive && !km.isKeyguardLocked) {
                if (shouldRun()) runNow(manual = false) else checkDim()
            }
        }
    }

    /** Each screen of a foldable has its own wallpaper: after folding / unfolding, fix this screen's dimming if needed. */
    private fun checkDim() {
        if (running || !settled()) return
        val p = prefs()
        if (p.getInt("wp_mode", 0) == 1) return
        val want = p.getBoolean("night_dim", false) && isNight()
        if (p.getBoolean("dimmed_" + screenState(), false) != want) reapplyDim()
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            val st = screenState()
            if (st != lastScreen) {
                // folded or unfolded: wait until the screen has been stable for a few seconds
                lastScreen = st
                lastFoldAt = SystemClock.elapsedRealtime()
                main.removeCallbacks(foldCheck)
                main.postDelayed(foldCheck, SETTLE_MS)
            } else if (settled()) {
                main.removeCallbacks(foldCheck)
                main.postDelayed(foldCheck, 2500)
            }
        }
    }

    override fun onServiceConnected() {
        instance = this
        val filter = IntentFilter(Intent.ACTION_USER_PRESENT)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(unlockReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(unlockReceiver, filter)
        }
        (getSystemService(DISPLAY_SERVICE) as DisplayManager).registerDisplayListener(displayListener, main)
        lastNight = isNight()
        lastScreen = screenState()
    }

    private fun isNight() = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
        android.content.res.Configuration.UI_MODE_NIGHT_YES

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        val night = (newConfig.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        if (lastNight != null && night != lastNight) {
            lastNight = night
            // only while unlocked; otherwise it's fixed right after the next unlock
            if (prefs().getBoolean("night_dim", false) && !getSystemService(KeyguardManager::class.java).isKeyguardLocked)
                main.postDelayed({ checkDim() }, 2500)
        }
        lastNight = night
    }

    /** Set the cached picture again (dimmed or not) after dark mode or the "Dim" option changed. No palette run. */
    @Volatile private var dimBusy = false

    fun reapplyDim() {
        if (running || dimBusy) return
        val p = prefs()
        if (p.getInt("wp_mode", 0) == 1) return
        val file = File(cacheDir, "bing.jpg")
        if (!file.exists()) return
        runState = screenState()
        dimBusy = true
        Thread {
            try { setTargets(file) } catch (e: Exception) { Log.e(TAG, "dim failed", e) } finally { dimBusy = false }
        }.start()
    }

    /** Use one of the last 7 days' images now (wallpaper + palette, like Run). */
    fun runWith(info: Bing.Info) {
        if (running) return
        pickedInfo = info
        prefs().edit().putString("picked_day", today()).apply()
        runNow(manual = true)
    }

    override fun onDestroy() {
        instance = null
        hideCover()
        try {
            unregisterReceiver(unlockReceiver)
            (getSystemService(DISPLAY_SERVICE) as DisplayManager).unregisterDisplayListener(displayListener)
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    // ---------------------------------------------------------------- step 1: wallpaper

    /**
     * @param manual true when started with the buttons in the app, false for the automatic daily run
     * @param wallpaperOnly true = never touch the colour palette on this run
     */
    fun runNow(manual: Boolean = true, wallpaperOnly: Boolean = false, retry: Boolean = false) {
        if (running) return
        if (!manual && !retry && prefs().getBoolean("wifi_only", false) && !onUnmeteredNetwork()) {
            lastAttemptAt = SystemClock.elapsedRealtime()
            runState = screenState()
            logRun(getString(R.string.wifi_skipped), false)
            return
        }
        running = true
        if (!retry) { paletteRetried = false; basicFailedRun = false }
        lastAttemptAt = SystemClock.elapsedRealtime()
        runState = screenState()
        toast(getString(if (runState == "inner") R.string.start_inner else R.string.start_cover))
        Thread {
            var error: String? = null
            try {
                fetchAndSetWallpaper()
            } catch (e: Exception) {
                Log.e(TAG, "wallpaper failed", e)
                error = e.message ?: e.javaClass.simpleName
            }
            main.post {
                if (error == null) {
                    val p = prefs()
                    p.edit().putString("last_$runState", today()).apply()
                    // palette_when: 0 = daily automatic run only, 1 = "Run now" only, 2 = both
                    val whenOk = when (p.getInt("palette_when", 2)) {
                        0 -> !manual
                        1 -> manual
                        else -> true
                    }
                    // an automatic run touches the palette only once per day (not again for the 2nd screen)
                    val onceOk = manual || p.getString("palette_day", "") != today()
                    if (p.getBoolean("palette", true) && !wallpaperOnly && whenOk && onceOk) {
                        if (!manual) p.edit().putString("palette_day", today()).apply()
                        beginPalette()
                    } else {
                        running = false
                        report(getString(R.string.wp_set), true)
                    }
                } else if (!retry) {
                    // one automatic retry (e.g. network not ready right after unlocking)
                    logRun(getString(R.string.wp_failed_retry, error ?: ""), false)
                    toast(getString(R.string.wp_retry_toast))
                    main.postDelayed({ running = false; runNow(manual, wallpaperOnly, retry = true) }, 5000)
                } else {
                    running = false
                    report(getString(R.string.wp_failed, error ?: ""), false)
                }
            }
        }.start()
    }

    /** True on Wi-Fi (or any other unmetered connection). */
    private fun onUnmeteredNetwork(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    private fun fetchAndSetWallpaper() {
        val p = prefs()
        val mkt = p.getString("mkt", "de-DE") ?: "de-DE"
        val picked = pickedInfo
        pickedInfo = null
        if (picked == null) prefs().edit().remove("picked_day").apply()
        val info = picked ?: Bing.info(mkt)
        val bytes = try {
            Bing.image(info, "UHD")
        } catch (e: Exception) {
            Bing.image(info, "1920x1080")
        }
        val file = File(cacheDir, "bing.jpg")
        file.writeBytes(bytes)
        p.edit().putString("w_title", info.title).putString("w_copy", info.copyright)
            .putString("w_date", info.date).apply()
        BingWidget.refresh(this)

        val target = p.getInt("target", 0)
        if (p.getInt("wp_mode", 0) == 1) {
            // Parallax: the live wallpaper on the home screen shows the new picture;
            // the lock screen (if wanted) still gets a normal wallpaper.
            ParallaxWallpaper.file(this).writeBytes(bytes)
            ParallaxWallpaper.reload()
            if (target != 1) setStatic(file, WallpaperManager.FLAG_LOCK)
            return
        }
        setTargets(file)
    }

    /**
     * Home and lock screen as two separate steps, each with a picture made for the screen in use.
     * If the phone is folded / unfolded in between, the lock screen is left for that screen's own run
     * (One UI showed the inner screen's lock picture cut off on the cover screen).
     */
    private fun setTargets(file: File) {
        when (prefs().getInt("target", 0)) {
            1 -> setStatic(file, WallpaperManager.FLAG_SYSTEM)
            2 -> setStatic(file, WallpaperManager.FLAG_LOCK)
            else -> {
                val state = runState
                setStatic(file, WallpaperManager.FLAG_SYSTEM)
                if (screenState() == state) setStatic(file, WallpaperManager.FLAG_LOCK)
                else logRun(getString(R.string.log_lock_skipped), false)
            }
        }
    }

    private fun targetFlags() = when (prefs().getInt("target", 0)) {
        1 -> WallpaperManager.FLAG_SYSTEM
        2 -> WallpaperManager.FLAG_LOCK
        else -> WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK
    }

    /** Pixel size of the screen in use right now, portrait (width <= height). */
    private fun screenPx(): Pair<Int, Int> {
        val dm = DisplayMetrics()
        val d = (getSystemService(DISPLAY_SERVICE) as DisplayManager).getDisplay(Display.DEFAULT_DISPLAY)
        @Suppress("DEPRECATION")
        d.getRealMetrics(dm)
        return minOf(dm.widthPixels, dm.heightPixels) to maxOf(dm.widthPixels, dm.heightPixels)
    }

    /**
     * Sets the wallpaper from the file, already cut and scaled to exactly this screen's pixel size
     * (Samsung's lock screen sometimes draws very large pictures at half size). Darker copy when
     * "Dim in dark mode" is on and dark mode is active. Falls back to the original file on any error.
     */
    private fun setStatic(file: File, flags: Int = targetFlags()) = synchronized(wpLock) { setStaticLocked(file, flags) }

    /** Only one wallpaper change at a time (two at once gave One UI a half-written picture -> default wallpaper). */
    private val wpLock = Any()

    private fun setStaticLocked(file: File, flags: Int) {
        val dim = prefs().getBoolean("night_dim", false) && isNight()
        val out = File(cacheDir, "wp_ready_${System.nanoTime()}.jpg")
        var outSize = ""
        val ok = try {
            val (sw, sh) = screenPx()
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, o)
            val iw = o.outWidth; val ih = o.outHeight
            if (iw <= 0 || ih <= 0) throw IllegalStateException("bad image")
            // the inner screen rotates (portrait / landscape): a square picture as big as its longest side
            // fits both; the cover screen is always portrait
            val aspect = if (runState == "inner") 1f else sw.toFloat() / sh
            val crop = wallpaperCrop(iw, ih, aspect) ?: android.graphics.Rect(0, 0, iw, ih)
            // read only the part we need, at a lower resolution if it's much bigger than the screen
            var sample = 1
            while (crop.height() / (sample * 2) >= sh) sample *= 2
            @Suppress("DEPRECATION")
            val dec = if (Build.VERSION.SDK_INT >= 31) android.graphics.BitmapRegionDecoder.newInstance(file.path)
                else android.graphics.BitmapRegionDecoder.newInstance(file.path, false)
            val part = dec!!.decodeRegion(crop, BitmapFactory.Options().apply { inSampleSize = sample })
            dec.recycle()
            val outH = sh
            val outW = (part.width.toFloat() * sh / part.height).toInt().coerceAtLeast(1)
            val scaled = android.graphics.Bitmap.createScaledBitmap(part, outW, outH, true)
            if (scaled !== part) part.recycle()
            val bmp = if (scaled.isMutable) scaled else scaled.copy(android.graphics.Bitmap.Config.ARGB_8888, true).also { scaled.recycle() }
            if (dim) android.graphics.Canvas(bmp).drawColor(Color.argb(77, 0, 0, 0)) // about 30 % darker
            out.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 95, it) }
            outSize = "${bmp.width}×${bmp.height}"
            bmp.recycle()
            // make sure the finished picture can really be opened before One UI gets it
            val chk = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(out.path, chk)
            if (chk.outWidth <= 0 || chk.outHeight <= 0) throw IllegalStateException("prepared picture unreadable")
            true
        } catch (e: Throwable) {
            Log.e(TAG, "prepare failed", e)
            false
        }
        val src = if (ok) out else file
        try {
            FileInputStream(src).use { input ->
                WallpaperManager.getInstance(this).setStream(input, null, true, flags)
            }
        } finally {
            out.delete()
        }
        prefs().edit().putBoolean("dimmed_$runState", ok && dim).apply()
        val which = when (flags) {
            WallpaperManager.FLAG_SYSTEM -> getString(R.string.log_home)
            WallpaperManager.FLAG_LOCK -> getString(R.string.log_lock)
            else -> getString(R.string.log_home_lock)
        }
        logRun(getString(if (ok && dim) R.string.log_wp_dim else R.string.log_wp, which, outSize.ifEmpty { getString(R.string.log_original) }), true)
    }

    /**
     * "Fixed": the part of the photo with exactly the screen's shape (centred; on the cover screen
     * Left / Centre / Right). "Scrolling": null = the whole photo (only scaled to the screen height).
     */
    private fun wallpaperCrop(iw: Int, ih: Int, aspect: Float): android.graphics.Rect? {
        if (prefs().getInt("wp_fit", 0) == 1) return null
        val pos = if (runState == "cover") prefs().getInt("cover_pos", 1) else 1
        val cropW = (ih * aspect).toInt()
        return if (cropW < iw) {
            val x0 = when (pos) { 0 -> 0; 2 -> iw - cropW; else -> (iw - cropW) / 2 }
            android.graphics.Rect(x0, 0, x0 + cropW, ih)
        } else {
            val cropH = (iw / aspect).toInt().coerceAtMost(ih)
            val y0 = (ih - cropH) / 2
            android.graphics.Rect(0, y0, iw, y0 + cropH)
        }
    }

    // ---------------------------------------------------------------- step 2: palette

    private var paletteRetried = false
    private var launches = 0
    private var lastLaunchAt = 0L
    private var scrollTries = 0
    // speed: 0 = Slow, 1 = Normal, 2 = Fast, 3 = Faster, 4 = Ultra fast  (all values in milliseconds)
    private fun speed() = prefs().getInt("speed", 1).coerceIn(0, 4)
    private fun tickMs() = longArrayOf(800, 500, 250, 180, 120)[speed()]
    private fun pageWaitMs() = longArrayOf(1500, 1000, 400, 350, 300)[speed()]
    private fun toggleWaitMs() = longArrayOf(3500, 2000, 1000, 700, 450)[speed()]
    private fun applyWaitMs() = longArrayOf(3500, 2500, 1500, 1000, 700)[speed()]
    private fun startDelayMs() = longArrayOf(3000, 2500, 1500, 1000, 700)[speed()]

    // lang setting: 0 = Auto (try every language), 1 = English, 2 = Deutsch, 3 = Italiano
    private fun activeLangs(): List<Labels> {
        val l = prefs().getInt("lang", 0)
        return if (l in 1..LANGS.size) listOf(LANGS[l - 1]) else LANGS
    }
    private val paletteRow get() = activeLangs().flatMap { it.palette }
    private val wallpaperRow get() = activeLangs().flatMap { it.wallpaper }
    private val pageMarker get() = activeLangs().flatMap { it.marker }
    private val applyLabels get() = activeLangs().flatMap { it.apply }

    private var round = 0
    private var applyPresses = 0
    private var palettePhase = 0 // 0 arrived, 1 switched off, 2 switched on, 3 Apply pressed
    private var phaseAt = 0L

    private fun launchSettings() {
        launches++
        lastLaunchAt = SystemClock.uptimeMillis()
        startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
    }

    private var navigateOnly = false
    private var lastKnownAt = 0L
    private var rescued = false

    /** A short name for the screen we are on (its first text), for the Run log. */
    private fun screenName(root: AccessibilityNodeInfo): String {
        fun first(n: AccessibilityNodeInfo?, d: Int): String? {
            if (n == null || d > 12) return null
            n.text?.toString()?.takeIf { it.isNotBlank() }?.let { return it }
            for (i in 0 until n.childCount) first(n.getChild(i), d + 1)?.let { return it }
            return null
        }
        return "${root.packageName} / ${first(root, 0) ?: "?"}".take(80)
    }

    /** Opens Settings > Wallpaper and style > Colour palette and stops there, changing nothing. */
    fun openPalettePage() {
        if (running) return
        running = true
        beginPalette(navigateOnly = true)
    }

    private fun beginPalette(navigateOnly: Boolean = false) {
        this.navigateOnly = navigateOnly
        startedAt = SystemClock.uptimeMillis()
        paletteSeenAt = 0L
        applied = false
        appliedAt = 0L
        palettePhase = 0
        round = 0
        phaseAt = 0L
        launches = 0
        scrollTries = 0
        lastKnownAt = SystemClock.uptimeMillis()
        rescued = false
        matchDone = false
        iconsBefore = null
        iconsDone = false
        if (navigateOnly && diagMode) {
            // diagnostic: no messages, they would cover the swatches in the screenshot
        } else if (navigateOnly) {
            toast(getString(R.string.opening_palette))
        } else {
            toast(getString(R.string.updating_palette))
            showCover()
        }
        launchSettings()
        main.postDelayed(tick, startDelayMs())
    }

    private val tick = object : Runnable {
        override fun run() {
            try {
                step()
            } catch (e: Exception) {
                Log.e(TAG, "step failed", e)
            }
            if (running) main.postDelayed(this, tickMs())
        }
    }

    private fun step() {
        val now = SystemClock.uptimeMillis()
        if (now - startedAt > 45000) {
            if (diagMode) {
                diagMode = false
                running = false
                navigateOnly = false
                main.removeCallbacks(tick)
                toast(getString(R.string.diag_failed, "palette page not found"))
                return
            }
            rootInActiveWindow?.let { logRun(getString(R.string.stuck_on, screenName(it)), false) }
            finish(R.string.err_timeout)
            return
        }
        val root = rootInActiveWindow ?: return

        // Only ever touch Settings (or Samsung's palette screens). On any other screen,
        // e.g. the home screen while Settings is still opening, do nothing at all.
        val pkg = root.packageName?.toString() ?: ""
        val inSettings = pkg == "com.android.settings"
        if (!inSettings && !pkg.startsWith("com.samsung")) {
            if (launches < 3 && now - lastLaunchAt > 6000) launchSettings()
            return
        }
        // Rescue: in Settings but on a page where we can't find our way -> restart Settings once
        if (find(root, pageMarker) != null || find(root, paletteRow) != null || find(root, wallpaperRow) != null) {
            lastKnownAt = now
        } else if (!rescued && now - lastKnownAt > 8000) {
            rescued = true
            logRun(getString(R.string.stuck_on, screenName(root)) + " - restarting Settings", false)
            scrollTries = 0
            lastKnownAt = now
            launchSettings()
            return
        }

        // On the "Colour palette" page. One UI keeps showing the colour swatches of the
        // PREVIOUS wallpaper (with Apply greyed out) until the palette switch is turned
        // off and on again, so we do exactly that, then press Apply if it lights up.
        if (find(root, pageMarker) != null) {
            if (paletteSeenAt == 0L) paletteSeenAt = now
            if (now - paletteSeenAt < pageWaitMs()) return // let the page finish loading
            if (navigateOnly && diagMode) { // diagnostic: record the page, then go home
                diagMode = false
                navigateOnly = false
                main.removeCallbacks(tick)
                main.postDelayed({ diagCapture(1) }, 2500) // let any message on screen disappear first
                return
            }
            if (navigateOnly) { // we only wanted to get here: stop and leave the page open for the user
                navigateOnly = false
                running = false
                main.removeCallbacks(tick)
                return
            }
            // Same sequence as by hand, in two rounds:
            //   round 0: switch OFF -> Apply        (page closes)
            //   round 1: open again, switch ON -> Apply
            // One UI reports the switch/Apply state of the accessibility nodes unreliably,
            // so the switch is tapped exactly ONCE per round (never re-checked) and Apply
            // is pressed after a fixed wait.
            val t = findToggle(root)
            if (t == null) {
                // The page can show up before its switch is loaded: keep looking for a few seconds
                if (now - paletteSeenAt < pageWaitMs() + 3000) return
                finish(R.string.err_switch)
                return
            }
            val wantOn = round == 1
            when (palettePhase) {
                0 -> {
                    if (!wantOn && iconsBefore == null) iconsBefore = findIconsToggle(root)?.isChecked
                    setStatus(getString(if (wantOn) R.string.st_on else R.string.st_off), if (wantOn) 3 else 1)
                    val isOn = if (t.isCheckable) t.isChecked else !wantOn
                    if (isOn != wantOn) click(t)
                    palettePhase = 1
                    phaseAt = now
                    applyPresses = 0
                }
                1 -> if (now - phaseAt > toggleWaitMs()) {
                    val mode = prefs().getInt("swatch_mode", if (prefs().getBoolean("automatch", true)) 1 else 0)
                    if (wantOn && !iconsDone) {
                        iconsDone = true
                        val want = when (prefs().getInt("icons_mode", 0)) {
                            1 -> true
                            2 -> false
                            else -> iconsBefore
                        }
                        val it2 = findIconsToggle(root)
                        if (want != null && it2 != null && it2.isChecked != want && click(it2)) {
                            phaseAt = now // give the page a moment, then continue
                            return
                        }
                    }
                    if (wantOn && !matchDone && mode != 0) {
                        matchDone = true
                        palettePhase = 4 // waiting for the screenshot
                        autoMatch(root, mode)
                        return
                    }
                    val apply = find(root, applyLabels)
                    if (apply != null) {
                        setStatus(getString(R.string.st_apply, round + 1), if (round == 0) 2 else 4)
                        click(apply)
                        applyPresses++
                        palettePhase = 2
                        appliedAt = now
                    } else if (now - phaseAt > 9000) {
                        finish(R.string.err_apply)
                    }
                }
                2 -> if (now - appliedAt > applyWaitMs()) {
                    // Still on the palette page: Apply did not take, press it again (max 4 times)
                    if (applyPresses < 4) {
                        find(root, applyLabels)?.let { click(it) }
                        applyPresses++
                        appliedAt = now
                    } else if (round == 0) {
                        round = 1
                        palettePhase = 0
                    } else {
                        finish(R.string.ok_palette)
                    }
                }
            }
            return
        }
        // Not on the palette page. After round 0's Apply we land back on "Wallpaper and style".
        paletteSeenAt = 0L
        if (palettePhase == 2 && now - appliedAt > minOf(1500L, applyWaitMs())) {
            if (round == 0) {
                round = 1
                palettePhase = 0
                setStatus(getString(R.string.st_reopen), 3)
            } else {
                finish(R.string.ok_palette)
                return
            }
        }

        find(root, paletteRow)?.let { if (click(it)) return }
        find(root, wallpaperRow)?.let { if (click(it)) return }
        // Label not visible yet: scroll the Settings list a few times only.
        if (inSettings && scrollTries < 10) {
            scroll(root, scrollTries < 6)
            scrollTries++
        }
    }

    // ---------------------------------------------------------------- cover screen

    private var cover: FrameLayout? = null
    private var coverStatus: TextView? = null

    private var coverStep: TextView? = null
    private var coverFill: View? = null
    private val COVER_STEPS = 4

    /** Full-screen cover: today's photo with a glass card (light or dark like the system), drawn over Settings while we tap it. */
    private fun showCover() {
        if (cover != null || !prefs().getBoolean("cover", true)) return
        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val d = resources.displayMetrics.density
            fun dp(v: Int) = (v * d).toInt()
            val dark = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES
            val fg = if (dark) Color.WHITE else Color.parseColor("#1C1B1F")
            val fg2 = if (dark) Color.parseColor("#CCFFFFFF") else Color.parseColor("#B31C1B1F")
            val accent = Color.parseColor("#E9A25F")

            val frame = FrameLayout(this)
            frame.setBackgroundColor(Color.BLACK)

            // photo, slowly zooming in
            val img = ImageView(this)
            img.scaleType = ImageView.ScaleType.CENTER_CROP
            var bmp: android.graphics.Bitmap? = null
            try {
                val o = BitmapFactory.Options().apply { inSampleSize = 2 }
                bmp = BitmapFactory.decodeFile(File(cacheDir, "bing.jpg").path, o)
                bmp?.let { img.setImageBitmap(it) }
            } catch (e: Exception) {
                Log.e(TAG, "cover image", e)
            }
            frame.addView(img, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            img.animate().scaleX(1.08f).scaleY(1.08f).setDuration(30000).setInterpolator(android.view.animation.LinearInterpolator()).start()

            // soft fade at the bottom
            val scrim = View(this)
            scrim.background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(if (dark) Color.parseColor("#D9000000") else Color.parseColor("#80000000"), Color.TRANSPARENT)
            )
            frame.addView(scrim, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, resources.displayMetrics.heightPixels * 3 / 5, Gravity.BOTTOM))

            // glass card
            val card = LinearLayout(this)
            card.orientation = LinearLayout.VERTICAL
            card.setPadding(dp(24), dp(24), dp(24), dp(20))
            card.background = GradientDrawable().apply {
                setColor(if (dark) Color.parseColor("#B8161210") else Color.parseColor("#E6FBF8F5"))
                cornerRadius = 32 * d
                setStroke(dp(1), if (dark) Color.parseColor("#2EFFFFFF") else Color.parseColor("#66FFFFFF"))
            }

            val head = LinearLayout(this)
            head.orientation = LinearLayout.HORIZONTAL
            head.gravity = Gravity.CENTER_VERTICAL
            val icon = ImageView(this)
            icon.setImageDrawable(packageManager.getApplicationIcon(packageName))
            head.addView(icon, LinearLayout.LayoutParams(dp(48), dp(48)))
            val texts = LinearLayout(this)
            texts.orientation = LinearLayout.VERTICAL
            val title = TextView(this)
            title.text = getString(R.string.cover_title)
            title.setTextColor(fg)
            title.textSize = 19f
            title.typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            texts.addView(title)
            val status = TextView(this)
            status.text = getString(R.string.wp_set)
            status.setTextColor(fg2)
            status.textSize = 15f
            texts.addView(status)
            val tp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            tp.marginStart = dp(16)
            head.addView(texts, tp)
            card.addView(head)

            // progress bar (fills step by step)
            val track = FrameLayout(this)
            track.background = GradientDrawable().apply {
                setColor(if (dark) Color.parseColor("#33FFFFFF") else Color.parseColor("#1F000000")); cornerRadius = 3 * d
            }
            val fill = View(this)
            fill.background = GradientDrawable().apply { setColor(accent); cornerRadius = 3 * d }
            fill.pivotX = 0f
            fill.scaleX = 0.04f
            track.addView(fill, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            val trp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6))
            trp.topMargin = dp(20)
            card.addView(track, trp)

            // step text + photo colours
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            val step = TextView(this)
            step.setTextColor(fg2)
            step.textSize = 13f
            row.addView(step, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val dots = ArrayList<Int>()
            bmp?.let { b ->
                val pal = androidx.palette.graphics.Palette.from(b).generate()
                listOf(pal.vibrantSwatch, pal.mutedSwatch, pal.lightMutedSwatch, pal.darkMutedSwatch, pal.darkVibrantSwatch)
                    .filterNotNull().map { it.rgb }.distinct().take(4).forEach { dots.add(it) }
            }
            for (c in dots) {
                val dot = View(this)
                dot.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL; setColor(c)
                    setStroke(dp(1), if (dark) Color.parseColor("#59FFFFFF") else Color.parseColor("#33000000"))
                }
                val dlp = LinearLayout.LayoutParams(dp(20), dp(20))
                dlp.marginStart = dp(8)
                row.addView(dot, dlp)
            }
            val rp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            rp.topMargin = dp(10)
            card.addView(row, rp)

            // Cancel (tonal pill, right)
            val cancel = TextView(this)
            cancel.text = getString(R.string.cancel)
            cancel.setTextColor(fg)
            cancel.textSize = 15f
            cancel.typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            cancel.setPadding(dp(20), dp(10), dp(20), dp(10))
            cancel.background = GradientDrawable().apply {
                setColor(if (dark) Color.parseColor("#2EFFFFFF") else Color.parseColor("#14000000")); cornerRadius = 24 * d
            }
            cancel.setOnClickListener { finish(R.string.cancelled) }
            val cp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            cp.topMargin = dp(16)
            cp.gravity = Gravity.END
            card.addView(cancel, cp)

            val lp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
            lp.leftMargin = dp(16); lp.rightMargin = dp(16); lp.bottomMargin = dp(56)
            frame.addView(card, lp)

            val wlp = WindowManager.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            )
            wlp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            frame.alpha = 0f
            card.translationY = 40 * d
            wm.addView(frame, wlp)
            frame.animate().alpha(1f).setDuration(250).start()
            card.animate().translationY(0f).setDuration(350).setInterpolator(android.view.animation.DecelerateInterpolator()).start()
            cover = frame
            coverStatus = status
            coverStep = step
            coverFill = fill
            setStep(1)
        } catch (e: Exception) {
            Log.e(TAG, "cover failed", e)
            cover = null
        }
    }

    /** Status line changes with a soft fade. */
    private fun setStatus(msg: String, step: Int = 0) {
        main.post {
            val st = coverStatus ?: return@post
            if (st.text != msg) {
                st.animate().cancel()
                st.animate().alpha(0f).setDuration(120).withEndAction {
                    st.text = msg
                    st.animate().alpha(1f).setDuration(180).start()
                }.start()
            }
            if (step > 0) setStep(step)
        }
    }

    private fun setStep(step: Int) {
        coverStep?.text = getString(R.string.cover_step, step, COVER_STEPS)
        coverFill?.animate()?.scaleX(step.toFloat() / COVER_STEPS)?.setDuration(450)
            ?.setInterpolator(android.view.animation.DecelerateInterpolator())?.start()
    }

    /** The launcher's package (home screen app), or null if it can't be found. */
    private val homePackage: String? by lazy {
        try {
            packageManager.resolveActivity(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
                android.content.pm.PackageManager.MATCH_DEFAULT_ONLY
            )?.activityInfo?.packageName
        } catch (e: Exception) {
            null
        }
    }

    /** Fades the cover out only once the home screen is really showing (checked often, at most 3 s). */
    private fun hideCoverWhenHome() {
        val c = cover ?: return
        val start = SystemClock.uptimeMillis()
        val check = object : Runnable {
            override fun run() {
                if (cover !== c) return // already removed, or a new run has its own cover
                val pkg = rootInActiveWindow?.packageName?.toString()
                val home = homePackage
                val atHome = pkg != null && (if (home != null) pkg == home else !pkg.contains("settings", true))
                if (atHome || SystemClock.uptimeMillis() - start > 3000) hideCover(200)
                else main.postDelayed(this, 150)
            }
        }
        main.postDelayed(check, 300)
    }

    /** Removes the cover; with a delay it first lets the home screen appear, then fades out. */
    private fun hideCover(delayMs: Long = 0) {
        val c = cover ?: return
        cover = null
        coverStatus = null
        coverStep = null
        coverFill = null
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        fun remove() {
            try { wm.removeView(c) } catch (e: Exception) { Log.e(TAG, "hide cover", e) }
        }
        if (delayMs <= 0) { remove(); return }
        main.postDelayed({
            c.animate().alpha(0f).setDuration(300).withEndAction { remove() }.start()
        }, delayMs)
    }

    private fun finish(msgRes: Int) {
        val message = getString(msgRes)
        val failed = msgRes == R.string.err_timeout || msgRes == R.string.err_switch || msgRes == R.string.err_apply
        if (failed && !paletteRetried && !navigateOnly) {
            // one automatic retry of the palette step (wallpaper is already set)
            paletteRetried = true
            logRun(getString(R.string.retrying_suffix, message), false)
            main.removeCallbacks(tick)
            performGlobalAction(GLOBAL_ACTION_HOME) // the cover stays on during the retry
            toast(getString(R.string.palette_retry_toast))
            main.postDelayed({ beginPalette() }, 2000)
            return
        }
        running = false
        navigateOnly = false
        main.removeCallbacks(tick)
        performGlobalAction(GLOBAL_ACTION_HOME)
        hideCoverWhenHome() // the home screen appears first, then the cover fades out
        val ok = msgRes == R.string.ok_palette
        if (msgRes == R.string.cancelled) toast(message) else report(message, ok)
    }

    /** Keeps the last 10 runs ("time|screen|ok|message", newest first) for the Run log in Settings. */
    private fun logRun(message: String, ok: Boolean) {
        try {
            val p = prefs()
            val time = SimpleDateFormat("dd.MM. HH:mm", Locale.getDefault()).format(Calendar.getInstance().time)
            val line = "$time|${getString(if (runState == "inner") R.string.log_inner else R.string.log_cover)}|${if (ok) 1 else 0}|${message.replace("|", "/").replace("\n", " ")}"
            val old = (p.getString("log", "") ?: "").split("\n").filter { it.isNotBlank() }
            p.edit().putString("log", (listOf(line) + old).take(20).joinToString("\n")).apply()
        } catch (e: Exception) {
            Log.e(TAG, "log failed", e)
        }
    }

    /** Toast + (optional) notification with the result of a run. */
    private fun report(message: String, ok: Boolean) {
        toast(message)
        logRun(message, ok)
        try {
            if (!prefs().getBoolean("notify", true)) return
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) return
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel("result", getString(R.string.notif_channel), NotificationManager.IMPORTANCE_DEFAULT)
            )
            val open = android.app.PendingIntent.getActivity(
                this, 0, Intent(this, MainActivity::class.java),
                android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
            )
            val n = Notification.Builder(this, "result")
                .setSmallIcon(R.drawable.ic_notif)
                .setContentTitle(if (ok) getString(R.string.app_name) else getString(R.string.notif_problem))
                .setContentText(message)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            nm.notify(1, n)
        } catch (e: Exception) {
            Log.e(TAG, "notify failed", e)
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun find(root: AccessibilityNodeInfo, labels: List<String>): AccessibilityNodeInfo? {
        for (label in labels) {
            val hit = root.findAccessibilityNodeInfosByText(label)
                ?.firstOrNull { it.text?.toString()?.trim().equals(label, ignoreCase = true) }
            if (hit != null) return hit
        }
        return null
    }

    /** The "Colour palette" on/off switch = the top-most checkable node on the page. */
    private var iconsBefore: Boolean? = null
    private var iconsDone = false
    private val ICON_WORDS = listOf("icon", "symbol", "icone", "icona")

    /** Text of a node and everything below it (to recognise which row a switch belongs to). */
    private fun rowText(n: AccessibilityNodeInfo?, depth: Int = 0): String {
        if (n == null || depth > 4) return ""
        val sb = StringBuilder()
        n.text?.let { sb.append(it).append(' ') }
        for (i in 0 until n.childCount) sb.append(rowText(n.getChild(i), depth + 1))
        return sb.toString()
    }

    /** The row of a switch: its parent (two levels up at most). */
    private fun rowOf(n: AccessibilityNodeInfo): String {
        val p1 = n.parent ?: return ""
        val t = rowText(p1)
        return if (t.isNotBlank()) t else rowText(p1.parent)
    }

    private fun isIconRow(t: String) = ICON_WORDS.any { t.lowercase().contains(it) }

    /** The "Apply palette to app icons" switch, or null. */
    private fun findIconsToggle(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val checkable = ArrayList<AccessibilityNodeInfo>()
        collectCheckable(root, checkable)
        return checkable.firstOrNull { isIconRow(rowOf(it)) }
    }

    private fun findToggle(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val all = ArrayList<AccessibilityNodeInfo>()
        collectCheckable(root, all)
        // 1st choice: the switch whose row says "Colour palette"
        all.firstOrNull { sw -> val t = rowOf(sw); !isIconRow(t) && paletteRow.any { t.contains(it, ignoreCase = true) } }?.let { return it }
        // otherwise: the topmost switch that is NOT the app-icons one
        val checkable = all.filter { !isIconRow(rowOf(it)) }
        val rect = android.graphics.Rect()
        val top = checkable.minByOrNull { n -> n.getBoundsInScreen(rect); rect.top }
        if (top != null) return top
        // Fallback: the "Colour palette" label that sits lowest on screen (the row, not the title).
        val rowRect = android.graphics.Rect()
        return paletteRow.flatMap { label ->
            root.findAccessibilityNodeInfosByText(label).orEmpty()
                .filter { it.text?.toString()?.trim().equals(label, ignoreCase = true) }
        }.maxByOrNull { n -> n.getBoundsInScreen(rowRect); rowRect.top }
    }

    private fun collectCheckable(n: AccessibilityNodeInfo, out: MutableList<AccessibilityNodeInfo>) {
        if (n.isCheckable && n.isVisibleToUser) out.add(n)
        for (i in 0 until n.childCount) {
            n.getChild(i)?.let { collectCheckable(it, out) }
        }
    }

    private fun click(node: AccessibilityNodeInfo): Boolean {
        var n: AccessibilityNodeInfo? = node
        while (n != null) {
            if (n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            n = n.parent
        }
        return false
    }

    private fun scroll(root: AccessibilityNodeInfo, forward: Boolean) {
        val scrollables = ArrayList<AccessibilityNodeInfo>()
        collectScrollable(root, scrollables)
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        for (s in scrollables) s.performAction(action)
    }

    private fun collectScrollable(n: AccessibilityNodeInfo, out: MutableList<AccessibilityNodeInfo>) {
        if (n.isScrollable) out.add(n)
        for (i in 0 until n.childCount) {
            n.getChild(i)?.let { collectScrollable(it, out) }
        }
    }


    // ---------------------------------------------------------------- auto-match swatch

    private var matchDone = false

    /** The tappable Wallpaper-colour swatches ("Colour 1" ... "Colour 4"), left to right. */
    private fun findSwatches(root: AccessibilityNodeInfo, max: Int = 4): List<AccessibilityNodeInfo> {
        val pagers = ArrayList<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            if (depth > 40) return
            if (n.className?.toString()?.contains("ViewPager") == true) pagers.add(n)
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, depth + 1) }
        }
        walk(root, 0)
        val screenW = resources.displayMetrics.widthPixels
        val out = ArrayList<AccessibilityNodeInfo>()
        for (p in pagers) for (i in 0 until p.childCount) {
            val c = p.getChild(i) ?: continue
            val r = android.graphics.Rect()
            c.getBoundsInScreen(r)
            if (c.isClickable && r.width() > 0 && r.height() > r.width() && r.left >= 0 && r.right <= screenW) out.add(c)
        }
        return out.sortedBy { n -> android.graphics.Rect().also { n.getBoundsInScreen(it) }.left }.take(max)
    }

    /** The two tabs "Wallpaper colours" / "Basic colours", left to right. */
    private fun findTabs(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            if (depth > 40 || out.isNotEmpty()) return
            if (n.className?.toString()?.contains("HorizontalScrollView") == true) {
                val kids = ArrayList<AccessibilityNodeInfo>()
                for (i in 0 until n.childCount) n.getChild(i)?.let { c ->
                    // tabs sit inside a container or directly in the scroll view
                    if (c.isClickable) kids.add(c) else for (k in 0 until c.childCount) c.getChild(k)?.let { if (it.isClickable) kids.add(it) }
                }
                if (kids.size >= 2) out.addAll(kids.sortedBy { k -> android.graphics.Rect().also { k.getBoundsInScreen(it) }.left })
                return
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, depth + 1) }
        }
        walk(root, 0)
        return out
    }

    private data class Pick(val idx: Int, val score: Double, val top: Int)
    private var basicFailedRun = false

    /** One candidate swatch: where it is (tab, pager page, index in that view) and how well it fits. */
    private data class Cand(val tab: Int, val page: Int, val idx: Int, val basic: Boolean, val score: Double, val top: Int)

    private fun bestOf(bmp: android.graphics.Bitmap, ox: Int, oy: Int, list: List<AccessibilityNodeInfo>, target: Int): Pick {
        var best = Pick(-1, Double.MAX_VALUE, 0)
        list.forEachIndexed { i, n ->
            val r = android.graphics.Rect()
            n.getBoundsInScreen(r)
            r.offset(-ox, -oy)
            val st = ColorUtil.stripes(bmp, r.left, r.top, r.right, r.bottom)
            val sc = ColorUtil.score(st, target)
            if (sc < best.score) best = Pick(i, sc, st[0])
        }
        return best
    }

    private fun matchDoneNow() {
        palettePhase = 1
        phaseAt = SystemClock.uptimeMillis() // wait again, then press Apply
    }

    /** Swipe the swatch pager to its next / previous page. */
    private fun scrollPager(forward: Boolean): Boolean {
        val root = rootInActiveWindow ?: return false
        var pager: AccessibilityNodeInfo? = null
        fun walk(n: AccessibilityNodeInfo, d: Int) {
            if (d > 40 || pager != null) return
            if (n.className?.toString()?.contains("ViewPager") == true) { pager = n; return }
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, d + 1) }
        }
        walk(root, 0)
        return pager?.performAction(
            if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        ) == true
    }

    /**
     * Reads the swatches visible right now and scores them. [basicFrom] = index from which the
     * swatches count as Basic colours (inner screen page 1: 4; everywhere else 0 or never).
     */
    private fun evalHere(tab: Int, page: Int, basicFrom: Int, target: Int, done: (List<Cand>) -> Unit) {
        val root = rootInActiveWindow ?: run { done(emptyList()); return }
        val sw = findSwatches(root, 8)
        if (sw.isEmpty()) { done(emptyList()); return }
        windowShot(root) { bmp, ox, oy ->
            if (bmp == null) { done(emptyList()); return@windowShot }
            val out = ArrayList<Cand>()
            sw.forEachIndexed { i, n ->
                val r = android.graphics.Rect()
                n.getBoundsInScreen(r)
                r.offset(-ox, -oy)
                val st = ColorUtil.stripes(bmp, r.left, r.top, r.right, r.bottom)
                out.add(Cand(tab, page, i, i >= basicFrom, ColorUtil.score(st, target), st[0]))
            }
            done(out)
        }
    }

    /**
     * Compares every swatch Samsung offers on every page (up to 4 per tab), then goes back to the
     * place of the best one and taps it. Inner screen: one pager (wallpaper + basic colours).
     * Cover screen: "Wallpaper colours" tab (all pages), then "Basic colours" tab (all pages) if wanted.
     */
    private fun matchAllPages(innerBoth: Boolean, first: List<Cand>, target: Int, withBasic: Boolean = true) {
        val cands = ArrayList(first)
        var tab = 0
        var page = 0

        /** Step the pager one page at a time until it shows [want]. */
        fun goToPage(want: Int, then: () -> Unit) {
            if (page == want) { then(); return }
            val fwd = want > page
            if (!scrollPager(fwd)) { then(); return }
            page += if (fwd) 1 else -1
            main.postDelayed({ goToPage(want, then) }, 700)
        }

        fun pickAndTap() {
            val best = cands.minByOrNull { it.score }
            if (best == null) { logRun(getString(R.string.am_skipped, "no swatches found"), false); matchDoneNow(); return }
            fun tapIt() {
                val sw = rootInActiveWindow?.let { findSwatches(it, 8) } ?: emptyList()
                if (best.idx in sw.indices && click(sw[best.idx])) {
                    val n = if (innerBoth && best.page == 0 && best.basic) best.idx - 3 else best.idx + 1
                    val p = if (best.page > 0) " (page ${best.page + 1})" else ""
                    val msg = getString(if (best.basic) R.string.am_picked_basic else R.string.am_picked, n, ColorUtil.hex(best.top), ColorUtil.hex(target)) + p
                    logRun(msg, true)
                    prefs().edit().putString("last_pick", msg).apply()
                } else logRun(getString(R.string.am_skipped, "tap failed"), false)
                matchDoneNow()
            }
            if (tab != best.tab) {
                // back to the first page before switching tab, so the tab opens on page 1
                goToPage(0) {
                    val tabs = rootInActiveWindow?.let { findTabs(it) } ?: emptyList()
                    if (tabs.size > best.tab) click(tabs[best.tab])
                    tab = best.tab; page = 0
                    main.postDelayed({ goToPage(best.page) { main.postDelayed({ tapIt() }, 300) } }, 1000)
                }
            } else goToPage(best.page) { main.postDelayed({ tapIt() }, 300) }
        }

        /** Swipe through the remaining pages of the current tab; stops when the swatches no longer change. */
        fun scanPages(prev: List<Cand>, then: () -> Unit) {
            if (page >= 3 || !scrollPager(true)) { then(); return }
            page++
            main.postDelayed({
                val basicFrom = if (tab == 1 || innerBoth) 0 else 99
                evalHere(tab, page, basicFrom, target) { c ->
                    if (c.isEmpty() || c.map { it.top } == prev.map { it.top }) {
                        page-- // it didn't really move: no more pages
                        then()
                    } else {
                        cands.addAll(c)
                        scanPages(c, then)
                    }
                }
            }, 900)
        }

        fun basicTab() {
            // cover screen: back to page 1, then open the Basic colours tab
            goToPage(0) {
                val tabs = rootInActiveWindow?.let { findTabs(it) } ?: emptyList()
                if (tabs.size < 2 || !click(tabs[1])) { pickAndTap(); return@goToPage }
                tab = 1; page = 0
                main.postDelayed({
                    val r3 = rootInActiveWindow
                    if (r3 == null || findToggle(r3) == null) {
                        // the page jumped away: start the palette step again, this time without Basic colours
                        basicFailedRun = true
                        logRun(getString(R.string.am_skipped, "Basic colours tab"), false)
                        beginPalette()
                        return@postDelayed
                    }
                    evalHere(1, 0, 0, target) { c -> cands.addAll(c); scanPages(c) { pickAndTap() } }
                }, 1200)
            }
        }

        scanPages(first) {
            if (!innerBoth && withBasic) basicTab() else pickAndTap()
        }
    }

    private fun autoMatch(root: AccessibilityNodeInfo, mode: Int) {
        fun skip(why: String) {
            logRun(getString(R.string.am_skipped, why), false)
            palettePhase = 1
            phaseAt = SystemClock.uptimeMillis() - toggleWaitMs() // press Apply right away
        }
        val swatches = findSwatches(root)
        if (swatches.size < 2) { skip("no swatches found"); return }
        if (mode >= 2) { // fixed swatch chosen in Settings
            val i = mode - 2
            if (i >= swatches.size || !click(swatches[i])) { skip("swatch ${i + 1} not found"); return }
            logRun(getString(R.string.am_fixed, i + 1), true)
            palettePhase = 1
            phaseAt = SystemClock.uptimeMillis()
            return
        }
        val target = ColorUtil.mainColourOf(File(cacheDir, "bing.jpg"))
        if (target == null) { skip("no wallpaper colour"); return }
        val all = findSwatches(root, 8)
        val useBasic = prefs().getBoolean("basic_colours", true) && !basicFailedRun
        val innerBoth = all.size >= 8
        if (useBasic || !innerBoth) {
            evalHere(0, 0, if (innerBoth) 4 else 99, target) { first ->
                if (first.isEmpty()) { skip("no screenshot"); return@evalHere }
                matchAllPages(innerBoth, first, target, useBasic)
            }
            return
        }
        windowShot(root) { bmp, ox, oy ->
            if (bmp == null) { skip("no screenshot"); return@windowShot }
            val wallList = all.take(4)
            val wall = bestOf(bmp, ox, oy, wallList, target)
            if (wall.idx < 0) { skip("no swatches found"); return@windowShot }
            if (!click(wallList[wall.idx])) { skip("tap failed"); return@windowShot }
            val msg = getString(R.string.am_picked, wall.idx + 1, ColorUtil.hex(wall.top), ColorUtil.hex(target))
            logRun(msg, true)
            prefs().edit().putString("last_pick", msg).apply()
            matchDoneNow()
        }
    }

    /**
     * Screenshot of the Settings window only (Android 14+), so the cover can stay on screen.
     * Older Android: hide the cover for a moment and capture the whole screen.
     * The callback gets the bitmap and the window's offset on screen.
     */
    private fun windowShot(root: AccessibilityNodeInfo, tries: Int = 0, cb: (android.graphics.Bitmap?, Int, Int) -> Unit) {
        fun fallback() {
            cover?.visibility = View.INVISIBLE
            main.postDelayed({
                diagScreenshot { b ->
                    cover?.visibility = View.VISIBLE
                    cb(b, 0, 0)
                }
            }, 300)
        }
        if (Build.VERSION.SDK_INT < 34) { fallback(); return }
        try {
            val wr = android.graphics.Rect()
            root.window?.getBoundsInScreen(wr)
            takeScreenshotOfWindow(root.windowId, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(r: ScreenshotResult) {
                    val hb = r.hardwareBuffer
                    val b = android.graphics.Bitmap.wrapHardwareBuffer(hb, r.colorSpace)
                        ?.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                    hb.close()
                    if (b == null) fallback() else cb(b, wr.left, wr.top)
                }
                override fun onFailure(code: Int) {
                    // Android allows about one screenshot per second: wait and try again, keep the cover on
                    if (code == android.accessibilityservice.AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT && tries < 3) {
                        main.postDelayed({ windowShot(rootInActiveWindow ?: root, tries + 1, cb) }, 1100)
                    } else fallback()
                }
            })
        } catch (e: Exception) {
            fallback()
        }
    }

    // ---------------------------------------------------------------- diagnostic (auto-match research)

    private var diagMode = false
    private val diagText = StringBuilder()
    private val diagShots = ArrayList<android.graphics.Bitmap>()
    private val BASIC_TAB = listOf("Basic colours", "Basic colors", "Grundfarben", "Basisfarben", "Colori di base", "Colori base")

    /** Opens the Colour palette page and saves everything the app can see there (text + screenshots). */
    fun diagnose() {
        if (running) return
        running = true
        diagMode = true
        diagText.setLength(0)
        diagShots.clear()
        val v = try { packageManager.getPackageInfo(packageName, 0).versionName } catch (e: Exception) { "?" }
        diagText.append("Bing Palette $v diagnostic\n")
        diagText.append("Device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})\n")
        diagText.append("Screen: ${screenState()}, ${resources.displayMetrics.widthPixels}x${resources.displayMetrics.heightPixels}\n\n")
        beginPalette(navigateOnly = true)
    }

    private fun diagCapture(n: Int) {
        val root = rootInActiveWindow
        diagText.append("=== Snapshot $n ===\n")
        val rects = ArrayList<Pair<String, android.graphics.Rect>>()
        if (root == null) diagText.append("(no window content)\n") else diagDump(root, 0, rects, intArrayOf(0))
        diagScreenshot { bmp ->
            if (bmp != null) {
                diagShots.add(bmp)
                if (root != null) {
                    val target = ColorUtil.mainColourOf(File(cacheDir, "bing.jpg"))
                    diagText.append("\n--- Swatches (snapshot $n), photo colour ${target?.let { ColorUtil.hex(it) } ?: "?"} ---\n")
                    findSwatches(root).forEachIndexed { i, sw ->
                        val r = android.graphics.Rect()
                        sw.getBoundsInScreen(r)
                        val st = ColorUtil.stripes(bmp, r.left, r.top, r.right, r.bottom)
                        val sc = target?.let { String.format(Locale.US, "%.1f", ColorUtil.score(st, it)) } ?: "-"
                        diagText.append("Colour ${i + 1} $r -> ${st.joinToString(" ") { ColorUtil.hex(it) }} score $sc\n")
                    }
                }
                diagText.append("\n--- Colours of tappable items (snapshot $n) ---\n")
                for ((name, r) in rects) {
                    if (r.width() <= 0 || r.height() <= 0) continue
                    val pts = (1..6).map { i -> r.top + r.height() * (2 * i - 1) / 12 }
                    val cols = pts.joinToString(" ") { y -> diagColour(bmp, r.centerX(), y) }
                    diagText.append("$name $r -> $cols\n")
                }
            } else {
                diagText.append("(no screenshot)\n")
            }
            diagText.append("\n")
            val basic = if (n == 1 && root != null) find(root, BASIC_TAB) else null
            if (basic != null) {
                click(basic)
                main.postDelayed({ diagCapture(2) }, 2000)
            } else {
                if (n == 1) diagText.append("(Basic colours tab not found)\n")
                diagFinish()
            }
        }
    }

    private fun diagDump(node: AccessibilityNodeInfo, depth: Int, rects: ArrayList<Pair<String, android.graphics.Rect>>, count: IntArray) {
        if (depth > 40 || count[0] > 1500) return
        count[0]++
        val r = android.graphics.Rect()
        node.getBoundsInScreen(r)
        val flags = buildString {
            if (node.isClickable) append("C")
            if (node.isCheckable) append("K")
            if (node.isChecked) append("X")
            if (node.isSelected) append("S")
            if (node.isEnabled) append("E")
            if (node.isScrollable) append("R")
        }
        val cls = node.className?.toString()?.substringAfterLast('.') ?: "?"
        val name = "#${count[0]} $cls"
        diagText.append("  ".repeat(depth)).append(name)
            .append(" [").append(flags).append("] ").append(r.toShortString())
        node.viewIdResourceName?.let { diagText.append(" id=").append(it) }
        node.text?.let { diagText.append(" text=\"").append(it).append('"') }
        node.contentDescription?.let { diagText.append(" desc=\"").append(it).append('"') }
        diagText.append('\n')
        if (node.isClickable) rects.add(name to r)
        for (i in 0 until node.childCount) node.getChild(i)?.let { diagDump(it, depth + 1, rects, count) }
    }

    private fun diagColour(b: android.graphics.Bitmap, x: Int, y: Int): String {
        if (x < 0 || y < 0 || x >= b.width || y >= b.height) return "-"
        return String.format("#%06X", 0xFFFFFF and b.getPixel(x, y))
    }

    private fun diagScreenshot(cb: (android.graphics.Bitmap?) -> Unit) {
        if (Build.VERSION.SDK_INT < 30) { cb(null); return }
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(r: ScreenshotResult) {
                    val hb = r.hardwareBuffer
                    val b = android.graphics.Bitmap.wrapHardwareBuffer(hb, r.colorSpace)
                        ?.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                    hb.close()
                    cb(b)
                }
                override fun onFailure(code: Int) {
                    diagText.append("screenshot failed, code $code (switch the accessibility service off and on once)\n")
                    cb(null)
                }
            })
        } catch (e: Exception) {
            diagText.append("screenshot error: ${e.message}\n")
            cb(null)
        }
    }

    private fun diagFinish() {
        val text = diagText.toString()
        val shots = ArrayList(diagShots)
        diagShots.clear()
        Thread {
            var err: String? = null
            try {
                val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Calendar.getInstance().time)
                saveDownload("palette_diag_$stamp.txt", "text/plain") { it.write(text.toByteArray()) }
                shots.forEachIndexed { i, b ->
                    saveDownload("palette_diag_${stamp}_${i + 1}.png", "image/png") { b.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                }
            } catch (e: Exception) {
                err = e.message ?: e.javaClass.simpleName
            }
            main.post {
                running = false
                performGlobalAction(GLOBAL_ACTION_HOME)
                toast(if (err == null) getString(R.string.diag_saved) else getString(R.string.diag_failed, err))
            }
        }.start()
    }

    private fun saveDownload(name: String, mime: String, write: (java.io.OutputStream) -> Unit) {
        val values = android.content.ContentValues().apply {
            put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name)
            put(android.provider.MediaStore.Downloads.MIME_TYPE, mime)
            put(android.provider.MediaStore.Downloads.RELATIVE_PATH, "Download/BingPalette")
        }
        val uri = contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw RuntimeException("Could not create $name")
        contentResolver.openOutputStream(uri)!!.use(write)
    }

    private fun toast(msg: String) {
        main.post { Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show() }
    }
}
