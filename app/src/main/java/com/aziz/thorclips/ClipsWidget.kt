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
    LAST3("Last 3 clips (slideshow)", "Latest clips"),
    FAVOURITES("Favourites (slideshow)", "Favourites"),
}

/** What pressing A on (or tapping) the widget does. */
enum class WidgetTap(val label: String) {
    OPEN_CLIPS("Open My Clips"),
    PLAY("Play that clip"),
}

/**
 * Home-screen widget: the newest clip, or a slideshow of the last 3 clips or your favourites,
 * each as a still or a short moving preview. Tap a clip to play it, tap the title to open My Clips.
 *
 * Kept light: nothing runs in the background on a timer. It only redraws when a clip is saved or
 * My Clips is opened, moving-preview frames are made once per clip and kept small, and the
 * launcher only animates it while it's on screen.
 *
 * Resizable from 2×1 up to (almost) a full screen; it tells the launcher its smallest and largest
 * size, which launchers like Cocoon use to offer sizes (Edit Grid → select it → Y).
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
        ids.forEach { e.remove("mode_$it"); e.remove("count_$it"); e.remove("moving_$it"); e.remove("quality_$it"); e.remove("tap_$it") }
        e.apply()
    }

    companion object {
        private val PROVIDERS = listOf(ClipsWidget::class.java)

        /** Most favourites in one slideshow (each picture uses memory the launcher limits). */
        private const val MAX_FAVOURITES = 8
        private const val MAX_FAVOURITES_MOVING = 4

        /**
         * Stay under the launcher's picture-memory limit for one widget (Android allows about
         * 1.5 × a full screen of pictures). Smoother previews get more room.
         */
        private fun memoryBudget(ctx: Context, q: PreviewQuality): Long {
            val want = when (q) {
                PreviewQuality.LIGHT -> 5L * 1024 * 1024
                PreviewQuality.SMOOTH -> 8L * 1024 * 1024
                PreviewQuality.EXTRA -> 10L * 1024 * 1024
            }
            // Android's limit: 1.5 × the main screen's pixels × 4 bytes. Keep 25% spare.
            val limit = runCatching {
                val dm = android.util.DisplayMetrics()
                @Suppress("DEPRECATION")
                ctx.getSystemService(android.hardware.display.DisplayManager::class.java)
                    .getDisplay(android.view.Display.DEFAULT_DISPLAY).getRealMetrics(dm)
                (1.5 * dm.widthPixels * dm.heightPixels * 4 * 0.75).toLong()
            }.getOrDefault(want)
            return minOf(want, limit)
        }

        private fun tileLayout(q: PreviewQuality) = when (q) {
            PreviewQuality.LIGHT -> R.layout.widget_tile
            PreviewQuality.SMOOTH -> R.layout.widget_tile_smooth
            PreviewQuality.EXTRA -> R.layout.widget_tile_extra
        }

        private fun prefs(ctx: Context) = ctx.getSharedPreferences("widgets", Context.MODE_PRIVATE)

        fun mode(ctx: Context, id: Int): WidgetMode {
            val p = prefs(ctx)
            val s = p.getString("mode_$id", null)
            if (s == "MOVING") return WidgetMode.LATEST // older version: "Latest clip – moving"
            if (s != null) runCatching { WidgetMode.valueOf(s) }.getOrNull()?.let { return it }
            return if (p.getInt("count_$id", 1) == 3) WidgetMode.LAST3 else WidgetMode.LATEST // first version
        }

        fun setMode(ctx: Context, id: Int, m: WidgetMode) = prefs(ctx).edit().putString("mode_$id", m.name).apply()

        /** Short moving preview on or off for widget [id]. */
        fun moving(ctx: Context, id: Int): Boolean {
            val p = prefs(ctx)
            return if (p.contains("moving_$id")) p.getBoolean("moving_$id", false) else p.getString("mode_$id", null) == "MOVING"
        }

        fun setMoving(ctx: Context, id: Int, on: Boolean) = prefs(ctx).edit().putBoolean("moving_$id", on).apply()

        fun quality(ctx: Context, id: Int): PreviewQuality =
            runCatching { PreviewQuality.valueOf(prefs(ctx).getString("quality_$id", "LIGHT")!!) }.getOrDefault(PreviewQuality.LIGHT)

        fun setQuality(ctx: Context, id: Int, q: PreviewQuality) = prefs(ctx).edit().putString("quality_$id", q.name).apply()

        fun tap(ctx: Context, id: Int): WidgetTap =
            runCatching { WidgetTap.valueOf(prefs(ctx).getString("tap_$id", "OPEN_CLIPS")!!) }.getOrDefault(WidgetTap.OPEN_CLIPS)

        fun setTap(ctx: Context, id: Int, t: WidgetTap) = prefs(ctx).edit().putString("tap_$id", t.name).apply()

        private fun allIds(ctx: Context, mgr: AppWidgetManager): List<Pair<Class<*>, IntArray>> =
            PROVIDERS.mapNotNull { cls ->
                runCatching { mgr.getAppWidgetIds(ComponentName(ctx, cls)) }.getOrNull()
                    ?.takeIf { it.isNotEmpty() }?.let { cls to it }
            }

        /** Redraws every clip widget on the home screen (cheap no-op if there are none). */
        fun refresh(ctx: Context) {
            val mgr = AppWidgetManager.getInstance(ctx) ?: return
            for ((cls, ids) in allIds(ctx, mgr)) {
                ctx.sendBroadcast(
                    Intent(ctx, cls)
                        .setAction(AppWidgetManager.ACTION_APPWIDGET_UPDATE)
                        .putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids)
                )
            }
        }

        /**
         * Redraws the widgets only if what they could show changed (newest clips, their names,
         * favourites). Called whenever My Clips opens, so it must stay cheap: runs in the background.
         */
        fun refreshIfChanged(ctx: Context) {
            val app = ctx.applicationContext
            Thread {
                runCatching {
                    val mgr = AppWidgetManager.getInstance(app) ?: return@Thread
                    if (allIds(app, mgr).isEmpty()) return@Thread
                    val favs = ClipsPrefs(app).favourites.sorted().joinToString(",")
                    val newest = ClipStore.newest(app, 3).joinToString(",") { "${it.id}:${it.name}:${it.title}" }
                    val sig = "$newest|$favs"
                    val p = prefs(app)
                    if (p.getString("last_sig", null) != sig) {
                        p.edit().putString("last_sig", sig).apply()
                        refresh(app)
                    }
                }
            }.apply { priority = Thread.MIN_PRIORITY }.start()
        }

        /** Builds and shows widget [id]. Loads previews, so call it off the main thread. */
        fun draw(ctx: Context, mgr: AppWidgetManager, id: Int, forceStill: Boolean = false) {
            val mode = mode(ctx, id)
            val wantMoving = moving(ctx, id) && !forceStill
            val quality = quality(ctx, id)
            val tapPlays = tap(ctx, id) == WidgetTap.PLAY
            val p = Settings(ctx).palette(ctx)
            val clips = runCatching {
                when (mode) {
                    WidgetMode.LATEST -> ClipStore.newest(ctx, 1)
                    WidgetMode.LAST3 -> ClipStore.newest(ctx, 3)
                    WidgetMode.FAVOURITES -> ClipStore.favourites(ctx, if (wantMoving) MAX_FAVOURITES_MOVING else MAX_FAVOURITES)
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
            // A / tap on the widget opens My Clips (unless set to play the clip, below).
            rv.setOnClickPendingIntent(R.id.widget_root, openClips)
            rv.setOnClickPendingIntent(R.id.widget_header, openClips)
            rv.setOnClickPendingIntent(R.id.widget_empty, openClips)
            rv.setOnClickPendingIntent(R.id.widget_flipper, openClips)

            // Very small widget: drop the title bar and the text on the picture so the picture fits.
            val opts = mgr.getAppWidgetOptions(id)
            val heightDp = opts?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0) ?: 0
            val tiny = heightDp in 1..99
            rv.setViewVisibility(R.id.widget_header, if (tiny) View.GONE else View.VISIBLE)
            rv.setViewPadding(R.id.widget_root, pad(ctx, tiny), pad(ctx, tiny), pad(ctx, tiny), pad(ctx, tiny))
            rv.setViewVisibility(R.id.widget_flipper, if (clips.isEmpty()) View.GONE else View.VISIBLE)
            rv.setViewVisibility(R.id.widget_empty, if (clips.isEmpty()) View.VISIBLE else View.GONE)

            // Sharper stills on a bigger widget, smaller ones when there are many.
            val widthDp = opts?.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 0) ?: 0
            val wantPx = (widthDp * ctx.resources.displayMetrics.density).toInt().takeIf { it > 0 } ?: 480
            val px = wantPx.coerceIn(240, if (clips.size > 3) 400 else if (clips.size > 1) 560 else 720)
            val frameWidth = if (clips.size > 1) WidgetFrames.SMALL_WIDTH else WidgetFrames.WIDTH

            var bytes = 0L
            val missing = ArrayList<Clip>()
            for ((i, c) in clips.withIndex()) {
                val tile = RemoteViews(ctx.packageName, tileLayout(quality))
                var frames: List<Bitmap>? = null
                if (wantMoving && !c.isImage) {
                    frames = WidgetFrames.load(ctx, c.id, frameWidth, quality)
                    if (frames == null && !WidgetFrames.tried(ctx, c.id, frameWidth, quality)) missing += c
                    // Over budget: show this one as a still instead.
                    if (frames != null && bytes + frames.sumOf { it.byteCount.toLong() } > memoryBudget(ctx, quality)) frames = null
                }
                if (frames != null) {
                    frames.forEach { tile.addView(R.id.tile_frames, frame(ctx, it)) }
                    bytes += frames.sumOf { it.byteCount.toLong() }
                } else {
                    val bmp = runCatching { ctx.contentResolver.loadThumbnail(c.uri, Size(px, px), null) }.getOrNull()
                    if (bmp != null) {
                        tile.addView(R.id.tile_frames, frame(ctx, bmp))
                        bytes += bmp.byteCount
                    }
                }
                val name = ClipStore.gameName(ctx, c) ?: ClipStore.title(c)
                tile.setTextViewText(R.id.tile_title, if (c.isImage) "▣  $name" else "▶  $name · ${c.durationMs / 1000}s")
                tile.setViewVisibility(R.id.tile_title, if (tiny) View.GONE else View.VISIBLE)
                if (tapPlays) {
                    val open = Intent(Intent.ACTION_VIEW).setDataAndType(c.uri, c.mime)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    tile.setOnClickPendingIntent(R.id.tile_root, PendingIntent.getActivity(ctx, id * 100 + i, open, flags))
                } else {
                    tile.setOnClickPendingIntent(R.id.tile_root, openClips)
                }
                rv.addView(R.id.widget_flipper, tile)
            }
            try {
                mgr.updateAppWidget(id, rv)
            } catch (e: IllegalArgumentException) {
                // Android said the pictures are too big for a widget: show stills instead of "Can't load widget".
                if (forceStill) throw e
                EventLog.add("widget too big for Android, showing stills: ${e.message}")
                draw(ctx, mgr, id, forceStill = true)
                return
            }
            // Moving frames not made yet: stills for now; make them one by one in the background, then redraw once.
            if (missing.isNotEmpty()) WidgetFrames.prepare(ctx, missing, frameWidth, quality) { refresh(ctx) }
        }

        private fun pad(ctx: Context, tiny: Boolean) = ((if (tiny) 4 else 10) * ctx.resources.displayMetrics.density).toInt()

        private fun frame(ctx: Context, bmp: Bitmap) = RemoteViews(ctx.packageName, R.layout.widget_frame).apply {
            setImageViewBitmap(R.id.frame_image, bmp)
        }
    }
}
