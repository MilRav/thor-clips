package com.aziz.thorclips

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Small still frames from the end of a clip, for the widget's short moving preview (a flipbook:
 * widgets can't play real video).
 *
 * Light on the device:
 *  - made once per clip, then kept as small JPEGs in the app's cache (Android may clear it any time);
 *  - made one clip at a time on a single low-priority thread, only when a widget needs them;
 *  - 8 frames, 240–320 px wide, loaded as 16-bit pictures (half the memory);
 *  - at most [KEEP] clips are kept; older ones are deleted.
 */
object WidgetFrames {
    /** 8 frames, 0.25 s apart ≈ the last 2 seconds of the clip, shown at the same speed. */
    const val COUNT = 8
    const val STEP_MS = 250L
    /** Frame width for one big preview, and for slideshows (several clips share the memory). */
    const val WIDTH = 320
    const val SMALL_WIDTH = 240
    private const val KEEP = 12

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "widget-frames").apply { priority = Thread.MIN_PRIORITY } }
    private val queued = java.util.Collections.synchronizedSet(HashSet<String>())
    private val pending = AtomicInteger(0)

    private fun root(ctx: Context) = File(ctx.cacheDir, "widget_frames")
    private fun dir(ctx: Context, id: Long, width: Int) = File(root(ctx), "${id}_$width")

    /** The frames for clip [id] if they're ready, else null. */
    fun load(ctx: Context, id: Long, width: Int): List<Bitmap>? {
        val d = dir(ctx, id, width)
        if (!File(d, "done").exists()) return null
        d.setLastModified(System.currentTimeMillis()) // recently used: keep it
        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
        return (0 until COUNT).mapNotNull { i ->
            File(d, "f$i.jpg").takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.path, opts) }
        }.takeIf { it.size >= 2 }
    }

    /** True once we've tried this clip (even if it gave no usable frames), so we don't retry forever. */
    fun tried(ctx: Context, id: Long, width: Int): Boolean = File(dir(ctx, id, width), "done").exists()

    /** Makes the frames for [clips] one at a time in the background, then calls [done] once. */
    fun prepare(ctx: Context, clips: List<Clip>, width: Int, done: () -> Unit) {
        val app = ctx.applicationContext
        var added = 0
        for (c in clips) {
            val key = "${c.id}_$width"
            if (!queued.add(key)) continue
            added++
            pending.incrementAndGet()
            worker.execute {
                try {
                    extract(app, c, width)
                } catch (t: Throwable) {
                    EventLog.add("widget preview failed: ${t.message}")
                } finally {
                    queued.remove(key)
                    if (pending.decrementAndGet() == 0) runCatching { done() } // all done: redraw once
                }
            }
        }
        if (added > 0) worker.execute { prune(app) }
    }

    private fun extract(ctx: Context, c: Clip, width: Int) {
        val d = dir(ctx, c.id, width).apply { mkdirs() }
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(ctx, c.uri)
            val durMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: c.durationMs
            val vw = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 16
            val vh = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 9
            val h = (width.toLong() * vh / vw.coerceAtLeast(1)).toInt().coerceIn(100, width * 2)
            // The action is usually right before you pressed save: use the end of the clip.
            val end = (durMs - 300).coerceAtLeast(0)
            val start = (end - STEP_MS * (COUNT - 1)).coerceAtLeast(0)
            for (i in 0 until COUNT) {
                val t = start + i * STEP_MS
                if (t > end) break
                val bmp = mmr.getScaledFrameAtTime(t * 1000, MediaMetadataRetriever.OPTION_CLOSEST, width, h) ?: continue
                File(d, "f$i.jpg").outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 65, it) }
                bmp.recycle()
            }
        } finally {
            runCatching { mmr.release() }
            File(d, "done").writeText("") // also when it failed: don't keep retrying the same clip
        }
    }

    /** Keeps only the [KEEP] most recently used clips' frames. */
    private fun prune(ctx: Context) {
        val dirs = root(ctx).listFiles()?.filter { it.isDirectory } ?: return
        dirs.sortedByDescending { it.lastModified() }.drop(KEEP).forEach { it.deleteRecursively() }
    }
}
