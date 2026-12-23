package com.sabou.ddm

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat

private enum class AudioTab(val key: String) {
    Tracks("audio_tracks"),
    Playlists("audio_playlists"),
    Favorites("audio_favorites"),
    Folders("audio_folders"),
}

private enum class AudioSort(val key: String) {
    Recent("sort_recent"),
    Title("sort_name"),
    Artist("sort_artist"),
    Duration("sort_duration"),
}

@Composable
fun AudioScreen(
    onOpenNav: () -> Unit,
    onOpenNowPlaying: () -> Unit,
) {
    val ctx = LocalContext.current
    var tab by remember { mutableStateOf(AudioTab.Tracks) }
    var sort by remember { mutableStateOf(AudioSort.Recent) }
    var sortMenu by remember { mutableStateOf(false) }
    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var openedPlaylistId by remember { mutableStateOf<String?>(null) }
    var openedFolder by remember { mutableStateOf<String?>(null) }
    var creatingPlaylist by remember { mutableStateOf(false) }
    var renamingPlaylist by remember { mutableStateOf<AudioPlaylist?>(null) }
    var addingToPlaylistTrack by remember { mutableStateOf<AudioTrack?>(null) }
    var pickingTracksForPlaylist by remember { mutableStateOf<AudioPlaylist?>(null) }

    val audioPerm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE
    var hasPerm by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(ctx, audioPerm) == PackageManager.PERMISSION_GRANTED)
    }
    val askPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        hasPerm = ok
        AudioEngine.scan(ctx)
    }

    LaunchedEffect(Unit) {
        if (AudioEngine.library.isEmpty()) AudioEngine.scan(ctx)
    }

    BackHandler(enabled = openedPlaylistId != null) { openedPlaylistId = null }
    BackHandler(enabled = openedFolder != null) { openedFolder = null }
    BackHandler(enabled = searching) { searching = false; query = "" }

    val allTracks = remember(AudioEngine.library.size, sort, query) {
        val base = AudioEngine.library.filter {
            query.isBlank() ||
                it.title.contains(query.trim(), true) ||
                it.artist.contains(query.trim(), true) ||
                it.album.contains(query.trim(), true)
        }
        when (sort) {
            AudioSort.Recent -> base.sortedByDescending { it.dateAdded }
            AudioSort.Title -> base.sortedBy { it.title.lowercase() }
            AudioSort.Artist -> base.sortedBy { it.artist.lowercase() }
            AudioSort.Duration -> base.sortedByDescending { it.durationMs }
        }
    }

    val openedPlaylist = openedPlaylistId?.let { id -> AudioEngine.playlists.firstOrNull { it.id == id } }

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
                            .clickable { askPerm.launch(audioPerm) }
                            .padding(horizontal = 14.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text("🎵", fontSize = 20.sp)
                        Column(Modifier.weight(1f)) {
                            Text(L.t("audio_perm_title"), color = Ui.Ink, fontWeight = FontWeight.ExtraBold, fontSize = 14.sp)
                            Text(L.t("audio_perm_sub"), color = Ui.Muted, fontSize = 12.sp)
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

                // Sub-navigation chips or opened Playlist / Folder header
                if (openedPlaylist != null) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .background(Ui.Card)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        SquareButton({ openedPlaylistId = null }) {
                            Text(if (L.rtl) "→" else "←", color = Ui.Ink, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                        }
                        Column(Modifier.weight(1f)) {
                            Text(openedPlaylist.name, color = Ui.Ink, fontWeight = FontWeight.ExtraBold, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(L.t("n_tracks", openedPlaylist.trackUris.size), color = Ui.Muted, fontSize = 12.sp)
                        }
                        SquareButton({ pickingTracksForPlaylist = openedPlaylist }) {
                            Icon(Icons.Filled.Add, L.t("add_tracks"), tint = Ui.AccentEnd, modifier = Modifier.size(20.dp))
                        }
                    }
                    Box(Modifier.fillMaxWidth().height(1.dp).background(Ui.Line))
                } else if (openedFolder != null) {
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
                        AudioTab.entries.forEach { t ->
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
                        placeholder = L.t("search_audio"),
                        ltr = false,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }

                when {
                    openedPlaylist != null -> {
                        val tracks = AudioEngine.tracksForPlaylist(openedPlaylist)
                        QuickPlayHeader(tracks, onAddMore = { pickingTracksForPlaylist = openedPlaylist })
                        if (tracks.isEmpty()) {
                            EmptyMediaBox("🎵", L.t("empty_playlist"))
                        } else {
                            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 16.dp)) {
                                itemsIndexed(tracks, key = { idx, t -> "${openedPlaylist.id}_${idx}_${t.uri}" }) { idx, track ->
                                    AudioTrackRow(
                                        track = track,
                                        active = AudioEngine.currentTrack?.uri == track.uri,
                                        onPlay = {
                                            AudioEngine.playQueue(tracks, idx)
                                            onOpenNowPlaying()
                                        },
                                        onAddPlaylist = { addingToPlaylistTrack = track },
                                        onMoveUp = if (idx > 0) ({ AudioEngine.moveTrackInPlaylist(openedPlaylist.id, idx, idx - 1) }) else null,
                                        onMoveDown = if (idx < tracks.lastIndex) ({ AudioEngine.moveTrackInPlaylist(openedPlaylist.id, idx, idx + 1) }) else null,
                                        onRemoveFromPlaylist = { AudioEngine.removeTrackFromPlaylist(openedPlaylist.id, track.uri) },
                                    )
                                }
                            }
                        }
                    }
                    openedFolder != null -> {
                        val tracks = allTracks.filter { it.folder == openedFolder }
                        QuickPlayHeader(tracks)
                        if (tracks.isEmpty()) {
                            EmptyMediaBox("🎵", L.t("no_audio"))
                        } else {
                            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 16.dp)) {
                                itemsIndexed(tracks, key = { _, t -> t.uri }) { idx, track ->
                                    AudioTrackRow(
                                        track = track,
                                        active = AudioEngine.currentTrack?.uri == track.uri,
                                        onPlay = {
                                            AudioEngine.playQueue(tracks, idx)
                                            onOpenNowPlaying()
                                        },
                                        onAddPlaylist = { addingToPlaylistTrack = track },
                                    )
                                }
                            }
                        }
                    }
                    tab == AudioTab.Tracks -> {
                        QuickPlayHeader(allTracks)
                        if (allTracks.isEmpty()) {
                            EmptyMediaBox("🎵", if (AudioEngine.scanning) L.t("scanning_media") else L.t("no_audio"))
                        } else {
                            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 16.dp)) {
                                itemsIndexed(allTracks, key = { _, t -> t.uri }) { idx, track ->
                                    AudioTrackRow(
                                        track = track,
                                        active = AudioEngine.currentTrack?.uri == track.uri,
                                        onPlay = {
                                            AudioEngine.playQueue(allTracks, idx)
                                            onOpenNowPlaying()
                                        },
                                        onAddPlaylist = { addingToPlaylistTrack = track },
                                    )
                                }
                            }
                        }
                    }
                    tab == AudioTab.Favorites -> {
                        val favTracks = allTracks.filter { AudioEngine.isFavorite(it.uri) }
                        QuickPlayHeader(favTracks)
                        if (favTracks.isEmpty()) {
                            EmptyMediaBox("♥", L.t("no_favorites"))
                        } else {
                            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 16.dp)) {
                                itemsIndexed(favTracks, key = { _, t -> t.uri }) { idx, track ->
                                    AudioTrackRow(
                                        track = track,
                                        active = AudioEngine.currentTrack?.uri == track.uri,
                                        onPlay = {
                                            AudioEngine.playQueue(favTracks, idx)
                                            onOpenNowPlaying()
                                        },
                                        onAddPlaylist = { addingToPlaylistTrack = track },
                                    )
                                }
                            }
                        }
                    }
                    tab == AudioTab.Playlists -> {
                        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            item(key = "create_pl") {
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(16.dp))
                                        .background(Ui.Gradient)
                                        .clickable { creatingPlaylist = true }
                                        .padding(horizontal = 16.dp, vertical = 14.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Box(
                                        Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(Color(0x33FFFFFF)),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(Icons.Filled.Add, null, tint = Color.White, modifier = Modifier.size(24.dp))
                                    }
                                    Column(Modifier.weight(1f)) {
                                        Text(L.t("create_playlist"), color = Color.White, fontWeight = FontWeight.ExtraBold, fontSize = 15.sp)
                                        Text(L.t("create_playlist_sub"), color = Color(0xDDFFFFFF), fontSize = 12.sp)
                                    }
                                }
                            }
                            if (AudioEngine.playlists.isEmpty()) {
                                item(key = "no_pl") {
                                    Text(
                                        L.t("no_playlists"),
                                        color = Ui.Muted,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier.fillMaxWidth().padding(vertical = 28.dp),
                                    )
                                }
                            }
                            items(AudioEngine.playlists, key = { it.id }) { pl ->
                                var menu by remember { mutableStateOf(false) }
                                val plTracks = AudioEngine.tracksForPlaylist(pl)
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(16.dp))
                                        .background(Ui.Card)
                                        .border(1.dp, Ui.Line, RoundedCornerShape(16.dp))
                                        .clickable { openedPlaylistId = pl.id }
                                        .padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    SquircleBadge(Color(0xFFEC4899), Color(0xFF8B5CF6), size = 46.dp, radius = 13.dp) {
                                        Text("♫", color = Color.White, fontSize = 21.sp, fontWeight = FontWeight.ExtraBold)
                                    }
                                    Column(Modifier.weight(1f)) {
                                        Text(pl.name, color = Ui.Ink, fontWeight = FontWeight.ExtraBold, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(L.t("n_tracks", plTracks.size), color = Ui.Muted, fontSize = 12.sp)
                                    }
                                    if (plTracks.isNotEmpty()) {
                                        SquareButton({
                                            AudioEngine.playQueue(plTracks, 0)
                                            onOpenNowPlaying()
                                        }) {
                                            Icon(Icons.Filled.PlayArrow, null, tint = Ui.AccentEnd, modifier = Modifier.size(22.dp))
                                        }
                                    }
                                    Box {
                                        SquareButton({ menu = true }) {
                                            Text("⋮", color = Ui.Ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                                        }
                                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, containerColor = Ui.Card) {
                                            DropdownMenuItem(text = { Text(L.t("add_tracks"), color = Ui.Ink) }, onClick = { menu = false; pickingTracksForPlaylist = pl })
                                            DropdownMenuItem(text = { Text(L.t("rename"), color = Ui.Ink) }, onClick = { menu = false; renamingPlaylist = pl })
                                            DropdownMenuItem(text = { Text(L.t("remove_short"), color = Ui.Red) }, onClick = { menu = false; AudioEngine.deletePlaylist(pl.id) })
                                        }
                                    }
                                }
                            }
                        }
                    }
                    tab == AudioTab.Folders -> {
                        val folders = allTracks.groupBy { it.folder }.entries.sortedByDescending { it.value.size }
                        if (folders.isEmpty()) {
                            EmptyMediaBox("📁", L.t("no_audio"))
                        } else {
                            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                items(folders, key = { it.key }) { (folder, tracks) ->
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
                                        SquircleBadge(Color(0xFFF59E0B), Color(0xFFD97706), size = 46.dp, radius = 13.dp) {
                                            Text("📁", fontSize = 20.sp)
                                        }
                                        Column(Modifier.weight(1f)) {
                                            Text(folder, color = Ui.Ink, fontWeight = FontWeight.ExtraBold, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text(L.t("n_tracks", tracks.size), color = Ui.Muted, fontSize = 12.sp)
                                        }
                                        SquareButton({
                                            AudioEngine.playQueue(tracks, 0)
                                            onOpenNowPlaying()
                                        }) {
                                            Icon(Icons.Filled.PlayArrow, null, tint = Ui.AccentEnd, modifier = Modifier.size(22.dp))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Persistent Mini-Player bar docked above BottomDock
        AudioMiniPlayer(onOpen = onOpenNowPlaying)

        BottomDock(L.t("nav_audio"), showLogo = true, onOpenNav = onOpenNav) {
            SquareButton({ searching = !searching; if (!searching) query = "" }) {
                Icon(Icons.Filled.Search, L.t("search_audio"), tint = if (searching) Ui.AccentEnd else Ui.Ink, modifier = Modifier.size(19.dp))
            }
            Box {
                SquareButton({ sortMenu = true }) {
                    Text("⇅", color = Ui.Ink, fontSize = 17.sp, fontWeight = FontWeight.ExtraBold)
                }
                DropdownMenu(expanded = sortMenu, onDismissRequest = { sortMenu = false }, containerColor = Ui.Card) {
                    AudioSort.entries.forEach { s ->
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
            SquareButton({ AudioEngine.scan(ctx) }) {
                Icon(Icons.Filled.Refresh, L.t("reload"), tint = Ui.Ink, modifier = Modifier.size(19.dp))
            }
        }
    }

    if (creatingPlaylist) {
        PlaylistNameDialog(
            title = L.t("create_playlist"),
            initial = "",
            onDismiss = { creatingPlaylist = false },
            onConfirm = { name ->
                val pl = AudioEngine.createPlaylist(name)
                creatingPlaylist = false
                openedPlaylistId = pl.id
            },
        )
    }

    renamingPlaylist?.let { pl ->
        PlaylistNameDialog(
            title = L.t("rename"),
            initial = pl.name,
            onDismiss = { renamingPlaylist = null },
            onConfirm = { name ->
                AudioEngine.renamePlaylist(pl.id, name)
                renamingPlaylist = null
            },
        )
    }

    addingToPlaylistTrack?.let { tr ->
        AddToPlaylistDialog(
            track = tr,
            onDismiss = { addingToPlaylistTrack = null },
        )
    }

    pickingTracksForPlaylist?.let { pl ->
        PickTracksForPlaylistDialog(
            playlist = pl,
            onDismiss = { pickingTracksForPlaylist = null },
        )
    }
}

@Composable
private fun QuickPlayHeader(tracks: List<AudioTrack>, onAddMore: (() -> Unit)? = null) {
    if (tracks.isEmpty() && onAddMore == null) return
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (tracks.isNotEmpty()) {
            Row(
                Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(Ui.Gradient)
                    .clickable {
                        if (AudioEngine.shuffle) AudioEngine.toggleShuffle()
                        AudioEngine.playQueue(tracks, 0)
                    }
                    .padding(horizontal = 13.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Icon(Icons.Filled.PlayArrow, null, tint = Color.White, modifier = Modifier.size(17.dp))
                Text(L.t("play_all"), color = Color.White, fontWeight = FontWeight.ExtraBold, fontSize = 13.sp)
            }
            Row(
                Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(Ui.Soft)
                    .border(1.dp, Ui.Line, RoundedCornerShape(12.dp))
                    .clickable {
                        if (!AudioEngine.shuffle) AudioEngine.toggleShuffle()
                        AudioEngine.playQueue(tracks, (0 until tracks.size).random())
                    }
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text("🔀", fontSize = 13.sp)
                Text(L.t("shuffle"), color = Ui.Ink, fontWeight = FontWeight.Bold, fontSize = 13.sp)
            }
        }
        Spacer(Modifier.weight(1f))
        Text(L.t("n_tracks", tracks.size), color = Ui.Muted, fontSize = 12.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun EmptyMediaBox(emoji: String, text: String) {
    Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(emoji, fontSize = 48.sp)
            Text(text, color = Ui.Muted, fontSize = 15.sp, textAlign = TextAlign.Center)
        }
    }
}

@Composable
fun TrackArtwork(track: AudioTrack, size: Dp = 48.dp, radius: Dp = 13.dp) {
    var bmp by remember(track.uri) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(track.uri) {
        AudioEngine.loadArt(track) { bmp = it }
    }
    val shape = RoundedCornerShape(radius)
    if (bmp != null) {
        Image(
            bitmap = bmp!!.asImageBitmap(),
            contentDescription = track.title,
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(size).clip(shape).border(0.8.dp, Ui.Line, shape),
        )
    } else {
        val hash = track.title.hashCode()
        val pair = ART_PALETTES[((hash % ART_PALETTES.size) + ART_PALETTES.size) % ART_PALETTES.size]
        SquircleBadge(Color(pair.first), Color(pair.second), size = size, radius = radius) {
            Text("♫", color = Color.White, fontSize = (size.value * 0.44f).sp, fontWeight = FontWeight.ExtraBold)
        }
    }
}

private val ART_PALETTES = listOf(
    0xFFEC4899 to 0xFF8B5CF6,
    0xFF2563EB to 0xFF38BDF8,
    0xFF10B981 to 0xFF14B8A6,
    0xFFF59E0B to 0xFFEF4444,
    0xFF6366F1 to 0xFFA855F7,
    0xFF06B6D4 to 0xFF3B82F6,
)

@Composable
private fun AudioTrackRow(
    track: AudioTrack,
    active: Boolean,
    onPlay: () -> Unit,
    onAddPlaylist: () -> Unit,
    onMoveUp: (() -> Unit)? = null,
    onMoveDown: (() -> Unit)? = null,
    onRemoveFromPlaylist: (() -> Unit)? = null,
) {
    val ctx = LocalContext.current
    var menu by remember { mutableStateOf(false) }
    val fav = AudioEngine.isFavorite(track.uri)
    val cardShape = RoundedCornerShape(15.dp)

    Box(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .clip(cardShape)
            .background(if (active) Ui.Select else Ui.Card)
            .border(1.dp, if (active) Ui.SelectLine else Ui.Line, cardShape)
            .clickable(onClick = onPlay),
    ) {
        Row(Modifier.padding(horizontal = 11.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Box {
                TrackArtwork(track, size = 48.dp, radius = 12.dp)
                if (active && AudioEngine.isPlaying) {
                    Box(
                        Modifier
                            .matchParentSize()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0x77000000)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("ılı", color = Color.White, fontWeight = FontWeight.ExtraBold, fontSize = 18.sp)
                    }
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    track.title,
                    color = if (active) (if (Ui.dark) Ui.AccentEnd else Ui.Accent) else Ui.Ink,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(textDirection = TextDirection.Content),
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    "${track.artist} · ${AudioEngine.formatTime(track.durationMs)}",
                    color = Ui.Muted,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                if (fav) "♥" else "♡",
                color = if (fav) Color(0xFFFB7185) else Ui.Muted,
                fontSize = 19.sp,
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable { AudioEngine.toggleFavorite(track.uri) }
                    .padding(horizontal = 8.dp, vertical = 6.dp),
            )
            Box {
                Text(
                    "⋮",
                    color = Ui.Muted,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable { menu = true }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                )
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, containerColor = Ui.Card) {
                    DropdownMenuItem(text = { Text(L.t("play_next"), color = Ui.Ink) }, onClick = {
                        menu = false
                        AudioEngine.playNextInQueue(track)
                        Toast.makeText(ctx, L.t("added_queue"), Toast.LENGTH_SHORT).show()
                    })
                    DropdownMenuItem(text = { Text(L.t("add_to_queue"), color = Ui.Ink) }, onClick = {
                        menu = false
                        AudioEngine.addToQueue(track)
                        Toast.makeText(ctx, L.t("added_queue"), Toast.LENGTH_SHORT).show()
                    })
                    DropdownMenuItem(text = { Text(L.t("add_to_playlist"), color = Ui.Ink) }, onClick = {
                        menu = false
                        onAddPlaylist()
                    })
                    if (onMoveUp != null) {
                        DropdownMenuItem(text = { Text("▲ " + L.t("move_up"), color = Ui.Ink) }, onClick = { menu = false; onMoveUp() })
                    }
                    if (onMoveDown != null) {
                        DropdownMenuItem(text = { Text("▼ " + L.t("move_down"), color = Ui.Ink) }, onClick = { menu = false; onMoveDown() })
                    }
                    if (onRemoveFromPlaylist != null) {
                        DropdownMenuItem(text = { Text(L.t("remove_from_pl"), color = Ui.Red) }, onClick = { menu = false; onRemoveFromPlaylist() })
                    }
                    if (track.path != null) {
                        DropdownMenuItem(text = { Text(L.t("share"), color = Ui.Ink) }, onClick = {
                            menu = false
                            FileActions.share(ctx, track.path)
                        })
                    }
                }
            }
        }
    }
}

/** Compact persistent Mini-Player docked directly above BottomDock whenever a track is loaded. */
@Composable
fun AudioMiniPlayer(onOpen: () -> Unit) {
    val track = AudioEngine.currentTrack ?: return
    val frac = if (AudioEngine.durationMs > 0L) (AudioEngine.positionMs.toFloat() / AudioEngine.durationMs).coerceIn(0f, 1f) else 0f

    Column(Modifier.fillMaxWidth().background(Ui.Card)) {
        Box(Modifier.fillMaxWidth().height(2.5.dp).background(Ui.Track)) {
            if (frac > 0f) {
                Box(Modifier.fillMaxWidth(frac).fillMaxHeight().background(Ui.Bar))
            }
        }
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onOpen)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            TrackArtwork(track, size = 42.dp, radius = 11.dp)
            Column(Modifier.weight(1f)) {
                Text(
                    track.title,
                    color = Ui.Ink,
                    fontWeight = FontWeight.ExtraBold,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(textDirection = TextDirection.Content),
                )
                Text(
                    track.artist,
                    color = Ui.Muted,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                "⏮",
                fontSize = 17.sp,
                color = Ui.Ink,
                modifier = Modifier.clip(CircleShape).clickable { AudioEngine.previous() }.padding(6.dp),
            )
            Box(
                Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(Ui.Gradient)
                    .clickable { AudioEngine.togglePlayPause() },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    if (AudioEngine.isPlaying) "❚❚" else "▶",
                    color = Color.White,
                    fontSize = if (AudioEngine.isPlaying) 12.sp else 14.sp,
                    fontWeight = FontWeight.ExtraBold,
                )
            }
            Text(
                "⏭",
                fontSize = 17.sp,
                color = Ui.Ink,
                modifier = Modifier.clip(CircleShape).clickable { AudioEngine.next() }.padding(6.dp),
            )
            Text(
                "✕",
                fontSize = 14.sp,
                color = Ui.Muted,
                modifier = Modifier.clip(CircleShape).clickable { AudioEngine.stop() }.padding(6.dp),
            )
        }
    }
}

/** Gorgeous full-screen Now Playing modal with Album Art, SeekBar, EQ, Speed, Sleep Timer, Queue & Playlist actions. */
@Composable
fun NowPlayingSheet(onClose: () -> Unit) {
    val track = AudioEngine.currentTrack
    if (track == null) {
        onClose()
        return
    }
    BackHandler { onClose() }

    var dragging by remember { mutableStateOf(false) }
    var dragPos by remember { mutableFloatStateOf(0f) }
    var showEq by remember { mutableStateOf(false) }
    var showSpeed by remember { mutableStateOf(false) }
    var showSleep by remember { mutableStateOf(false) }
    var showQueue by remember { mutableStateOf(false) }
    var showAddPl by remember { mutableStateOf(false) }

    val dur = AudioEngine.durationMs.coerceAtLeast(1L)
    val shownPos = if (dragging) dragPos.toLong() else AudioEngine.positionMs
    val fav = AudioEngine.isFavorite(track.uri)

    Box(
        Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = if (Ui.dark) listOf(Ui.Accent.copy(alpha = 0.24f), Ui.Page, Ui.Page)
                    else listOf(Ui.Accent.copy(alpha = 0.14f), Ui.Page, Ui.Page)
                )
            )
            .pointerInput(Unit) { detectTapGestures { } },
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Header row
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                SquareButton(onClose) { Text("⌄", color = Ui.Ink, fontSize = 20.sp, fontWeight = FontWeight.ExtraBold) }
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(L.t("now_playing"), color = Ui.Muted, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    if (AudioEngine.sleepRemainingSec > 0) {
                        Text(
                            "🌙 ${AudioEngine.formatTime(AudioEngine.sleepRemainingSec * 1000L)}",
                            color = Ui.AccentEnd,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.ExtraBold,
                        )
                    } else if (AudioEngine.sleepAfterTrack) {
                        Text("🌙 " + L.t("sleep_end_track"), color = Ui.AccentEnd, fontSize = 11.sp, fontWeight = FontWeight.ExtraBold)
                    }
                }
                SquareButton({ showQueue = true }) { Text("☰", color = Ui.Ink, fontSize = 17.sp, fontWeight = FontWeight.Bold) }
            }

            Spacer(Modifier.weight(0.6f))

            // Large rounded Album Art with soft glow
            Box(
                Modifier
                    .size(258.dp)
                    .shadow(24.dp, RoundedCornerShape(28.dp), ambientColor = Ui.Accent, spotColor = Ui.Accent)
                    .clip(RoundedCornerShape(28.dp))
                    .background(Ui.Card)
                    .border(1.5.dp, Ui.SelectLine.copy(alpha = 0.45f), RoundedCornerShape(28.dp)),
                contentAlignment = Alignment.Center,
            ) {
                val bmp = AudioEngine.currentArt
                if (bmp != null) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = track.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    VinylFallbackArt(track.title)
                }
            }

            Spacer(Modifier.weight(0.5f))

            // Track Title, Artist & Favorite Heart
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        track.title,
                        color = Ui.Ink,
                        fontWeight = FontWeight.ExtraBold,
                        fontSize = 20.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        style = TextStyle(textDirection = TextDirection.Content),
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        "${track.artist} · ${track.album}",
                        color = Ui.Muted,
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(10.dp))
                Box(
                    Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(if (fav) Color(0x28FB7185) else Ui.Soft)
                        .clickable { AudioEngine.toggleFavorite(track.uri) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(if (fav) "♥" else "♡", color = if (fav) Color(0xFFFB7185) else Ui.Ink, fontSize = 22.sp)
                }
            }

            Spacer(Modifier.height(14.dp))

            // Seek Slider
            Slider(
                value = shownPos.toFloat().coerceIn(0f, dur.toFloat()),
                onValueChange = {
                    dragging = true
                    dragPos = it
                },
                onValueChangeFinished = {
                    dragging = false
                    AudioEngine.seekTo(dragPos.toLong())
                },
                valueRange = 0f..dur.toFloat(),
                colors = SliderDefaults.colors(
                    thumbColor = Ui.AccentEnd,
                    activeTrackColor = Ui.Accent,
                    inactiveTrackColor = Ui.Track,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(AudioEngine.formatTime(shownPos), color = Ui.Muted, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                Text(AudioEngine.formatTime(dur), color = Ui.Muted, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }

            Spacer(Modifier.height(14.dp))

            // Transport Controls (Shuffle / Prev / Play-Pause / Next / Repeat)
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TransportIcon(
                    glyph = "🔀",
                    active = AudioEngine.shuffle,
                    onClick = { AudioEngine.toggleShuffle() },
                )
                TransportIcon(glyph = "⏮", active = false, size = 24, onClick = { AudioEngine.previous() })
                Box(
                    Modifier
                        .size(68.dp)
                        .shadow(14.dp, CircleShape, ambientColor = Ui.Accent, spotColor = Ui.Accent)
                        .clip(CircleShape)
                        .background(Ui.Gradient)
                        .border(1.5.dp, Color(0x55FFFFFF), CircleShape)
                        .clickable { AudioEngine.togglePlayPause() },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        if (AudioEngine.isPlaying) "❚❚" else "▶",
                        color = Color.White,
                        fontSize = if (AudioEngine.isPlaying) 22.sp else 26.sp,
                        fontWeight = FontWeight.ExtraBold,
                    )
                }
                TransportIcon(glyph = "⏭", active = false, size = 24, onClick = { AudioEngine.next() })
                TransportIcon(
                    glyph = if (AudioEngine.repeatMode == RepeatMode.ONE) "🔂" else "🔁",
                    active = AudioEngine.repeatMode != RepeatMode.OFF,
                    onClick = { AudioEngine.cycleRepeat() },
                )
            }

            Spacer(Modifier.height(20.dp))

            // Quick Feature Pill Row (EQ, Speed, Sleep Timer, + Playlist, -10s/+10s)
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FeatureChip(
                    icon = "🎛",
                    label = L.t("eq_title"),
                    active = AudioEngine.eqEnabled,
                    onClick = { showEq = true },
                )
                FeatureChip(
                    icon = "⚡",
                    label = "${"%.2f".format(AudioEngine.speed).trimEnd('0').trimEnd('.')}x",
                    active = AudioEngine.speed != 1f,
                    onClick = { showSpeed = true },
                )
                FeatureChip(
                    icon = "🌙",
                    label = L.t("sleep_timer"),
                    active = AudioEngine.sleepRemainingSec > 0 || AudioEngine.sleepAfterTrack,
                    onClick = { showSleep = true },
                )
                FeatureChip(
                    icon = "＋",
                    label = L.t("add_to_playlist"),
                    active = false,
                    onClick = { showAddPl = true },
                )
                FeatureChip(icon = "⏪", label = "-10s", active = false, onClick = { AudioEngine.skipBy(-10_000L) })
                FeatureChip(icon = "⏩", label = "+10s", active = false, onClick = { AudioEngine.skipBy(10_000L) })
            }

            Spacer(Modifier.height(10.dp))
        }
    }

    if (showEq) EqualizerDialog(onDismiss = { showEq = false })
    if (showSpeed) SpeedDialog(
        current = AudioEngine.speed,
        values = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f),
        onPick = { AudioEngine.setPlaybackSpeed(it); showSpeed = false },
        onDismiss = { showSpeed = false },
    )
    if (showSleep) SleepTimerDialog(onDismiss = { showSleep = false })
    if (showQueue) QueueDialog(onDismiss = { showQueue = false })
    if (showAddPl) AddToPlaylistDialog(track = track, onDismiss = { showAddPl = false })
}

