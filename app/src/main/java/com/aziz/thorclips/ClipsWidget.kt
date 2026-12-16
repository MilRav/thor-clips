package com.aziz.thorclips

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.util.Size
import android.view.View
import android.widget.RemoteViews

/** What a clip widget shows. */
enum class WidgetMode(val label: String, val header: String) {
    LATEST("Latest clip", "Latest clip"),
    MOVING("Latest clip – moving preview", "Latest clip"),
    LAST3("Last 3 clips – slideshow", "Latest clips"),
    FAVOURITES("Favourites – slideshow", "Favourites"),
}

/**
 * Home-screen widget: the newest clip (still or moving), or a slideshow of the last 3 clips
 * or your favourites. Tap a clip to play it, tap the title to open My Clips.
 * It refreshes when a clip is saved and whenever My Clips is opened (after deleting, trimming…).
 */
class ClipsWidget : AppWidgetProvider() {

    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        // Loading previews takes a moment, so do it off the main thread.
        val pending = goAsync()
        Thread {
            try {
                ids.forEach { id -> runCatching { draw(ctx, mgr, id) }.onFailure { EventLog.add("widget: ${it.message}") } }
            } finally {
                pending.finish()
            }
        }.start()
    }

    override fun onAppWidgetOptionsChanged(ctx: Context, mgr: AppWidgetManager, id: Int, options: Bundle) {
        onUpdate(ctx, mgr, intArrayOf(id)) // resized: redraw with sharper/smaller previews
    }

    override fun onDeleted(ctx: Context, ids: IntArray) {
        val e = prefs(ctx).edit()
        ids.forEach { e.remove("mode_$it"); e.remove("count_$it") }
        e.apply()
    }

    companion object {
        /** Most favourites in one slideshow (each picture uses memory the launcher limits). */
        private const val MAX_FAVOURITES = 8

        private fun prefs(ctx: Context) = ctx.getSharedPreferences("widgets", Context.MODE_PRIVATE)

        fun mode(ctx: Context, id: Int): WidgetMode {
            val p = prefs(ctx)
            p.getString("mode_$id", null)?.let { s -> runCatching { WidgetMode.valueOf(s) }.getOrNull()?.let { return it } }
            return if (p.getInt("count_$id", 1) == 3) WidgetMode.LAST3 else WidgetMode.LATEST // older versions
        }

        fun setMode(ctx: Context, id: Int, m: WidgetMode) = prefs(ctx).edit().putString("mode_$id", m.name).apply()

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
            val mode = mode(ctx, id)
            val p = Settings(ctx).palette(ctx)
            val clips = runCatching {
                when (mode) {
                    WidgetMode.LATEST, WidgetMode.MOVING -> ClipStore.newest(ctx, 1)
                    WidgetMode.LAST3 -> ClipStore.newest(ctx, 3)
                    WidgetMode.FAVOURITES -> ClipStore.favourites(ctx, MAX_FAVOURITES)
                }
            }.getOrDefault(emptyList())
            val rv = RemoteViews(ctx.packageName, R.layout.widget_clips)
            val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

            // Look: follows the Dual Clips theme and accent colour.
            rv.setInt(R.id.widget_root, "setBackgroundResource",
                if (p.dark) R.drawable.widget_bg_dark else R.drawable.widget_bg_light)
            rv.setTextViewText(R.id.widget_header, mode.header)
            rv.setTextColor(R.id.widget_header, if (p.dark) p.c2 else p.c1)
            rv.setTextColor(R.id.widget_empty, p.dim)
            rv.setTextViewText(R.id.widget_empty,
                if (mode == WidgetMode.FAVOURITES) "No favourites yet\nHold Y on a clip in My Clips → Favourite" else "No clips yet")
            val openClips = PendingIntent.getActivity(
                ctx, id * 100 + 99,
                Intent(ctx, ClipsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), flags
            )
            rv.setOnClickPendingIntent(R.id.widget_header, openClips)
            rv.setOnClickPendingIntent(R.id.widget_empty, openClips)
            rv.setViewVisibility(R.id.widget_flipper, if (clips.isEmpty()) View.GONE else View.VISIBLE)
            rv.setViewVisibility(R.id.widget_empty, if (clips.isEmpty()) View.VISIBLE else View.GONE)

            // Sharper previews on a bigger widget, smaller ones when there are many (launcher memory limit).
            val widthDp = mgr.getAppWidgetOptions(id)?.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 0) ?: 0
            val wantPx = (widthDp * ctx.resources.displayMetrics.density).toInt().takeIf { it > 0 } ?: 480
            val px = wantPx.coerceIn(240, if (clips.size > 3) 400 else if (clips.size > 1) 560 else 720)

            for ((i, c) in clips.withIndex()) {
                val tile = RemoteViews(ctx.packageName, R.layout.widget_tile)
                val moving = if (mode == WidgetMode.MOVING && !c.isImage) {
                    WidgetFrames.load(ctx, c.id).also { frames ->
                        // Not made yet: show a still now, make the frames in the background, then redraw.
                        if (frames == null && !WidgetFrames.tried(ctx, c.id)) WidgetFrames.prepare(ctx, c) { refresh(ctx) }
                    }
                } else null
                if (moving != null) {
                    moving.forEach { tile.addView(R.id.tile_frames, frame(ctx, it)) }
                } else {
                    val bmp = runCatching { ctx.contentResolver.loadThumbnail(c.uri, Size(px, px), null) }.getOrNull()
                    if (bmp != null) tile.addView(R.id.tile_frames, frame(ctx, bmp))
                }
                val name = ClipStore.gameName(ctx, c) ?: ClipStore.title(c)
                tile.setTextViewText(R.id.tile_title, if (c.isImage) "▣  $name" else "▶  $name · ${c.durationMs / 1000}s")
                val open = Intent(Intent.ACTION_VIEW).setDataAndType(c.uri, c.mime)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                tile.setOnClickPendingIntent(R.id.tile_root, PendingIntent.getActivity(ctx, id * 100 + i, open, flags))
                rv.addView(R.id.widget_flipper, tile)
            }
            mgr.updateAppWidget(id, rv)
        }

        private fun frame(ctx: Context, bmp: Bitmap) = RemoteViews(ctx.packageName, R.layout.widget_frame).apply {
            setImageViewBitmap(R.id.frame_image, bmp)
        }
    }
}
