package app.bingpalette

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.view.View
import android.widget.RemoteViews
import java.io.File
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Locale

/** Home-screen widget: today's image, its title, location and date. Tap = open the app, Run button = start a run. */
class BingWidget : AppWidgetProvider() {

    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        render(ctx, mgr, ids)
    }

    companion object {
        /** Redraw every placed widget (called after a new wallpaper was set). */
        fun refresh(ctx: Context) {
            try {
                val mgr = AppWidgetManager.getInstance(ctx)
                val ids = mgr.getAppWidgetIds(ComponentName(ctx, BingWidget::class.java))
                if (ids.isNotEmpty()) render(ctx, mgr, ids)
            } catch (_: Exception) {
            }
        }

        private fun render(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
            val p = ctx.getSharedPreferences(PaletteService.PREFS, Context.MODE_PRIVATE)
            val v = RemoteViews(ctx.packageName, R.layout.widget_bing)
            val bmp = thumb(File(ctx.cacheDir, "bing.jpg"))
            if (bmp != null) v.setImageViewBitmap(R.id.widgetImage, bmp)
            val title = p.getString("w_title", "") ?: ""
            v.setTextViewText(R.id.widgetTitle, title.ifEmpty { ctx.getString(R.string.widget_empty) })
            val sub = p.getString("w_copy", "") ?: ""
            v.setTextViewText(R.id.widgetSub, sub)
            v.setViewVisibility(R.id.widgetSub, if (sub.isEmpty()) View.GONE else View.VISIBLE)
            v.setTextViewText(R.id.widgetDate, niceDate(p.getString("w_date", "") ?: ""))
            val open = PendingIntent.getActivity(
                ctx, 3, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            v.setOnClickPendingIntent(R.id.widgetRoot, open)
            // small Run button: starts a run without opening the app
            val run = PendingIntent.getActivity(
                ctx, 4, Intent(ctx, RunNowActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            v.setOnClickPendingIntent(R.id.widgetRun, run)
            mgr.updateAppWidget(ids, v)
        }

        private fun niceDate(d: String): String = try {
            DateFormat.getDateInstance(DateFormat.MEDIUM).format(SimpleDateFormat("yyyyMMdd", Locale.US).parse(d)!!)
        } catch (e: Exception) {
            ""
        }

        /** Small copy of the image: widgets have a size limit for pictures. */
        private fun thumb(f: File): Bitmap? {
            if (!f.exists()) return null
            val o = BitmapFactory.Options().apply { inSampleSize = 4 }
            val b = BitmapFactory.decodeFile(f.path, o) ?: return null
            val w = 640
            if (b.width <= w) return b
            return Bitmap.createScaledBitmap(b, w, b.height * w / b.width, true)
        }
    }
}