@Composable
private fun VinylFallbackArt(seed: String) {
    val hash = seed.hashCode()
    val pair = ART_PALETTES[((hash % ART_PALETTES.size) + ART_PALETTES.size) % ART_PALETTES.size]
    Box(
        Modifier
            .fillMaxSize()
            .background(Brush.linearGradient(listOf(Color(pair.first), Color(pair.second)))),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val c = Offset(size.width / 2f, size.height / 2f)
            drawCircle(Color(0x22000000), radius = size.minDimension * 0.42f, center = c)
            drawCircle(Color(0x28FFFFFF), radius = size.minDimension * 0.34f, center = c, style = androidx.compose.ui.graphics.drawscope.Stroke(2f))
            drawCircle(Color(0x22FFFFFF), radius = size.minDimension * 0.25f, center = c, style = androidx.compose.ui.graphics.drawscope.Stroke(2f))
            drawCircle(Color(0x33000000), radius = size.minDimension * 0.14f, center = c)
        }
        Text("♫", color = Color.White, fontSize = 68.sp, fontWeight = FontWeight.ExtraBold)
    }
}

@Composable
private fun TransportIcon(glyph: String, active: Boolean, size: Int = 20, onClick: () -> Unit) {
    Box(
        Modifier
            .size(46.dp)
            .clip(CircleShape)
            .background(if (active) Ui.Accent.copy(alpha = 0.2f) else Color.Transparent)
            .border(if (active) 1.dp else 0.dp, if (active) Ui.SelectLine else Color.Transparent, CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(glyph, fontSize = size.sp, color = if (active) Ui.AccentEnd else Ui.Ink)
    }
}

@Composable
private fun FeatureChip(icon: String, label: String, active: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    Row(
        Modifier
            .clip(shape)
            .background(if (active) Ui.Accent.copy(alpha = 0.22f) else Ui.Card)
            .border(1.dp, if (active) Ui.SelectLine else Ui.Line, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Text(icon, fontSize = 14.sp)
        Text(label, color = if (active) Ui.AccentEnd else Ui.Ink, fontWeight = FontWeight.Bold, fontSize = 12.sp)
    }
}

@Composable
private fun EqualizerDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Ui.Card,
        title = {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("🎛 " + L.t("eq_title"), color = Ui.Ink, fontWeight = FontWeight.ExtraBold, modifier = Modifier.weight(1f))
                Switch(
                    checked = AudioEngine.eqEnabled,
                    onCheckedChange = { AudioEngine.setEqEnabledState(it) },
                    colors = SwitchDefaults.colors(checkedTrackColor = Ui.Accent, checkedThumbColor = Color.White),
                )
            }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    AudioEngine.EQ_PRESETS.forEachIndexed { idx, (key, _) ->
                        val on = AudioEngine.eqPreset == idx
                        Text(
                            L.t(key),
                            color = if (on) Color.White else Ui.Label,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp,
                            modifier = Modifier
                                .clip(RoundedCornerShape(14.dp))
                                .background(if (on) Ui.Gradient else SolidColor(Ui.Chip))
                                .clickable { AudioEngine.selectEqPreset(idx) }
                                .padding(horizontal = 11.dp, vertical = 5.dp),
                        )
                    }
                }
                for (i in 0 until 5) {
                    val v = AudioEngine.eqBands[i]
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(AudioEngine.BAND_LABELS[i], color = Ui.Muted, fontSize = 11.sp, modifier = Modifier.width(46.dp))
                        Slider(
                            value = v.toFloat(),
                            onValueChange = { AudioEngine.setEqBand(i, it.toInt()) },
                            valueRange = -1200f..1200f,
                            colors = SliderDefaults.colors(thumbColor = Ui.AccentEnd, activeTrackColor = Ui.Accent),
                            modifier = Modifier.weight(1f),
                        )
                        Text("${if (v >= 0) "+" else ""}${v / 100}dB", color = Ui.Ink, fontSize = 11.sp, modifier = Modifier.width(40.dp), textAlign = TextAlign.End)
                    }
                }
                HorizontalDivider(color = Ui.Line)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(L.t("bass_boost"), color = Ui.Ink, fontWeight = FontWeight.Bold, fontSize = 13.sp, modifier = Modifier.width(78.dp))
                    Slider(
                        value = AudioEngine.bassStrength.toFloat(),
                        onValueChange = { AudioEngine.setBass(it.toInt()) },
                        valueRange = 0f..1000f,
                        colors = SliderDefaults.colors(thumbColor = Ui.Green, activeTrackColor = Ui.Green),
                        modifier = Modifier.weight(1f),
                    )
                    Text("${AudioEngine.bassStrength / 10}%", color = Ui.Green, fontWeight = FontWeight.Bold, fontSize = 12.sp, modifier = Modifier.width(38.dp), textAlign = TextAlign.End)
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(L.t("done"), color = Ui.AccentEnd, fontWeight = FontWeight.Bold) } },
    )
}

