package com.aziz.thorclips

import android.app.Activity
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.text.format.DateUtils
import android.text.format.Formatter
import java.nio.ByteBuffer

data class Clip(
    val id: Long,
    val uri: Uri,
    val name: String,
    val durationMs: Long,
    val dateSec: Long,
    val sizeBytes: Long,
    val isImage: Boolean = false,
    /** Package name of the game/app this was recorded in, if known. */
    val game: String? = null,
    /** For emulators: the game's name taken from the ROM file ("Mario Kart DS"), if found. */
    val title: String? = null,
    /** Picture size in pixels (0 if Android doesn't know), used for "Match each clip" previews. */
    val width: Int = 0,
    val height: Int = 0,
) {
    val mime get() = if (isImage) "image/png" else "video/mp4"
}

/** Reading, renaming, deleting and trimming clips in Movies/DualClips (and the old ThorClips folder). */
object ClipStore {

    // ---------------------------------------------------------------- access to older clips

    /** Permissions needed to see clips Dual Clips didn't create itself (e.g. after a reinstall). */
    fun readPermissions(): Array<String> =
        if (android.os.Build.VERSION.SDK_INT >= 33)
            arrayOf(android.Manifest.permission.READ_MEDIA_VIDEO, android.Manifest.permission.READ_MEDIA_IMAGES)
        else arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE)

    fun canReadAll(ctx: Context): Boolean = readPermissions().all {
        ctx.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }

    /** True if this install of Dual Clips created the file (then it can rename/change it without asking). */
    fun isOurs(ctx: Context, c: Clip): Boolean = runCatching {
        ctx.contentResolver.query(c.uri, arrayOf(MediaStore.MediaColumns.OWNER_PACKAGE_NAME), null, null, null)?.use { cur ->
            cur.moveToFirst() && cur.getString(0) == ctx.packageName
        } ?: false
    }.getOrDefault(false)

    /** Asks Android for permission to change a clip we didn't create; the answer comes in onActivityResult. */
    fun askWrite(a: Activity, c: Clip, requestCode: Int) {
        val pi = MediaStore.createWriteRequest(a.contentResolver, listOf(c.uri))
        a.startIntentSenderForResult(pi.intentSender, requestCode, null, 0, 0, 0)
    }

    /**
     * The game a file name starts with ("Mario Kart DS_DualClip_20261216_173600.mp4" → "Mario Kart DS").
     * Used when the app has no saved game for a clip, e.g. after a reinstall wiped its data.
     */
    fun gameFromFileName(name: String): String? =
        Regex("""^(.+?)_Dual(?:Clip|Shot)_\d{8}_\d{6}""").find(name)?.groupValues?.get(1)?.trim()?.ifEmpty { null }

    /** Adds the saved game/title tags (or the game from the file name) to a clip. */
    fun withTags(c: Clip, prefs: ClipsPrefs): Clip =
        c.copy(game = prefs.gameFor(c.id), title = prefs.titleFor(c.id) ?: gameFromFileName(c.name))

    fun list(ctx: Context, prefs: ClipsPrefs): List<Clip> = applyGameFilter(ctx, listAll(ctx, prefs), prefs)

    /** Everything matching the Clips/Screenshots filter, sorted, with games attached (no game filter). */
    fun listAll(ctx: Context, prefs: ClipsPrefs): List<Clip> {
        val out = ArrayList<Clip>()
        val f = prefs.filter
        if (f != LibraryFilter.SHOTS) out += query(ctx, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "Movies", false)
        if (f != LibraryFilter.CLIPS) out += query(ctx, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "Pictures", true)
        val withGames = out.map { withTags(it, prefs) }
        val favs = prefs.favourites
        val sorted = when (prefs.sort) {
            SortOrder.NEWEST -> withGames.sortedByDescending { it.dateSec }
            SortOrder.OLDEST -> withGames.sortedBy { it.dateSec }
            SortOrder.LONGEST -> withGames.sortedByDescending { it.durationMs }
            // A–Z by game name, unknown games last, newest first inside each game.
            SortOrder.GAME -> withGames.sortedWith(
                compareBy<Clip>({ gameName(ctx, it) == null }, { gameName(ctx, it)?.lowercase() ?: "" })
                    .thenByDescending { it.dateSec }
            )
        }
        // Favourites always float to the top.
        return sorted.sortedByDescending { it.id.toString() in favs }
    }

    /** The [n] newest clips (videos only), with their game names attached. Used by the home-screen widget. */
    fun newest(ctx: Context, n: Int): List<Clip> {
        val prefs = ClipsPrefs(ctx)
        return query(ctx, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "Movies", false)
            .sortedByDescending { it.dateSec }
            .take(n)
            .map { withTags(it, prefs) }
    }

    /** Your favourite clips and screenshots, newest first (at most [max]). Used by the widget's Favourites slideshow. */
    fun favourites(ctx: Context, max: Int): List<Clip> {
        val prefs = ClipsPrefs(ctx)
        val favs = prefs.favourites
        if (favs.isEmpty()) return emptyList()
        val all = query(ctx, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "Movies", false) +
            query(ctx, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "Pictures", true)
        return all.filter { it.id.toString() in favs }
            .sortedByDescending { it.dateSec }
            .take(max)
            .map { withTags(it, prefs) }
    }

    /** [n] random clips (videos only), the same ones for the same [seed]. Used by the widget's Random slideshow. */
    fun randomClips(ctx: Context, n: Int, seed: Long): List<Clip> {
        val prefs = ClipsPrefs(ctx)
        return query(ctx, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "Movies", false)
            .sortedBy { it.id }
            .shuffled(java.util.Random(seed))
            .take(n)
            .map { withTags(it, prefs) }
    }

    fun applyGameFilter(ctx: Context, list: List<Clip>, prefs: ClipsPrefs): List<Clip> = when (val g = prefs.gameFilter) {
        null -> list
        UNKNOWN_GAME -> list.filter { gameName(ctx, it) == null }
        else -> list.filter { gameName(ctx, it) == g }
    }

    /** What to call the game of a clip: the ROM's name for emulators, else the app's name. */
    fun gameName(ctx: Context, c: Clip): String? = c.title ?: c.game?.let { gameLabel(ctx, it) }

    // ---------------------------------------------------------------- game names

    private val labelCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** The app's name as shown in the launcher ("Mario Kart 8"), or the package name if it was uninstalled. */
    fun gameLabel(ctx: Context, pkg: String): String = labelCache.getOrPut(pkg) {
        runCatching {
            val pm = ctx.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString().trim()
        }.getOrNull()?.takeIf { it.isNotEmpty() } ?: pkg
    }

    /**
     * File name for a new clip/screenshot: "Game Name_DualClip_20261216_173600.mp4",
     * or "DualClip_20261216_173600.mp4" when the game is unknown or the option is off.
     * [title] is the ROM's game name for emulators; otherwise the app's name is used.
     */
    fun newFileName(ctx: Context, prefix: String, ext: String, gamePkg: String?, title: String? = null): String {
        val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date())
        val label = title ?: gamePkg?.let { gameLabel(ctx, it) }
        val game = if (label != null && Settings(ctx).gameInName) safeName(label).take(40).trim() else ""
        return if (game.isEmpty()) "${prefix}_$stamp.$ext" else "${game}_${prefix}_$stamp.$ext"
    }

    /**
     * Turns the file an emulator was opened with into a game name:
     * "content://…/primary%3ARoms%2Fnds%2FMario%20Kart%20DS%20(USA)%20%5B!%5D.nds" → "Mario Kart DS".
     * Returns null when it doesn't look like a game file (no file extension, just a number, …).
     */
    fun romTitle(data: String?): String? {
        if (data.isNullOrBlank()) return null
        var name = Uri.decode(data.substringBefore('?').substringBefore('#'))
        name = name.trimEnd('/').substringAfterLast('/').substringAfterLast(':')
        val dot = name.lastIndexOf('.')
        if (dot <= 0) return null
        val ext = name.substring(dot + 1)
        if (ext.length !in 2..5 || !ext.all { it.isLetterOrDigit() }) return null
        name = name.substring(0, dot)
        name = name.replace(Regex("""\([^)]*\)|\[[^\]]*\]"""), " ") // (USA) (Rev 1) [!] …
            .replace('_', ' ')
            .replace(Regex("""\s+"""), " ")
            .trim(' ', '-', '.')
        if (name.isEmpty() || name.all { it.isDigit() }) return null
        return name
    }

    /** Removes characters that aren't allowed in file names. */
    private fun safeName(s: String) = s.replace(Regex("""[\\/:*?"<>|\u0000-\u001f]"""), "").replace(Regex("""\s+"""), " ").trim()

    private fun query(ctx: Context, table: Uri, root: String, images: Boolean): List<Clip> {
        val out = ArrayList<Clip>()
        val projection = arrayListOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.WIDTH,
            MediaStore.MediaColumns.HEIGHT,
        )
        if (!images) projection += MediaStore.Video.Media.DURATION
        val folders = Settings(ctx).knownFolders.map { "%$root/$it/%" } + "%$EXPORT_FOLDER/%"
        val where = folders.joinToString(" OR ") { "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?" }
        ctx.contentResolver.query(
            table,
            projection.toTypedArray(),
            where,
            folders.toTypedArray(),
            null
        )?.use { c ->
            val iId = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val iName = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val iDate = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
            val iSize = c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val iW = c.getColumnIndex(MediaStore.MediaColumns.WIDTH)
            val iH = c.getColumnIndex(MediaStore.MediaColumns.HEIGHT)
            val iDur = if (images) -1 else c.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
            while (c.moveToNext()) {
                val id = c.getLong(iId)
                out += Clip(
                    id,
                    ContentUris.withAppendedId(table, id),
                    c.getString(iName) ?: (if (images) "shot.png" else "clip.mp4"),
                    if (iDur >= 0) c.getLong(iDur) else 0L,
                    c.getLong(iDate),
                    c.getLong(iSize),
                    images,
                    width = if (iW >= 0) c.getInt(iW) else 0,
                    height = if (iH >= 0) c.getInt(iH) else 0,
                )
            }
        }
        return out
    }

    /** Volume new files go to: the SD card if chosen and present, else Thor storage. */
    fun saveVolume(ctx: Context): String {
        val st = Settings(ctx)
        if (st.saveToSd) sdCardVolume(ctx)?.let { return it.first }
        return MediaStore.VOLUME_EXTERNAL_PRIMARY
    }

    fun saveTable(ctx: Context, image: Boolean): Uri {
        val v = saveVolume(ctx)
        return if (image) MediaStore.Images.Media.getContentUri(v) else MediaStore.Video.Media.getContentUri(v)
    }

    fun relativePath(ctx: Context, image: Boolean): String =
        (if (image) Environment.DIRECTORY_PICTURES else Environment.DIRECTORY_MOVIES) + "/" + Settings(ctx).folderName

    /** Human-readable "where do my clips go" text for settings. */
    fun saveLocationLabel(ctx: Context): String {
        val st = Settings(ctx)
        val sd = sdCardVolume(ctx)
        val where = if (st.saveToSd && sd != null) sd.second else if (st.saveToSd) "Thor (no SD card found)" else "Thor storage"
        return "$where › Movies/${st.folderName}"
    }

    fun title(c: Clip) = c.name.substringBeforeLast('.')

    fun meta(ctx: Context, c: Clip): String {
        val ago = DateUtils.getRelativeTimeSpanString(c.dateSec * 1000)
        val kind = if (c.isImage) "Screenshot" else "${c.durationMs / 1000}s"
        val game = gameName(ctx, c)?.let { "$it · " } ?: ""
        return "$game$kind · $ago · ${Formatter.formatShortFileSize(ctx, c.sizeBytes)}"
    }

    fun rename(ctx: Context, c: Clip, newName: String): Boolean {
        val clean = newName.trim().replace(Regex("""[\\/:*?"<>|]"""), "_").ifEmpty { return false }
        val ext = if (c.isImage) "png" else "mp4"
        val v = ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, "$clean.$ext") }
        return ctx.contentResolver.update(c.uri, v, null, null) > 0
    }

    /** Deletes directly if we own the file; otherwise asks Android to confirm. */
    fun delete(a: Activity, c: Clip, requestCode: Int): Boolean {
        return try {
            a.contentResolver.delete(c.uri, null, null) > 0
        } catch (e: SecurityException) {
            val pi = MediaStore.createDeleteRequest(a.contentResolver, listOf(c.uri))
            a.startIntentSenderForResult(pi.intentSender, requestCode, null, 0, 0, 0)
            false
        }
    }

    fun share(a: Activity, c: Clip) {
        val i = Intent(Intent.ACTION_SEND).setType(c.mime)
            .putExtra(Intent.EXTRA_STREAM, c.uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        a.startActivity(Intent.createChooser(i, if (c.isImage) "Share screenshot" else "Share clip"))
    }

    fun shareMany(a: Activity, list: List<Clip>) {
        if (list.isEmpty()) return
        if (list.size == 1) { share(a, list[0]); return }
        val type = when {
            list.all { it.isImage } -> "image/*"
            list.none { it.isImage } -> "video/*"
            else -> "*/*"
        }
        val i = Intent(Intent.ACTION_SEND_MULTIPLE).setType(type)
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(list.map { it.uri }))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        a.startActivity(Intent.createChooser(i, "Share ${list.size} items"))
    }

    /** Deletes what it can directly; anything else goes to Android's confirm prompt. Returns how many were deleted now. */
    fun deleteMany(a: Activity, list: List<Clip>, requestCode: Int): Int {
        var done = 0
        val needAsk = ArrayList<Uri>()
        for (c in list) {
            try {
                if (a.contentResolver.delete(c.uri, null, null) > 0) done++
            } catch (e: SecurityException) {
                needAsk += c.uri
            }
        }
        if (needAsk.isNotEmpty()) {
            val pi = MediaStore.createDeleteRequest(a.contentResolver, needAsk)
            a.startIntentSenderForResult(pi.intentSender, requestCode, null, 0, 0, 0)
        }
        return done
    }

    // ---------------------------------------------------------------- SD card export

    const val EXPORT_FOLDER = "DCIM/DualClips"

    /** The MediaStore name of a mounted SD card, or null if there isn't one. */
    fun sdCardVolume(ctx: Context): Pair<String, String>? {
        val sm = ctx.getSystemService(android.os.storage.StorageManager::class.java) ?: return null
        val v = sm.storageVolumes.firstOrNull {
            it.isRemovable && it.state == Environment.MEDIA_MOUNTED
        } ?: return null
        val name = v.mediaStoreVolumeName ?: return null
        return name to v.getDescription(ctx)
    }

    /**
     * Copies (or moves) clips and screenshots to SD card → DCIM/DualClips.
     * Returns (exported, failed).
     */
    fun exportToSd(ctx: Context, volume: String, list: List<Clip>, move: Boolean, progress: (Int) -> Unit): Pair<Int, Int> {
        var ok = 0
        var bad = 0
        val r = ctx.contentResolver
        for ((i, c) in list.withIndex()) {
            progress(i)
            val table = if (c.isImage) MediaStore.Images.Media.getContentUri(volume) else MediaStore.Video.Media.getContentUri(volume)
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, c.name)
                put(MediaStore.MediaColumns.MIME_TYPE, c.mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, EXPORT_FOLDER)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            var dest: Uri? = null
            try {
                dest = r.insert(table, values) ?: throw IllegalStateException("couldn't create file on SD card")
                r.openInputStream(c.uri)!!.use { input ->
                    r.openOutputStream(dest)!!.use { out -> input.copyTo(out, 1 shl 20) }
                }
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                r.update(dest, values, null, null)
                ClipsPrefs(ctx).copyTags(c.id, ContentUris.parseId(dest))
                if (move) runCatching { r.delete(c.uri, null, null) }
                ok++
            } catch (t: Throwable) {
                dest?.let { runCatching { r.delete(it, null, null) } }
                bad++
            }
        }
        progress(list.size)
        return ok to bad
    }

    /** Rewrites a clip keeping only its no-mic audio track (no quality loss). */
    fun removeMic(ctx: Context, c: Clip): Boolean {
        val src = java.io.File(ctx.cacheDir, "nomic_src.mp4")
        val dst = java.io.File(ctx.cacheDir, "nomic_out.mp4")
        try {
            ctx.contentResolver.openInputStream(c.uri)!!.use { i -> src.outputStream().use { i.copyTo(it) } }
            val ok = java.io.FileOutputStream(dst).use { AudioMixer.writeWithoutMic(src, it.fd) }
            if (!ok) return false
            ctx.contentResolver.openOutputStream(c.uri, "wt")!!.use { o -> dst.inputStream().use { it.copyTo(o) } }
            return true
        } finally {
            src.delete(); dst.delete()
        }
    }

    fun play(a: Activity, c: Clip) {
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(c.uri, c.mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { a.startActivity(i) }
    }

    // ---------------------------------------------------------------- editors

    data class Editor(val pkg: String, val cls: String, val action: String, val label: String)

    /** Apps that can edit a video (ACTION_EDIT), plus apps that accept one (ACTION_SEND) as a fallback. */
    fun editors(ctx: Context, mime: String = "video/mp4"): List<Editor> {
        val pm = ctx.packageManager
        val seen = HashSet<String>()
        val out = ArrayList<Editor>()
        for (action in listOf(Intent.ACTION_EDIT, Intent.ACTION_SEND)) {
            val i = Intent(action).setType(mime)
            @Suppress("DEPRECATION")
            for (ri in pm.queryIntentActivities(i, PackageManager.MATCH_DEFAULT_ONLY)) {
                val pkg = ri.activityInfo.packageName
                if (pkg == ctx.packageName || !seen.add(pkg)) continue
                val label = ri.loadLabel(pm).toString()
                // Share-only targets are mostly chat apps; keep the ones that look like editors.
                if (action == Intent.ACTION_SEND && !looksLikeEditor(pkg, label)) continue
                out += Editor(pkg, ri.activityInfo.name, action, label)
            }
        }
        return out.sortedBy { it.label.lowercase() }
    }

    private fun looksLikeEditor(pkg: String, label: String): Boolean {
        val s = (pkg + " " + label).lowercase()
        return listOf("edit", "capcut", "lemon", "vn", "inshot", "kinemaster", "powerdirector", "cut", "video", "movie", "studio",
            "photo", "snapseed", "lightroom", "picsart", "canva", "gallery", "markup")
            .any { s.contains(it) }
    }

    fun openInEditor(a: Activity, c: Clip, e: Editor) {
        val i = Intent(e.action).setClassName(e.pkg, e.cls)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        if (e.action == Intent.ACTION_EDIT) i.setDataAndType(c.uri, c.mime)
        else i.setType(c.mime).putExtra(Intent.EXTRA_STREAM, c.uri)
        a.startActivity(i)
    }

    fun encodeEditor(e: Editor) = "${e.pkg}|${e.cls}|${e.action}|${e.label}"
    fun decodeEditor(s: String?): Editor? {
        val p = s?.split('|') ?: return null
        return if (p.size == 4) Editor(p[0], p[1], p[2], p[3]) else null
    }

    // ---------------------------------------------------------------- info

    fun info(ctx: Context, c: Clip, prefs: ClipsPrefs): String {
        var res = "?"
        if (c.isImage) {
            runCatching {
                val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                ctx.contentResolver.openInputStream(c.uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, o) }
                res = "${o.outWidth} × ${o.outHeight}"
            }
        }
        if (!c.isImage) {
            val mmr = MediaMetadataRetriever()
            try {
            mmr.setDataSource(ctx, c.uri)
            val w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            val h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            res = "$w × $h"
        } catch (_: Throwable) {
        } finally {
            runCatching { mmr.release() }
        }
        }
        val app = prefs.gameFor(c.id)?.let { gameLabel(ctx, it) }
        val title = prefs.titleFor(c.id) ?: gameFromFileName(c.name)
        val game = when {
            title != null && app != null -> "$title ($app)"
            else -> title ?: app ?: "Unknown"
        }
        val date = DateUtils.formatDateTime(
            ctx, c.dateSec * 1000,
            DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_YEAR
        )
        val length = if (c.isImage) "Screenshot" else "${c.durationMs / 1000}s"
        return "Name: ${title(c)}\nGame: $game\nLength: $length\n" +
            "Size: ${Formatter.formatFileSize(ctx, c.sizeBytes)}\nResolution: $res\nSaved: $date"
    }

    // ---------------------------------------------------------------- trim

    /**
     * Copies [startMs]..[endMs] into a new clip without re-encoding (fast, no quality loss).
     * The start snaps back to the nearest keyframe (at most ~1 s earlier).
     */
    fun trim(ctx: Context, c: Clip, startMs: Long, endMs: Long): Uri {
        val ex = MediaExtractor()
        ex.setDataSource(ctx, c.uri, null)
        val name = title(c) + "_trim.mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, relativePath(ctx, false))
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val resolver = ctx.contentResolver
        val out = resolver.insert(saveTable(ctx, false), values)
            ?: throw IllegalStateException("couldn't create file")
        try {
            resolver.openFileDescriptor(out, "rw")!!.use { pfd ->
                val muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                try {
                    val map = HashMap<Int, Int>()
                    var maxIn = 1 shl 20
                    var videoTrack = -1
                    for (t in 0 until ex.trackCount) {
                        val f = ex.getTrackFormat(t)
                        val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                        if (!mime.startsWith("video/") && !mime.startsWith("audio/")) continue
                        if (mime.startsWith("video/")) videoTrack = t
                        if (f.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                            maxIn = maxOf(maxIn, f.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
                        }
                        ex.selectTrack(t)
                        map[t] = muxer.addTrack(f)
                    }
                    muxer.start()
                    val startUs = startMs * 1000
                    val endUs = endMs * 1000
                    ex.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    var base = -1L
                    val buf = ByteBuffer.allocateDirect(maxIn * 2)
                    val info = MediaCodec.BufferInfo()
                    while (true) {
                        val track = ex.sampleTrackIndex
                        if (track < 0) break
                        val t = ex.sampleTime
                        if (t > endUs) break
                        if (base < 0) {
                            // Start the file on the first video keyframe.
                            if (track != videoTrack && videoTrack >= 0) { ex.advance(); continue }
                            base = t
                        }
                        if (t < base) { ex.advance(); continue }
                        buf.clear()
                        val size = ex.readSampleData(buf, 0)
                        if (size < 0) break
                        val key = ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
                        info.set(0, size, t - base, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                        muxer.writeSampleData(map[track]!!, buf, info)
                        ex.advance()
                    }
                    muxer.stop()
                } finally {
                    runCatching { muxer.release() }
                    runCatching { ex.release() }
                }
            }
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            resolver.update(out, values, null, null)
            ClipsPrefs(ctx).copyTags(c.id, ContentUris.parseId(out))
            return out
        } catch (t: Throwable) {
            runCatching { resolver.delete(out, null, null) }
            throw t
        }
    }
}
