package com.aziz.thorclips

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import java.io.File
import java.util.Collections

/**
 * Small still frames from the end of a clip, for the widget's moving preview (a flipbook:
 * widgets can't play real video). Taken once in the background and kept in the app's cache,
 * only for the newest clip.
 */
object WidgetFrames {
    /** Number of frames and the time between them: 12 × 0.2 s ≈ the last 2.5 s of the clip. */
    const val COUNT = 12
    const val STEP_MS = 200L
    private const val WIDTH = 320

    private val busy = Collections.synchronizedSet(HashSet<Long>())

    private fun root(ctx: Context) = File(ctx.cacheDir, "widget_frames")
    private fun dir(ctx: Context, id: Long) = File(root(ctx), id.toString())

    /** The frames for clip [id] if they're ready, else null. */
    fun load(ctx: Context, id: Long): List<Bitmap>? {
        val d = dir(ctx, id)
        if (!File(d, "done").exists()) return null
        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 } // half the memory
        return (0 until COUNT).mapNotNull { i ->
            File(d, "f$i.jpg").takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.path, opts) }
        }.takeIf { it.size >= 2 }
    }

    /** True once we've tried this clip (even if it gave no usable frames), so we don't retry forever. */
    fun tried(ctx: Context, id: Long): Boolean = File(dir(ctx, id), "done").exists()

    /** Starts taking the frames of [c] in the background (once), then calls [done]. */
    fun prepare(ctx: Context, c: Clip, done: () -> Unit) {
        if (!busy.add(c.id)) return
        val app = ctx.applicationContext
        Thread {
            try {
                extract(app, c)
                done()
            } catch (t: Throwable) {
                EventLog.add("widget preview failed: ${t.message}")
            } finally {
                busy.remove(c.id)
            }
        }.apply { priority = Thread.MIN_PRIORITY }.start()
    }

    private fun extract(ctx: Context, c: Clip) {
        // Only the newest clip needs frames: drop older ones.
        root(ctx).listFiles()?.filter { it.name != c.id.toString() }?.forEach { it.deleteRecursively() }
        val d = dir(ctx, c.id).apply { mkdirs() }
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(ctx, c.uri)
            val durMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: c.durationMs
            val vw = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 16
            val vh = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 9
            val w = WIDTH
            val h = (WIDTH.toLong() * vh / vw.coerceAtLeast(1)).toInt().coerceIn(120, 720)
            // The action is usually right before you pressed save: use the end of the clip.
            val end = (durMs - 300).coerceAtLeast(0)
            val start = (end - STEP_MS * (COUNT - 1)).coerceAtLeast(0)
            for (i in 0 until COUNT) {
                val t = start + i * STEP_MS
                if (t > end) break
                val bmp = mmr.getScaledFrameAtTime(t * 1000, MediaMetadataRetriever.OPTION_CLOSEST, w, h) ?: continue
                File(d, "f$i.jpg").outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 70, it) }
                bmp.recycle()
            }
            File(d, "done").writeText("")
        } finally {
            runCatching { mmr.release() }
        }
    }
}