@Composable
private fun SpeedDialog(current: Float, values: List<Float>, onPick: (Float) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Ui.Card,
        title = { Text("⚡ " + L.t("playback_speed"), color = Ui.Ink, fontWeight = FontWeight.ExtraBold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                values.chunked(3).forEach { row ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        row.forEach { spd ->
                            val on = kotlin.math.abs(current - spd) < 0.02f
                            Box(
                                Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(if (on) Ui.Gradient else SolidColor(Ui.Soft))
                                    .border(1.dp, if (on) Ui.SelectLine else Ui.Line, RoundedCornerShape(12.dp))
                                    .clickable { onPick(spd) }
                                    .padding(vertical = 10.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("${spd}x", color = if (on) Color.White else Ui.Ink, fontWeight = FontWeight.ExtraBold, fontSize = 14.sp)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(L.t("cancel"), color = Ui.Muted) } },
    )
}

@Composable
private fun SleepTimerDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Ui.Card,
        title = { Text("🌙 " + L.t("sleep_timer"), color = Ui.Ink, fontWeight = FontWeight.ExtraBold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(0, 10, 15, 30, 45, 60).forEach { mins ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Ui.Soft)
                            .clickable { AudioEngine.setSleepMinutes(mins); onDismiss() }
                            .padding(horizontal = 14.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            if (mins == 0) L.t("sleep_off") else L.t("sleep_mins", mins),
                            color = if (mins == 0) Ui.Red else Ui.Ink,
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp,
                        )
                    }
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Ui.Soft)
                        .clickable { AudioEngine.setSleepEndOfTrack(); onDismiss() }
                        .padding(horizontal = 14.dp, vertical = 11.dp),
                ) {
                    Text(L.t("sleep_end_track"), color = Ui.AccentEnd, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(L.t("cancel"), color = Ui.Muted) } },
    )
}

