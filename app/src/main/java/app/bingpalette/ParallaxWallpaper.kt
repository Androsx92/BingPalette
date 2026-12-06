package app.bingpalette

import android.app.WallpaperColors
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.service.wallpaper.WallpaperService
import android.view.SurfaceHolder
import java.io.File

/**
 * Test feature: today's image as a live wallpaper that moves gently when the phone is tilted
 * (and a little when you swipe between home screen pages).
 */
class ParallaxWallpaper : WallpaperService() {

    companion object {
        private val engines = HashSet<ParallaxEngine>()

        /** The app saves the new picture here; every running wallpaper reloads it. */
        fun file(ctx: Context) = File(ctx.filesDir, "parallax.jpg")

        fun reload() {
            Handler(Looper.getMainLooper()).post { engines.toList().forEach { it.load() } }
        }
    }

    override fun onCreateEngine(): Engine = ParallaxEngine()

    inner class ParallaxEngine : Engine(), SensorEventListener {
        private val handler = Handler(Looper.getMainLooper())
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        private var bmp: Bitmap? = null
        private var w = 0
        private var h = 0
        private var visible = false
        private var pageOffset = 0.5f
        private var tiltX = 0f
        private var tiltY = 0f
        private var baseX = Float.NaN
        private var baseY = Float.NaN
        private var sensors: SensorManager? = null
        private val drawRunnable = Runnable { draw() }

        // 0 = low, 1 = medium, 2 = high
        private fun strength(): Float {
            val s = applicationContext.getSharedPreferences(PaletteService.PREFS, Context.MODE_PRIVATE).getInt("parallax_strength", 1)
            return floatArrayOf(0.04f, 0.07f, 0.11f)[s.coerceIn(0, 2)]
        }

        override fun onCreate(holder: SurfaceHolder) {
            super.onCreate(holder)
            engines.add(this)
            sensors = getSystemService(Context.SENSOR_SERVICE) as SensorManager
            load()
        }

        override fun onDestroy() {
            engines.remove(this)
            sensors?.unregisterListener(this)
            handler.removeCallbacks(drawRunnable)
            super.onDestroy()
        }

        fun load() {
            val f = file(applicationContext)
            val src = if (f.exists()) f else File(cacheDir, "bing.jpg")
            if (!src.exists()) { bmp = null; draw(); return }
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(src.path, o)
            var sample = 1
            while (o.outWidth / (sample * 2) >= 2400) sample *= 2
            bmp = BitmapFactory.decodeFile(src.path, BitmapFactory.Options().apply { inSampleSize = sample })
            if (android.os.Build.VERSION.SDK_INT >= 27) notifyColorsChanged()
            draw()
        }

        override fun onComputeColors(): WallpaperColors? {
            val b = bmp ?: return null
            return WallpaperColors.fromBitmap(b)
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            w = width; h = height
            draw()
        }

        override fun onVisibilityChanged(v: Boolean) {
            visible = v
            val sm = sensors
            if (v) {
                baseX = Float.NaN
                sm?.getDefaultSensor(Sensor.TYPE_GRAVITY)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
                draw()
            } else {
                sm?.unregisterListener(this)
            }
        }

        override fun onOffsetsChanged(xOffset: Float, yOffset: Float, xStep: Float, yStep: Float, xPx: Int, yPx: Int) {
            pageOffset = xOffset
            schedule()
        }

        override fun onSensorChanged(e: SensorEvent) {
            val gx = e.values[0] / 9.81f
            val gy = e.values[1] / 9.81f
            if (baseX.isNaN()) { baseX = gx; baseY = gy }
            // the "rest" position follows slowly, so the picture recentres when you hold the phone differently
            baseX += (gx - baseX) * 0.01f
            baseY += (gy - baseY) * 0.01f
            val tx = (gx - baseX).coerceIn(-0.5f, 0.5f) * 2f
            val ty = (gy - baseY).coerceIn(-0.5f, 0.5f) * 2f
            tiltX += (tx - tiltX) * 0.15f
            tiltY += (ty - tiltY) * 0.15f
            schedule()
        }

        override fun onAccuracyChanged(s: Sensor?, a: Int) {}

        private fun schedule() {
            if (!visible) return
            handler.removeCallbacks(drawRunnable)
            handler.postDelayed(drawRunnable, 16)
        }

        private fun draw() {
            val holder = surfaceHolder ?: return
            if (w == 0 || h == 0) return
            var c: Canvas? = null
            try {
                c = holder.lockCanvas() ?: return
                c.drawColor(Color.BLACK)
                val b = bmp ?: return
                val st = strength()
                val zoom = 1f + st * 2f
                val scale = maxOf(w / b.width.toFloat(), h / b.height.toFloat()) * zoom
                val dw = b.width * scale
                val dh = b.height * scale
                val spareX = (dw - w) / 2f
                val spareY = (dh - h) / 2f
                val px = ((pageOffset - 0.5f) * 0.6f + tiltX).coerceIn(-1f, 1f)
                val py = (-tiltY).coerceIn(-1f, 1f)
                val left = -spareX + px * spareX
                val top = -spareY + py * spareY
                c.drawBitmap(b, null, RectF(left, top, left + dw, top + dh), paint)
            } catch (_: Exception) {
            } finally {
                if (c != null) try { holder.unlockCanvasAndPost(c) } catch (_: Exception) {}
            }
        }
    }
}
