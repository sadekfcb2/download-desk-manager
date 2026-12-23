package com.sabou.ddm

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.sabou.ddm.engine.Download
import com.sabou.ddm.engine.Engine
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    /** A link shared to the app (or opened with it): the add sheet shows it. */
    private var shared by mutableStateOf<String?>(null)
    /** Target page requested by a media notification tap ("audio" / "browser"). */
    private var requestedPage by mutableStateOf<String?>(null)

    private val askPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { got ->
            if (got[Manifest.permission.WRITE_EXTERNAL_STORAGE] == false) {
                Toast.makeText(this, L.t("storage_needed"), Toast.LENGTH_LONG).show()
            }
        }

    private var folderDone: ((android.net.Uri?) -> Unit)? = null
    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        folderDone?.invoke(uri)
        folderDone = null
    }
    private var torrentDone: ((android.net.Uri?) -> Unit)? = null
    private val pickTorrent = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        torrentDone?.invoke(uri)
        torrentDone = null
    }

    /** The pickers point at this screen (the small share window may have taken them). */
    private fun hooks() {
        Torrents.launch = { done ->
            torrentDone = done
            try {
                pickTorrent.launch(arrayOf("application/x-bittorrent", "application/octet-stream", "*/*"))
            } catch (_: Exception) {
                torrentDone = null
            }
        }
        Folders.launch = { done ->
            folderDone = done
            try {
                pickFolder.launch(null)
            } catch (_: Exception) {
                folderDone = null
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        hooks()
        Ui.systemDark = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        themedDark = Ui.dark
        if (!themedDark) setTheme(R.style.Theme_Ddm_Light)
        val topBar = if (themedDark) 0xFF131720.toInt() else 0xFFF1F5F9.toInt()
        val navBar = if (themedDark) 0xFF1D2330.toInt() else android.graphics.Color.WHITE
        enableEdgeToEdge(
            statusBarStyle = if (themedDark) SystemBarStyle.dark(topBar) else SystemBarStyle.light(topBar, topBar),
            navigationBarStyle = if (themedDark) SystemBarStyle.dark(navBar) else SystemBarStyle.light(navBar, navBar),
        )
        super.onCreate(savedInstanceState)
        askWhatIsNeeded()
        shared = linkOf(intent)
        requestedPage = intent?.getStringExtra(MediaPlaybackService.EXTRA_PAGE)
        setContent {
            DdmTheme {
                Shell(
                    shared = shared,
                    onSharedTaken = { shared = null },
                    requestedPage = requestedPage,
                    onPageTaken = { requestedPage = null },
                )
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        Ui.systemDark = (newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }

    override fun onResume() {
        super.onResume()
        hooks()
        visible = true
    }

    override fun onPause() {
        visible = false
        super.onPause()
    }

    companion object {
        var themedDark = true

        @Volatile
        var visible = false
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        linkOf(intent)?.let { shared = it }
        intent.getStringExtra(MediaPlaybackService.EXTRA_PAGE)?.let { requestedPage = it }
    }

    private fun linkOf(i: Intent?): String? {
        i?.getStringExtra(EXTRA_BROWSE)?.let { return BROWSE + it }
        val data = i?.data
        @Suppress("DEPRECATION")
        val stream = i?.getParcelableExtra<android.net.Uri>(Intent.EXTRA_STREAM)
        return when (i?.action) {
            Intent.ACTION_SEND -> if (stream != null) Torrents.copy(this, stream) else Files.findLink(i.getStringExtra(Intent.EXTRA_TEXT))
            Intent.ACTION_VIEW -> if (data != null && (data.scheme == "content" || data.scheme == "file")) Torrents.copy(this, data) else i.dataString
            else -> null
        }
    }

    private fun askWhatIsNeeded() {
        val want = mutableListOf<String>()
        if (Build.VERSION.SDK_INT <= 28) want += Manifest.permission.WRITE_EXTERNAL_STORAGE
        if (Build.VERSION.SDK_INT >= 33) want += Manifest.permission.POST_NOTIFICATIONS
        val missing = want.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) askPermissions.launch(missing.toTypedArray())
    }
}

private enum class Page(val label: String) {
    Downloads("nav_downloads"),
    Browser("nav_browser"),
    Torrent("nav_torrent"),
    Audio("nav_audio"),
    Video("nav_video"),
    Settings("nav_settings"),
}

data class Adding(
    val link: String,
    val fromClipboard: Boolean,
    val referer: String? = null,
    val cookies: String? = null,
    val userAgent: String? = null,
    val fileName: String? = null,
    val size: Long? = null,
    val dialog: Boolean = false,
    val videoPage: Boolean = false,
    val locked: Boolean = false,
    val media: List<Media> = emptyList(),
)

@Composable
private fun Shell(
    shared: String?,
    onSharedTaken: () -> Unit,
    requestedPage: String?,
    onPageTaken: () -> Unit,
) {
    val ctx = LocalContext.current
    var page by remember { mutableStateOf(Page.Downloads) }
    var list by remember { mutableStateOf(emptyList<Download>()) }
    var adding by remember { mutableStateOf<Adding?>(null) }
    var shield by remember { mutableStateOf(false) }
    var about by remember { mutableStateOf(false) }
    var navOpen by remember { mutableStateOf(false) }
    var nowPlayingOpen by remember { mutableStateOf(false) }
    var playlist by remember { mutableStateOf<PlaylistInfo?>(null) }
    val activity = LocalContext.current as ComponentActivity
    val browser = remember { Tabs(activity) { adding = it } }
    var visits by remember { mutableStateOf(false) }
    val lifecycleOwner = LocalLifecycleOwner.current

    // Persist open ordinary browser tabs whenever app pauses or stops (safe against swipe-kill)
    // and keep YouTube / browser media playing smoothly when Web.bgPlay is enabled.
    DisposableEffect(lifecycleOwner, browser) {
        val obs = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    browser.saveNow()
                    Shield.flush()
                    if (Web.bgPlay) browser.onAppBackgrounded()
                }
                Lifecycle.Event.ON_STOP -> {
                    browser.saveNow()
                    Shield.flush()
                    if (Web.bgPlay) browser.onAppBackgrounded()
                }
                Lifecycle.Event.ON_RESUME -> {
                    if (page == Page.Browser) browser.resume()
                }
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(obs)
            browser.destroy()
        }
    }

    LaunchedEffect(Ui.dark) { if (Ui.dark != MainActivity.themedDark) activity.recreate() }
    LaunchedEffect(Unit) { Updater.startAuto(ctx) }
    LaunchedEffect(page) { if (page == Page.Browser) browser.resume() else browser.pause() }
    LaunchedEffect(requestedPage) {
        when (requestedPage) {
            "audio" -> {
                page = Page.Audio
                if (AudioEngine.currentTrack != null) nowPlayingOpen = true
                onPageTaken()
            }
            "browser" -> {
                page = Page.Browser
                onPageTaken()
            }
            "video" -> {
                page = Page.Video
                onPageTaken()
            }
        }
    }

    LaunchedEffect(Unit) {
        while (true) {
            list = Download.parseList(Engine.list())
            delay(500)
        }
    }
    LaunchedEffect(shared) {
        if (shared != null) {
            if (shared.startsWith(BROWSE)) {
                adding = null
                page = Page.Browser
                browser.current.open(shared.removePrefix(BROWSE))
            } else {
                adding = Adding(shared, false, locked = true)
                page = Page.Downloads
            }
            onSharedTaken()
        }
    }
    DdmApp.engineError?.let { err ->
        LaunchedEffect(err) {
            Toast.makeText(ctx, L.t("engine_error", err), Toast.LENGTH_LONG).show()
        }
    }
    // Stop at the home screen of each module (Downloads, Browser, Torrent, Audio, Video, Settings)
    // when pressing hardware Back at root, instead of jumping to Downloads or exiting.
    // Child BackHandlers (folders, playlists, web history, search, sheets, dialogs, overlays, fullscreen)
    // are composed after this one so they always take priority.
    BackHandler(enabled = true) { /* intentionally stay on current module home */ }

    val activeCount = list.count { it.running || it.queued }

    Box(Modifier.fillMaxSize().background(Ui.Page)) {
        // Keep playing WebView attached to the window when switching to other in-app screens while Background Play is ON
        if (page != Page.Browser && Web.bgPlay) {
            val bgTab = browser.activeMediaTab
            if (bgTab != null) {
                key(bgTab) {
                    AndroidView(
                        factory = {
                            (bgTab.web.parent as? android.view.ViewGroup)?.removeView(bgTab.web)
                            bgTab.web
                        },
                        modifier = Modifier.size(1.dp),
                    )
                }
            }
        }
        Column(Modifier.fillMaxSize()) {
            UpdateBanner()
            Box(Modifier.weight(1f)) {
                when {
                    shield -> ShieldSettings(onBack = { shield = false })
                    about -> AboutScreen(onBack = { about = false })
                    visits -> VisitsScreen(bookmarks = false, onBack = { visits = false }) {
                        visits = false
                        page = Page.Browser
                        browser.current.open(it)
                    }
                    page == Page.Downloads -> DownloadsScreen(
                        list = list,
                        torrentsOnly = false,
                        onOpenNav = { navOpen = true },
                        onAddClick = { adding = Adding(clipboardLink(ctx) ?: "", clipboardLink(ctx) != null) },
                        onSettings = { page = Page.Settings },
                        onOpenNowPlaying = { nowPlayingOpen = true },
                    )
                    page == Page.Torrent -> DownloadsScreen(
                        list = list,
                        torrentsOnly = true,
                        onOpenNav = { navOpen = true },
                        onAddClick = { adding = Adding(clipboardLink(ctx) ?: "", clipboardLink(ctx) != null) },
                        onSettings = { page = Page.Settings },
                        onOpenNowPlaying = { nowPlayingOpen = true },
                    )
                    page == Page.Browser -> BrowserScreen(
                        tabs = browser,
                        onShieldSettings = { shield = true },
                        onAdd = { adding = it },
                        onOpenNav = { navOpen = true },
                    )
                    page == Page.Audio -> AudioScreen(
                        onOpenNav = { navOpen = true },
                        onOpenNowPlaying = { nowPlayingOpen = true },
                    )
                    page == Page.Video -> VideoLibraryScreen(
                        onOpenNav = { navOpen = true },
                        onOpenNowPlaying = { nowPlayingOpen = true },
                    )
                    else -> SettingsScreen(
                        onShield = { shield = true },
                        onAbout = { about = true },
                        onHistory = { visits = true },
                        onOpenNav = { navOpen = true },
                        onBgPlayChanged = { browser.applyBgPlay() },
                    )
                }
            }
        }

        if (nowPlayingOpen && AudioEngine.currentTrack != null) {
            NowPlayingSheet(onClose = { nowPlayingOpen = false })
        }

        if (navOpen) {
            NavSwitcherOverlay(
                current = page,
                activeDownloads = activeCount,
                openTabs = browser.all.size,
                onDismiss = { navOpen = false },
                onPick = { p ->
                    navOpen = false
                    shield = false
                    about = false
                    visits = false
                    page = p
                },
            )
        }

        browser.fullscreen?.let { v ->
            BackHandler { browser.exitFullscreen() }
            key(v) {
                AndroidView(
                    factory = {
                        (v.parent as? android.view.ViewGroup)?.removeView(v)
                        android.widget.FrameLayout(it).apply {
                            setBackgroundColor(android.graphics.Color.BLACK)
                            addView(v, android.widget.FrameLayout.LayoutParams(-1, -1))
                        }
                    },
                    onRelease = { container ->
                        try { container.removeAllViews() } catch (_: Exception) {}
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }

    val view = androidx.compose.ui.platform.LocalView.current
    LaunchedEffect(browser.fullscreen) {
        val bars = androidx.core.view.WindowCompat.getInsetsController(activity.window, view)
        if (browser.fullscreen != null) {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (Build.VERSION.SDK_INT >= 28) {
                activity.window.attributes = activity.window.attributes.apply {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            // Rotate into landscape fullscreen even when phone Auto-Rotate is turned off
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            bars.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            bars.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        } else {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            bars.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        }
    }

    SupportDialog()
    WhatsNewDialog()

    adding?.let { a ->
        AddSheet(
            first = a,
            onClose = { adding = null },
            onPlaylist = { playlist = it; page = Page.Downloads },
            onBrowse = { link -> adding = null; page = Page.Browser; browser.current.open(link) },
        )
    }
    playlist?.let { p -> PlaylistScreen(p, onClose = { playlist = null }) }
}

/** Crisp 2x2 grid icon button that opens the section switcher (Downloads / Browser / Torrent / Settings). */
@Composable
fun NavMenuButton(onClick: () -> Unit, tint: Color = if (Ui.dark) Ui.AccentEnd else Ui.Accent, bg: Color = Ui.Accent.copy(alpha = if (Ui.dark) 0.16f else 0.11f)) {
    val shape = RoundedCornerShape(11.dp)
    Box(
        Modifier
            .size(38.dp)
            .clip(shape)
            .background(bg)
            .border(1.dp, tint.copy(alpha = 0.42f), shape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        NavGridGlyph(tint)
    }
}

@Composable
private fun NavGridGlyph(color: Color) {
    Canvas(Modifier.size(18.dp)) {
        val gap = size.width * 0.14f
        val cell = (size.width - gap) / 2f
        val r = CornerRadius(cell * 0.28f, cell * 0.28f)
        drawRoundRect(color, topLeft = Offset(0f, 0f), size = Size(cell, cell), cornerRadius = r)
        drawRoundRect(color, topLeft = Offset(cell + gap, 0f), size = Size(cell, cell), cornerRadius = r)
        drawRoundRect(color, topLeft = Offset(0f, cell + gap), size = Size(cell, cell), cornerRadius = r)
        drawRoundRect(color, topLeft = Offset(cell + gap, cell + gap), size = Size(cell, cell), cornerRadius = r)
    }
}

@Composable
private fun NavSwitcherOverlay(
    current: Page,
    activeDownloads: Int,
    openTabs: Int,
    onDismiss: () -> Unit,
    onPick: (Page) -> Unit,
) {
    BackHandler { onDismiss() }
    Box(
        Modifier
            .fillMaxSize()
            .background(Color(0x78000000))
            .clickable(onClick = onDismiss),
    ) {
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 12.dp, vertical = 12.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(Ui.Card)
                .border(1.dp, Ui.Line, RoundedCornerShape(24.dp))
                .pointerInput(Unit) { detectTapGestures { } }
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Image(painterResource(R.drawable.ic_ddm_logo), "Download Desk Manager", Modifier.size(28.dp))
                Text("Download Desk Manager", fontWeight = FontWeight.ExtraBold, fontSize = 16.sp, color = Ui.Ink)
                Text(
                    "V3",
                    color = Color.White,
                    fontWeight = FontWeight.ExtraBold,
                    fontSize = 11.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(7.dp))
                        .background(Ui.Gradient)
                        .padding(horizontal = 6.dp, vertical = 1.dp),
                )
                Spacer(Modifier.weight(1f))
                SquareButton(onDismiss) { Text("✕", color = Ui.Ink, fontSize = 15.sp, fontWeight = FontWeight.Bold) }
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                NavTile(
                    title = L.t("nav_downloads"),
                    selected = current == Page.Downloads,
                    topColor = Color(0xFF2563EB),
                    botColor = Color(0xFF38BDF8),
                    badge = if (activeDownloads > 0) "$activeDownloads" else null,
                    modifier = Modifier.weight(1f),
                    onClick = { onPick(Page.Downloads) },
                ) { NavDownloadGlyph(Color.White) }
                NavTile(
                    title = L.t("nav_browser"),
                    selected = current == Page.Browser,
                    topColor = Color(0xFF0EA5E9),
                    botColor = Color(0xFF2563EB),
                    badge = if (Web.bgPlay) "$openTabs · 🎧" else "$openTabs",
                    modifier = Modifier.weight(1f),
                    onClick = { onPick(Page.Browser) },
                ) { NavGlobeGlyph(Color.White) }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                NavTile(
                    title = L.t("nav_torrent"),
                    selected = current == Page.Torrent,
                    topColor = Color(0xFF14B8A6),
                    botColor = Color(0xFF0D9488),
                    badge = null,
                    modifier = Modifier.weight(1f),
                    onClick = { onPick(Page.Torrent) },
                ) { NavMagnetGlyph(Color.White) }
                NavTile(
                    title = L.t("nav_audio"),
                    selected = current == Page.Audio,
                    topColor = Color(0xFFEC4899),
                    botColor = Color(0xFF8B5CF6),
                    badge = when {
                        AudioEngine.isPlaying -> "▶"
                        AudioEngine.library.isNotEmpty() -> "${AudioEngine.library.size}"
                        else -> null
                    },
                    modifier = Modifier.weight(1f),
                    onClick = { onPick(Page.Audio) },
                ) { NavMusicGlyph(Color.White) }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                NavTile(
                    title = L.t("nav_video"),
                    selected = current == Page.Video,
                    topColor = Color(0xFFEF4444),
                    botColor = Color(0xFFF97316),
                    badge = if (VideoStore.library.isNotEmpty()) "${VideoStore.library.size}" else null,
                    modifier = Modifier.weight(1f),
                    onClick = { onPick(Page.Video) },
                ) { NavVideoGlyph(Color.White) }
                NavTile(
                    title = L.t("nav_settings"),
                    selected = current == Page.Settings,
                    topColor = Color(0xFF6366F1),
                    botColor = Color(0xFF4F46E5),
                    badge = null,
                    modifier = Modifier.weight(1f),
                    onClick = { onPick(Page.Settings) },
                ) { Icon(Icons.Filled.Settings, null, tint = Color.White, modifier = Modifier.size(21.dp)) }
            }
        }
    }
}

@Composable
private fun NavTile(
    title: String,
    selected: Boolean,
    topColor: Color,
    botColor: Color,
    badge: String?,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    icon: @Composable () -> Unit,
) {
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier
            .clip(shape)
            .background(if (selected) Ui.Select else Ui.Soft)
            .border(if (selected) 1.5.dp else 1.dp, if (selected) Ui.SelectLine else Ui.Line, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SquircleBadge(topColor, botColor, size = 40.dp, radius = 12.dp) { icon() }
        Column(Modifier.weight(1f)) {
            Text(
                title,
                color = Ui.Ink,
                fontWeight = FontWeight.ExtraBold,
                fontSize = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (badge != null) {
                Text(
                    badge,
                    color = if (Ui.dark) Ui.AccentEnd else Ui.Accent,
                    fontWeight = FontWeight.ExtraBold,
                    fontSize = 12.sp,
                )
            }
        }
    }
}

@Composable
private fun NavDownloadGlyph(color: Color) {
    Canvas(Modifier.size(21.dp)) {
        val w = size.width
        val h = size.height
        val sw = w * 0.11f
        drawLine(color, Offset(w * 0.5f, h * 0.14f), Offset(w * 0.5f, h * 0.64f), strokeWidth = sw, cap = StrokeCap.Round)
        val head = Path().apply {
            moveTo(w * 0.27f, h * 0.45f)
            lineTo(w * 0.50f, h * 0.68f)
            lineTo(w * 0.73f, h * 0.45f)
        }
        drawPath(head, color, style = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round))
        val tray = Path().apply {
            moveTo(w * 0.18f, h * 0.68f)
            lineTo(w * 0.18f, h * 0.84f)
            lineTo(w * 0.82f, h * 0.84f)
            lineTo(w * 0.82f, h * 0.68f)
        }
        drawPath(tray, color, style = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

@Composable
private fun NavGlobeGlyph(color: Color) {
    Canvas(Modifier.size(21.dp)) {
        val w = size.width
        val h = size.height
        val sw = w * 0.095f
        val r = w * 0.38f
        val c = Offset(w / 2f, h / 2f)
        drawCircle(color, radius = r, center = c, style = Stroke(width = sw))
        drawOval(color, topLeft = Offset(c.x - r * 0.48f, c.y - r), size = Size(r * 0.96f, r * 2f), style = Stroke(width = sw * 0.9f))
        drawLine(color, Offset(c.x - r, c.y), Offset(c.x + r, c.y), strokeWidth = sw * 0.9f)
    }
}

@Composable
private fun NavMagnetGlyph(color: Color) {
    Canvas(Modifier.size(21.dp)) {
        val w = size.width
        val h = size.height
        val sw = w * 0.12f
        val u = Path().apply {
            moveTo(w * 0.24f, h * 0.20f)
            lineTo(w * 0.24f, h * 0.54f)
            cubicTo(w * 0.24f, h * 0.86f, w * 0.76f, h * 0.86f, w * 0.76f, h * 0.54f)
            lineTo(w * 0.76f, h * 0.20f)
        }
        drawPath(u, color, style = Stroke(width = sw, cap = StrokeCap.Round))
        drawLine(color, Offset(w * 0.17f, h * 0.30f), Offset(w * 0.31f, h * 0.30f), strokeWidth = sw * 0.8f, cap = StrokeCap.Round)
        drawLine(color, Offset(w * 0.69f, h * 0.30f), Offset(w * 0.83f, h * 0.30f), strokeWidth = sw * 0.8f, cap = StrokeCap.Round)
    }
}

@Composable
private fun NavMusicGlyph(color: Color) {
    Canvas(Modifier.size(21.dp)) {
        val w = size.width
        val h = size.height
        val sw = w * 0.105f
        val beam = Path().apply {
            moveTo(w * 0.36f, h * 0.68f)
            lineTo(w * 0.36f, h * 0.24f)
            lineTo(w * 0.80f, h * 0.16f)
            lineTo(w * 0.80f, h * 0.60f)
        }
        drawPath(beam, color, style = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round))
        drawCircle(color, radius = w * 0.14f, center = Offset(w * 0.27f, h * 0.72f))
        drawCircle(color, radius = w * 0.14f, center = Offset(w * 0.71f, h * 0.64f))
    }
}

@Composable
private fun NavVideoGlyph(color: Color) {
    Canvas(Modifier.size(21.dp)) {
        val w = size.width
        val h = size.height
        val sw = w * 0.10f
        drawRoundRect(
            color,
            topLeft = Offset(w * 0.10f, h * 0.20f),
            size = Size(w * 0.80f, h * 0.60f),
            cornerRadius = CornerRadius(w * 0.14f, w * 0.14f),
            style = Stroke(width = sw),
        )
        val play = Path().apply {
            moveTo(w * 0.42f, h * 0.36f)
            lineTo(w * 0.66f, h * 0.50f)
            lineTo(w * 0.42f, h * 0.64f)
            close()
        }
        drawPath(play, color)
    }
}

/**
 * Unified bottom dock bar with the module-switcher button pinned on the physical LEFT
 * (consistent in both RTL and LTR), action icons evenly distributed across the remaining
 * bar space in their exact order, and the section title + logo anchored cleanly on the right.
 */
@Composable
fun BottomDock(
    title: String,
    showLogo: Boolean = false,
    badge: String? = null,
    onOpenNav: (() -> Unit)? = null,
    actions: @Composable () -> Unit = {},
) {
    val contentDir = if (L.rtl) LayoutDirection.Rtl else LayoutDirection.Ltr
    Column(Modifier.fillMaxWidth().background(Ui.TopBarBg)) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(Ui.Line))
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Row(
                Modifier.fillMaxWidth().navigationBarsPadding().height(62.dp).padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (onOpenNav != null) {
                    NavMenuButton(onClick = onOpenNav)
                }
                Row(
                    Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = if (onOpenNav != null) Arrangement.SpaceEvenly else Arrangement.spacedBy(8.dp, Alignment.Start),
                ) {
                    actions()
                }
                Row(
                    if (onOpenNav != null) Modifier.widthIn(max = 148.dp) else Modifier.widthIn(max = 220.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                ) {
                    CompositionLocalProvider(LocalLayoutDirection provides contentDir) {
                        Row(
                            Modifier.weight(1f, fill = false),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Text(
                                title,
                                fontWeight = FontWeight.ExtraBold,
                                fontSize = 16.sp,
                                color = Ui.Ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (badge != null) {
                                Text(
                                    badge,
                                    color = Color.White,
                                    fontWeight = FontWeight.ExtraBold,
                                    fontSize = 10.sp,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(Ui.Gradient)
                                        .padding(horizontal = 5.dp, vertical = 1.dp),
                                )
                            }
                        }
                    }
                    if (showLogo) {
                        Image(
                            painterResource(R.drawable.ic_ddm_logo),
                            "Download Desk Manager",
                            Modifier.size(28.dp),
                        )
                    }
                }
            }
        }
    }
}

/** Top header bar kept for full-screen modals that already have their own bottom action bar (e.g. Playlist, Tabs). */
@Composable
fun TopBar(title: String, showLogo: Boolean = false, badge: String? = null, actions: @Composable () -> Unit = {}) {
    Column(Modifier.fillMaxWidth().background(Ui.TopBarBg).statusBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().height(58.dp).padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (showLogo) {
                Image(
                    painterResource(R.drawable.ic_ddm_logo),
                    "Download Desk Manager",
                    Modifier.size(30.dp),
                )
            }
            Row(
                Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    title,
                    fontWeight = FontWeight.ExtraBold,
                    fontSize = 19.sp,
                    color = Ui.Ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (badge != null) {
                    Text(
                        badge,
                        color = Color.White,
                        fontWeight = FontWeight.ExtraBold,
                        fontSize = 11.sp,
                        modifier = Modifier
                            .clip(RoundedCornerShape(7.dp))
                            .background(Ui.Gradient)
                            .padding(horizontal = 6.dp, vertical = 1.dp),
                    )
                }
            }
            actions()
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(Ui.Line))
    }
}

@Composable
fun SquareButton(onClick: () -> Unit, content: @Composable () -> Unit) {
    val shape = RoundedCornerShape(11.dp)
    Box(
        Modifier
            .size(38.dp)
            .clip(shape)
            .background(Ui.Soft)
            .border(1.dp, Ui.Line, shape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { content() }
}

private enum class Tab(val label: String) { All("tab_all"), Running("tab_running"), Done("tab_done"), Torrent("nav_torrent") }

private enum class FormatCat(val key: String, val icon: String) {
    All("tab_all", ""),
    Audio("fmt_audio", "🎵"),
    Video("fmt_video", "🎬"),
    Compressed("fmt_compressed", "🗜"),
    Documents("fmt_documents", "📄"),
    Apps("fmt_apps", "📦"),
    Other("fmt_other", "📁"),
}

private val AUDIO_FMT_EXTS = setOf("mp3", "m4a", "wav", "flac", "ogg", "opus", "aac", "wma", "mka", "amr", "aiff", "mid", "midi")
private val VIDEO_FMT_EXTS = setOf("mp4", "mkv", "webm", "mov", "avi", "flv", "ts", "m4v", "3gp", "wmv", "mpg", "mpeg", "ogv", "rm", "rmvb", "m3u8")
private val ARCHIVE_FMT_EXTS = setOf("zip", "rar", "7z", "tar", "gz", "gzip", "bz2", "xz", "zst", "tgz", "iso", "img", "cab", "arj", "lzh", "ace")
private val DOC_FMT_EXTS = setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "csv", "rtf", "odt", "ods", "odp", "epub", "djvu", "md", "mobi", "chm", "pps")
private val APP_FMT_EXTS = setOf("apk", "xapk", "apkm", "apks", "aab", "exe", "msi", "msu", "dmg", "deb", "rpm", "appimage", "ipa", "bin")

private fun formatCategoryOf(d: Download): FormatCat {
    val ext = d.shownName.substringAfterLast('.', "").lowercase()
        .ifEmpty { d.path.substringAfterLast('.', "").lowercase() }
    return when {
        ext in AUDIO_FMT_EXTS -> FormatCat.Audio
        ext in VIDEO_FMT_EXTS -> FormatCat.Video
        ext in ARCHIVE_FMT_EXTS || (ext.length == 3 && ext[0] == 'r' && ext[1].isDigit() && ext[2].isDigit()) -> FormatCat.Compressed
        ext in DOC_FMT_EXTS -> FormatCat.Documents
        ext in APP_FMT_EXTS -> FormatCat.Apps
        d.category == "Music" -> FormatCat.Audio
        d.category == "Video" -> FormatCat.Video
        d.category == "Compressed" -> FormatCat.Compressed
        d.category == "Documents" -> FormatCat.Documents
        d.category == "Programs" -> FormatCat.Apps
        else -> FormatCat.Other
    }
}

@Composable
private fun DownloadsScreen(
    list: List<Download>,
    torrentsOnly: Boolean,
    onOpenNav: () -> Unit,
    onAddClick: () -> Unit,
    onSettings: () -> Unit,
    onOpenNowPlaying: () -> Unit,
) {
    var tab by remember { mutableStateOf(Tab.All) }
    var formatCat by remember { mutableStateOf(FormatCat.All) }
    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var menu by remember { mutableStateOf(false) }
    val ctx = LocalContext.current
    BackHandler(enabled = searching) { searching = false; query = "" }

    val activeList = list.filter { it.running || it.queued }
    val totalSpeed = activeList.sumOf { it.speed }

    Column(Modifier.fillMaxSize().background(Ui.Page)) {
        // Content area (top of screen -> above unified bottom dock)
        Box(Modifier.weight(1f).fillMaxWidth().statusBarsPadding()) {
            Column(Modifier.fillMaxSize()) {
                if (activeList.isNotEmpty()) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .background(Ui.Card)
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(Ui.Green))
                        Text(
                            L.t("n_running", activeList.size),
                            color = Ui.Label,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f),
                        )
                        if (totalSpeed > 0) {
                            Text(
                                Format.speed(totalSpeed),
                                color = if (Ui.dark) Ui.AccentEnd else Ui.Accent,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.ExtraBold,
                            )
                        }
                    }
                    Box(Modifier.fillMaxWidth().height(1.dp).background(Ui.Line))
                }
                if (WifiOnly.blocked) {
                    Text(
                        "⏸ " + L.t("wifi_banner"),
                        color = if (Ui.dark) Ui.Warn else Color(0xFF8A5A00),
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp,
                        modifier = Modifier
                            .padding(start = 12.dp, end = 12.dp, top = 10.dp)
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (Ui.dark) Color(0xFF2D2414) else Color(0xFFFFF4E0))
                            .border(1.dp, Ui.Warn.copy(alpha = 0.4f), RoundedCornerShape(12.dp))
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                    )
                }
                val grouped = Playlists.grouped()
                val byId = list.associateBy { it.id }
                val baseForTab = list.filter { it.id !in grouped || tab == Tab.Done || query.isNotBlank() }.filter {
                    val inTab = if (torrentsOnly) it.torrent else when (tab) {
                        Tab.All -> true
                        Tab.Running -> it.running || it.queued
                        Tab.Done -> it.completed
                        Tab.Torrent -> it.torrent
                    }
                    inTab && (query.isBlank() || it.name.contains(query.trim(), ignoreCase = true))
                }
                if (!torrentsOnly) {
                    // Row 1: Status filters (All / Running / Done / Torrent)
                    Row(
                        Modifier.horizontalScroll(rememberScrollState()).padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Tab.entries.forEach { t ->
                            val on = t == tab
                            val shape = RoundedCornerShape(18.dp)
                            Text(
                                L.t(t.label),
                                modifier = Modifier
                                    .clip(shape)
                                    .background(if (on) Ui.Gradient else androidx.compose.ui.graphics.SolidColor(Ui.Chip))
                                    .border(1.dp, if (on) Ui.SelectLine else Ui.Line, shape)
                                    .clickable { tab = t }
                                    .padding(horizontal = 14.dp, vertical = 5.dp),
                                color = if (on) Color.White else Ui.Label,
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp,
                            )
                        }
                    }
                    // Row 2: Format categories (All / Audio / Video / Archives / Documents / Apps)
                    val counts = baseForTab.groupingBy { formatCategoryOf(it) }.eachCount()
                    val visibleCats = buildList {
                        add(FormatCat.All)
                        add(FormatCat.Audio)
                        add(FormatCat.Video)
                        add(FormatCat.Compressed)
                        add(FormatCat.Documents)
                        add(FormatCat.Apps)
                        if ((counts[FormatCat.Other] ?: 0) > 0 || formatCat == FormatCat.Other) add(FormatCat.Other)
                    }
                    Row(
                        Modifier.horizontalScroll(rememberScrollState()).padding(start = 12.dp, end = 12.dp, top = 2.dp, bottom = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        visibleCats.forEach { cat ->
                            val on = cat == formatCat
                            val count = if (cat == FormatCat.All) baseForTab.size else (counts[cat] ?: 0)
                            val shape = RoundedCornerShape(15.dp)
                            val label = buildString {
                                if (cat.icon.isNotEmpty()) {
                                    append(cat.icon)
                                    append(' ')
                                }
                                append(L.t(cat.key))
                                if (count > 0) append(" ($count)")
                            }
                            Text(
                                label,
                                modifier = Modifier
                                    .clip(shape)
                                    .background(
                                        if (on) Ui.Select
                                        else Ui.Card
                                    )
                                    .border(1.dp, if (on) Ui.SelectLine else Ui.Line, shape)
                                    .clickable { formatCat = if (on && cat != FormatCat.All) FormatCat.All else cat }
                                    .padding(horizontal = 11.dp, vertical = 5.dp),
                                color = if (on) (if (Ui.dark) Ui.AccentEnd else Ui.Accent) else Ui.Label,
                                fontWeight = if (on) FontWeight.ExtraBold else FontWeight.Bold,
                                fontSize = 12.5.sp,
                            )
                        }
                    }
                }
                if (searching) {
                    Field(query, { query = it }, placeholder = L.t("search_name"), ltr = false, modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
                }
                val showPlaylistCards = !torrentsOnly &&
                    tab != Tab.Done &&
                    tab != Tab.Torrent &&
                    query.isBlank() &&
                    (formatCat == FormatCat.All || formatCat == FormatCat.Video || formatCat == FormatCat.Audio)
                val cards = if (!showPlaylistCards) emptyList()
                else Playlists.groups.filter { g ->
                    tab != Tab.Running || g.preparing > 0 || g.ids.any { byId[it]?.let { d -> d.running || d.queued } == true }
                }
                val shown = if (torrentsOnly || formatCat == FormatCat.All) baseForTab
                else baseForTab.filter { formatCategoryOf(it) == formatCat }
                if (shown.isEmpty() && cards.isEmpty()) {
                    Box(Modifier.weight(1f).fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Image(painterResource(R.drawable.ic_ddm_logo), null, Modifier.size(64.dp))
                            Text(
                                if (torrentsOnly) L.t("empty_torrent") else L.t("empty"),
                                color = Ui.Muted,
                                textAlign = TextAlign.Center,
                                fontSize = 15.sp,
                            )
                        }
                    }
                } else {
                    LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(top = 4.dp, bottom = 92.dp)) {
                        items(cards, key = { it.id }) { g -> PlaylistCard(g, byId) }
                        items(shown, key = { it.id }) { d -> DownloadRow(d, onOpenNowPlaying) }
                    }
                }
            }

            // Floating + button neatly docked above the bottom bar
            Box(
                Modifier
                    .align(Alignment.BottomEnd)
                    .padding(18.dp)
                    .size(58.dp)
                    .shadow(10.dp, RoundedCornerShape(17.dp), ambientColor = Ui.Accent, spotColor = Ui.Accent)
                    .clip(RoundedCornerShape(17.dp))
                    .background(Ui.Gradient)
                    .border(1.dp, Color(0x44FFFFFF), RoundedCornerShape(17.dp))
                    .clickable(onClick = onAddClick),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Filled.Add, L.t("new_dl"), tint = Color.White, modifier = Modifier.size(28.dp))
            }
        }

        // Persistent Audio Mini-Player above BottomDock when audio is active
        AudioMiniPlayer(onOpen = onOpenNowPlaying)

        // Unified bottom dock with switcher button pinned on the physical left
        BottomDock(
            title = if (torrentsOnly) L.t("nav_torrent") else "DDM",
            showLogo = true,
            badge = if (torrentsOnly) null else "V3",
            onOpenNav = onOpenNav,
        ) {
            val wifiShape = RoundedCornerShape(11.dp)
            Box(
                modifier = Modifier
                    .height(38.dp)
                    .clip(wifiShape)
                    .background(if (WifiOnly.on) Ui.Gradient else androidx.compose.ui.graphics.SolidColor(Ui.Soft))
                    .border(1.dp, if (WifiOnly.on) Ui.SelectLine else Ui.Line, wifiShape)
                    .clickable {
                        WifiOnly.set(!WifiOnly.on)
                        Toast.makeText(ctx, if (WifiOnly.on) L.t("wifi_on_toast") else L.t("wifi_off_toast"), Toast.LENGTH_SHORT).show()
                    }
                    .padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "Wi-Fi",
                    color = if (WifiOnly.on) Color.White else Ui.Label,
                    fontWeight = FontWeight.ExtraBold,
                    fontSize = 12.sp,
                )
            }
            SquareButton({ searching = !searching; if (!searching) query = "" }) {
                Icon(Icons.Filled.Search, L.t("search_name"), tint = if (searching) Ui.AccentEnd else Ui.Ink, modifier = Modifier.size(19.dp))
            }
            Box {
                SquareButton({ menu = true }) {
                    Icon(Icons.Filled.Settings, L.t("nav_settings"), tint = Ui.Ink, modifier = Modifier.size(19.dp))
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, containerColor = Ui.Card) {
                    DropdownMenuItem(text = { Text(L.t("resume_all"), color = Ui.Ink) }, onClick = {
                        menu = false
                        Engine.startAll()
                        DownloadService.start(ctx)
                    })
                    DropdownMenuItem(text = { Text(L.t("pause_all"), color = Ui.Ink) }, onClick = { menu = false; Engine.pauseAll() })
                    DropdownMenuItem(text = { Text(L.t("nav_settings"), color = Ui.Ink) }, onClick = { menu = false; onSettings() })
                }
            }
        }
    }
}

