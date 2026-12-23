package com.sabou.ddm

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.LruCache
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors

data class AudioTrack(
    val id: Long,
    val uri: String,
    val path: String?,
    val title: String,
    val artist: String,
    val album: String,
    val albumId: Long,
    val durationMs: Long,
    val size: Long,
    val dateAdded: Long,
    val folder: String,
)

data class AudioPlaylist(
    val id: String,
    val name: String,
    val trackUris: List<String>,
    val createdAt: Long,
)

enum class RepeatMode { OFF, ALL, ONE }

/**
 * Full-featured local & downloaded audio playback engine with playlists,
 * favorites, play queue, shuffle/repeat, speed control, sleep timer,
 * 5-band Equalizer + BassBoost, AudioFocus, and MediaPlaybackService sync.
 */
object AudioEngine {
    private lateinit var appCtx: Context
    private lateinit var playlistsFile: File
    private lateinit var favoritesFile: File
    private val io = Executors.newSingleThreadExecutor()
    private val artPool = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())

    private var player: MediaPlayer? = null
    private var equalizer: Equalizer? = null
    private var bassBoost: BassBoost? = null
    private var audioManager: AudioManager? = null
    private var focusRequest: AudioFocusRequest? = null

    val library = mutableStateListOf<AudioTrack>()
    val playlists = mutableStateListOf<AudioPlaylist>()
    val favorites = mutableStateListOf<String>()
    val queue = mutableStateListOf<AudioTrack>()

    var scanning by mutableStateOf(false)
        private set
    var currentIndex by mutableIntStateOf(-1)
        private set
    var currentTrack by mutableStateOf<AudioTrack?>(null)
        private set
    var currentArt by mutableStateOf<Bitmap?>(null)
        private set
    var isPlaying by mutableStateOf(false)
        private set
    var positionMs by mutableLongStateOf(0L)
        private set
    var durationMs by mutableLongStateOf(0L)
        private set
    var shuffle by mutableStateOf(false)
        private set
    var repeatMode by mutableStateOf(RepeatMode.OFF)
        private set
    var speed by mutableFloatStateOf(1f)
        private set

    // Sleep timer state
    var sleepEndAtMs by mutableLongStateOf(0L)
        private set
    var sleepAfterTrack by mutableStateOf(false)
        private set
    var sleepRemainingSec by mutableIntStateOf(0)
        private set

    // Equalizer state
    var eqEnabled by mutableStateOf(false)
        private set
    var eqPreset by mutableIntStateOf(0) // 0=Normal, 1=Bass, 2=Pop, 3=Rock, 4=Jazz, 5=Classical, 6=Vocal, -1=Custom
        private set
    val eqBands = mutableStateListOf(0, 0, 0, 0, 0) // millibels (-1200..+1200)
    var bassStrength by mutableIntStateOf(0) // 0..1000
        private set

    private val artCache = object : LruCache<String, Bitmap>(24 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> pause()
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                try { player?.setVolume(0.25f, 0.25f) } catch (_: Exception) {}
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                try { player?.setVolume(1f, 1f) } catch (_: Exception) {}
            }
        }
    }

    private val tickTask = object : Runnable {
        override fun run() {
            val mp = player
            if (mp != null) {
                try {
                    if (mp.isPlaying) {
                        positionMs = mp.currentPosition.toLong().coerceAtLeast(0L)
                        if (durationMs <= 0L) durationMs = mp.duration.toLong().coerceAtLeast(0L)
                    }
                } catch (_: Exception) {
                }
            }
            if (sleepEndAtMs > 0L) {
                val rem = ((sleepEndAtMs - System.currentTimeMillis()) / 1000L).toInt()
                if (rem <= 0) {
                    sleepEndAtMs = 0L
                    sleepRemainingSec = 0
                    pause()
                } else {
                    sleepRemainingSec = rem
                }
            } else {
                sleepRemainingSec = 0
            }
            if (isPlaying || sleepEndAtMs > 0L) {
                main.postDelayed(this, 500)
            }
        }
    }

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        audioManager = appCtx.getSystemService(AudioManager::class.java)
        playlistsFile = File(appCtx.filesDir, "audio_playlists.json")
        favoritesFile = File(appCtx.filesDir, "audio_favorites.json")
        val prefs = appCtx.getSharedPreferences("audio_player", Context.MODE_PRIVATE)
        shuffle = prefs.getBoolean("shuffle", false)
        repeatMode = RepeatMode.entries.getOrElse(prefs.getInt("repeat", 0)) { RepeatMode.OFF }
        speed = prefs.getFloat("speed", 1f).coerceIn(0.5f, 2f)
        eqEnabled = prefs.getBoolean("eqEnabled", false)
        eqPreset = prefs.getInt("eqPreset", 0)
        bassStrength = prefs.getInt("bass", 0).coerceIn(0, 1000)
        for (i in 0 until 5) {
            eqBands[i] = prefs.getInt("eqBand$i", 0).coerceIn(-1200, 1200)
        }
        loadPlaylists()
        loadFavorites()
    }

    private fun savePrefs() {
        if (!::appCtx.isInitialized) return
        appCtx.getSharedPreferences("audio_player", Context.MODE_PRIVATE).edit().apply {
            putBoolean("shuffle", shuffle)
            putInt("repeat", repeatMode.ordinal)
            putFloat("speed", speed)
            putBoolean("eqEnabled", eqEnabled)
            putInt("eqPreset", eqPreset)
            putInt("bass", bassStrength)
            for (i in 0 until 5) putInt("eqBand$i", eqBands[i])
            apply()
        }
    }

    // ------------------------------------------------------------ Library Scanning

    fun scan(ctx: Context) {
        if (scanning) return
        scanning = true
        val app = ctx.applicationContext
        io.execute {
            val found = LinkedHashMap<String, AudioTrack>()
            val seenPaths = HashSet<String>()

            // 1. MediaStore device audio
            try {
                val cols = arrayOf(
                    MediaStore.Audio.Media._ID,
                    MediaStore.Audio.Media.TITLE,
                    MediaStore.Audio.Media.ARTIST,
                    MediaStore.Audio.Media.ALBUM,
                    MediaStore.Audio.Media.ALBUM_ID,
                    MediaStore.Audio.Media.DURATION,
                    MediaStore.Audio.Media.SIZE,
                    MediaStore.Audio.Media.DATE_ADDED,
                    MediaStore.Audio.Media.DATA,
                )
                val sel = "${MediaStore.Audio.Media.DURATION} >= 3000"
                app.contentResolver.query(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    cols,
                    sel,
                    null,
                    "${MediaStore.Audio.Media.DATE_ADDED} DESC",
                )?.use { c ->
                    val iId = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                    val iTitle = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                    val iArtist = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                    val iAlbum = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
                    val iAlbumId = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM_ID)
                    val iDur = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                    val iSize = c.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
                    val iDate = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED)
                    val iData = c.getColumnIndex(MediaStore.Audio.Media.DATA)
                    while (c.moveToNext()) {
                        val id = c.getLong(iId)
                        val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id).toString()
                        val path = if (iData >= 0) c.getString(iData) else null
                        if (path != null && !File(path).isFile) continue
                        val folder = path?.let { File(it).parentFile?.name } ?: "Music"
                        val title = c.getString(iTitle)?.takeIf { it.isNotBlank() }
                            ?: path?.let { File(it).nameWithoutExtension } ?: "Audio"
                        val rawArtist = c.getString(iArtist)
                        val artist = if (rawArtist.isNullOrBlank() || rawArtist == "<unknown>") L.t("unknown_artist") else rawArtist
                        val rawAlbum = c.getString(iAlbum)
                        val album = if (rawAlbum.isNullOrBlank() || rawAlbum == "<unknown>") folder else rawAlbum
                        val track = AudioTrack(
                            id = id,
                            uri = uri,
                            path = path,
                            title = title,
                            artist = artist,
                            album = album,
                            albumId = c.getLong(iAlbumId),
                            durationMs = c.getLong(iDur).coerceAtLeast(0L),
                            size = c.getLong(iSize).coerceAtLeast(0L),
                            dateAdded = c.getLong(iDate) * 1000L,
                            folder = folder,
                        )
                        found[uri] = track
                        if (path != null) seenPaths.add(path)
                    }
                }
            } catch (_: Exception) {
            }

            // 2. Also scan DDM download folder so newly downloaded MP3/M4A show up instantly
            try {
                val root = DdmApp.downloadRoot()
                if (root.isDirectory) {
                    root.walkTopDown().maxDepth(4).forEach { f ->
                        if (!f.isFile || f.absolutePath in seenPaths) return@forEach
                        val ext = f.extension.lowercase()
                        if (ext !in AUDIO_EXTS) return@forEach
                        val track = trackFromFile(f) ?: return@forEach
                        found[track.uri] = track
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

    fun trackFromFile(f: File): AudioTrack? {
        if (!f.isFile) return null
        var title = f.nameWithoutExtension
        var artist = L.t("unknown_artist")
        var album = f.parentFile?.name ?: "Downloads"
        var dur = 0L
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(f.absolutePath)
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }?.let { title = it }
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.takeIf { it.isNotBlank() }?.let { artist = it }
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)?.takeIf { it.isNotBlank() }?.let { album = it }
            dur = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Exception) {
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }
        return AudioTrack(
            id = f.absolutePath.hashCode().toLong(),
            uri = Uri.fromFile(f).toString(),
            path = f.absolutePath,
            title = title,
            artist = artist,
            album = album,
            albumId = 0L,
            durationMs = dur,
            size = f.length(),
            dateAdded = f.lastModified(),
            folder = f.parentFile?.name ?: "Downloads",
        )
    }

    /** Play a single local audio file directly (e.g. from Downloads list). */
    fun playFile(ctx: Context, path: String): Boolean {
        val f = File(path)
        if (!f.isFile) return false
        val existing = library.indexOfFirst { it.path == f.absolutePath }
        if (existing >= 0) {
            playQueue(library.toList(), existing)
            return true
        }
        val t = trackFromFile(f) ?: return false
        playQueue(listOf(t), 0)
        return true
    }

    // ------------------------------------------------------------ Album Art

    fun loadArt(track: AudioTrack, onReady: (Bitmap?) -> Unit) {
        val cached = artCache.get(track.uri)
        if (cached != null) {
            onReady(cached)
            return
        }
        artPool.execute {
            val bmp = decodeArt(track)
            if (bmp != null) artCache.put(track.uri, bmp)
            main.post { onReady(bmp) }
        }
    }

    private fun decodeArt(track: AudioTrack): Bitmap? {
        // Try embedded cover art first (works for both MediaStore & downloaded MP3/M4A with mutagen tags)
        val mmr = MediaMetadataRetriever()
        try {
            if (track.path != null && File(track.path).isFile) {
                mmr.setDataSource(track.path)
            } else {
                mmr.setDataSource(appCtx, Uri.parse(track.uri))
            }
            val bytes = mmr.embeddedPicture
            if (bytes != null && bytes.isNotEmpty()) {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                var sample = 1
                while (opts.outWidth / sample > 512 || opts.outHeight / sample > 512) sample *= 2
                val dec = BitmapFactory.Options().apply { inSampleSize = sample }
                return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, dec)
            }
        } catch (_: Exception) {
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }
        // Fallback: Android 10+ MediaStore album thumbnail
        if (Build.VERSION.SDK_INT >= 29 && track.uri.startsWith("content://")) {
            try {
                return appCtx.contentResolver.loadThumbnail(Uri.parse(track.uri), android.util.Size(384, 384), null)
            } catch (_: Exception) {
            }
        }
        return null
    }

    // ------------------------------------------------------------ Playback Controls

    fun playQueue(tracks: List<AudioTrack>, startIndex: Int) {
        if (tracks.isEmpty()) return
        val idx = startIndex.coerceIn(0, tracks.lastIndex)
        queue.clear()
        queue.addAll(tracks)
        playAt(idx)
    }

    fun playNextInQueue(track: AudioTrack) {
        if (queue.isEmpty()) {
            playQueue(listOf(track), 0)
            return
        }
        val insertAt = (currentIndex + 1).coerceIn(0, queue.size)
        queue.add(insertAt, track)
    }

    fun addToQueue(track: AudioTrack) {
        if (queue.isEmpty()) {
            playQueue(listOf(track), 0)
            return
        }
        queue.add(track)
    }

    fun playAt(index: Int) {
        if (index !in queue.indices) return
        // Pause browser media cleanly before starting local music
        Tabs.activePause?.invoke()
        currentIndex = index
        val track = queue[index]
        currentTrack = track
        positionMs = 0L
        durationMs = track.durationMs
        currentArt = artCache.get(track.uri)
        loadArt(track) { bmp ->
            if (currentTrack?.uri == track.uri) {
                currentArt = bmp
                syncService()
            }
        }

        releasePlayerOnly()
        requestFocus()

        val mp = MediaPlayer()
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .build()
            )
            if (track.path != null && File(track.path).isFile) {
                mp.setDataSource(track.path)
            } else {
                mp.setDataSource(appCtx, Uri.parse(track.uri))
            }
            mp.setOnPreparedListener { p ->
                durationMs = p.duration.toLong().coerceAtLeast(track.durationMs)
                applySpeedTo(p)
                attachEffects(p.audioSessionId)
                p.start()
                isPlaying = true
                startTicks()
                syncService()
            }
            mp.setOnCompletionListener {
                if (sleepAfterTrack) {
                    sleepAfterTrack = false
                    isPlaying = false
                    syncService()
                    return@setOnCompletionListener
                }
                when (repeatMode) {
                    RepeatMode.ONE -> playAt(currentIndex)
                    RepeatMode.ALL -> next(auto = true)
                    RepeatMode.OFF -> {
                        if (shuffle || currentIndex < queue.lastIndex) {
                            next(auto = true)
                        } else {
                            isPlaying = false
                            positionMs = durationMs
                            syncService()
                        }
                    }
                }
            }
            mp.setOnErrorListener { _, _, _ ->
                isPlaying = false
                syncService()
                true
            }
            player = mp
            mp.prepareAsync()
        } catch (_: Exception) {
            try { mp.release() } catch (_: Exception) {}
            isPlaying = false
            syncService()
        }
    }

    fun play() {
        val mp = player ?: run {
            if (currentIndex in queue.indices) playAt(currentIndex)
            return
        }
        Tabs.activePause?.invoke()
        requestFocus()
        try {
            applySpeedTo(mp)
            mp.start()
            isPlaying = true
            startTicks()
            syncService()
        } catch (_: Exception) {
        }
    }

    fun pause() {
        try {
            player?.let { if (it.isPlaying) it.pause() }
        } catch (_: Exception) {
        }
        isPlaying = false
        syncService()
    }

    fun togglePlayPause() {
        if (isPlaying) pause() else play()
    }

    fun next(auto: Boolean = false) {
        if (queue.isEmpty()) return
        val nextIdx = when {
            shuffle && queue.size > 1 -> {
                var r = (0 until queue.size).random()
                if (r == currentIndex) r = (r + 1) % queue.size
                r
            }
            currentIndex < queue.lastIndex -> currentIndex + 1
            repeatMode == RepeatMode.ALL || !auto -> 0
            else -> return
        }
        playAt(nextIdx)
    }

    fun previous() {
        if (queue.isEmpty()) return
        if (positionMs > 3500L) {
            seekTo(0L)
            return
        }
        val prevIdx = if (currentIndex > 0) currentIndex - 1 else queue.lastIndex
        playAt(prevIdx)
    }

    fun seekTo(ms: Long) {
        val target = ms.coerceIn(0L, durationMs.coerceAtLeast(1L))
        positionMs = target
        try {
            player?.seekTo(target.toInt())
        } catch (_: Exception) {
        }
        syncService()
    }

    fun skipBy(deltaMs: Long) = seekTo(positionMs + deltaMs)

    fun stop() {
        releasePlayerOnly()
        abandonFocus()
        isPlaying = false
        currentTrack = null
        currentIndex = -1
        positionMs = 0L
        durationMs = 0L
        sleepEndAtMs = 0L
        sleepAfterTrack = false
        sleepRemainingSec = 0
        main.removeCallbacks(tickTask)
        if (::appCtx.isInitialized) {
            MediaPlaybackService.stopIf(appCtx, MediaPlaybackService.Mode.AUDIO)
        }
    }

    fun toggleShuffle() {
        shuffle = !shuffle
        savePrefs()
    }

    fun cycleRepeat() {
        repeatMode = when (repeatMode) {
            RepeatMode.OFF -> RepeatMode.ALL
            RepeatMode.ALL -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.OFF
        }
        savePrefs()
    }

    fun setPlaybackSpeed(v: Float) {
        speed = v.coerceIn(0.5f, 2.0f)
        player?.let { applySpeedTo(it) }
        savePrefs()
        syncService()
    }

    fun setSleepMinutes(minutes: Int) {
        sleepAfterTrack = false
        if (minutes <= 0) {
            sleepEndAtMs = 0L
            sleepRemainingSec = 0
        } else {
            sleepEndAtMs = System.currentTimeMillis() + minutes * 60_000L
            sleepRemainingSec = minutes * 60
            startTicks()
        }
    }

    fun setSleepEndOfTrack() {
        sleepEndAtMs = 0L
        sleepRemainingSec = 0
        sleepAfterTrack = true
    }

    // ------------------------------------------------------------ Equalizer & Bass Boost

    fun setEqEnabledState(on: Boolean) {
        eqEnabled = on
        applyEffects()
        savePrefs()
    }

    fun selectEqPreset(presetIdx: Int) {
        eqPreset = presetIdx
        eqEnabled = presetIdx != 0 || bassStrength > 0
        val levels = EQ_PRESETS.getOrNull(presetIdx)?.second ?: intArrayOf(0, 0, 0, 0, 0)
        for (i in 0 until 5) eqBands[i] = levels[i]
        if (presetIdx == 1 && bassStrength < 500) bassStrength = 650
        if (presetIdx == 0) bassStrength = 0
        applyEffects()
        savePrefs()
    }

    fun setEqBand(band: Int, millibels: Int) {
        if (band !in 0..4) return
        eqBands[band] = millibels.coerceIn(-1200, 1200)
        eqPreset = -1
        eqEnabled = true
        applyEffects()
        savePrefs()
    }

    fun setBass(strength: Int) {
        bassStrength = strength.coerceIn(0, 1000)
        if (bassStrength > 0) eqEnabled = true
        applyEffects()
        savePrefs()
    }

    private fun attachEffects(sessionId: Int) {
        releaseEffects()
        if (sessionId == 0) return
        try {
            equalizer = Equalizer(0, sessionId)
        } catch (_: Throwable) {
            equalizer = null
        }
        try {
            bassBoost = BassBoost(0, sessionId)
        } catch (_: Throwable) {
            bassBoost = null
        }
        applyEffects()
    }

    private fun applyEffects() {
        try {
            equalizer?.let { eq ->
                eq.enabled = eqEnabled
                val count = eq.numberOfBands.toInt()
                val range = eq.bandLevelRange
                val min = range[0].toInt()
                val max = range[1].toInt()
                for (b in 0 until count) {
                    val idx = (b * 5 / count.coerceAtLeast(1)).coerceIn(0, 4)
                    val lvl = eqBands[idx].coerceIn(min, max).toShort()
                    eq.setBandLevel(b.toShort(), lvl)
                }
            }
        } catch (_: Throwable) {
        }
        try {
            bassBoost?.let { bb ->
                bb.enabled = eqEnabled && bassStrength > 0
                if (bb.strengthSupported) bb.setStrength(bassStrength.toShort())
            }
        } catch (_: Throwable) {
        }
    }

    private fun releaseEffects() {
        try { equalizer?.release() } catch (_: Throwable) {}
        try { bassBoost?.release() } catch (_: Throwable) {}
        equalizer = null
        bassBoost = null
    }

    private fun applySpeedTo(mp: MediaPlayer) {
        try {
            val wasPlaying = mp.isPlaying
            mp.playbackParams = PlaybackParams().setSpeed(speed)
            if (!wasPlaying && mp.isPlaying) mp.pause()
        } catch (_: Throwable) {
        }
    }

    private fun releasePlayerOnly() {
        releaseEffects()
        try {
            player?.stop()
        } catch (_: Exception) {
        }
        try {
            player?.release()
        } catch (_: Exception) {
        }
        player = null
    }

    private fun requestFocus() {
        val am = audioManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setOnAudioFocusChangeListener(focusListener)
                    .build()
                focusRequest = req
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
            }
        } catch (_: Exception) {
        }
    }

    private fun abandonFocus() {
        val am = audioManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                focusRequest?.let { am.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(focusListener)
            }
        } catch (_: Exception) {
        }
    }

    private fun startTicks() {
        main.removeCallbacks(tickTask)
        main.post(tickTask)
    }

    private fun syncService() {
        if (!::appCtx.isInitialized) return
        val t = currentTrack ?: return
        MediaPlaybackService.updateAudio(
            ctx = appCtx,
            title = t.title,
            artist = t.artist,
            playing = isPlaying,
            positionMs = positionMs,
            durationMs = durationMs,
            speed = speed,
            art = currentArt,
        )
    }

    // ------------------------------------------------------------ Favorites & Playlists

    fun isFavorite(uri: String): Boolean = uri in favorites

    fun toggleFavorite(uri: String) {
        if (!favorites.remove(uri)) favorites.add(0, uri)
        saveFavorites()
    }

    fun createPlaylist(name: String, initialTracks: List<String> = emptyList()): AudioPlaylist {
        val pl = AudioPlaylist(
            id = UUID.randomUUID().toString(),
            name = name.trim().ifEmpty { L.t("new_playlist") },
            trackUris = initialTracks.distinct(),
            createdAt = System.currentTimeMillis(),
        )
        playlists.add(0, pl)
        savePlaylists()
        return pl
    }

    fun renamePlaylist(id: String, newName: String) {
        val idx = playlists.indexOfFirst { it.id == id }
        if (idx < 0 || newName.isBlank()) return
        playlists[idx] = playlists[idx].copy(name = newName.trim())
        savePlaylists()
    }

    fun deletePlaylist(id: String) {
        playlists.removeAll { it.id == id }
        savePlaylists()
    }

    fun addTrackToPlaylist(playlistId: String, uri: String) {
        val idx = playlists.indexOfFirst { it.id == playlistId }
        if (idx < 0) return
        val pl = playlists[idx]
        if (uri !in pl.trackUris) {
            playlists[idx] = pl.copy(trackUris = pl.trackUris + uri)
            savePlaylists()
        }
    }

    fun removeTrackFromPlaylist(playlistId: String, uri: String) {
        val idx = playlists.indexOfFirst { it.id == playlistId }
        if (idx < 0) return
        val pl = playlists[idx]
        playlists[idx] = pl.copy(trackUris = pl.trackUris.filterNot { it == uri })
        savePlaylists()
    }

    fun moveTrackInPlaylist(playlistId: String, fromIndex: Int, toIndex: Int) {
        val idx = playlists.indexOfFirst { it.id == playlistId }
        if (idx < 0) return
        val pl = playlists[idx]
        if (fromIndex !in pl.trackUris.indices || toIndex !in pl.trackUris.indices) return
        val list = pl.trackUris.toMutableList()
        val item = list.removeAt(fromIndex)
        list.add(toIndex, item)
        playlists[idx] = pl.copy(trackUris = list)
        savePlaylists()
    }

    fun tracksForPlaylist(pl: AudioPlaylist): List<AudioTrack> {
        val byUri = library.associateBy { it.uri }
        return pl.trackUris.mapNotNull { byUri[it] }
    }

    private fun loadPlaylists() {
        try {
            if (!playlistsFile.isFile) return
            val arr = JSONArray(playlistsFile.readText())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val uris = mutableListOf<String>()
                val uArr = o.optJSONArray("tracks")
                if (uArr != null) {
                    for (j in 0 until uArr.length()) uris += uArr.getString(j)
                }
                playlists += AudioPlaylist(
                    id = o.getString("id"),
                    name = o.getString("name"),
                    trackUris = uris,
                    createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                )
            }
        } catch (_: Exception) {
        }
    }

    private fun savePlaylists() {
        val snap = playlists.toList()
        io.execute {
            try {
                val arr = JSONArray()
                snap.forEach { pl ->
                    val tracks = JSONArray()
                    pl.trackUris.forEach { tracks.put(it) }
                    arr.put(
                        JSONObject()
                            .put("id", pl.id)
                            .put("name", pl.name)
                            .put("tracks", tracks)
                            .put("createdAt", pl.createdAt)
                    )
                }
                val tmp = File(playlistsFile.path + ".tmp")
                tmp.writeText(arr.toString())
                if (!tmp.renameTo(playlistsFile)) {
                    playlistsFile.writeText(arr.toString())
                    tmp.delete()
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun loadFavorites() {
        try {
            if (!favoritesFile.isFile) return
            val arr = JSONArray(favoritesFile.readText())
            for (i in 0 until arr.length()) favorites += arr.getString(i)
        } catch (_: Exception) {
        }
    }

    private fun saveFavorites() {
        val snap = favorites.toList()
        io.execute {
            try {
                val arr = JSONArray()
                snap.forEach { arr.put(it) }
                val tmp = File(favoritesFile.path + ".tmp")
                tmp.writeText(arr.toString())
                if (!tmp.renameTo(favoritesFile)) {
                    favoritesFile.writeText(arr.toString())
                    tmp.delete()
                }
            } catch (_: Exception) {
            }
        }
    }

    val AUDIO_EXTS = setOf("mp3", "m4a", "aac", "flac", "wav", "ogg", "opus", "wma", "amr")

    val EQ_PRESETS = listOf(
        "eq_normal" to intArrayOf(0, 0, 0, 0, 0),
        "eq_bass" to intArrayOf(850, 500, 100, 0, 200),
        "eq_pop" to intArrayOf(-150, 300, 550, 250, -100),
        "eq_rock" to intArrayOf(600, 300, -150, 350, 650),
        "eq_jazz" to intArrayOf(350, 200, -150, 250, 450),
        "eq_classical" to intArrayOf(450, 300, -100, 300, 500),
        "eq_vocal" to intArrayOf(-250, 100, 650, 450, 150),
    )

    val BAND_LABELS = listOf("60Hz", "230Hz", "910Hz", "3.6kHz", "14kHz")

    fun formatTime(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0L) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }
}
