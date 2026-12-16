package com.aziz.thorclips

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Size
import android.view.View
import android.widget.RemoteViews

/**
 * Home-screen widget with the newest clip, or the last 3 side by side.
 * Tap a preview to play it, tap the title to open My Clips.
 * It refreshes when a clip is saved and whenever My Clips is opened (after deleting, trimming…).
 */
class ClipsWidget : AppWidgetProvider() {

    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        // Loading previews takes a moment, so do it off the main thread.
        val pending = goAsync()
        Thread {
            try {
                ids.forEach { runCatching { draw(ctx, mgr, it) } }
            } finally {
                pending.finish()
            }
        }.start()
    }

    override fun onAppWidgetOptionsChanged(ctx: Context, mgr: AppWidgetManager, id: Int, options: Bundle) {
        onUpdate(ctx, mgr, intArrayOf(id)) // resized: redraw
    }

    override fun onDeleted(ctx: Context, ids: IntArray) {
        val e = prefs(ctx).edit()
        ids.forEach { e.remove("count_$it") }
        e.apply()
    }

    private class Tile(val box: Int, val thumb: Int, val title: Int, val play: Int)

    companion object {
        private val TILES = arrayOf(
            Tile(R.id.tile1, R.id.thumb1, R.id.title1, R.id.play1),
            Tile(R.id.tile2, R.id.thumb2, R.id.title2, R.id.play2),
            Tile(R.id.tile3, R.id.thumb3, R.id.title3, R.id.play3),
        )

        private fun prefs(ctx: Context) = ctx.getSharedPreferences("widgets", Context.MODE_PRIVATE)

        /** How many clips widget [id] shows: 1 or 3. */
        fun count(ctx: Context, id: Int): Int = prefs(ctx).getInt("count_$id", 1)
        fun setCount(ctx: Context, id: Int, n: Int) = prefs(ctx).edit().putInt("count_$id", n).apply()

        /** Redraws every clip widget on the home screen (cheap no-op if there are none). */
        fun refresh(ctx: Context) {
            val mgr = AppWidgetManager.getInstance(ctx) ?: return
            val ids = runCatching { mgr.getAppWidgetIds(ComponentName(ctx, ClipsWidget::class.java)) }.getOrNull()
            if (ids == null || ids.isEmpty()) return
            ctx.sendBroadcast(
                Intent(ctx, ClipsWidget::class.java)
                    .setAction(AppWidgetManager.ACTION_APPWIDGET_UPDATE)
                    .putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids)
            )
        }

        /** Builds and shows widget [id]. Loads previews, so call it off the main thread. */
        fun draw(ctx: Context, mgr: AppWidgetManager, id: Int) {
            val n = count(ctx, id)
            val p = Settings(ctx).palette(ctx)
            val clips = runCatching { ClipStore.newest(ctx, n) }.getOrDefault(emptyList())
            val rv = RemoteViews(ctx.packageName, R.layout.widget_clips)
            val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

            // Look: follows the Dual Clips theme and accent colour.
            rv.setInt(R.id.widget_root, "setBackgroundResource",
                if (p.dark) R.drawable.widget_bg_dark else R.drawable.widget_bg_light)
            rv.setTextViewText(R.id.widget_header, if (n == 1) "Latest clip" else "Latest clips")
            rv.setTextColor(R.id.widget_header, if (p.dark) p.c2 else p.c1)
            rv.setTextColor(R.id.widget_empty, p.dim)
            val openClips = PendingIntent.getActivity(
                ctx, id * 10 + 9,
                Intent(ctx, ClipsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), flags
            )
            rv.setOnClickPendingIntent(R.id.widget_header, openClips)
            rv.setOnClickPendingIntent(R.id.widget_empty, openClips)

            rv.setViewVisibility(R.id.widget_row, if (clips.isEmpty()) View.GONE else View.VISIBLE)
            rv.setViewVisibility(R.id.widget_empty, if (clips.isEmpty()) View.VISIBLE else View.GONE)

            val px = if (n == 1) 640 else 400
            for ((i, t) in TILES.withIndex()) {
                val c = clips.getOrNull(i)
                if (i >= n || c == null) {
                    rv.setViewVisibility(t.box, View.GONE)
                    continue
                }
                rv.setViewVisibility(t.box, View.VISIBLE)
                val bmp = runCatching { ctx.contentResolver.loadThumbnail(c.uri, Size(px, px), null) }.getOrNull()
                if (bmp != null) rv.setImageViewBitmap(t.thumb, bmp) else rv.setImageViewResource(t.thumb, 0)
                val name = ClipStore.gameName(ctx, c) ?: ClipStore.title(c)
                rv.setTextViewText(t.title, "$name · ${c.durationMs / 1000}s")
                val play = Intent(Intent.ACTION_VIEW).setDataAndType(c.uri, c.mime)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                rv.setOnClickPendingIntent(t.box, PendingIntent.getActivity(ctx, id * 10 + i, play, flags))
            }
            mgr.updateAppWidget(id, rv)
        }
    }
}