fun clipboardLink(ctx: Context): String? {
    val cm = ctx.getSystemService(ClipboardManager::class.java) ?: return null
    val clip = try { cm.primaryClip } catch (_: Exception) { null } ?: return null
    if (clip.itemCount == 0) return null
    return Files.findLink(clip.getItemAt(0).coerceToText(ctx)?.toString())
}

fun kindName(category: String): String = L.t("cat_" + category).let { if (it.startsWith("cat_")) L.t("cat_General") else it }

private fun statusText(d: Download): String = d.clip?.let { "✂ $it · " }.orEmpty() + when {
    WifiOnly.waits(d) -> L.t("wifi_waiting") + if (d.done > 0) " · " + Format.progressLine(d.done, d.total, 0, null) else ""
    d.waiting -> L.t("st_waiting_net")
    d.completed -> "${Format.size(d.total ?: d.done)} · ${kindName(d.category)}"
    d.failed -> d.error?.takeIf { it.isNotBlank() } ?: L.t("st_failed")
    d.status == "Downloading" && d.torrent ->
        listOfNotNull(L.t("nav_torrent"), L.t("sources", d.connections).takeIf { d.connections > 0 }, Format.speed(d.speed).takeIf { d.speed > 0 })
            .joinToString(" · ")
    d.status == "Downloading" && d.clip != null && (d.total ?: 0L) <= 0L ->
        "${(d.fraction * 100).toInt()}% · " + Format.progressLine(d.done, null, d.speed, null)
    d.status == "Downloading" -> Format.progressLine(d.done, d.total, d.speed, d.eta)
    d.status == "Connecting" -> L.t("st_connecting")
    d.status == "Queued" -> L.t("st_queued")
    d.status == "Assembling" -> L.t("st_assembling")
    else -> if (d.done > 0) Format.progressLine(d.done, d.total, 0, null) else L.t("st_paused")
}

