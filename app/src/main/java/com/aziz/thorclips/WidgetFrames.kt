package com.aziz.thorclips

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * How smooth the moving preview is: pictures shown per second. [frameMs] must match the
 * flipInterval of its tile layout (widget_tile / _smooth / _extra.xml).
 */
enum class PreviewQuality(val label: String, val fps: Int, val frameMs: Int, val note: String) {
    LIGHT("Light", 4, 250, "4 pictures a second · lightest"),
    SMOOTH("Smooth", 8, 125, "8 a second · ~2× memory, takes longer to make"),
    EXTRA("Extra smooth", 12, 83, "12 a second · ~3× memory, takes much longer to make"),
}

/** How much of the clip the moving preview shows. 0 = the whole clip. */
enum class PreviewLength(val label: String, val ms: Long) {
    S2("2 seconds", 2_000), S5("5 seconds", 5_000), S10("10 seconds", 10_000),
    S20("20 seconds", 20_000), WHOLE("Whole clip", 0),
}

/** Which part of the clip the moving preview shows. */
enum class PreviewPart(val label: String) {
    END("End of the clip"), START("Start of the clip"), MIDDLE("Middle of the clip"), RANDOM("Random part"),
}

/**
 * Exactly which frames to take from a clip: [count] pictures, [stepMs] apart in the clip,
 * starting at [startMs], [width] pixels wide. Also the name of its cache folder.
 */
data class FrameSpec(val count: Int, val stepMs: Long, val startMs: Long, val width: Int) {
    val key get() = "${count}_${stepMs}_${startMs}_$width"
}

/**
 * Small still frames from a clip, for the widget's moving preview (a flipbook: widgets can't
 * play real video).
 *
 * Light on the device:
 *  - made once per clip and setting, then kept as small JPEGs in the app's cache (Android may clear it any time);
 *  - made one clip at a time on a single low-priority thread, only when a widget needs them;
 *  - 240–320 px wide, loaded as 16-bit pictures (half the memory), and never more than fit the
 *    widget's memory budget (ClipsWidget works out [FrameSpec.count]);
 *  - at most [KEEP] sets are kept; older ones are deleted.
 */
object WidgetFrames {
    /** Frame width for one big preview, and for slideshows (several clips share the memory). */
    const val WIDTH = 320
    const val SMALL_WIDTH = 240
    /** Most frames for one clip, however much memory there is (each one takes time to make). */
    const val MAX_COUNT = 96
    private const val KEEP = 12

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "widget-frames").apply { priority = Thread.MIN_PRIORITY } }
    private val queued = java.util.Collections.synchronizedSet(HashSet<String>())
    private val pending = AtomicInteger(0)

    private fun root(ctx: Context) = File(ctx.cacheDir, "widget_frames")
    private fun dir(ctx: Context, id: Long, s: FrameSpec) = File(root(ctx), "${id}_${s.key}")

    /** The frames for clip [id] if they're ready, else null. */
    fun load(ctx: Context, id: Long, s: FrameSpec): List<Bitmap>? {
        val d = dir(ctx, id, s)
        if (!File(d, "done").exists()) return null
        d.setLastModified(System.currentTimeMillis()) // recently used: keep it
        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
        return (0 until s.count).mapNotNull { i ->
            File(d, "f$i.jpg").takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.path, opts) }
        }.takeIf { it.size >= 2 }
    }

    /** True once we've tried this clip (even if it gave no usable frames), so we don't retry forever. */
    fun tried(ctx: Context, id: Long, s: FrameSpec): Boolean = File(dir(ctx, id, s), "done").exists()

    /** Makes the frames for [jobs] one at a time in the background, then calls [done] once. */
    fun prepare(ctx: Context, jobs: List<Pair<Clip, FrameSpec>>, done: () -> Unit) {
        val app = ctx.applicationContext
        var added = 0
        for ((c, s) in jobs) {
            val key = "${c.id}_${s.key}"
            if (!queued.add(key)) continue
            added++
            pending.incrementAndGet()
            worker.execute {
                try {
                    extract(app, c, s)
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

    private fun extract(ctx: Context, c: Clip, s: FrameSpec) {
        val d = dir(ctx, c.id, s).apply { mkdirs() }
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(ctx, c.uri)
            val vw = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 16
            val vh = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 9
            val h = (s.width.toLong() * vh / vw.coerceAtLeast(1)).toInt().coerceIn(100, s.width * 2)
            for (i in 0 until s.count) {
                val t = s.startMs + i * s.stepMs
                val bmp = mmr.getScaledFrameAtTime(t * 1000, MediaMetadataRetriever.OPTION_CLOSEST, s.width, h) ?: continue
                File(d, "f$i.jpg").outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 65, it) }
                bmp.recycle()
            }
        } finally {
            runCatching { mmr.release() }
            File(d, "done").writeText("") // also when it failed: don't keep retrying the same clip
        }
    }

    /** Keeps only the [KEEP] most recently used frame sets. */
    private fun prune(ctx: Context) {
        val dirs = root(ctx).listFiles()?.filter { it.isDirectory } ?: return
        dirs.sortedByDescending { it.lastModified() }.drop(KEEP).forEach { it.deleteRecursively() }
    }
}