@Composable
private fun QueueDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Ui.Card,
        title = { Text(L.t("play_queue", AudioEngine.queue.size), color = Ui.Ink, fontWeight = FontWeight.ExtraBold) },
        text = {
            LazyColumn(Modifier.height(320.dp)) {
                itemsIndexed(AudioEngine.queue, key = { idx, t -> "${idx}_${t.uri}" }) { idx, tr ->
                    val active = idx == AudioEngine.currentIndex
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (active) Ui.Select else Color.Transparent)
                            .clickable { AudioEngine.playAt(idx); onDismiss() }
                            .padding(horizontal = 8.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(if (active) "▶" else "${idx + 1}", color = if (active) Ui.AccentEnd else Ui.Muted, fontSize = 12.sp, fontWeight = FontWeight.Bold, modifier = Modifier.width(24.dp))
                        Column(Modifier.weight(1f)) {
                            Text(tr.title, color = Ui.Ink, fontWeight = FontWeight.Bold, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(tr.artist, color = Ui.Muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(L.t("done"), color = Ui.AccentEnd, fontWeight = FontWeight.Bold) } },
    )
}

@Composable
private fun PlaylistNameDialog(title: String, initial: String, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var name by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Ui.Card,
        title = { Text(title, color = Ui.Ink, fontWeight = FontWeight.ExtraBold) },
        text = { Field(name, { name = it }, placeholder = L.t("playlist_name_hint"), ltr = false) },
        confirmButton = {
            TextButton(onClick = { if (name.isNotBlank()) onConfirm(name) }) {
                Text(L.t("done"), color = Ui.AccentEnd, fontWeight = FontWeight.ExtraBold)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(L.t("cancel"), color = Ui.Muted) } },
    )
}

@Composable
private fun AddToPlaylistDialog(track: AudioTrack, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    var newName by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Ui.Card,
        title = { Text(L.t("add_to_playlist"), color = Ui.Ink, fontWeight = FontWeight.ExtraBold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Field(
                    value = newName,
                    onChange = { newName = it },
                    placeholder = L.t("new_playlist"),
                    ltr = false,
                    trailing = {
                        Text(
                            "＋",
                            color = Ui.AccentEnd,
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = 18.sp,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    if (newName.isNotBlank()) {
                                        AudioEngine.createPlaylist(newName, listOf(track.uri))
                                        Toast.makeText(ctx, L.t("added_to_pl"), Toast.LENGTH_SHORT).show()
                                        onDismiss()
                                    }
                                }
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    },
                )
                if (AudioEngine.playlists.isNotEmpty()) {
                    HorizontalDivider(color = Ui.Line)
                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        AudioEngine.playlists.forEach { pl ->
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(Ui.Soft)
                                    .clickable {
                                        AudioEngine.addTrackToPlaylist(pl.id, track.uri)
                                        Toast.makeText(ctx, L.t("added_to_pl"), Toast.LENGTH_SHORT).show()
                                        onDismiss()
                                    }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("♫ ", color = Ui.AccentEnd, fontSize = 15.sp)
                                Text(pl.name, color = Ui.Ink, fontWeight = FontWeight.Bold, fontSize = 14.sp, modifier = Modifier.weight(1f))
                                Text("${pl.trackUris.size}", color = Ui.Muted, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(L.t("cancel"), color = Ui.Muted) } },
    )
}

@Composable
private fun PickTracksForPlaylistDialog(playlist: AudioPlaylist, onDismiss: () -> Unit) {
    val selected = remember(playlist.id) { mutableStateOf(playlist.trackUris.toSet()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Ui.Card,
        title = { Text(L.t("add_tracks"), color = Ui.Ink, fontWeight = FontWeight.ExtraBold) },
        text = {
            LazyColumn(Modifier.height(340.dp)) {
                items(AudioEngine.library, key = { it.uri }) { tr ->
                    val on = tr.uri in selected.value
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (on) Ui.Select else Color.Transparent)
                            .clickable {
                                selected.value = if (on) selected.value - tr.uri else selected.value + tr.uri
                            }
                            .padding(horizontal = 8.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(if (on) "☑" else "☐", color = if (on) Ui.AccentEnd else Ui.Muted, fontSize = 18.sp, modifier = Modifier.width(26.dp))
                        Column(Modifier.weight(1f)) {
                            Text(tr.title, color = Ui.Ink, fontWeight = FontWeight.Bold, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(tr.artist, color = Ui.Muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val chosen = selected.value
                chosen.forEach { AudioEngine.addTrackToPlaylist(playlist.id, it) }
                playlist.trackUris.filterNot { it in chosen }.forEach { AudioEngine.removeTrackFromPlaylist(playlist.id, it) }
                onDismiss()
            }) { Text(L.t("done"), color = Ui.AccentEnd, fontWeight = FontWeight.ExtraBold) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(L.t("cancel"), color = Ui.Muted) } },
    )
}