private fun statusBadge(d: Download): Pair<String, Color> = when {
    d.completed -> L.t("st_done") to Ui.Green
    d.failed -> L.t("st_failed") to Ui.Red
    WifiOnly.waits(d) || d.waiting -> L.t("wifi_waiting") to Ui.Warn
    d.running -> "${(d.progress * 100).toInt().coerceIn(0, 100)}%" to (if (Ui.dark) Ui.AccentEnd else Ui.Accent)
    d.queued -> L.t("st_queued") to Ui.Warn
    else -> L.t("st_paused") to Ui.Muted
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DownloadRow(d: Download, onOpenNowPlaying: () -> Unit) {
    val ctx = LocalContext.current
    var menu by remember { mutableStateOf(false) }
    val ext = d.path.substringAfterLast('.', "").lowercase()
    fun openExternal() {
        val i = Files.openIntent(ctx, d.path)
        if (i == null) {
            Toast.makeText(ctx, L.t("file_missing"), Toast.LENGTH_SHORT).show()
            return
        }
        try {
            ctx.startActivity(Intent.createChooser(i, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            Toast.makeText(ctx, L.t("no_app"), Toast.LENGTH_SHORT).show()
        }
    }
    fun open() {
        if (ext in VideoStore.VIDEO_EXTS && VideoStore.openFile(ctx, d.path)) return
        if (ext in AudioEngine.AUDIO_EXTS && AudioEngine.playFile(ctx, d.path)) {
            onOpenNowPlaying()
            return
        }
        openExternal()
    }
    fun resume() {
        if (WifiOnly.blocked) {
            Toast.makeText(ctx, L.t("wifi_banner"), Toast.LENGTH_SHORT).show()
            WifiOnly.hold(d.id)
            return
        }
        if (d.failed) Engine.restart(d.id) else Engine.start(d.id)
        DownloadService.start(ctx)
    }
    val cardShape = RoundedCornerShape(16.dp)
    val borderColor = if (d.running) Ui.SelectLine.copy(alpha = 0.55f) else Ui.Line
    Box(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 5.dp)
            .clip(cardShape)
            .background(Ui.Card)
            .border(1.dp, borderColor, cardShape)
            .combinedClickable(onClick = { if (d.completed) open() else { menu = true } }, onLongClick = { menu = true }),
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            FileTypeBadge(d, size = 46.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        d.shownName,
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp,
                        color = Ui.Ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = TextStyle(textDirection = TextDirection.Content),
                        modifier = Modifier.weight(1f),
                    )
                    val (pillText, pillColor) = statusBadge(d)
                    Text(
                        pillText,
                        color = pillColor,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.ExtraBold,
                        maxLines = 1,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(pillColor.copy(alpha = if (Ui.dark) 0.16f else 0.12f))
                            .border(0.7.dp, pillColor.copy(alpha = 0.35f), RoundedCornerShape(8.dp))
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                    )
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    statusText(d),
                    color = if (d.failed) Ui.Red else Ui.Muted,
                    fontSize = 12.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(7.dp))
                ProgressBar(d)
            }
            Spacer(Modifier.width(10.dp))
            SquareButton({
                when {
                    d.running || d.queued -> Engine.pause(d.id)
                    d.completed -> open()
                    else -> resume()
                }
            }) {
                when {
                    d.running || d.queued -> PauseGlyph()
                    d.completed -> Text("↗", fontSize = 18.sp, color = Ui.Green, fontWeight = FontWeight.ExtraBold)
                    d.failed -> Icon(Icons.Filled.Refresh, L.t("retry"), tint = Ui.Red, modifier = Modifier.size(19.dp))
                    else -> Icon(Icons.Filled.PlayArrow, L.t("resume"), tint = Ui.AccentEnd, modifier = Modifier.size(21.dp))
                }
            }
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, containerColor = Ui.Card) {
            if (d.completed) DropdownMenuItem(text = { Text(L.t("open"), color = Ui.Ink) }, onClick = { menu = false; open() })
            if (d.completed && (ext in VideoStore.VIDEO_EXTS || ext in AudioEngine.AUDIO_EXTS)) {
                DropdownMenuItem(text = { Text(L.t("open_external"), color = Ui.Ink) }, onClick = { menu = false; openExternal() })
            }
            if (d.running || d.queued) DropdownMenuItem(text = { Text(L.t("pause"), color = Ui.Ink) }, onClick = { menu = false; Engine.pause(d.id) })
            if (d.paused) DropdownMenuItem(text = { Text(L.t("resume"), color = Ui.Ink) }, onClick = { menu = false; resume() })
            if (d.failed || d.completed) DropdownMenuItem(text = { Text(L.t("download_again"), color = Ui.Ink) }, onClick = {
                menu = false
                Engine.restart(d.id)
                DownloadService.start(ctx)
            })
            if (d.failed && d.error != null) DropdownMenuItem(text = { Text(L.t("reason", d.error), fontSize = 13.sp, color = Ui.Muted) }, onClick = { menu = false })
            if (d.completed) DropdownMenuItem(text = { Text(L.t("share"), color = Ui.Ink) }, onClick = {
                menu = false
                if (!FileActions.share(ctx, d.path)) Toast.makeText(ctx, L.t("file_missing"), Toast.LENGTH_SHORT).show()
            })
            DropdownMenuItem(text = { Text(L.t("remove"), color = Ui.Ink) }, onClick = { menu = false; Engine.remove(d.id, false) })
            DropdownMenuItem(text = { Text(L.t("remove_file"), color = Ui.Red) }, onClick = { menu = false; Engine.remove(d.id, true) })
        }
    }
}

