package com.sabou.ddm

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.LruCache
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

data class VideoItem(
    val id: Long,
    val uri: String,
    val path: String?,
    val title: String,
    val durationMs: Long,
    val size: Long,
    val width: Int,
    val height: Int,
    val dateAdded: Long,
    val folder: String,
)

/**
 * Video library scanner, thumbnail LRU cache, resume-position persistence,
 * and playlist launcher for the MX-style VideoPlayerActivity.
 */
object VideoStore {
    private lateinit var appCtx: Context
    private lateinit var posFile: File
    private val io = Executors.newSingleThreadExecutor()
    private val thumbPool = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())

    val library = mutableStateListOf<VideoItem>()
    val positions = mutableStateMapOf<String, Long>()
    var scanning by mutableStateOf(false)
        private set

    // Active playlist passed in-memory to VideoPlayerActivity
    @Volatile var activeList: List<VideoItem> = emptyList()
    @Volatile var activeIndex: Int = 0

    private val thumbCache = object : LruCache<String, Bitmap>(28 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        posFile = File(appCtx.filesDir, "video_positions.json")
        try {
            if (posFile.isFile) {
                val obj = JSONObject(posFile.readText())
                obj.keys().forEach { k ->
                    val v = obj.optLong(k, 0L)
                    if (v > 0L) positions[k] = v
                }
            }
        } catch (_: Exception) {
        }
    }

    fun positionOf(uri: String): Long = positions[uri] ?: 0L

    fun savePosition(uri: String, posMs: Long, durationMs: Long) {
        if (durationMs > 0L && posMs > (durationMs * 0.96).toLong()) {
            positions.remove(uri)
        } else if (posMs > 3000L) {
            positions[uri] = posMs
        } else {
            positions.remove(uri)
        }
        val snap = HashMap(positions)
        io.execute {
            try {
                val o = JSONObject()
                snap.forEach { (k, v) -> o.put(k, v) }
                val tmp = File(posFile.path + ".tmp")
                tmp.writeText(o.toString())
                if (!tmp.renameTo(posFile)) {
                    posFile.writeText(o.toString())
                    tmp.delete()
                }
            } catch (_: Exception) {
            }
        }
    }

    fun scan(ctx: Context) {
        if (scanning) return
        scanning = true
        val app = ctx.applicationContext
        io.execute {
            val found = LinkedHashMap<String, VideoItem>()
            val seenPaths = HashSet<String>()

            // 1. MediaStore videos
            try {
                val cols = arrayOf(
                    MediaStore.Video.Media._ID,
                    MediaStore.Video.Media.DISPLAY_NAME,
                    MediaStore.Video.Media.DURATION,
                    MediaStore.Video.Media.SIZE,
                    MediaStore.Video.Media.WIDTH,
                    MediaStore.Video.Media.HEIGHT,
                    MediaStore.Video.Media.DATE_ADDED,
                    MediaStore.Video.Media.DATA,
                )
                app.contentResolver.query(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    cols,
                    null,
                    null,
                    "${MediaStore.Video.Media.DATE_ADDED} DESC",
                )?.use { c ->
                    val iId = c.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                    val iName = c.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                    val iDur = c.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
                    val iSize = c.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                    val iW = c.getColumnIndex(MediaStore.Video.Media.WIDTH)
                    val iH = c.getColumnIndex(MediaStore.Video.Media.HEIGHT)
                    val iDate = c.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_ADDED)
                    val iData = c.getColumnIndex(MediaStore.Video.Media.DATA)
                    while (c.moveToNext()) {
                        val id = c.getLong(iId)
                        val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id).toString()
                        val path = if (iData >= 0) c.getString(iData) else null
                        if (path != null && !File(path).isFile) continue
                        val folder = path?.let { File(it).parentFile?.name } ?: "Videos"
                        val rawName = c.getString(iName) ?: path?.let { File(it).name } ?: "Video"
                        val title = rawName.substringBeforeLast('.')
                        val item = VideoItem(
                            id = id,
                            uri = uri,
                            path = path,
                            title = title,
                            durationMs = c.getLong(iDur).coerceAtLeast(0L),
                            size = c.getLong(iSize).coerceAtLeast(0L),
                            width = if (iW >= 0) c.getInt(iW) else 0,
                            height = if (iH >= 0) c.getInt(iH) else 0,
                            dateAdded = c.getLong(iDate) * 1000L,
                            folder = folder,
                        )
                        found[uri] = item
                        if (path != null) seenPaths.add(path)
                    }
                }
            } catch (_: Exception) {
            }

            // 2. Also scan DDM download folder for newly downloaded videos
            try {
                val root = DdmApp.downloadRoot()
                if (root.isDirectory) {
                    root.walkTopDown().maxDepth(4).forEach { f ->
                        if (!f.isFile || f.absolutePath in seenPaths) return@forEach
                        val ext = f.extension.lowercase()
                        if (ext !in VIDEO_EXTS) return@forEach
                        val item = itemFromFile(f) ?: return@forEach
                        found[item.uri] = item
                        seenPaths.add(f.absolutePath)
                    }
                }
            } catch (_: Exception) {
            }

            val list = found.values.sortedByDescending { it.dateAdded }
            main.post {
                library.clear()
                library.addAll(list)
                scanning = false
            }
        }
    }

    fun itemFromFile(f: File): VideoItem? {
        if (!f.isFile) return null
        var dur = 0L
        var w = 0
        var h = 0
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(f.absolutePath)
            dur = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
        } catch (_: Exception) {
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }
        return VideoItem(
            id = f.absolutePath.hashCode().toLong(),
            uri = Uri.fromFile(f).toString(),
            path = f.absolutePath,
            title = f.nameWithoutExtension,
            durationMs = dur,
            size = f.length(),
            width = w,
            height = h,
            dateAdded = f.lastModified(),
            folder = f.parentFile?.name ?: "Downloads",
        )
    }

    fun loadThumb(item: VideoItem, onReady: (Bitmap?) -> Unit) {
        val cached = thumbCache.get(item.uri)
        if (cached != null) {
            onReady(cached)
            return
        }
        thumbPool.execute {
            val bmp = decodeThumb(item)
            if (bmp != null) thumbCache.put(item.uri, bmp)
            main.post { onReady(bmp) }
        }
    }

    private fun decodeThumb(item: VideoItem): Bitmap? {
        if (Build.VERSION.SDK_INT >= 29 && item.uri.startsWith("content://")) {
            try {
                return appCtx.contentResolver.loadThumbnail(Uri.parse(item.uri), android.util.Size(320, 180), null)
            } catch (_: Exception) {
            }
        }
        val mmr = MediaMetadataRetriever()
        return try {
            if (item.path != null && File(item.path).isFile) {
                mmr.setDataSource(item.path)
            } else {
                mmr.setDataSource(appCtx, Uri.parse(item.uri))
            }
            val atUs = if (item.durationMs > 4000L) 2_000_000L else 0L
            mmr.getFrameAtTime(atUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { raw ->
                val scale = (320f / raw.width.coerceAtLeast(1)).coerceAtMost(1f)
                if (scale < 0.95f) {
                    Bitmap.createScaledBitmap(raw, (raw.width * scale).toInt().coerceAtLeast(1), (raw.height * scale).toInt().coerceAtLeast(1), true)
                } else raw
            }
        } catch (_: Exception) {
            null
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }
    }

    fun openList(ctx: Context, list: List<VideoItem>, index: Int) {
        if (list.isEmpty()) return
        activeList = list
        activeIndex = index.coerceIn(0, list.lastIndex)
        ctx.startActivity(Intent(ctx, VideoPlayerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Launch a single local video file (e.g. from DDM Downloads list) directly in our MX-style player. */
    fun openFile(ctx: Context, path: String): Boolean {
        val f = File(path)
        if (!f.isFile) return false
        val idx = library.indexOfFirst { it.path == f.absolutePath }
        if (idx >= 0) {
            openList(ctx, library.toList(), idx)
            return true
        }
        val item = itemFromFile(f) ?: return false
        openList(ctx, listOf(item), 0)
        return true
    }

    fun resBadge(w: Int, h: Int): String? {
        val m = minOf(w, h)
        return when {
            m >= 2000 -> "4K"
            m >= 1350 -> "2K"
            m >= 1000 -> "1080p"
            m >= 680 -> "720p"
            m >= 440 -> "480p"
            else -> null
        }
    }

    val VIDEO_EXTS = setOf("mp4", "mkv", "webm", "mov", "avi", "m4v", "3gp", "ts", "flv")
}

private enum class VideoTab(val key: String) {
    Folders("audio_folders"),
    All("tab_all"),
    Recent("video_recent"),
}

private enum class VideoSort(val key: String) {
    Recent("sort_recent"),
    Title("sort_name"),
    Size("size"),
    Duration("sort_duration"),
}

@Composable
fun VideoLibraryScreen(
    onOpenNav: () -> Unit,
    onOpenNowPlaying: () -> Unit,
) {
    val ctx = LocalContext.current
    var tab by remember { mutableStateOf(VideoTab.Folders) }
    var sort by remember { mutableStateOf(VideoSort.Recent) }
    var sortMenu by remember { mutableStateOf(false) }
    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var openedFolder by remember { mutableStateOf<String?>(null) }

    val videoPerm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_VIDEO else Manifest.permission.READ_EXTERNAL_STORAGE
    var hasPerm by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(ctx, videoPerm) == PackageManager.PERMISSION_GRANTED)
    }
    val askPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        hasPerm = ok
        VideoStore.scan(ctx)
    }

    LaunchedEffect(Unit) {
        if (VideoStore.library.isEmpty()) VideoStore.scan(ctx)
    }

    BackHandler(enabled = openedFolder != null) { openedFolder = null }
    BackHandler(enabled = searching) { searching = false; query = "" }

    val filtered = remember(VideoStore.library.size, sort, query) {
        val base = VideoStore.library.filter {
            query.isBlank() || it.title.contains(query.trim(), true) || it.folder.contains(query.trim(), true)
        }
        when (sort) {
            VideoSort.Recent -> base.sortedByDescending { it.dateAdded }
            VideoSort.Title -> base.sortedBy { it.title.lowercase() }
            VideoSort.Size -> base.sortedByDescending { it.size }
            VideoSort.Duration -> base.sortedByDescending { it.durationMs }
        }
    }

    Column(Modifier.fillMaxSize().background(Ui.Page)) {
        Box(Modifier.weight(1f).fillMaxWidth().statusBarsPadding()) {
            Column(Modifier.fillMaxSize()) {
                if (!hasPerm) {
                    Row(
                        Modifier
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(Ui.tint(Ui.Accent))
                            .border(1.dp, Ui.SelectLine.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
                            .clickable { askPerm.launch(videoPerm) }
                            .padding(horizontal = 14.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text("🎬", fontSize = 20.sp)
                        Column(Modifier.weight(1f)) {
                            Text(L.t("video_perm_title"), color = Ui.Ink, fontWeight = FontWeight.ExtraBold, fontSize = 14.sp)
                            Text(L.t("video_perm_sub"), color = Ui.Muted, fontSize = 12.sp)
                        }
                        Text(
                            L.t("grant_perm"),
                            color = Color.White,
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = 12.sp,
                            modifier = Modifier
                                .clip(RoundedCornerShape(9.dp))
                                .background(Ui.Gradient)
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                    }
                }

                if (openedFolder != null) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .background(Ui.Card)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        SquareButton({ openedFolder = null }) {
                            Text(if (L.rtl) "→" else "←", color = Ui.Ink, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                        }
                        Text("📁 $openedFolder", color = Ui.Ink, fontWeight = FontWeight.ExtraBold, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    }
                    Box(Modifier.fillMaxWidth().height(1.dp).background(Ui.Line))
                } else {
                    Row(
                        Modifier
                            .horizontalScroll(rememberScrollState())
                            .padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        VideoTab.entries.forEach { t ->
                            val on = t == tab
                            val shape = RoundedCornerShape(18.dp)
                            Text(
                                L.t(t.key),
                                modifier = Modifier
                                    .clip(shape)
                                    .background(if (on) Ui.Gradient else SolidColor(Ui.Chip))
                                    .border(1.dp, if (on) Ui.SelectLine else Ui.Line, shape)
                                    .clickable { tab = t }
                                    .padding(horizontal = 15.dp, vertical = 5.dp),
                                color = if (on) Color.White else Ui.Label,
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp,
                            )
                        }
                    }
                }

                if (searching) {
                    Field(
                        value = query,
                        onChange = { query = it },
                        placeholder = L.t("search_video"),
                        ltr = false,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }

                when {
                    openedFolder != null -> {
                        val list = filtered.filter { it.folder == openedFolder }
                        VideoItemList(list, Modifier.weight(1f))
                    }
                    tab == VideoTab.Folders && query.isBlank() -> {
                        val folders = filtered.groupBy { it.folder }.entries.sortedByDescending { it.value.size }
                        if (folders.isEmpty()) {
                            Box(Modifier.weight(1f).fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Text("🎬", fontSize = 48.sp)
                                    Text(if (VideoStore.scanning) L.t("scanning_media") else L.t("no_videos"), color = Ui.Muted, fontSize = 15.sp, textAlign = TextAlign.Center)
                                }
                            }
                        } else {
                            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                items(folders, key = { it.key }) { (folder, videos) ->
                                    val totalBytes = videos.sumOf { it.size }
                                    Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(16.dp))
                                            .background(Ui.Card)
                                            .border(1.dp, Ui.Line, RoundedCornerShape(16.dp))
                                            .clickable { openedFolder = folder }
                                            .padding(12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    ) {
                                        SquircleBadge(Color(0xFFEF4444), Color(0xFFDC2626), size = 48.dp, radius = 13.dp) {
                                            Text("📁", fontSize = 21.sp)
                                        }
                                        Column(Modifier.weight(1f)) {
                                            Text(folder, color = Ui.Ink, fontWeight = FontWeight.ExtraBold, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text("${L.t("n_videos", videos.size)} · ${Format.size(totalBytes)}", color = Ui.Muted, fontSize = 12.sp)
                                        }
                                        SquareButton({ VideoStore.openList(ctx, videos, 0) }) {
                                            Icon(Icons.Filled.PlayArrow, null, tint = Ui.AccentEnd, modifier = Modifier.size(22.dp))
                                        }
                                    }
                                }
                            }
                        }
                    }
                    tab == VideoTab.Recent -> {
                        val recent = filtered.filter { VideoStore.positionOf(it.uri) > 0L }
                        VideoItemList(recent, Modifier.weight(1f))
                    }
                    else -> {
                        VideoItemList(filtered, Modifier.weight(1f))
                    }
                }
            }
        }

        AudioMiniPlayer(onOpen = onOpenNowPlaying)

        BottomDock(L.t("nav_video"), showLogo = true, onOpenNav = onOpenNav) {
            SquareButton({ searching = !searching; if (!searching) query = "" }) {
                Icon(Icons.Filled.Search, L.t("search_video"), tint = if (searching) Ui.AccentEnd else Ui.Ink, modifier = Modifier.size(19.dp))
            }
            Box {
                SquareButton({ sortMenu = true }) {
                    Text("⇅", color = Ui.Ink, fontSize = 17.sp, fontWeight = FontWeight.ExtraBold)
                }
                DropdownMenu(expanded = sortMenu, onDismissRequest = { sortMenu = false }, containerColor = Ui.Card) {
                    VideoSort.entries.forEach { s ->
                        DropdownMenuItem(
                            text = {
                                Text(
                                    (if (sort == s) "✓ " else "") + L.t(s.key),
                                    color = if (sort == s) Ui.AccentEnd else Ui.Ink,
                                    fontWeight = if (sort == s) FontWeight.ExtraBold else FontWeight.Normal,
                                )
                            },
                            onClick = { sort = s; sortMenu = false },
                        )
                    }
                }
            }
            SquareButton({ VideoStore.scan(ctx) }) {
                Icon(Icons.Filled.Refresh, L.t("reload"), tint = Ui.Ink, modifier = Modifier.size(19.dp))
            }
        }
    }
}

@Composable
private fun VideoItemList(list: List<VideoItem>, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    if (list.isEmpty()) {
        Box(modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("🎬", fontSize = 48.sp)
                Text(if (VideoStore.scanning) L.t("scanning_media") else L.t("no_videos"), color = Ui.Muted, fontSize = 15.sp, textAlign = TextAlign.Center)
            }
        }
        return
    }
    LazyColumn(modifier, contentPadding = PaddingValues(vertical = 6.dp)) {
        itemsIndexed(list, key = { _, v -> v.uri }) { idx, v ->
            VideoCardRow(v) { VideoStore.openList(ctx, list, idx) }
        }
    }
}

@Composable
private fun VideoCardRow(v: VideoItem, onClick: () -> Unit) {
    val ctx = LocalContext.current
    var thumb by remember(v.uri) { mutableStateOf<Bitmap?>(null) }
    var menu by remember { mutableStateOf(false) }
    LaunchedEffect(v.uri) {
        VideoStore.loadThumb(v) { thumb = it }
    }
    val savedPos = VideoStore.positionOf(v.uri)
    val frac = if (v.durationMs > 0L && savedPos > 0L) (savedPos.toFloat() / v.durationMs).coerceIn(0f, 1f) else 0f
    val res = VideoStore.resBadge(v.width, v.height)
    val cardShape = RoundedCornerShape(16.dp)

    Box(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 5.dp)
            .clip(cardShape)
            .background(Ui.Card)
            .border(1.dp, Ui.Line, cardShape)
            .clickable(onClick = onClick),
    ) {
        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(
                Modifier
                    .size(width = 114.dp, height = 66.dp)
                    .clip(RoundedCornerShape(11.dp))
                    .background(Color(0xFF0E131D)),
                contentAlignment = Alignment.Center,
            ) {
                if (thumb != null) {
                    Image(
                        bitmap = thumb!!.asImageBitmap(),
                        contentDescription = v.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Text("🎬", fontSize = 24.sp)
                }
                // Duration badge
                Text(
                    AudioEngine.formatTime(v.durationMs),
                    color = Color.White,
                    fontWeight = FontWeight.ExtraBold,
                    fontSize = 10.sp,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(4.dp)
                        .clip(RoundedCornerShape(5.dp))
                        .background(Color(0xBB000000))
                        .padding(horizontal = 5.dp, vertical = 1.dp),
                )
                if (res != null) {
                    Text(
                        res,
                        color = Color.White,
                        fontWeight = FontWeight.ExtraBold,
                        fontSize = 9.sp,
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(4.dp)
                            .clip(RoundedCornerShape(5.dp))
                            .background(Ui.Accent.copy(alpha = 0.88f))
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                    )
                }
                if (frac > 0f) {
                    Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(3.dp).background(Color(0x55FFFFFF))) {
                        Box(Modifier.fillMaxWidth(frac).fillMaxHeight().background(Ui.AccentEnd))
                    }
                }
            }
            Column(Modifier.weight(1f)) {
                Text(
                    v.title,
                    color = Ui.Ink,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(textDirection = TextDirection.Content),
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    buildString {
                        append(Format.size(v.size))
                        append(" · ")
                        append(v.folder)
                        if (savedPos > 0L) {
                            append(" · ")
                            append(AudioEngine.formatTime(savedPos))
                        }
                    },
                    color = Ui.Muted,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (v.path != null) {
                Box {
                    Text(
                        "⋮",
                        color = Ui.Muted,
                        fontSize = 19.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.clip(RoundedCornerShape(10.dp)).clickable { menu = true }.padding(8.dp),
                    )
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, containerColor = Ui.Card) {
                        DropdownMenuItem(text = { Text(L.t("share"), color = Ui.Ink) }, onClick = {
                            menu = false
                            FileActions.share(ctx, v.path)
                        })
                        if (savedPos > 0L) {
                            DropdownMenuItem(text = { Text(L.t("restart_beginning"), color = Ui.Ink) }, onClick = {
                                menu = false
                                VideoStore.savePosition(v.uri, 0L, v.durationMs)
                                onClick()
                            })
                        }
                    }
                }
            }
        }
    }
}
