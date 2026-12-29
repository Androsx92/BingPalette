package app.bingpalette

import android.app.Dialog
import android.content.ContentValues
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import org.json.JSONObject
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.palette.graphics.Palette
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.timepicker.MaterialTimePicker
import com.google.android.material.timepicker.TimeFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var statusTitle: TextView
    private lateinit var statusText: TextView
    private lateinit var enableButton: MaterialButton
    private lateinit var previewImage: ImageView
    private lateinit var previewTitle: TextView
    private lateinit var previewSub: TextView
    private lateinit var timeValue: TextView
    private lateinit var dotMain: View
    private lateinit var dotMainLabel: TextView
    private lateinit var dotRow: LinearLayout
    private var currentInfo: Bing.Info? = null
    private var currentBmp: Bitmap? = null

    // Backup: export / import all settings as a small JSON file
    private val exportLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            val json = JSONObject()
            for ((k, v) in prefs.all) {
                if (k == "log" || k == "palette_day" || k == "pause_day" || k.startsWith("last_") || k.startsWith("dimmed_") || k == "picked_day" || k == "last_pick") continue
                val o = JSONObject()
                when (v) {
                    is Boolean -> o.put("t", "b").put("v", v)
                    is Int -> o.put("t", "i").put("v", v)
                    is Long -> o.put("t", "l").put("v", v)
                    is Float -> o.put("t", "f").put("v", v.toDouble())
                    is String -> o.put("t", "s").put("v", v)
                    else -> continue
                }
                json.put(k, o)
            }
            contentResolver.openOutputStream(uri)!!.use { it.write(json.toString(2).toByteArray()) }
            Toast.makeText(this, getString(R.string.backup_saved), Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, e.message ?: "Error", Toast.LENGTH_LONG).show()
        }
    }

    private val importLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            val text = contentResolver.openInputStream(uri)!!.use { String(it.readBytes()) }
            val json = JSONObject(text)
            val e = prefs.edit()
            for (k in json.keys()) {
                val o = json.getJSONObject(k)
                when (o.getString("t")) {
                    "b" -> e.putBoolean(k, o.getBoolean("v"))
                    "i" -> e.putInt(k, o.getInt("v"))
                    "l" -> e.putLong(k, o.getLong("v"))
                    "f" -> e.putFloat(k, o.getDouble("v").toFloat())
                    "s" -> e.putString(k, o.getString("v"))
                }
            }
            e.apply()
            Toast.makeText(this, getString(R.string.backup_loaded), Toast.LENGTH_SHORT).show()
            recreate()
        } catch (ex: Exception) {
            Toast.makeText(this, getString(R.string.backup_failed), Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)
        prefs = getSharedPreferences(PaletteService.PREFS, MODE_PRIVATE)

        // Edge-to-edge: no coloured bars, content pads itself below the status bar.
        val root = findViewById<View>(R.id.root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val b = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(b.left, b.top, b.right, 0)
            insets
        }
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, root).apply {
            isAppearanceLightStatusBars = !night
            isAppearanceLightNavigationBars = !night
        }

        statusTitle = findViewById(R.id.statusTitle)
        statusText = findViewById(R.id.statusText)
        enableButton = findViewById(R.id.enableButton)
        previewImage = findViewById(R.id.previewImage)
        previewTitle = findViewById(R.id.previewTitle)
        previewSub = findViewById(R.id.previewSub)
        timeValue = findViewById(R.id.valTime)
        dotMain = findViewById(R.id.dotMain)
        dotMainLabel = findViewById(R.id.dotMainLabel)
        dotRow = findViewById(R.id.dotRow)

        // Tap targets on the preview card
        previewImage.setOnClickListener {
            // today's picture first, then swipe on to the days before
            val info = currentInfo
            val bmp = currentBmp
            if (info != null && bmp != null && !viewerCache.containsKey(info.urlBase)) viewerCache[info.urlBase] = bmp
            openViewer(viewerList(), 0)
        }
        previewSub.setOnClickListener { showMarketPicker() }
        val openPalette = View.OnClickListener {
            val svc = PaletteService.instance
            if (svc == null) {
                Toast.makeText(this, getString(R.string.need_service), Toast.LENGTH_LONG).show()
            } else {
                svc.openPalettePage()
            }
        }
        val mainInfo = View.OnClickListener { mainColour?.let { showColourInfo(it, true, openPalette) } }
        dotMain.setOnClickListener(mainInfo)
        dotMainLabel.setOnClickListener(mainInfo)

        setupSubPages()
        bindChips(R.id.fitGroup, "wp_fit", listOf(R.id.chipFitFixed, R.id.chipFitScroll), 0)
        bindChips(R.id.coverPosGroup, "cover_pos", listOf(R.id.chipPosLeft, R.id.chipPosCenter, R.id.chipPosRight), 1)
        val basicSwitch = findViewById<MaterialSwitch>(R.id.basicSwitch)
        basicSwitch.isChecked = prefs.getBoolean("basic_colours", true)
        basicSwitch.setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean("basic_colours", on).apply() }
        findViewById<View>(R.id.updateCheckButton).setOnClickListener { checkForUpdate(true) }
        findViewById<View>(R.id.guideButton).setOnClickListener { showGuide() }
        // first start: setup guide (existing users already have settings, so they skip it)
        if (!prefs.contains("onboarded")) {
            if (prefs.contains("log") || prefs.contains("last_inner") || prefs.contains("last_cover")) prefs.edit().putBoolean("onboarded", true).apply()
            else findViewById<View>(android.R.id.content).post { showGuide() }
        }
        findViewById<View>(R.id.exportButton).setOnClickListener {
            exportLauncher.launch("BingPalette_settings.json")
        }
        findViewById<View>(R.id.importButton).setOnClickListener {
            importLauncher.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
        }
        findViewById<View>(R.id.diagButton).setOnClickListener {
            val svc = PaletteService.instance
            if (svc == null) {
                Toast.makeText(this, getString(R.string.need_service), Toast.LENGTH_LONG).show()
            } else {
                svc.diagnose()
            }
        }
        findViewById<MaterialButton>(R.id.pauseButton).setOnClickListener {
            val today = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
            if (prefs.getString("pause_day", "") == today) {
                prefs.edit().remove("pause_day").apply()
                Toast.makeText(this, getString(R.string.resumed_toast), Toast.LENGTH_SHORT).show()
            } else {
                prefs.edit().putString("pause_day", today).apply()
                Toast.makeText(this, getString(R.string.paused_toast), Toast.LENGTH_SHORT).show()
            }
            refreshPause()
            RunTileService.refresh(this)
        }
        findViewById<MaterialButton>(R.id.clearLogButton).setOnClickListener {
            prefs.edit().remove("log").apply()
            refreshLog()
        }
        findViewById<MaterialButton>(R.id.setupButton).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        enableButton.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        findViewById<MaterialButton>(R.id.runButton).setOnClickListener {
            val svc = PaletteService.instance
            if (svc == null) {
                Toast.makeText(this, getString(R.string.need_service), Toast.LENGTH_LONG).show()
            } else {
                svc.runNow()
            }
        }

        // Bottom navigation: Home / Settings
        val home = findViewById<View>(R.id.pageHome)
        val settings = findViewById<View>(R.id.pageSettings)
        val nav = findViewById<BottomNavigationView>(R.id.bottomNav)
        nav.setOnItemSelectedListener { item ->
            val show = if (item.itemId == R.id.nav_settings) settings else home
            val hide = if (show === settings) home else settings
            if (show.visibility != View.VISIBLE) {
                fadeThrough(hide, show)
                if (show === settings) staggerTiles()
            }
            true
        }
        findViewById<View>(R.id.githubButton).setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/Androsx92/BingPalette")))
            } catch (e: Exception) {
                Toast.makeText(this, getString(R.string.no_browser), Toast.LENGTH_SHORT).show()
            }
        }

        bindSettings()

        val info = packageManager.getPackageInfo(packageName, 0)
        val buildDate = try {
            val d = SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(BuildConfig.BUILD_DATE)!!
            java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(d)
        } catch (e: Exception) {
            BuildConfig.BUILD_DATE
        }
        val versionLabel = "Bing Palette v${info.versionName} · $buildDate"
        findViewById<TextView>(R.id.versionText).text = versionLabel
        findViewById<TextView>(R.id.infoVersion).text = versionLabel
    }

    // ---- Settings sub-pages
    private val subPages = listOf(
        R.id.rowWallpaper to (R.id.subWallpaper to R.string.wallpaper),
        R.id.rowSchedule to (R.id.subSchedule to R.string.schedule),
        R.id.rowPalette to (R.id.subPalette to R.string.colour_palette),
        R.id.rowAppearance to (R.id.subAppearance to R.string.appearance),
        R.id.rowAdvanced to (R.id.subAdvanced to R.string.advanced),
        R.id.rowBackup to (R.id.subBackup to R.string.backup_title),
        R.id.rowLog to (R.id.subLog to R.string.run_log),
        R.id.rowPrivacy to (R.id.subPrivacy to R.string.privacy_title),
        R.id.rowAbout to (R.id.subAbout to R.string.about_title),
    )
    private val ease = android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)

    /** Material "fade through": the old page fades out, the new one fades and grows in. */
    private fun fadeThrough(out: View, inn: View) {
        out.animate().cancel(); inn.animate().cancel()
        out.animate().alpha(0f).setDuration(90).withEndAction {
            out.visibility = View.GONE
            out.alpha = 1f
            inn.alpha = 0f; inn.scaleX = 0.96f; inn.scaleY = 0.96f
            inn.visibility = View.VISIBLE
            inn.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(210).setInterpolator(ease).start()
        }.start()
    }

    /** Settings tiles appear one after another. */
    private fun staggerTiles(root: View? = null, withStatus: Boolean = true) {
        val d = resources.displayMetrics.density
        val tiles = ArrayList<View>()
        if (withStatus) tiles.add(findViewById(R.id.statusCard))
        fun collect(v: View) {
            if (v.tag == "tile") { tiles.add(v); return }
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) collect(v.getChildAt(i))
        }
        collect(root ?: findViewById(R.id.menuGroups))
        tiles.forEachIndexed { i, t ->
            t.animate().cancel()
            t.alpha = 0f; t.translationY = 24 * d
            t.animate().alpha(1f).translationY(0f).setStartDelay(60L + i * 30L).setDuration(300).setInterpolator(ease).start()
        }
    }

    /** Tiles shrink a little while pressed. */
    private fun pressEffect(row: View) {
        val card = row.parent as? View ?: return
        row.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> card.animate().scaleX(0.97f).scaleY(0.97f).setDuration(120).start()
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL ->
                    card.animate().scaleX(1f).scaleY(1f).setDuration(180).setInterpolator(ease).start()
            }
            false
        }
    }

    /** Sub-page in from the right, menu out to the left (and the reverse when going back). */
    private fun slide(out: View, inn: View, forward: Boolean) {
        val w = findViewById<View>(R.id.pageSettings).width.toFloat().coerceAtLeast(1f) * 0.25f
        out.animate().cancel(); inn.animate().cancel()
        out.animate().alpha(0f).translationX(if (forward) -w else w).setDuration(150).withEndAction {
            out.visibility = View.GONE; out.alpha = 1f; out.translationX = 0f
            inn.alpha = 0f; inn.translationX = if (forward) w else -w
            inn.visibility = View.VISIBLE
            inn.animate().alpha(1f).translationX(0f).setDuration(250).setInterpolator(ease).start()
        }.start()
    }
    private var subBack: androidx.activity.OnBackPressedCallback? = null

    private fun setupSubPages() {
        for ((row, page) in subPages) {
            val r = findViewById<View>(row)
            r.setOnClickListener { openSub(page.first, page.second) }
            pressEffect(r)
        }
        findViewById<View>(R.id.subBack).setOnClickListener { closeSub() }
        val cb = object : androidx.activity.OnBackPressedCallback(false) {
            override fun handleOnBackPressed() { closeSub() }
        }
        onBackPressedDispatcher.addCallback(this, cb)
        subBack = cb
    }

    private fun openSub(page: Int, title: Int) {
        val menu = findViewById<View>(R.id.settingsMenu)
        val target = findViewById<View>(page)
        for ((_, pg) in subPages) if (pg.first != page) findViewById<View>(pg.first).visibility = View.GONE
        findViewById<TextView>(R.id.subTitle).text = getString(title)
        slide(findViewById(R.id.settingsTitle), findViewById(R.id.subHeader), true)
        slide(menu, target, true)
        findViewById<View>(R.id.pageSettings).scrollTo(0, 0)
        if (page == R.id.subLog) refreshLog()
        target.postDelayed({ staggerTiles(target, false) }, 150)
        subBack?.isEnabled = true
    }

    private fun closeSub() {
        val open = subPages.map { findViewById<View>(it.second.first) }.firstOrNull { it.visibility == View.VISIBLE }
        val menu = findViewById<View>(R.id.settingsMenu)
        slide(findViewById(R.id.subHeader), findViewById(R.id.settingsTitle), false)
        if (open != null) slide(open, menu, false) else menu.visibility = View.VISIBLE
        findViewById<View>(R.id.pageSettings).scrollTo(0, 0)
        subBack?.isEnabled = false
    }

    private fun themeColor(attr: Int): Int {
        val tv = android.util.TypedValue()
        theme.resolveAttribute(attr, tv, true)
        return tv.data
    }

    private fun tintStatusCard(ready: Boolean) {
        val card = findViewById<com.google.android.material.card.MaterialCardView>(R.id.statusCard)
        val bg = themeColor(if (ready) com.google.android.material.R.attr.colorPrimaryContainer else com.google.android.material.R.attr.colorErrorContainer)
        val fg = themeColor(if (ready) com.google.android.material.R.attr.colorOnPrimaryContainer else com.google.android.material.R.attr.colorOnErrorContainer)
        card.setCardBackgroundColor(bg)
        findViewById<TextView>(R.id.statusTitle).setTextColor(fg)
        findViewById<TextView>(R.id.statusText).setTextColor(fg)
    }

    private fun refreshPause() {
        val today = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
        val paused = prefs.getString("pause_day", "") == today
        val b = findViewById<MaterialButton>(R.id.pauseButton)
        b.text = getString(if (paused) R.string.resume_short else R.string.pause_short)
        b.setIconResource(if (paused) R.drawable.ic_r_play else R.drawable.ic_r_pause)
    }

    private fun shareImage(bmp: Bitmap, info: Bing.Info?) {
        try {
            val dir = java.io.File(cacheDir, "shared")
            dir.mkdirs()
            val f = java.io.File(dir, "bing_image.jpg")
            f.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
            val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
            val send = Intent(Intent.ACTION_SEND)
                .setType("image/jpeg")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val caption = listOfNotNull(info?.title, info?.copyright).filter { it.isNotBlank() }.joinToString("\n")
            if (caption.isNotEmpty()) send.putExtra(Intent.EXTRA_TEXT, caption)
            startActivity(Intent.createChooser(send, getString(R.string.share_title)))
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.share_failed), Toast.LENGTH_SHORT).show()
        }
    }

    override fun onResume() {
        super.onResume()
        guideBuild?.invoke() // refresh the "service is on" line
        checkForUpdate(false)
        // back from "Install unknown apps": continue the update if it's allowed now
        pendingApk?.let { if (packageManager.canRequestPackageInstalls() && it.exists()) installApk(it) }
        refreshPause()
        if (PaletteService.instance != null) {
            statusTitle.text = getString(R.string.ready)
            statusText.text = getString(R.string.status_on)
            enableButton.text = getString(R.string.manage)
        } else {
            statusTitle.text = getString(R.string.setup_needed)
            statusText.text = getString(R.string.setup_hint)
            enableButton.text = getString(R.string.enable)
        }
        findViewById<View>(R.id.setupCard).visibility =
            if (PaletteService.instance == null) View.VISIBLE else View.GONE
        tintStatusCard(PaletteService.instance != null)
        // Settings: the status card only shows when something needs to be done
        findViewById<View>(R.id.statusCard).visibility =
            if (PaletteService.instance == null) View.VISIBLE else View.GONE
        PaletteService.runListener = { r ->
            showProgress(r)
            if (!r) loadPreview() // a run just finished: show the new picture and colours
        }
        showProgress(PaletteService.instance?.isRunning == true)
        refreshLog()
        loadPreview()
    }

    override fun onPause() {
        super.onPause()
        PaletteService.runListener = null
    }

    private fun showProgress(on: Boolean) {
        findViewById<View>(R.id.runProgress).visibility = if (on) View.VISIBLE else View.GONE
    }

    private fun refreshLog() {
        val lines = (prefs.getString("log", "") ?: "").split("\n").filter { it.isNotBlank() }
        val head = findViewById<TextView>(R.id.logText)
        val list = findViewById<LinearLayout>(R.id.logList)
        list.removeAllViews()
        head.visibility = if (lines.isEmpty()) View.VISIBLE else View.GONE
        head.text = getString(R.string.no_runs)
        val d = resources.displayMetrics.density
        for (l in lines) {
            val f = l.split("|", limit = 4)
            val ok = f.size >= 4 && f[2] == "1"
            val row = LinearLayout(this)
            row.orientation = LinearLayout.VERTICAL
            row.setPadding(0, (10 * d).toInt(), 0, (10 * d).toInt())
            val tv = android.util.TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
            row.setBackgroundResource(tv.resourceId)
            val top = TextView(this)
            top.text = if (f.size < 4) "" else "${if (ok) "✓" else "✗"}  ${f[0]} · ${f[1]}"
            top.setTextColor(themeColor(if (ok) androidx.appcompat.R.attr.colorPrimary else androidx.appcompat.R.attr.colorError))
            top.textSize = 13f
            val msg = TextView(this)
            msg.text = if (f.size < 4) l else f[3]
            msg.setTextColor(themeColor(com.google.android.material.R.attr.colorOnSurface))
            msg.textSize = 15f
            msg.maxLines = 1
            msg.ellipsize = android.text.TextUtils.TruncateAt.END
            row.addView(top)
            row.addView(msg)
            // tap = show the whole entry
            row.setOnClickListener {
                val open = msg.maxLines == 1
                msg.maxLines = if (open) Int.MAX_VALUE else 1
                msg.ellipsize = if (open) null else android.text.TextUtils.TruncateAt.END
            }
            list.addView(row)
        }
    }

    // ---------------------------------------------------------------- update check (GitHub releases)

    private fun newer(a: String, b: String): Boolean {
        val x = a.trimStart('v', 'V').split(".").map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val y = b.trimStart('v', 'V').split(".").map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        for (k in 0 until maxOf(x.size, y.size)) {
            val p = x.getOrElse(k) { 0 }; val q = y.getOrElse(k) { 0 }
            if (p != q) return p > q
        }
        return false
    }

    private fun checkForUpdate(manual: Boolean) {
        val now = System.currentTimeMillis()
        if (!manual && now - prefs.getLong("upd_last", 0) < 12 * 3600 * 1000L) return
        prefs.edit().putLong("upd_last", now).apply()
        val current = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "0" } catch (e: Exception) { "0" }
        Thread {
            try {
                val c = java.net.URL("https://api.github.com/repos/Androsx92/BingPalette/releases/latest").openConnection() as java.net.HttpURLConnection
                c.setRequestProperty("User-Agent", "BingPalette")
                c.setRequestProperty("Accept", "application/vnd.github+json")
                c.connectTimeout = 10000; c.readTimeout = 10000
                val json = org.json.JSONObject(c.inputStream.bufferedReader().readText())
                val tag = json.getString("tag_name")
                var url = json.optString("html_url")
                val assets = json.optJSONArray("assets")
                if (assets != null) for (k in 0 until assets.length()) {
                    val a = assets.getJSONObject(k)
                    if (a.optString("name").endsWith(".apk")) { url = a.optString("browser_download_url"); break }
                }
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    val card = findViewById<View>(R.id.updateCard)
                    if (newer(tag, current) && (manual || prefs.getString("upd_skip", "") != tag)) {
                        findViewById<TextView>(R.id.updateText).text = getString(R.string.upd_text, tag.trimStart('v', 'V'), current)
                        findViewById<View>(R.id.updateDownload).setOnClickListener {
                            if (url.endsWith(".apk")) {
                                downloadUpdate(url)
                            } else try {
                                // release without an APK: open its page instead
                                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                            } catch (e: Exception) {
                                Toast.makeText(this, getString(R.string.no_browser), Toast.LENGTH_SHORT).show()
                            }
                        }
                        findViewById<View>(R.id.updateLater).setOnClickListener {
                            prefs.edit().putString("upd_skip", tag).apply()
                            card.visibility = View.GONE
                        }
                        card.visibility = View.VISIBLE
                        if (manual) findViewById<BottomNavigationView>(R.id.bottomNav).selectedItemId = R.id.nav_home
                    } else {
                        card.visibility = View.GONE
                        if (manual) Toast.makeText(this, getString(R.string.upd_latest), Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                if (manual) runOnUiThread { Toast.makeText(this, getString(R.string.upd_failed), Toast.LENGTH_SHORT).show() }
            }
        }.start()
    }

    // ---------------------------------------------------------------- in-app update (download + Android installer)

    private var downloading = false
    private var pendingApk: java.io.File? = null

    private fun downloadUpdate(url: String) {
        if (downloading) return
        downloading = true
        val bar = findViewById<com.google.android.material.progressindicator.LinearProgressIndicator>(R.id.updateProgress)
        val text = findViewById<TextView>(R.id.updateText)
        val btn = findViewById<View>(R.id.updateDownload)
        btn.isEnabled = false
        bar.isIndeterminate = true
        bar.visibility = View.VISIBLE
        text.text = getString(R.string.upd_downloading, 0)
        Thread {
            try {
                val dir = java.io.File(cacheDir, "updates")
                dir.mkdirs()
                val f = java.io.File(dir, "BingPalette-update.apk")
                val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                c.setRequestProperty("User-Agent", "BingPalette")
                c.instanceFollowRedirects = true // GitHub sends the file from another address
                c.connectTimeout = 15000
                c.readTimeout = 30000
                try {
                    if (c.responseCode !in 200..299) throw RuntimeException("HTTP ${c.responseCode}")
                    val total = c.contentLengthLong
                    c.inputStream.use { input ->
                        f.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024)
                            var done = 0L
                            var last = -1
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                done += n
                                if (total > 0) {
                                    val p = (done * 100 / total).toInt().coerceIn(0, 100)
                                    if (p != last) {
                                        last = p
                                        runOnUiThread {
                                            if (!isDestroyed) {
                                                if (bar.isIndeterminate) bar.isIndeterminate = false
                                                bar.setProgressCompat(p, true)
                                                text.text = getString(R.string.upd_downloading, p)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (total > 0 && f.length() != total) throw RuntimeException("incomplete")
                } finally {
                    c.disconnect()
                }
                runOnUiThread {
                    downloading = false
                    if (isDestroyed) return@runOnUiThread
                    bar.visibility = View.GONE
                    btn.isEnabled = true
                    installApk(f)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    downloading = false
                    if (isDestroyed) return@runOnUiThread
                    bar.visibility = View.GONE
                    btn.isEnabled = true
                    text.text = getString(R.string.upd_dl_failed)
                }
            }
        }.start()
    }

    /** Hands the APK to Android's installer. First time: Android asks to allow installs from this app. */
    private fun installApk(f: java.io.File) {
        if (!packageManager.canRequestPackageInstalls()) {
            pendingApk = f
            Toast.makeText(this, getString(R.string.upd_allow), Toast.LENGTH_LONG).show()
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES))
            }
            return
        }
        pendingApk = null
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
            startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            findViewById<TextView>(R.id.updateText).text = getString(R.string.upd_dl_failed)
        }
    }

    // ---------------------------------------------------------------- first-start setup guide

    private var guide: View? = null
    private var guidePage = 0
    private var guideBuild: (() -> Unit)? = null

    private fun showGuide() {
        if (guide != null) return
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val host = findViewById<android.view.ViewGroup>(android.R.id.content)
        val frame = FrameLayout(this)
        frame.setBackgroundColor(themeColor(com.google.android.material.R.attr.colorSurface))
        frame.isClickable = true
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.gravity = Gravity.CENTER_HORIZONTAL
        col.setPadding(dp(32), dp(48), dp(32), dp(32))
        frame.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val skip = MaterialButton(this, null, androidx.appcompat.R.attr.borderlessButtonStyle)
        skip.text = getString(R.string.ob_skip)
        val skp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        skp.gravity = Gravity.END
        col.addView(skip, skp)

        val content = LinearLayout(this)
        content.orientation = LinearLayout.VERTICAL
        content.gravity = Gravity.CENTER
        col.addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val dots = LinearLayout(this)
        dots.gravity = Gravity.CENTER
        col.addView(dots, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val nav = LinearLayout(this)
        nav.orientation = LinearLayout.HORIZONTAL
        val back = MaterialButton(this, null, androidx.appcompat.R.attr.borderlessButtonStyle)
        back.text = getString(R.string.ob_back)
        val next = MaterialButton(this)
        nav.addView(back, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        nav.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        nav.addView(next, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val np = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        np.topMargin = dp(16)
        col.addView(nav, np)

        fun close() {
            prefs.edit().putBoolean("onboarded", true).apply()
            guide = null
            guideBuild = null
            frame.animate().alpha(0f).setDuration(250).withEndAction { host.removeView(frame) }.start()
        }
        skip.setOnClickListener { close() }

        fun build() {
            content.removeAllViews()
            val icon = ImageView(this)
            icon.setImageDrawable(packageManager.getApplicationIcon(packageName))
            content.addView(icon, LinearLayout.LayoutParams(dp(96), dp(96)))
            val title = TextView(this)
            title.textSize = 26f
            title.gravity = Gravity.CENTER
            title.setTextColor(themeColor(com.google.android.material.R.attr.colorOnSurface))
            val tp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            tp.topMargin = dp(24)
            content.addView(title, tp)
            val text = TextView(this)
            text.textSize = 16f
            text.gravity = Gravity.CENTER
            text.setTextColor(themeColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
            val xp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            xp.topMargin = dp(12)
            content.addView(text, xp)
            val bp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            bp.topMargin = dp(24)
            when (guidePage) {
                0 -> { title.text = getString(R.string.ob1_title); text.text = getString(R.string.ob1_text) }
                1 -> {
                    title.text = getString(R.string.ob2_title); text.text = getString(R.string.ob2_text)
                    if (PaletteService.instance != null) {
                        val ok = TextView(this)
                        ok.text = getString(R.string.ob2_on)
                        ok.textSize = 16f
                        ok.setTextColor(themeColor(androidx.appcompat.R.attr.colorPrimary))
                        content.addView(ok, bp)
                    } else {
                        val b = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle)
                        b.text = getString(R.string.ob2_button)
                        b.setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                        content.addView(b, bp)
                    }
                }
                else -> {
                    title.text = getString(R.string.ob3_title); text.text = getString(R.string.ob3_text)
                    if (android.os.Build.VERSION.SDK_INT >= 33) {
                        val b = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle)
                        b.text = getString(R.string.ob3_button)
                        b.setOnClickListener { askNotificationPermission() }
                        content.addView(b, bp)
                    }
                }
            }
            back.visibility = if (guidePage == 0) View.INVISIBLE else View.VISIBLE
            next.text = getString(if (guidePage == 2) R.string.ob_done else R.string.ob_next)
            dots.removeAllViews()
            for (k in 0..2) {
                val dot = View(this)
                dot.background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(themeColor(if (k == guidePage) androidx.appcompat.R.attr.colorPrimary else com.google.android.material.R.attr.colorOutlineVariant))
                }
                val lp = LinearLayout.LayoutParams(dp(8), dp(8))
                lp.marginStart = dp(4); lp.marginEnd = dp(4)
                dots.addView(dot, lp)
            }
            content.alpha = 0f; content.translationX = dp(24).toFloat()
            content.animate().alpha(1f).translationX(0f).setDuration(250).start()
        }
        back.setOnClickListener { if (guidePage > 0) { guidePage--; build() } }
        next.setOnClickListener { if (guidePage < 2) { guidePage++; build() } else close() }
        guidePage = 0
        guideBuild = { build() }
        build()
        frame.alpha = 0f
        host.addView(frame, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        frame.animate().alpha(1f).setDuration(250).start()
        guide = frame
    }


    private fun loadPreview() {
        val mkt = prefs.getString("mkt", "de-DE") ?: "de-DE"
        previewSub.text = Markets.label(mkt)
        loadHistory(mkt)
        Thread {
            try {
                val info = Bing.info(mkt)
                val bytes = Bing.image(info, "1366x768")
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                val pal = Palette.from(bmp).maximumColorCount(24).generate()
                val main = pickMain(pal)
                val others = listOfNotNull(
                    pal.vibrantSwatch?.rgb, pal.mutedSwatch?.rgb, pal.darkVibrantSwatch?.rgb,
                    pal.lightVibrantSwatch?.rgb, pal.darkMutedSwatch?.rgb
                ).take(4)
                runOnUiThread {
                    if (!isDestroyed) {
                        currentInfo = info
                        currentBmp = bmp
                        previewImage.setImageBitmap(bmp)
                        previewTitle.text = info.title.ifEmpty { getString(R.string.today_image) }
                        previewSub.text = Markets.label(mkt) + "\n" + info.copyright
                        showColours(main, others)
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { if (!isDestroyed) previewTitle.text = getString(R.string.preview_unavailable) }
            }
        }.start()
    }


    // ---------------------------------------------------------------- last 7 days + full-screen viewer

    private var historyItems: List<Bing.Info> = emptyList()
    private val viewerCache = HashMap<String, Bitmap>() // key: Bing.Info.urlBase

    /** What the viewer can swipe through: today's picture, then the 7 days before. */
    private fun viewerList(): List<Bing.Info> = listOfNotNull(currentInfo) + historyItems
    private var mainColour: Int? = null

    /** "Last 7 days": a grid of the 7 days before today (today is the big picture above); 6 fill the 3-column grid; tap one to view it full screen. */
    private fun loadHistory(mkt: String) {
        val grid = findViewById<LinearLayout>(R.id.historyGrid)
        Thread {
            try {
                val items = Bing.list(mkt, 7).drop(1) // the 6 days before today (the first one is today); 6 fills the 3-column grid
                val thumbs = items.map { info ->
                    try {
                        val b = Bing.image(info, "320x240")
                        BitmapFactory.decodeByteArray(b, 0, b.size)
                    } catch (e: Exception) {
                        null
                    }
                }
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    // only pictures whose thumbnail loaded, so positions match in the viewer
                    val ok = items.indices.filter { thumbs[it] != null }
                    historyItems = ok.map { items[it] }
                    viewerCache.clear()
                    grid.post { fillGrid(grid, ok.map { i -> thumbs[i]!! to historyLabel(items[i].date) }) }
                }
            } catch (e: Exception) {
                // offline: leave the grid as it is
            }
        }.start()
    }

    /** 3 columns, 16:9 thumbnails with the date underneath. */
    private fun fillGrid(grid: LinearLayout, cells: List<Pair<Bitmap, String>>) {
        grid.removeAllViews()
        val d = resources.displayMetrics.density
        val cols = 3
        val gap = (8 * d).toInt()
        // Home may be hidden (Settings tab open): then width is 0, so work it out from the screen width
        val inner = if (grid.width > 0) grid.width - grid.paddingStart - grid.paddingEnd
            else resources.displayMetrics.widthPixels - (72 * d).toInt()
        if (inner <= 0) return
        val cellW = (inner - gap * (cols - 1)) / cols
        val cellH = cellW * 9 / 16
        var row: LinearLayout? = null
        cells.forEachIndexed { i, (bmp, label) ->
            if (i % cols == 0) {
                row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                val rp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                if (i > 0) rp.topMargin = gap
                grid.addView(row, rp)
            }
            val col = LinearLayout(this)
            col.orientation = LinearLayout.VERTICAL
            val iv = ImageView(this)
            iv.scaleType = ImageView.ScaleType.CENTER_CROP
            iv.setImageBitmap(bmp)
            iv.clipToOutline = true
            iv.background = GradientDrawable().apply { cornerRadius = 12 * d; setColor(Color.DKGRAY) }
            iv.contentDescription = label
            iv.setOnClickListener { openViewer(viewerList(), i + if (currentInfo != null) 1 else 0) }
            col.addView(iv, LinearLayout.LayoutParams(cellW, cellH))
            val tv = TextView(this)
            tv.text = label
            tv.textSize = 12f
            tv.maxLines = 1
            tv.ellipsize = android.text.TextUtils.TruncateAt.END
            tv.setTextColor(previewSub.currentTextColor)
            tv.setPadding(0, (4 * d).toInt(), 0, 0)
            col.addView(tv)
            val lp = LinearLayout.LayoutParams(cellW, ViewGroup.LayoutParams.WRAP_CONTENT)
            if (i % cols != 0) lp.marginStart = gap
            row!!.addView(col, lp)
        }
    }

    private fun historyLabel(date: String): String {
        if (date == Bing.day(0)) return getString(R.string.today)
        return try {
            val d = SimpleDateFormat("yyyyMMdd", Locale.US).parse(date)!!
            SimpleDateFormat("EEE d MMM", Locale.getDefault()).format(d)
        } catch (e: Exception) {
            date
        }
    }

    /** Most common colour, but favouring colourful ones over pale or near-black areas. */
    private fun pickMain(pal: Palette): Int = ColorUtil.pickMain(pal)

    /**
     * Full-screen viewer for [items], starting at [start]. Pinch to zoom, double-tap,
     * swipe left / right for the other days, tap to close.
     */
    private fun openViewer(items: List<Bing.Info>, start: Int) {
        if (items.isEmpty()) return
        var index = start.coerceIn(0, items.size - 1)
        val d = resources.displayMetrics.density
        val dialog = Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val frame = FrameLayout(this)
        frame.setBackgroundColor(Color.BLACK)
        val img = ZoomImageView(this)
        img.onTap = { dialog.dismiss() }
        frame.addView(img, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Caption: date, title and description (hidden while zoomed in)
        val caption = TextView(this)
        caption.setTextColor(Color.WHITE)
        caption.textSize = 14f
        val cp = (12 * d).toInt()
        caption.setPadding(cp, cp, cp, cp)
        caption.background = GradientDrawable().apply {
            setColor(Color.parseColor("#99000000"))
            cornerRadius = 16 * d
        }
        val clp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        clp.leftMargin = (16 * d).toInt()
        clp.rightMargin = (16 * d).toInt()
        clp.bottomMargin = (124 * d).toInt()
        frame.addView(caption, clp)
        img.onZoomChanged = { zoomed -> caption.visibility = if (zoomed) View.GONE else View.VISIBLE }

        // Page dots
        val dots = LinearLayout(this)
        dots.gravity = Gravity.CENTER
        val dlp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        dlp.bottomMargin = (104 * d).toInt()
        frame.addView(dots, dlp)

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER
        val download = MaterialButton(this)
        download.text = getString(R.string.btn_download)
        val share = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle)
        share.text = getString(R.string.btn_share)
        val use = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle)
        use.text = getString(R.string.use_image)
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.marginEnd = (12 * d).toInt()
        row.addView(download, lp)
        row.addView(share, LinearLayout.LayoutParams(lp))
        row.addView(use)
        val rlp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        rlp.bottomMargin = (48 * d).toInt()
        frame.addView(row, rlp)

        fun show(i: Int) {
            index = i
            val info = items[i]
            caption.text = listOf(historyLabel(info.date), info.title, info.copyright)
                .filter { it.isNotBlank() }.joinToString("\n")
            caption.visibility = View.VISIBLE
            dots.removeAllViews()
            if (items.size > 1) for (k in items.indices) {
                val dot = View(this)
                dot.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(if (k == i) Color.WHITE else Color.parseColor("#66FFFFFF"))
                }
                val dp = LinearLayout.LayoutParams((7 * d).toInt(), (7 * d).toInt())
                dp.marginStart = (3 * d).toInt(); dp.marginEnd = (3 * d).toInt()
                dots.addView(dot, dp)
            }
            val cached = viewerCache[info.urlBase]
            if (cached != null) {
                img.setImageBitmap(cached)
            } else {
                img.setImageBitmap(null)
                Thread {
                    try {
                        val b = Bing.image(info, "1920x1080")
                        val bmp = BitmapFactory.decodeByteArray(b, 0, b.size)
                        runOnUiThread {
                            if (bmp != null) viewerCache[info.urlBase] = bmp
                            if (dialog.isShowing && index == i) img.setImageBitmap(bmp)
                        }
                    } catch (e: Exception) {
                        runOnUiThread {
                            if (dialog.isShowing && index == i) Toast.makeText(this, getString(R.string.couldnt_load), Toast.LENGTH_SHORT).show()
                        }
                    }
                }.start()
            }
        }

        img.onSwipe = { dir ->
            val n = index + dir
            if (n in items.indices) show(n)
        }
        download.setOnClickListener { downloadImage(items[index]) }
        share.setOnClickListener {
            val bmp = viewerCache[items[index].urlBase]
            if (bmp != null) shareImage(bmp, items[index])
            else Toast.makeText(this, getString(R.string.image_not_loaded), Toast.LENGTH_SHORT).show()
        }
        use.setOnClickListener {
            val svc = PaletteService.instance
            if (svc == null) {
                Toast.makeText(this, getString(R.string.need_service), Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this, getString(R.string.use_image_toast), Toast.LENGTH_SHORT).show()
                dialog.dismiss()
                svc.runWith(items[index])
            }
        }

        dialog.setContentView(frame)
        // Really full screen: draw behind the status / navigation bars and the camera cut-out
        dialog.window?.let { w ->
            WindowCompat.setDecorFitsSystemWindows(w, false)
            w.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.BLACK))
            w.addFlags(android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
            val wlp = w.attributes
            wlp.layoutInDisplayCutoutMode = android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            w.attributes = wlp
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            w.statusBarColor = Color.BLACK
            w.navigationBarColor = Color.BLACK
        }
        show(index)
        dialog.show()
        dialog.window?.let { w ->
            val c = WindowCompat.getInsetsController(w, frame)
            c.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            c.hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    /** Tap on a colour dot: the colour, its hex code (copy), and for the main colour what auto-match did last. */
    private fun showColourInfo(colour: Int, isMain: Boolean, openPalette: View.OnClickListener?) {
        val d = resources.displayMetrics.density
        val hex = ColorUtil.hex(colour)
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.gravity = Gravity.CENTER_HORIZONTAL
        val pad = (24 * d).toInt()
        box.setPadding(pad, (16 * d).toInt(), pad, 0)
        val swatch = View(this)
        swatch.background = oval(colour)
        box.addView(swatch, LinearLayout.LayoutParams((72 * d).toInt(), (72 * d).toInt()))
        val text = TextView(this)
        val lines = ArrayList<String>()
        lines.add(getString(if (isMain) R.string.col_main_info else R.string.col_other_info))
        if (isMain) prefs.getString("last_pick", null)?.let { lines.add(getString(R.string.col_last_pick, it)) }
        text.text = lines.joinToString("\n\n")
        text.textSize = 15f
        text.setTextColor(themeColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
        val tlp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        tlp.topMargin = (16 * d).toInt()
        box.addView(text, tlp)
        val b = MaterialAlertDialogBuilder(this)
            .setTitle(hex)
            .setView(box)
            .setPositiveButton(getString(R.string.btn_close), null)
            .setNegativeButton(getString(R.string.col_copy)) { _, _ ->
                val cm = getSystemService(android.content.ClipboardManager::class.java)
                cm?.setPrimaryClip(android.content.ClipData.newPlainText("colour", hex))
                Toast.makeText(this, getString(R.string.col_copied, hex), Toast.LENGTH_SHORT).show()
            }
        if (openPalette != null) b.setNeutralButton(getString(R.string.col_open)) { _, _ -> openPalette.onClick(dotMain) }
        b.show()
    }

    private fun downloadImage(info: Bing.Info? = currentInfo) {
        if (info == null) return
        Toast.makeText(this, getString(R.string.downloading), Toast.LENGTH_SHORT).show()
        Thread {
            try {
                val bytes = try {
                    Bing.image(info, "UHD")
                } catch (e: Exception) {
                    Bing.image(info, "1920x1080")
                }
                val day = info.date.ifEmpty { SimpleDateFormat("yyyyMMdd", Locale.US).format(Date()) }
                val name = "BingPalette_" + day + "_" + info.title.replace(Regex("[^A-Za-z0-9]+"), "_").trim('_').take(40) + ".jpg"
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/BingPalette")
                }
                val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: throw RuntimeException("Could not create file")
                contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                runOnUiThread { Toast.makeText(this, getString(R.string.saved_to), Toast.LENGTH_LONG).show() }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, getString(R.string.download_failed, e.message ?: ""), Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    private fun showMarketPicker() {
        val labels = Markets.codes.map { Markets.label(it) }.toTypedArray()
        val current = Markets.codes.indexOf(prefs.getString("mkt", "de-DE") ?: "de-DE")
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.market_title))
            .setSingleChoiceItems(labels, current) { dlg, which ->
                prefs.edit().putString("mkt", Markets.codes[which]).apply()
                findViewById<TextView>(R.id.valMarket).text = labels[which]
                loadPreview()
                dlg.dismiss()
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .show()
    }

    private fun oval(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
        setStroke((1 * resources.displayMetrics.density).toInt(), 0x33808080)
    }

    private fun showColours(main: Int, others: List<Int>) {
        mainColour = main
        dotMain.background = oval(main)
        dotMainLabel.text = getString(R.string.dominant, 0xFFFFFF and main)
        dotRow.removeAllViews()
        val d = resources.displayMetrics.density
        for (c in others) {
            val v = View(this)
            val lp = LinearLayout.LayoutParams((24 * d).toInt(), (24 * d).toInt())
            lp.marginStart = (6 * d).toInt()
            v.layoutParams = lp
            v.background = oval(c)
            v.setOnClickListener { showColourInfo(c, false, null) }
            dotRow.addView(v)
        }
    }

    // ---------------------------------------------------------------- settings tab

    private fun bindSettings() {
        val wifiSwitch = findViewById<MaterialSwitch>(R.id.wifiSwitch)
        wifiSwitch.isChecked = prefs.getBoolean("wifi_only", false)
        wifiSwitch.setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean("wifi_only", on).apply() }

        val autoSwitch = findViewById<MaterialSwitch>(R.id.autoSwitch)
        autoSwitch.isChecked = prefs.getBoolean("auto", true)
        autoSwitch.setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean("auto", on).apply() }

        updateTimeText()
        findViewById<View>(R.id.rowTime).setOnClickListener {
            val picker = MaterialTimePicker.Builder()
                .setTimeFormat(TimeFormat.CLOCK_24H)
                .setHour(prefs.getInt("hour", 5))
                .setMinute(prefs.getInt("minute", 0))
                .setInputMode(MaterialTimePicker.INPUT_MODE_CLOCK)
                .setTitleText(getString(R.string.start_after))
                .build()
            picker.addOnPositiveButtonClickListener {
                prefs.edit().putInt("hour", picker.hour).putInt("minute", picker.minute).apply()
                updateTimeText()
            }
            picker.show(supportFragmentManager, "time")
        }

        findViewById<TextView>(R.id.valMarket).text = Markets.label(prefs.getString("mkt", "de-DE") ?: "de-DE")
        findViewById<View>(R.id.rowMarket).setOnClickListener { showMarketPicker() }

        bindChips(R.id.paletteWhenGroup, "palette_when", listOf(R.id.chipWhenDaily, R.id.chipWhenManual, R.id.chipWhenBoth), 2)
        bindChips(R.id.speedGroup, "speed", listOf(R.id.chipSpeedSafe, R.id.chipSpeedFast, R.id.chipSpeedUltra, R.id.chipSpeedFaster, R.id.chipSpeedMax), 1)
        bindChips(R.id.langGroup, "lang", listOf(R.id.chipLangAuto, R.id.chipLangEn, R.id.chipLangDe, R.id.chipLangIt), 0)
        bindChips(R.id.targetGroup, "target", listOf(R.id.chipTargetBoth, R.id.chipTargetHome, R.id.chipTargetLock))
        bindChips(R.id.screensGroup, "screens", listOf(R.id.chipScreensBoth, R.id.chipScreensInner, R.id.chipScreensCover))

        val paletteSwitch = findViewById<MaterialSwitch>(R.id.paletteSwitch)
        paletteSwitch.isChecked = prefs.getBoolean("palette", true)
        paletteSwitch.setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean("palette", on).apply() }

        val coverSwitch = findViewById<MaterialSwitch>(R.id.coverSwitch)
        coverSwitch.isChecked = prefs.getBoolean("cover", true)
        coverSwitch.setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean("cover", on).apply() }

        val notifySwitch = findViewById<MaterialSwitch>(R.id.notifySwitch)
        notifySwitch.isChecked = prefs.getBoolean("notify", true)
        notifySwitch.setOnCheckedChangeListener { _, on ->
            prefs.edit().putBoolean("notify", on).apply()
            if (on) askNotificationPermission()
        }
        if (notifySwitch.isChecked) askNotificationPermission()

        // swatch_mode: 0 = Samsung's choice, 1 = auto-match, 2..5 = always swatch 1..4
        bindChips(
            R.id.swatchGroup, "swatch_mode",
            listOf(R.id.chipSwSamsung, R.id.chipSwAuto, R.id.chipSw1, R.id.chipSw2, R.id.chipSw3, R.id.chipSw4),
            if (prefs.getBoolean("automatch", true)) 1 else 0
        )

        // App icon: 0 Auto, 1 Light, 2 Dark, 3 Classic = enable one launcher alias (4 = old "Material You", same icon as Auto)
        if (!prefs.contains("icon_mode")) {
            val m = if (prefs.getBoolean("icon_dark", false)) 2 else 0
            prefs.edit().putInt("icon_mode", m).apply()
        }
        val iconIds = listOf(R.id.chipIconAuto, R.id.chipIconLight, R.id.chipIconDark, R.id.chipIconClassic)
        // 3.1.2's "Material You" icon (4) is now the Auto icon: move those users to Auto
        if (prefs.getInt("icon_mode", 0) == 4) {
            prefs.edit().putInt("icon_mode", 0).apply()
            setLauncherIcon(0)
        }
        val iconGroup = findViewById<ChipGroup>(R.id.iconGroup)
        iconGroup.check(iconIds[prefs.getInt("icon_mode", 0).coerceIn(0, iconIds.size - 1)])
        iconGroup.setOnCheckedStateChangeListener { _, ids ->
            val m = iconIds.indexOf(ids.firstOrNull())
            if (m < 0 || m == prefs.getInt("icon_mode", 0)) return@setOnCheckedStateChangeListener
            prefs.edit().putInt("icon_mode", m).apply()
            setLauncherIcon(m)
        }

        bindChips(R.id.iconsGroup, "icons_mode", listOf(R.id.chipIconsKeep, R.id.chipIconsOn, R.id.chipIconsOff), 0)
        bindChips(R.id.strengthGroup, "parallax_strength", listOf(R.id.chipStrLow, R.id.chipStrMid, R.id.chipStrHigh), 0)

        // Wallpaper type: normal / parallax live wallpaper
        val box = findViewById<View>(R.id.parallaxBox)
        val wpIds = listOf(R.id.chipWpStatic, R.id.chipWpParallax)
        val wpGroup = findViewById<ChipGroup>(R.id.wpModeGroup)
        wpGroup.check(wpIds[prefs.getInt("wp_mode", 0).coerceIn(0, 1)])
        box.visibility = if (prefs.getInt("wp_mode", 0) == 1) View.VISIBLE else View.GONE
        wpGroup.setOnCheckedStateChangeListener { _, ids ->
            val m = wpIds.indexOf(ids.firstOrNull()).coerceAtLeast(0)
            prefs.edit().putInt("wp_mode", m).apply()
            box.visibility = if (m == 1) View.VISIBLE else View.GONE
        }
        val dimSwitch = findViewById<MaterialSwitch>(R.id.nightDimSwitch)
        dimSwitch.isChecked = prefs.getBoolean("night_dim", false)
        dimSwitch.setOnCheckedChangeListener { _, on ->
            prefs.edit().putBoolean("night_dim", on).apply()
            PaletteService.instance?.reapplyDim()
        }

        wireRows(findViewById(R.id.pageSettings))

        findViewById<View>(R.id.parallaxButton).setOnClickListener {
            // copy today's picture for the live wallpaper, then open Android's preview to set it
            try {
                val src = java.io.File(cacheDir, "bing.jpg")
                if (src.exists()) src.copyTo(ParallaxWallpaper.file(this), overwrite = true)
            } catch (_: Exception) {
            }
            try {
                startActivity(
                    Intent(android.app.WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER).putExtra(
                        android.app.WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
                        android.content.ComponentName(this, ParallaxWallpaper::class.java)
                    )
                )
            } catch (e: Exception) {
                startActivity(Intent(android.app.WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER))
            }
        }
    }

    private val iconAliases = listOf("LauncherLight", "LauncherLightFixed", "LauncherDark", "LauncherClassic", "LauncherYou")

    /** mode: 0 Auto, 1 Light, 2 Dark, 3 Classic (4 = old "Material You" alias, kept so it can be switched off). ".LauncherLight" is the Auto one (kept for older installs). */
    private fun setLauncherIcon(mode: Int) {
        val pm = packageManager
        val on = android.content.ComponentName(packageName, "app.bingpalette." + iconAliases[mode])
        pm.setComponentEnabledSetting(on, android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED, android.content.pm.PackageManager.DONT_KILL_APP)
        iconAliases.forEachIndexed { i, n ->
            if (i != mode) pm.setComponentEnabledSetting(
                android.content.ComponentName(packageName, "app.bingpalette.$n"),
                android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED, android.content.pm.PackageManager.DONT_KILL_APP
            )
        }
    }

    /**
     * Settings rows: a "choice" row shows the selected option and opens a list to pick from
     * (the hidden chip group keeps the value); a "switchrow" toggles its switch when tapped.
     */
    private fun wireRows(v: View) {
        if (v is ChipGroup && v.tag == "pick") { wirePick(v); return }
        if (v.tag == "switchrow" && v is ViewGroup) {
            val sw = findSwitch(v)
            if (sw != null) v.setOnClickListener { sw.toggle() }
        }
        if (v is LinearLayout && v.isClickable && v.parent is com.google.android.material.card.MaterialCardView) pressEffect(v)
        if (v is ViewGroup) for (i in 0 until v.childCount) wireRows(v.getChildAt(i))
    }

    private fun findSwitch(v: ViewGroup): MaterialSwitch? {
        for (i in 0 until v.childCount) {
            val c = v.getChildAt(i)
            if (c is MaterialSwitch) return c
            if (c is ViewGroup) findSwitch(c)?.let { return it }
        }
        return null
    }

    private fun wirePick(group: ChipGroup) {
        val card = group.parent as? ViewGroup ?: return
        val row = card.getChildAt(0) as? ViewGroup ?: return
        val value = row.findViewWithTag<TextView>("value")
        val title = row.findViewWithTag<TextView>("title")?.text ?: ""
        val chips = (0 until group.childCount).mapNotNull { group.getChildAt(it) as? com.google.android.material.chip.Chip }
        fun show() { value?.text = chips.firstOrNull { it.isChecked }?.text ?: "" }
        show()
        pressEffect(row)
        row.setOnClickListener {
            val labels = chips.map { it.text }.toTypedArray()
            val cur = chips.indexOfFirst { it.isChecked }
            MaterialAlertDialogBuilder(this)
                .setTitle(title)
                .setSingleChoiceItems(labels, cur) { dlg, which ->
                    group.check(chips[which].id)
                    show()
                    dlg.dismiss()
                }
                .setNegativeButton(getString(R.string.cancel), null)
                .show()
        }
    }

    private fun updateTimeText() {
        timeValue.text = String.format(Locale.US, "%02d:%02d", prefs.getInt("hour", 5), prefs.getInt("minute", 0))
    }

    private fun bindChips(groupId: Int, key: String, ids: List<Int>, default: Int = 0) {
        val group = findViewById<ChipGroup>(groupId)
        group.check(ids[prefs.getInt(key, default).coerceIn(0, ids.size - 1)])
        group.setOnCheckedStateChangeListener { _, checked ->
            val i = ids.indexOf(checked.firstOrNull())
            if (i >= 0) prefs.edit().putInt(key, i).apply()
        }
    }

    private fun askNotificationPermission() {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 7)
        }
    }
}