@Composable
private fun ProgressBar(d: Download) {
    val unknown = (d.running && (d.total == null || d.total == 0L) && d.fraction <= 0f) || d.status == "Connecting"
    Box(
        Modifier
            .fillMaxWidth()
            .height(6.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(Ui.Track)
            .border(0.5.dp, Ui.Line.copy(alpha = 0.6f), RoundedCornerShape(4.dp)),
    ) {
        val frac = if (unknown) 0.18f else d.progress
        if (frac > 0f) {
            val fill = when {
                d.completed -> Modifier.background(Ui.OkBar)
                d.failed -> Modifier.background(Ui.Red)
                d.running || d.queued -> Modifier.background(Ui.Bar)
                else -> Modifier.background(Ui.Muted.copy(alpha = 0.65f))
            }
            Box(
                Modifier
                    .fillMaxWidth(frac)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(4.dp))
                    .then(fill),
            )
        }
    }
}

@Composable
private fun PauseGlyph() {
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(Modifier.size(width = 4.dp, height = 14.dp).background(Ui.Warn, RoundedCornerShape(1.5.dp)))
        Box(Modifier.size(width = 4.dp, height = 14.dp).background(Ui.Warn, RoundedCornerShape(1.5.dp)))
    }
}

/** A crisp dark-slate/light-slate text field matching PC input-bg & line tokens. */
@Composable
fun Field(
    value: String,
    onChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    ltr: Boolean = true,
    readOnly: Boolean = false,
    trailing: @Composable (() -> Unit)? = null,
) {
    Row(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(if (readOnly) Ui.Soft else Ui.Field)
            .border(1.dp, Ui.FieldLine, RoundedCornerShape(12.dp))
            .padding(start = 12.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f).padding(vertical = 11.dp)) {
            if (value.isEmpty() && placeholder.isNotEmpty()) Text(placeholder, color = Ui.Muted, fontSize = 15.sp)
            BasicTextField(
                value = value,
                onValueChange = onChange,
                singleLine = true,
                readOnly = readOnly,
                enabled = !readOnly,
                textStyle = TextStyle(
                    fontSize = 15.sp, color = if (readOnly) Ui.Muted else Ui.Ink, fontFamily = Ui.Cairo,
                    textDirection = if (ltr) TextDirection.Ltr else TextDirection.Content,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        trailing?.invoke()
    }
}

@Composable
private fun SettingsScreen(
    onShield: () -> Unit,
    onAbout: () -> Unit,
    onHistory: () -> Unit,
    onOpenNav: () -> Unit,
    onBgPlayChanged: () -> Unit,
) {
    val ctx = LocalContext.current
    var ytdlp by remember { mutableStateOf("…") }
    LaunchedEffect(Unit) {
        ytdlp = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { Video.ytdlpVersion() }
    }
    var st by remember { mutableStateOf(Folders.settings()) }
    fun save(dir: String? = null, cat: Boolean = st.optBoolean("categoryFolders", true), conn: Int = st.optInt("connections", 8), max: Int = st.optInt("maxActive", 0)) {
        val err = Engine.setSettings(dir, cat, conn, max)
        if (err != null) Toast.makeText(ctx, L.t("not_saved", err), Toast.LENGTH_LONG).show()
        st = Folders.settings()
    }
    Column(Modifier.fillMaxSize().background(Ui.Page)) {
        Column(
            Modifier
                .weight(1f)
                .statusBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(Modifier.clickable(onClick = onShield)) {
                SettingCard("🛡", Color(0xFF22C55E), Color(0xFF16A34A), L.t("adblock_browser"), L.t("adblock_browser_sub", "%,d".format(Shield.adsBlocked)))
            }
            LanguageCard()
            AppearanceCard()
            Box(Modifier.clickable { Folders.pick(ctx) { save(dir = it) } }) {
                SettingCard("📁", Color(0xFFF59E0B), Color(0xFFD97706), L.t("save_folder_tap"), Folders.show(st.optString("dir")))
            }
            val default = DdmApp.downloadRoot().path
            if (st.optString("dir") != default) {
                Text(
                    L.t("default_folder"),
                    color = Ui.AccentEnd, fontWeight = FontWeight.Bold, fontSize = 13.sp,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable { save(dir = default) }.padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
            OptionCard("🗂", Color(0xFF06B6D4), Color(0xFF0284C7), L.t("cat_folders"), L.t("cat_folders_sub")) {
                androidx.compose.material3.Switch(
                    checked = st.optBoolean("categoryFolders", true),
                    onCheckedChange = { save(cat = it) },
                    colors = androidx.compose.material3.SwitchDefaults.colors(checkedTrackColor = Ui.Accent, checkedThumbColor = Color.White),
                )
            }
            OptionCard("📶", Color(0xFF14B8A6), Color(0xFF0D9488), L.t("wifi_only"), L.t("wifi_only_sub")) {
                androidx.compose.material3.Switch(
                    checked = WifiOnly.on,
                    onCheckedChange = { WifiOnly.set(it) },
                    colors = androidx.compose.material3.SwitchDefaults.colors(checkedTrackColor = Ui.Accent, checkedThumbColor = Color.White),
                )
            }
            FloatingCard()
            Choices("⚡", Color(0xFFF59E0B), Color(0xFFEA580C), L.t("conn_per_file"), listOf(1, 2, 4, 8, 16, 32), st.optInt("connections", 8), { "$it" }) { save(conn = it) }
            Choices("⬇", Color(0xFF3B82F6), Color(0xFF1D4ED8), L.t("at_once"), listOf(1, 2, 3, 5, 0), st.optInt("maxActive", 0), { if (it == 0) L.t("no_limit") else "$it" }) { save(max = it) }
            Box(Modifier.clickable(onClick = onHistory)) {
                SettingCard("🕘", Color(0xFF6366F1), Color(0xFF4F46E5), L.t("history"), L.t("history_sub", Web.history.size) + if (L.rtl) " ‹" else " ›")
            }
            OptionCard("🖥", Color(0xFF64748B), Color(0xFF475569), L.t("desktop_default"), L.t("desktop_default_sub")) {
                androidx.compose.material3.Switch(
                    checked = Web.desktopDefault,
                    onCheckedChange = { Web.pickDesktopDefault(it) },
                    colors = androidx.compose.material3.SwitchDefaults.colors(checkedTrackColor = Ui.Accent, checkedThumbColor = Color.White),
                )
            }
            OptionCard("🎧", Color(0xFF10B981), Color(0xFF059669), L.t("bg_play"), L.t("bg_play_sub")) {
                androidx.compose.material3.Switch(
                    checked = Web.bgPlay,
                    onCheckedChange = { Web.pickBgPlay(it); onBgPlayChanged() },
                    colors = androidx.compose.material3.SwitchDefaults.colors(checkedTrackColor = Ui.Green, checkedThumbColor = Color.White),
                )
            }
            UpdateCard()
            SettingCard("🎬", Color(0xFFEF4444), Color(0xFFDC2626), L.t("videos"), "yt-dlp $ytdlp")
            Box(Modifier.clickable(onClick = onAbout)) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(Ui.Card)
                        .border(1.dp, Ui.Line, RoundedCornerShape(16.dp))
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Image(painterResource(R.drawable.ic_ddm_logo), null, Modifier.size(44.dp))
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(L.t("about"), fontWeight = FontWeight.Bold, fontSize = 16.sp, color = Ui.Ink)
                        Text(L.t("about_sub") + if (L.rtl) " ‹" else " ›", color = Ui.Muted, fontSize = 13.sp)
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
        BottomDock(L.t("nav_settings"), showLogo = true, onOpenNav = onOpenNav)
    }
}

@Composable
private fun UpdateBanner() {
    val ctx = LocalContext.current
    val s = Updater.state
    if (s !is Updater.State.Ready) return
    Row(
        Modifier
            .fillMaxWidth()
            .background(Ui.Gradient)
            .statusBarsPadding()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("⬆ " + L.t("upd_ready", s.version), color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp, modifier = Modifier.weight(1f))
        Text(
            L.t("upd_install"),
            color = Ui.Accent, fontWeight = FontWeight.ExtraBold, fontSize = 14.sp,
            modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(Color.White).clickable { Updater.install(ctx, s.apk, s.version) }
                .padding(horizontal = 12.dp, vertical = 6.dp),
        )
    }
}

@Composable
private fun UpdateCard() {
    val ctx = LocalContext.current
    val s = Updater.state
    val line = when (s) {
        Updater.State.Idle -> L.t("version", Updater.current(ctx))
        Updater.State.Checking -> L.t("upd_checking")
        is Updater.State.Latest -> L.t("upd_latest", s.version)
        is Updater.State.Downloading -> L.t("upd_downloading", s.version, if (s.permille >= 0) "${s.permille / 10}%" else "")
        is Updater.State.Ready -> L.t("upd_ready", s.version)
        Updater.State.Installing -> L.t("upd_installing")
        is Updater.State.Failed -> L.t("upd_failed", s.why)
    }
    OptionCard("⬆", Color(0xFF22C55E), Color(0xFF15803D), L.t("upd_title"), line) {
        val busy = s is Updater.State.Checking || s is Updater.State.Downloading || s is Updater.State.Installing
        Text(
            if (s is Updater.State.Ready) L.t("upd_install") else L.t("upd_check"),
            color = if (busy) Ui.Muted else Ui.AccentEnd, fontWeight = FontWeight.ExtraBold, fontSize = 14.sp,
            modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(enabled = !busy) { Updater.check(ctx) }.padding(8.dp),
        )
    }
}

@Composable
private fun AppearanceCard() {
    val cardShape = RoundedCornerShape(16.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(Ui.Card)
            .border(1.dp, Ui.Line, cardShape)
            .padding(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SquircleBadge(Color(0xFF8B5CF6), Color(0xFF6D28D9)) { Text("🎨", fontSize = 20.sp) }
            Spacer(Modifier.width(12.dp))
            Text(L.t("appearance"), fontWeight = FontWeight.Bold, fontSize = 16.sp, color = Ui.Ink)
        }
        Spacer(Modifier.height(10.dp))
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("theme_system", "theme_light", "theme_dark").forEachIndexed { i, key ->
                val on = Ui.mode == i
                val chipShape = RoundedCornerShape(18.dp)
                Text(
                    L.t(key),
                    modifier = Modifier
                        .clip(chipShape)
                        .background(if (on) Ui.Gradient else androidx.compose.ui.graphics.SolidColor(Ui.Chip))
                        .border(1.dp, if (on) Ui.SelectLine else Ui.Line, chipShape)
                        .clickable { Ui.pickMode(i) }
                        .padding(horizontal = 15.dp, vertical = 5.dp),
                    color = if (on) Color.White else Ui.Label,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp,
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        Text(L.t("accent"), color = Ui.Label, fontWeight = FontWeight.Bold, fontSize = 13.sp)
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Ui.ACCENTS.forEachIndexed { i, (a, b) ->
                val on = Ui.accent == i
                Box(
                    Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(Brush.linearGradient(listOf(Color(a), Color(b))))
                        .then(if (on) Modifier.border(2.dp, Color.White, CircleShape) else Modifier)
                        .clickable { Ui.pickAccent(i) },
                    contentAlignment = Alignment.Center,
                ) { if (on) Text("✓", color = Color.White, fontWeight = FontWeight.ExtraBold, fontSize = 17.sp) }
            }
        }
    }
}

@Composable
private fun LanguageCard() {
    val ctx = LocalContext.current
    val cardShape = RoundedCornerShape(16.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(Ui.Card)
            .border(1.dp, Ui.Line, cardShape)
            .padding(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SquircleBadge(Color(0xFF3B82F6), Color(0xFF1D4ED8)) { Text("🌍", fontSize = 20.sp) }
            Spacer(Modifier.width(12.dp))
            Text(L.t("language"), fontWeight = FontWeight.Bold, fontSize = 16.sp, color = Ui.Ink)
        }
        Spacer(Modifier.height(10.dp))
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            L.NAMES.forEach { (code, name) ->
                val on = code == L.lang
                val chipShape = RoundedCornerShape(18.dp)
                Text(
                    name,
                    modifier = Modifier
                        .clip(chipShape)
                        .background(if (on) Ui.Gradient else androidx.compose.ui.graphics.SolidColor(Ui.Chip))
                        .border(1.dp, if (on) Ui.SelectLine else Ui.Line, chipShape)
                        .clickable { L.set(ctx, code) }
                        .padding(horizontal = 15.dp, vertical = 5.dp),
                    color = if (on) Color.White else Ui.Label,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp,
                )
            }
        }
    }
}

@Composable
private fun OptionCard(icon: String, topColor: Color, botColor: Color, title: String, sub: String, end: @Composable () -> Unit) {
    val cardShape = RoundedCornerShape(16.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(Ui.Card)
            .border(1.dp, Ui.Line, cardShape)
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SquircleBadge(topColor, botColor) { Text(icon, fontSize = 20.sp, color = Color.White, fontWeight = FontWeight.ExtraBold) }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Bold, fontSize = 16.sp, color = Ui.Ink)
            Text(sub, color = Ui.Muted, fontSize = 13.sp)
        }
        end()
    }
}

@Composable
private fun Choices(icon: String, topColor: Color, botColor: Color, title: String, values: List<Int>, now: Int, label: (Int) -> String, onPick: (Int) -> Unit) {
    val cardShape = RoundedCornerShape(16.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(Ui.Card)
            .border(1.dp, Ui.Line, cardShape)
            .padding(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SquircleBadge(topColor, botColor) { Text(icon, fontSize = 20.sp, color = Color.White, fontWeight = FontWeight.ExtraBold) }
            Spacer(Modifier.width(12.dp))
            Text(title, fontWeight = FontWeight.Bold, fontSize = 16.sp, color = Ui.Ink)
        }
        Spacer(Modifier.height(10.dp))
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            values.forEach { v ->
                val on = v == now
                val chipShape = RoundedCornerShape(18.dp)
                Text(
                    label(v),
                    modifier = Modifier
                        .clip(chipShape)
                        .background(if (on) Ui.Gradient else androidx.compose.ui.graphics.SolidColor(Ui.Chip))
                        .border(1.dp, if (on) Ui.SelectLine else Ui.Line, chipShape)
                        .clickable { onPick(v) }
                        .padding(horizontal = 15.dp, vertical = 5.dp),
                    color = if (on) Color.White else Ui.Label,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp,
                )
            }
        }
    }
}

@Composable
private fun SettingCard(icon: String, topColor: Color, botColor: Color, title: String, sub: String) {
    val cardShape = RoundedCornerShape(16.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(Ui.Card)
            .border(1.dp, Ui.Line, cardShape)
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SquircleBadge(topColor, botColor) { Text(icon, fontSize = 20.sp, color = Color.White, fontWeight = FontWeight.ExtraBold) }
        Spacer(Modifier.width(12.dp))
        Column {
            Text(title, fontWeight = FontWeight.Bold, fontSize = 16.sp, color = Ui.Ink)
            Text(sub, color = Ui.Muted, fontSize = 13.sp)
        }
    }
}

@Composable
private fun FloatingCard() {
    val ctx = LocalContext.current
    var allowed by remember { mutableStateOf(Bubble.allowed(ctx)) }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_RESUME) allowed = Bubble.allowed(ctx)
        }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }
    val sub = when {
        !Web.floating -> L.t("floating_sub")
        allowed -> L.t("floating_sub")
        else -> L.t("floating_allow")
    }
    Box(Modifier.clickable(enabled = Web.floating && !allowed) { Bubble.askPermission(ctx) }) {
        OptionCard("🫧", Color(0xFF38BDF8), Color(0xFF2563EB), L.t("floating"), sub) {
            androidx.compose.material3.Switch(
                checked = Web.floating,
                onCheckedChange = {
                    Web.pickFloating(it)
                    if (it && !Bubble.allowed(ctx)) Bubble.askPermission(ctx)
                },
                colors = androidx.compose.material3.SwitchDefaults.colors(checkedTrackColor = Ui.Accent, checkedThumbColor = Color.White),
            )
        }
    }
}

/** A shared link to open in the browser (a web page, not a file). */
const val EXTRA_BROWSE = "com.sabou.ddm.BROWSE"
private const val BROWSE = "browse:"
