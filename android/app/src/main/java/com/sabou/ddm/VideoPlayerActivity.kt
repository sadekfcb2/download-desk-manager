package com.sabou.ddm

import android.app.PictureInPictureParams
import android.content.ContentValues
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.media.audiofx.LoudnessEnhancer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Rational
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.roundToInt

private enum class AspectMode(val key: String) {
    FIT("aspect_fit"),
    CROP("aspect_crop"),
    STRETCH("aspect_stretch"),
    R16_9("aspect_16_9"),
    R4_3("aspect_4_3"),
    ORIGINAL("aspect_100"),
}

private enum class RotateMode(val key: String) {
    AUTO("rot_auto"),
    LANDSCAPE("rot_land"),
    PORTRAIT("rot_port"),
}

/**
 * Full-featured MX Player–style video player activity:
 *  - Right vertical swipe: Volume (0%–200% with LoudnessEnhancer SW boost)
 *  - Left vertical swipe: Brightness (0%–100%)
 *  - Horizontal swipe: Frame-accurate seek scrub with live delta HUD
 *  - Double-tap left/right: -10s / +10s jump; Double-tap center: Play/Pause
 *  - Pinch to zoom & pan (50%–400%) + 6 aspect ratio / crop modes
 *  - Long press: Instant 2.0x boost speed while held
 *  - Screen lock, rotation toggle, speed (0.25x–3.0x), multi-audio track selector
 *  - Subtitles (.srt/.vtt/.ass auto-detect + picker + size + ±0.1s sync)
 *  - Picture-in-Picture (PiP), Background Audio Play, A-B Repeat, Sleep Timer,
 *    Night Filter, Screenshot capture, and auto-resume position.
 */
class VideoPlayerActivity : ComponentActivity() {
    private val main = Handler(Looper.getMainLooper())
    private var audioManager: AudioManager? = null
    private var mediaPlayer: MediaPlayer? = null
    private var loudness: LoudnessEnhancer? = null
    private var textureView: TextureView? = null
    private var activeSurface: Surface? = null

    private var playlist: List<VideoItem> = emptyList()
    private var currentIndex by mutableIntStateOf(0)
    private var currentItem by mutableStateOf<VideoItem?>(null)

    private var isPlaying by mutableStateOf(false)
    private var positionMs by mutableLongStateOf(0L)
    private var durationMs by mutableLongStateOf(0L)
    private var videoW by mutableIntStateOf(16)
    private var videoH by mutableIntStateOf(9)
    private var viewW = 1
    private var viewH = 1

    // HUD & Gesture State
    private var showHud by mutableStateOf(true)
    private var locked by mutableStateOf(false)
    private var showUnlockHint by mutableStateOf(false)
    private var inPip by mutableStateOf(false)
    private var showRemaining by mutableStateOf(false)
    private var aspectMode by mutableStateOf(AspectMode.FIT)
    private var rotateMode by mutableStateOf(RotateMode.AUTO)
    private var isFullscreenLandscape by mutableStateOf(false)
    private var zoomScale by mutableFloatStateOf(1f)
    private var panX = 0f
    private var panY = 0f

    // Speed / Boost / Night / Background / A-B / Sleep
    private var speed by mutableFloatStateOf(1f)
    private var fast2xHeld by mutableStateOf(false)
    private var volumePct by mutableIntStateOf(100) // 0..200 (101..200 = LoudnessEnhancer)
    private var brightnessPct by mutableIntStateOf(50)
    private var bgAudio by mutableStateOf(false)
    private var nightFilter by mutableStateOf(false)
    private var abPointA by mutableLongStateOf(-1L)
    private var abPointB by mutableLongStateOf(-1L)
    private var sleepEndAtMs by mutableLongStateOf(0L)
    private var resumePromptMs by mutableLongStateOf(0L)

    // Gesture visual indicators
    private var gestureHudKind by mutableStateOf<String?>(null) // "vol", "bright", "seek", "info"
    private var gestureHudValue by mutableStateOf("")
    private var gestureHudSub by mutableStateOf("")
    private var gestureHudFraction by mutableFloatStateOf(0f)

    // Audio tracks & Subtitles
    private val audioTracks = mutableStateListOf<Pair<Int, String>>()
    private var selectedAudioTrack by mutableIntStateOf(-1)
    private var subtitleCues by mutableStateOf<List<SubtitleCue>>(emptyList())
    private var subtitleName by mutableStateOf("")
    private var subtitleEnabled by mutableStateOf(true)
    private var subtitleSizeSp by mutableFloatStateOf(18f)
    private var subtitleOffsetMs by mutableLongStateOf(0L)
    private var activeSubtitleText by mutableStateOf<String?>(null)

    // Dialog toggles
    private var dialogKind by mutableStateOf<String?>(null) // "speed", "sub", "audio", "more", "sleep", "info"

    private val pickSubtitle = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val cues = Subtitles.loadFromUri(this, uri)
            if (cues.isEmpty()) {
                Toast.makeText(this, L.t("sub_invalid"), Toast.LENGTH_SHORT).show()
            } else {
                subtitleCues = cues
                subtitleName = uri.lastPathSegment?.substringAfterLast('/') ?: "Subtitle"
                subtitleEnabled = true
                subtitleOffsetMs = 0L
                Toast.makeText(this, L.t("sub_loaded", cues.size), Toast.LENGTH_SHORT).show()
            }
        }
    }

    private val hideHudTask = Runnable { if (isPlaying && dialogKind == null) showHud = false }
    private val hideGestureHudTask = Runnable { gestureHudKind = null }
    private val hideUnlockTask = Runnable { showUnlockHint = false }
    private val hideResumePromptTask = Runnable { resumePromptMs = 0L }

    private val tickTask = object : Runnable {
        override fun run() {
            val mp = mediaPlayer
            if (mp != null) {
                try {
                    if (mp.isPlaying) {
                        val pos = mp.currentPosition.toLong().coerceAtLeast(0L)
                        positionMs = pos
                        if (durationMs <= 0L) durationMs = mp.duration.toLong().coerceAtLeast(0L)
                        // A-B Repeat loop
                        if (abPointA >= 0L && abPointB > abPointA && pos >= abPointB) {
                            seekAccurate(abPointA)
                        }
                        // Live Subtitle cue lookup
                        activeSubtitleText = if (subtitleEnabled && subtitleCues.isNotEmpty()) {
                            Subtitles.cueAt(subtitleCues, pos, subtitleOffsetMs)
                        } else null
                    }
                } catch (_: Exception) {
                }
            }
            if (sleepEndAtMs > 0L && System.currentTimeMillis() >= sleepEndAtMs) {
                sleepEndAtMs = 0L
                pausePlayback()
            }
            main.postDelayed(this, 200)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        isFullscreenLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        hideSystemBars()

        audioManager = getSystemService(AudioManager::class.java)
        initVolumeAndBrightness()

        playlist = VideoStore.activeList
        currentIndex = VideoStore.activeIndex.coerceIn(0, (playlist.size - 1).coerceAtLeast(0))
        currentItem = playlist.getOrNull(currentIndex)
        if (currentItem == null) {
            finish()
            return
        }

        // Pause local audio player & browser audio cleanly
        if (AudioEngine.isPlaying) AudioEngine.pause()
        Tabs.activePause?.invoke()

        setContent {
            DdmTheme {
                VideoPlayerUi()
            }
        }
        main.post(tickTask)
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        val newList = VideoStore.activeList
        if (newList.isNotEmpty()) {
            saveCurrentPosition()
            playlist = newList
            currentIndex = VideoStore.activeIndex.coerceIn(0, newList.lastIndex)
            openVideoAt(currentIndex)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        isFullscreenLandscape = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE
        hideSystemBars()
        main.postDelayed({ updateVideoTransform() }, 80)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip = isInPictureInPictureMode
        if (inPip) showHud = false
        main.postDelayed({ updateVideoTransform() }, 60)
    }

    override fun onPause() {
        saveCurrentPosition()
        val keepPlaying = bgAudio || (Build.VERSION.SDK_INT >= 24 && isInPictureInPictureMode)
        if (!keepPlaying) {
            pausePlayback()
        } else if (bgAudio) {
            syncBgNotification()
        }
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        if (bgAudio) {
            MediaPlaybackService.stopIf(this, MediaPlaybackService.Mode.VIDEO)
        }
    }

    override fun onDestroy() {
        saveCurrentPosition()
        main.removeCallbacksAndMessages(null)
        MediaPlaybackService.stopIf(this, MediaPlaybackService.Mode.VIDEO)
        releasePlayer()
        super.onDestroy()
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val ctrl = WindowCompat.getInsetsController(window, window.decorView)
        ctrl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        ctrl.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun initVolumeAndBrightness() {
        val am = audioManager
        if (am != null) {
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            volumePct = ((cur * 100f) / max).roundToInt().coerceIn(0, 100)
        }
        val b = window.attributes.screenBrightness
        brightnessPct = if (b in 0f..1f) (b * 100f).roundToInt() else 55
    }

    // ------------------------------------------------------------ Playback Lifecycle

    private fun openVideoAt(idx: Int) {
        if (idx !in playlist.indices) return
        saveCurrentPosition()
        currentIndex = idx
        val item = playlist[idx]
        currentItem = item
        abPointA = -1L
        abPointB = -1L
        zoomScale = 1f
        panX = 0f
        panY = 0f
        audioTracks.clear()
        selectedAudioTrack = -1
        subtitleCues = emptyList()
        subtitleName = ""
        subtitleOffsetMs = 0L
        activeSubtitleText = null

        // Auto-discover sibling .srt / .vtt subtitle file next to video
        Subtitles.findSibling(item.path)?.let { subFile ->
            val cues = Subtitles.loadFromFile(subFile)
            if (cues.isNotEmpty()) {
                subtitleCues = cues
                subtitleName = subFile.name
                subtitleEnabled = true
            }
        }

        val surf = activeSurface ?: return
        releasePlayer()

        val mp = MediaPlayer()
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .build()
            )
            if (item.path != null && File(item.path).isFile) {
                mp.setDataSource(item.path)
            } else {
                mp.setDataSource(this, Uri.parse(item.uri))
            }
            mp.setSurface(surf)
            mp.setOnVideoSizeChangedListener { _, w, h ->
                if (w > 0 && h > 0) {
                    videoW = w
                    videoH = h
                    updateVideoTransform()
                }
            }
            mp.setOnPreparedListener { p ->
                durationMs = p.duration.toLong().coerceAtLeast(item.durationMs)
                if (p.videoWidth > 0 && p.videoHeight > 0) {
                    videoW = p.videoWidth
                    videoH = p.videoHeight
                }
                updateVideoTransform()
                attachLoudness(p.audioSessionId)
                readAudioTracks(p)
                applySpeed(p)

                val saved = VideoStore.positionOf(item.uri)
                if (saved > 5000L && (durationMs <= 0L || saved < durationMs - 4000L)) {
                    seekAccurate(saved)
                    resumePromptMs = saved
                    main.removeCallbacks(hideResumePromptTask)
                    main.postDelayed(hideResumePromptTask, 5500)
                }
                p.start()
                isPlaying = true
                scheduleHideHud()
                if (bgAudio) syncBgNotification()
            }
            mp.setOnCompletionListener {
                VideoStore.savePosition(item.uri, durationMs, durationMs)
                if (currentIndex < playlist.lastIndex) {
                    openVideoAt(currentIndex + 1)
                } else {
                    isPlaying = false
                    showHud = true
                    if (bgAudio) syncBgNotification()
                }
            }
            mp.setOnErrorListener { _, _, _ ->
                isPlaying = false
                showHud = true
                Toast.makeText(this, L.t("video_play_error"), Toast.LENGTH_LONG).show()
                true
            }
            mediaPlayer = mp
            mp.prepareAsync()
        } catch (_: Exception) {
            try { mp.release() } catch (_: Exception) {}
            Toast.makeText(this, L.t("video_play_error"), Toast.LENGTH_LONG).show()
        }
    }

    private fun readAudioTracks(mp: MediaPlayer) {
        audioTracks.clear()
        try {
            val info = mp.trackInfo
            var count = 0
            info.forEachIndexed { idx, ti ->
                if (ti.trackType == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO) {
                    count++
                    val lang = ti.language?.takeIf { it.isNotBlank() && it != "und" }?.uppercase() ?: "Track $count"
                    audioTracks += idx to "${L.t("audio_track")} #$count ($lang)"
                }
            }
            selectedAudioTrack = try {
                mp.getSelectedTrack(MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO)
            } catch (_: Exception) {
                audioTracks.firstOrNull()?.first ?: -1
            }
        } catch (_: Throwable) {
        }
    }

    private fun selectAudioTrack(idx: Int) {
        try {
            mediaPlayer?.selectTrack(idx)
            selectedAudioTrack = idx
        } catch (_: Throwable) {
        }
    }

    private fun attachLoudness(sessionId: Int) {
        try { loudness?.release() } catch (_: Throwable) {}
        loudness = null
        if (sessionId == 0) return
        try {
            loudness = LoudnessEnhancer(sessionId).apply {
                applyVolumeBoost(this)
            }
        } catch (_: Throwable) {
        }
    }

    private fun applyVolumeBoost(le: LoudnessEnhancer? = loudness) {
        val boost = (volumePct - 100).coerceIn(0, 100)
        try {
            le?.setTargetGain(boost * 15) // up to +1500 mB (+15 dB)
            le?.enabled = boost > 0
        } catch (_: Throwable) {
        }
    }

    private fun setVolumePercent(pct: Int) {
        volumePct = pct.coerceIn(0, 200)
        val am = audioManager
        if (am != null) {
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val sysLevel = ((volumePct.coerceAtMost(100) / 100f) * max).roundToInt().coerceIn(0, max)
            try {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, sysLevel, 0)
            } catch (_: Exception) {
            }
        }
        applyVolumeBoost()
        showGestureHud("vol", "$volumePct%", if (volumePct > 100) L.t("vol_boost") else "", volumePct / 200f)
    }

    private fun setBrightnessPercent(pct: Int) {
        brightnessPct = pct.coerceIn(1, 100)
        val lp = window.attributes
        lp.screenBrightness = (brightnessPct / 100f).coerceIn(0.01f, 1f)
        window.attributes = lp
        showGestureHud("bright", "$brightnessPct%", "", brightnessPct / 100f)
    }

    private fun playPlayback() {
        try {
            mediaPlayer?.let { p ->
                applySpeed(p)
                p.start()
                isPlaying = true
                scheduleHideHud()
                if (bgAudio) syncBgNotification()
            }
        } catch (_: Exception) {
        }
    }

    private fun pausePlayback() {
        try {
            mediaPlayer?.let { if (it.isPlaying) it.pause() }
        } catch (_: Exception) {
        }
        isPlaying = false
        if (bgAudio) syncBgNotification()
    }

    private fun togglePlayPause() {
        if (isPlaying) pausePlayback() else playPlayback()
    }

    private fun seekAccurate(ms: Long) {
        val target = ms.coerceIn(0L, durationMs.coerceAtLeast(1L))
        positionMs = target
        try {
            val mp = mediaPlayer ?: return
            if (Build.VERSION.SDK_INT >= 26) {
                mp.seekTo(target, MediaPlayer.SEEK_CLOSEST)
            } else {
                mp.seekTo(target.toInt())
            }
        } catch (_: Exception) {
        }
    }

    private fun applySpeed(mp: MediaPlayer? = mediaPlayer) {
        val target = if (fast2xHeld) 2.0f else speed
        try {
            mp?.let { p ->
                val wasPlaying = p.isPlaying
                p.playbackParams = PlaybackParams().setSpeed(target.coerceIn(0.25f, 3.0f))
                if (!wasPlaying && p.isPlaying) p.pause()
            }
        } catch (_: Throwable) {
        }
    }

    private fun saveCurrentPosition() {
        val item = currentItem ?: return
        if (positionMs > 0L) VideoStore.savePosition(item.uri, positionMs, durationMs)
    }

    private fun releasePlayer() {
        try { loudness?.release() } catch (_: Throwable) {}
        loudness = null
        try { mediaPlayer?.stop() } catch (_: Exception) {}
        try { mediaPlayer?.release() } catch (_: Exception) {}
        mediaPlayer = null
    }

    private fun syncBgNotification() {
        val item = currentItem ?: return
        MediaPlaybackService.updateVideo(
            ctx = this,
            title = item.title,
            playing = isPlaying,
            positionMs = positionMs,
            durationMs = durationMs,
            speed = speed,
            callbacks = MediaPlaybackService.VideoCallbacks(
                onPlay = { main.post { playPlayback() } },
                onPause = { main.post { pausePlayback() } },
                onToggle = { main.post { togglePlayPause() } },
                onNext = { main.post { if (currentIndex < playlist.lastIndex) openVideoAt(currentIndex + 1) } },
                onPrev = { main.post { if (currentIndex > 0) openVideoAt(currentIndex - 1) } },
                onSeek = { pos -> main.post { seekAccurate(pos) } },
                onStop = { main.post { bgAudio = false; pausePlayback() } },
            ),
        )
    }

    // ------------------------------------------------------------ Video Matrix & Tools

    private fun updateVideoTransform() {
        val tv = textureView ?: return
        if (viewW <= 0 || viewH <= 0 || videoW <= 0 || videoH <= 0) return

        val vw = viewW.toFloat()
        val vh = viewH.toFloat()
        val videoAspect = when (aspectMode) {
            AspectMode.R16_9 -> 16f / 9f
            AspectMode.R4_3 -> 4f / 3f
            else -> videoW.toFloat() / videoH.toFloat()
        }
        val viewAspect = vw / vh

        var sx = 1f
        var sy = 1f
        when (aspectMode) {
            AspectMode.STRETCH -> {
                sx = 1f
                sy = 1f
            }
            AspectMode.CROP -> {
                if (videoAspect > viewAspect) {
                    sx = videoAspect / viewAspect
                } else {
                    sy = viewAspect / videoAspect
                }
            }
            AspectMode.ORIGINAL -> {
                sx = videoW / vw
                sy = videoH / vh
            }
            AspectMode.FIT, AspectMode.R16_9, AspectMode.R4_3 -> {
                if (videoAspect > viewAspect) {
                    sy = viewAspect / videoAspect
                } else {
                    sx = videoAspect / viewAspect
                }
            }
        }

        val finalSx = sx * zoomScale
        val finalSy = sy * zoomScale
        val maxPanX = ((vw * finalSx - vw) / 2f).coerceAtLeast(0f)
        val maxPanY = ((vh * finalSy - vh) / 2f).coerceAtLeast(0f)
        panX = panX.coerceIn(-maxPanX, maxPanX)
        panY = panY.coerceIn(-maxPanY, maxPanY)

        val m = Matrix()
        m.setScale(finalSx, finalSy, vw / 2f, vh / 2f)
        m.postTranslate(panX, panY)
        tv.setTransform(m)
    }

    private fun cycleAspect() {
        val all = AspectMode.entries
        aspectMode = all[(aspectMode.ordinal + 1) % all.size]
        zoomScale = 1f
        panX = 0f
        panY = 0f
        updateVideoTransform()
        showGestureHud("info", L.t(aspectMode.key), "", 0f)
    }

    private fun cycleRotation() {
        val all = RotateMode.entries
        rotateMode = all[(rotateMode.ordinal + 1) % all.size]
        requestedOrientation = when (rotateMode) {
            RotateMode.AUTO -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            RotateMode.LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            RotateMode.PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        }
        isFullscreenLandscape = rotateMode == RotateMode.LANDSCAPE ||
            (rotateMode == RotateMode.AUTO && resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)
        hideSystemBars()
        main.postDelayed({ updateVideoTransform() }, 120)
        showGestureHud("info", L.t(rotateMode.key), "", 0f)
    }

    /**
     * One-tap fullscreen landscape toggle that bypasses the phone's system
     * Auto-Rotate lock (`SCREEN_ORIENTATION_SENSOR_LANDSCAPE` / `PORTRAIT`).
     */
    private fun toggleFullscreenLandscape() {
        val goingLandscape = !isFullscreenLandscape
        isFullscreenLandscape = goingLandscape
        rotateMode = if (goingLandscape) RotateMode.LANDSCAPE else RotateMode.PORTRAIT
        requestedOrientation = if (goingLandscape) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        hideSystemBars()
        main.postDelayed({ updateVideoTransform() }, 120)
        showGestureHud("info", L.t(if (goingLandscape) "fullscreen_on" else "fullscreen_off"), "", 0f)
    }

    private fun enterPip() {
        if (Build.VERSION.SDK_INT < 26) return
        try {
            val w = videoW.coerceAtLeast(1)
            val h = videoH.coerceAtLeast(1)
            val ratio = (w.toFloat() / h.toFloat()).coerceIn(0.42f, 2.38f)
            val r = Rational((ratio * 1000).roundToInt(), 1000)
            enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(r).build())
        } catch (_: Exception) {
        }
    }

    private fun takeScreenshot() {
        val bmp = try { textureView?.bitmap } catch (_: Exception) { null }
        if (bmp == null) {
            Toast.makeText(this, L.t("screenshot_fail"), Toast.LENGTH_SHORT).show()
            return
        }
        val name = "DDM_${System.currentTimeMillis()}.png"
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val cv = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/DownloadDeskManager")
                }
                val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)
                if (uri != null) {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                    }
                    Toast.makeText(this, L.t("screenshot_saved"), Toast.LENGTH_SHORT).show()
                    return
                }
            }
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "DownloadDeskManager")
            dir.mkdirs()
            val f = File(dir, name)
            FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            android.media.MediaScannerConnection.scanFile(this, arrayOf(f.absolutePath), arrayOf("image/png"), null)
            Toast.makeText(this, L.t("screenshot_saved"), Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
            Toast.makeText(this, L.t("screenshot_fail"), Toast.LENGTH_SHORT).show()
        }
    }

    private fun showGestureHud(kind: String, value: String, sub: String, fraction: Float) {
        gestureHudKind = kind
        gestureHudValue = value
        gestureHudSub = sub
        gestureHudFraction = fraction.coerceIn(0f, 1f)
        main.removeCallbacks(hideGestureHudTask)
        main.postDelayed(hideGestureHudTask, 950)
    }

    private fun scheduleHideHud() {
        main.removeCallbacks(hideHudTask)
        if (isPlaying && dialogKind == null) {
            main.postDelayed(hideHudTask, 3500)
        }
    }

    // ------------------------------------------------------------ MX Gesture Stage View

    private fun buildStageView(ctx: Context): View {
        val container = FrameLayout(ctx).apply { setBackgroundColor(android.graphics.Color.BLACK) }
        val tv = TextureView(ctx).apply {
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                    viewW = width.coerceAtLeast(1)
                    viewH = height.coerceAtLeast(1)
                    activeSurface = Surface(surface)
                    if (mediaPlayer == null) {
                        openVideoAt(currentIndex)
                    } else {
                        try { mediaPlayer?.setSurface(activeSurface) } catch (_: Exception) {}
                        updateVideoTransform()
                    }
                }
                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                    viewW = width.coerceAtLeast(1)
                    viewH = height.coerceAtLeast(1)
                    updateVideoTransform()
                }
                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                    try { mediaPlayer?.setSurface(null) } catch (_: Exception) {}
                    activeSurface?.release()
                    activeSurface = null
                    return true
                }
                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
            }
        }
        textureView = tv
        container.addView(tv, FrameLayout.LayoutParams(-1, -1))

        // Gesture Layer on top of TextureView (underneath Compose HUD controls)
        val gestureLayer = object : View(ctx) {
            private var mode = 0 // 0=none, 1=seek, 2=brightness, 3=volume, 4=pinch
            private var startX = 0f
            private var startY = 0f
            private var startPos = 0L
            private var scrubTarget = 0L
            private var startVol = 100
            private var startBright = 50
            private var lastPanX = 0f
            private var lastPanY = 0f

            private val scaleDetector = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    if (locked) return false
                    mode = 4
                    return true
                }
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    if (locked) return false
                    zoomScale = (zoomScale * detector.scaleFactor).coerceIn(0.5f, 4.0f)
                    updateVideoTransform()
                    showGestureHud("info", "${(zoomScale * 100).roundToInt()}%", L.t("zoom"), 0f)
                    return true
                }
            })

            private val tapDetector = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    if (locked) {
                        showUnlockHint = true
                        main.removeCallbacks(hideUnlockTask)
                        main.postDelayed(hideUnlockTask, 3000)
                        return true
                    }
                    showHud = !showHud
                    if (showHud) scheduleHideHud()
                    return true
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    if (locked) return true
                    val third = width / 3f
                    when {
                        e.x < third -> {
                            val target = (positionMs - 10_000L).coerceAtLeast(0L)
                            seekAccurate(target)
                            showGestureHud("seek", "« 10s", AudioEngine.formatTime(target), 0f)
                        }
                        e.x > third * 2f -> {
                            val target = (positionMs + 10_000L).coerceAtMost(durationMs)
                            seekAccurate(target)
                            showGestureHud("seek", "10s »", AudioEngine.formatTime(target), 0f)
                        }
                        else -> {
                            togglePlayPause()
                            showGestureHud("info", if (isPlaying) "▶" else "❚❚", "", 0f)
                        }
                    }
                    return true
                }

                override fun onLongPress(e: MotionEvent) {
                    if (locked || !isPlaying) return
                    fast2xHeld = true
                    applySpeed()
                }
            })

            override fun onTouchEvent(event: MotionEvent): Boolean {
                if (inPip) return false
                scaleDetector.onTouchEvent(event)
                tapDetector.onTouchEvent(event)

                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        mode = 0
                        startX = event.x
                        startY = event.y
                        lastPanX = event.x
                        lastPanY = event.y
                        startPos = positionMs
                        scrubTarget = positionMs
                        startVol = volumePct
                        startBright = brightnessPct
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (locked || fast2xHeld) return true
                        if (scaleDetector.isInProgress) {
                            mode = 4
                            return true
                        }
                        val dx = event.x - startX
                        val dy = event.y - startY
                        if (mode == 0 && (abs(dx) > 26f || abs(dy) > 26f)) {
                            // Ignore edge gestures near system bars
                            val margin = height * 0.08f
                            if (startY < margin || startY > height - margin) return true
                            mode = when {
                                zoomScale > 1.05f && event.pointerCount >= 2 -> 4
                                abs(dx) > abs(dy) * 1.2f -> 1
                                startX < width / 2f -> 2
                                else -> 3
                            }
                        }
                        when (mode) {
                            1 -> {
                                // Smooth MX seek: full width swipe = ~90s (or shorter for short clips)
                                val spanMs = durationMs.coerceIn(20_000L, 120_000L)
                                val deltaMs = ((dx / width.coerceAtLeast(1)) * spanMs).toLong()
                                scrubTarget = (startPos + deltaMs).coerceIn(0L, durationMs.coerceAtLeast(1L))
                                val sign = if (deltaMs >= 0L) "+" else "-"
                                showGestureHud(
                                    "seek",
                                    AudioEngine.formatTime(scrubTarget),
                                    "[$sign${AudioEngine.formatTime(abs(deltaMs))}]",
                                    if (durationMs > 0L) scrubTarget.toFloat() / durationMs else 0f,
                                )
                            }
                            2 -> {
                                val delta = ((-dy / (height * 0.65f)) * 100f).roundToInt()
                                setBrightnessPercent(startBright + delta)
                            }
                            3 -> {
                                val delta = ((-dy / (height * 0.65f)) * 160f).roundToInt()
                                setVolumePercent(startVol + delta)
                            }
                            4 -> {
                                if (zoomScale > 1.02f && event.pointerCount == 1) {
                                    panX += (event.x - lastPanX)
                                    panY += (event.y - lastPanY)
                                    updateVideoTransform()
                                }
                            }
                        }
                        lastPanX = event.x
                        lastPanY = event.y
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (fast2xHeld) {
                            fast2xHeld = false
                            applySpeed()
                        }
                        if (mode == 1) {
                            seekAccurate(scrubTarget)
                        }
                        mode = 0
                    }
                }
                return true
            }
        }
        container.addView(gestureLayer, FrameLayout.LayoutParams(-1, -1))
        return container
    }

    // ------------------------------------------------------------ Compose HUD

    @Composable
    private fun VideoPlayerUi() {
        val item = currentItem
        BackHandler(enabled = locked) {
            showUnlockHint = true
            main.removeCallbacks(hideUnlockTask)
            main.postDelayed(hideUnlockTask, 3000)
        }
        BackHandler(enabled = !locked && dialogKind != null) {
            dialogKind = null
            scheduleHideHud()
        }

        Box(Modifier.fillMaxSize().background(Color.Black)) {
            // Hardware TextureView + MX Gesture Engine
            AndroidView(factory = { buildStageView(it) }, modifier = Modifier.fillMaxSize())

            // Optional warm night filter tint
            if (nightFilter) {
                Box(Modifier.fillMaxSize().background(Color(0x3C1C0E00)))
            }

            // Crisp Subtitles Overlay
            if (!inPip && activeSubtitleText != null) {
                Box(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .padding(horizontal = 20.dp, vertical = if (showHud && !locked) 118.dp else 28.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0x99000000))
                        .padding(horizontal = 12.dp, vertical = 5.dp),
                ) {
                    Text(
                        text = activeSubtitleText!!,
                        color = Color.White,
                        fontSize = subtitleSizeSp.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                        style = TextStyle(textDirection = TextDirection.Content),
                    )
                }
            }

            // Long-press 2.0x boost badge
            if (fast2xHeld && !inPip) {
                Text(
                    "⏩ 2.0x",
                    color = Color.White,
                    fontWeight = FontWeight.ExtraBold,
                    fontSize = 14.sp,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .statusBarsPadding()
                        .padding(top = 18.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .background(Ui.Accent.copy(alpha = 0.88f))
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }

            // Resume-from-last-position quick pill
            if (resumePromptMs > 0L && !inPip && !locked) {
                Row(
                    Modifier
                        .align(Alignment.BottomStart)
                        .padding(start = 16.dp, bottom = if (showHud) 126.dp else 24.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xCC131720))
                        .border(1.dp, Ui.SelectLine.copy(alpha = 0.6f), RoundedCornerShape(14.dp))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(L.t("resumed_from", AudioEngine.formatTime(resumePromptMs)), color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    Text(
                        L.t("restart_beginning"),
                        color = Ui.AccentEnd,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.ExtraBold,
                        modifier = Modifier.clickable {
                            resumePromptMs = 0L
                            seekAccurate(0L)
                        },
                    )
                }
            }

            // Center MX Gesture HUD (Volume / Brightness / Seek / Zoom / Aspect)
            if (!inPip && gestureHudKind != null) {
                Box(
                    Modifier
                        .align(Alignment.Center)
                        .clip(RoundedCornerShape(18.dp))
                        .background(Color(0xC8111622))
                        .border(1.dp, Color(0x38FFFFFF), RoundedCornerShape(18.dp))
                        .padding(horizontal = 22.dp, vertical = 14.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        val icon = when (gestureHudKind) {
                            "vol" -> if (volumePct == 0) "🔇" else if (volumePct > 100) "🔊+" else "🔊"
                            "bright" -> "☀"
                            "seek" -> "⏱"
                            else -> ""
                        }
                        Text(
                            if (icon.isNotEmpty()) "$icon  $gestureHudValue" else gestureHudValue,
                            color = if (gestureHudKind == "vol" && volumePct > 100) Color(0xFFFBBF24) else Color.White,
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = 20.sp,
                        )
                        if (gestureHudSub.isNotEmpty()) {
                            Text(gestureHudSub, color = Color(0xFF94A3B8), fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        }
                        if (gestureHudKind == "vol" || gestureHudKind == "bright") {
                            Box(Modifier.width(120.dp).height(6.dp).clip(RoundedCornerShape(3.dp)).background(Color(0x44FFFFFF))) {
                                Box(
                                    Modifier
                                        .fillMaxWidth(gestureHudFraction)
                                        .fillMaxHeight()
                                        .background(if (gestureHudKind == "vol" && volumePct > 100) Color(0xFFFBBF24) else Ui.AccentEnd),
                                )
                            }
                        }
                    }
                }
            }

            // Screen Lock Unlock Button
            if (locked && showUnlockHint && !inPip) {
                Row(
                    Modifier
                        .align(Alignment.TopStart)
                        .statusBarsPadding()
                        .padding(16.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xCC131720))
                        .border(1.dp, Ui.AccentEnd, RoundedCornerShape(14.dp))
                        .clickable {
                            locked = false
                            showUnlockHint = false
                            showHud = true
                            scheduleHideHud()
                        }
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text("🔓", fontSize = 18.sp)
                    Text(L.t("unlock_screen"), color = Color.White, fontWeight = FontWeight.ExtraBold, fontSize = 13.sp)
                }
            }

            // Top & Bottom MX Controls HUD
            AnimatedVisibility(
                visible = showHud && !locked && !inPip,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.fillMaxSize(),
            ) {
                Box(Modifier.fillMaxSize()) {
                    // Top Gradient Header Bar
                    Row(
                        Modifier
                            .align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .background(Brush.verticalGradient(listOf(Color(0xCC000000), Color.Transparent)))
                            .statusBarsPadding()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PlayerPillButton(if (L.rtl) "→" else "←") { finish() }
                        Column(Modifier.weight(1f)) {
                            Text(
                                item?.title ?: "",
                                color = Color.White,
                                fontWeight = FontWeight.ExtraBold,
                                fontSize = 15.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = TextStyle(textDirection = TextDirection.Content),
                            )
                            val tags = buildList {
                                if (bgAudio) add("🎧")
                                if (abPointA >= 0L) add(if (abPointB > abPointA) "A⇄B" else "A…")
                                if (sleepEndAtMs > 0L) add("🌙")
                                if (nightFilter) add("🕶")
                            }
                            if (tags.isNotEmpty()) {
                                Text(tags.joinToString(" · "), color = Ui.AccentEnd, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                        if (audioTracks.size > 1) {
                            PlayerPillButton("🎵") { dialogKind = "audio" }
                        }
                        PlayerPillButton("CC", active = subtitleEnabled && subtitleCues.isNotEmpty()) { dialogKind = "sub" }
                        PlayerPillButton("🎧", active = bgAudio) {
                            bgAudio = !bgAudio
                            if (bgAudio) syncBgNotification() else MediaPlaybackService.stopIf(this@VideoPlayerActivity, MediaPlaybackService.Mode.VIDEO)
                            Toast.makeText(this@VideoPlayerActivity, if (bgAudio) L.t("bg_play_on") else L.t("bg_play_off"), Toast.LENGTH_SHORT).show()
                        }
                        if (Build.VERSION.SDK_INT >= 26) {
                            PlayerPillButton("⧉") { enterPip() }
                        }
                        PlayerPillButton("⋮") { dialogKind = "more" }
                    }

                    // Bottom Gradient Control Dock
                    Column(
                        Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xDD000000))))
                            .navigationBarsPadding()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                    ) {
                        // Timeline row
                        val dur = durationMs.coerceAtLeast(1L)
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(AudioEngine.formatTime(positionMs), color = Color.White, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                            Slider(
                                value = positionMs.toFloat().coerceIn(0f, dur.toFloat()),
                                onValueChange = {
                                    main.removeCallbacks(hideHudTask)
                                    positionMs = it.toLong()
                                },
                                onValueChangeFinished = {
                                    seekAccurate(positionMs)
                                    scheduleHideHud()
                                },
                                valueRange = 0f..dur.toFloat(),
                                colors = SliderDefaults.colors(
                                    thumbColor = Ui.AccentEnd,
                                    activeTrackColor = Ui.Accent,
                                    inactiveTrackColor = Color(0x55FFFFFF),
                                ),
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                if (showRemaining) "-${AudioEngine.formatTime((dur - positionMs).coerceAtLeast(0L))}" else AudioEngine.formatTime(dur),
                                color = Color.White,
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.sp,
                                modifier = Modifier.clickable { showRemaining = !showRemaining },
                            )
                        }

                        // Action Buttons Row (Lock | Prev | Play/Pause | Next | Speed | Rotate | Aspect)
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            PlayerPillButton("🔒") {
                                locked = true
                                showHud = false
                                showUnlockHint = true
                                main.removeCallbacks(hideUnlockTask)
                                main.postDelayed(hideUnlockTask, 2200)
                            }
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                PlayerPillButton("⏮", enabled = currentIndex > 0) { openVideoAt(currentIndex - 1) }
                                Box(
                                    Modifier
                                        .size(52.dp)
                                        .clip(CircleShape)
                                        .background(Ui.Gradient)
                                        .clickable { togglePlayPause() },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        if (isPlaying) "❚❚" else "▶",
                                        color = Color.White,
                                        fontSize = if (isPlaying) 18.sp else 21.sp,
                                        fontWeight = FontWeight.ExtraBold,
                                    )
                                }
                                PlayerPillButton("⏭", enabled = currentIndex < playlist.lastIndex) { openVideoAt(currentIndex + 1) }
                            }
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                PlayerTextChip("${"%.2f".format(speed).trimEnd('0').trimEnd('.')}x", active = speed != 1f) { dialogKind = "speed" }
                                PlayerPillButton("⊞", active = aspectMode != AspectMode.FIT || zoomScale != 1f) { cycleAspect() }
                                PlayerIconButton(active = isFullscreenLandscape, onClick = { toggleFullscreenLandscape() }) {
                                    FullscreenGlyph(exit = isFullscreenLandscape, color = Color.White)
                                }
                            }
                        }
                    }
                }
            }

            // Dialogs
            when (dialogKind) {
                "speed" -> VideoSpeedDialog()
                "sub" -> SubtitleSettingsDialog()
                "audio" -> AudioTracksDialog()
                "more" -> MoreToolsDialog()
                "sleep" -> VideoSleepDialog()
                "info" -> VideoInfoDialog()
            }
        }
    }

    @Composable
    private fun PlayerPillButton(glyph: String, active: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
        PlayerIconButton(active = active, enabled = enabled, onClick = onClick) {
            Text(glyph, color = if (enabled) Color.White else Color(0x55FFFFFF), fontWeight = FontWeight.ExtraBold, fontSize = 15.sp)
        }
    }

    @Composable
    private fun PlayerIconButton(active: Boolean = false, enabled: Boolean = true, onClick: () -> Unit, content: @Composable () -> Unit) {
        Box(
            Modifier
                .size(38.dp)
                .clip(RoundedCornerShape(11.dp))
                .background(if (active) Ui.Accent.copy(alpha = 0.85f) else Color(0x66000000))
                .border(1.dp, if (active) Color.White else Color(0x33FFFFFF), RoundedCornerShape(11.dp))
                .clickable(enabled = enabled) {
                    scheduleHideHud()
                    onClick()
                },
            contentAlignment = Alignment.Center,
        ) {
            content()
        }
    }

    /** Crisp 4-corner expand/collapse icon for 1-tap Fullscreen Landscape toggle. */
    @Composable
    private fun FullscreenGlyph(exit: Boolean, color: Color) {
        Canvas(Modifier.size(18.dp)) {
            val w = size.width
            val h = size.height
            val sw = w * 0.12f
            val m = w * 0.14f
            val arm = w * 0.24f
            val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
            if (!exit) {
                // Four outward corners (enter fullscreen)
                val tl = Path().apply { moveTo(m, m + arm); lineTo(m, m); lineTo(m + arm, m) }
                val tr = Path().apply { moveTo(w - m - arm, m); lineTo(w - m, m); lineTo(w - m, m + arm) }
                val bl = Path().apply { moveTo(m, h - m - arm); lineTo(m, h - m); lineTo(m + arm, h - m) }
                val br = Path().apply { moveTo(w - m - arm, h - m); lineTo(w - m, h - m); lineTo(w - m, h - m - arm) }
                drawPath(tl, color, style = stroke)
                drawPath(tr, color, style = stroke)
                drawPath(bl, color, style = stroke)
                drawPath(br, color, style = stroke)
            } else {
                // Four inward corners (exit fullscreen)
                val c = m + arm
                val tl = Path().apply { moveTo(m, c); lineTo(c, c); lineTo(c, m) }
                val tr = Path().apply { moveTo(w - m, c); lineTo(w - c, c); lineTo(w - c, m) }
                val bl = Path().apply { moveTo(m, h - c); lineTo(c, h - c); lineTo(c, h - m) }
                val br = Path().apply { moveTo(w - m, h - c); lineTo(w - c, h - c); lineTo(w - c, h - m) }
                drawPath(tl, color, style = stroke)
                drawPath(tr, color, style = stroke)
                drawPath(bl, color, style = stroke)
                drawPath(br, color, style = stroke)
            }
        }
    }

    @Composable
    private fun PlayerTextChip(text: String, active: Boolean, onClick: () -> Unit) {
        Box(
            Modifier
                .height(38.dp)
                .clip(RoundedCornerShape(11.dp))
                .background(if (active) Ui.Accent.copy(alpha = 0.85f) else Color(0x66000000))
                .border(1.dp, if (active) Color.White else Color(0x33FFFFFF), RoundedCornerShape(11.dp))
                .clickable {
                    scheduleHideHud()
                    onClick()
                }
                .padding(horizontal = 9.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(text, color = Color.White, fontWeight = FontWeight.ExtraBold, fontSize = 12.sp)
        }
    }

    @Composable
    private fun VideoSpeedDialog() {
        val presets = listOf(0.25f, 0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f, 2.5f, 3.0f)
        AlertDialog(
            onDismissRequest = { dialogKind = null; scheduleHideHud() },
            containerColor = Ui.Card,
            title = { Text("⚡ " + L.t("playback_speed") + " (${"%.2f".format(speed)}x)", color = Ui.Ink, fontWeight = FontWeight.ExtraBold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                        SquareButton({ speed = (speed - 0.05f).coerceIn(0.25f, 3f); applySpeed() }) { Text("−", color = Ui.Ink, fontSize = 20.sp, fontWeight = FontWeight.Bold) }
                        Text("${"%.2f".format(speed)}x", color = Ui.AccentEnd, fontSize = 20.sp, fontWeight = FontWeight.ExtraBold, modifier = Modifier.padding(horizontal = 20.dp))
                        SquareButton({ speed = (speed + 0.05f).coerceIn(0.25f, 3f); applySpeed() }) { Text("+", color = Ui.Ink, fontSize = 20.sp, fontWeight = FontWeight.Bold) }
                    }
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        presets.forEach { s ->
                            val on = abs(speed - s) < 0.02f
                            Text(
                                "${s}x",
                                color = if (on) Color.White else Ui.Label,
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (on) Ui.Gradient else SolidColor(Ui.Soft))
                                    .clickable { speed = s; applySpeed() }
                                    .padding(horizontal = 11.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { dialogKind = null; scheduleHideHud() }) { Text(L.t("done"), color = Ui.AccentEnd, fontWeight = FontWeight.Bold) } },
        )
    }

    @Composable
    private fun SubtitleSettingsDialog() {
        AlertDialog(
            onDismissRequest = { dialogKind = null; scheduleHideHud() },
            containerColor = Ui.Card,
            title = { Text("CC · " + L.t("subtitles"), color = Ui.Ink, fontWeight = FontWeight.ExtraBold) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Ui.Gradient)
                            .clickable {
                                try {
                                    pickSubtitle.launch(arrayOf("*/*"))
                                } catch (_: Exception) {
                                }
                            }
                            .padding(horizontal = 14.dp, vertical = 11.dp),
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        Text("📂 " + L.t("pick_subtitle"), color = Color.White, fontWeight = FontWeight.ExtraBold, fontSize = 14.sp)
                    }
                    if (subtitleName.isNotEmpty()) {
                        Text(subtitleName, color = Ui.AccentEnd, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(L.t("sub_show"), color = Ui.Ink, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        Switch(
                            checked = subtitleEnabled,
                            onCheckedChange = { subtitleEnabled = it },
                            colors = SwitchDefaults.colors(checkedTrackColor = Ui.Accent, checkedThumbColor = Color.White),
                        )
                    }
                    HorizontalDivider(color = Ui.Line)
                    Text("${L.t("text_size")}: ${subtitleSizeSp.toInt()}sp", color = Ui.Ink, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    Slider(
                        value = subtitleSizeSp,
                        onValueChange = { subtitleSizeSp = it },
                        valueRange = 13f..34f,
                        colors = SliderDefaults.colors(thumbColor = Ui.AccentEnd, activeTrackColor = Ui.Accent),
                    )
                    Text("${L.t("sub_sync")}: ${"%.1f".format(subtitleOffsetMs / 1000f)}s", color = Ui.Ink, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        listOf(-500L to "-0.5s", -100L to "-0.1s", 0L to "0s", 100L to "+0.1s", 500L to "+0.5s").forEach { (d, lbl) ->
                            Text(
                                lbl,
                                color = Ui.Ink,
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.sp,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(Ui.Soft)
                                    .clickable { subtitleOffsetMs = if (d == 0L) 0L else subtitleOffsetMs + d }
                                    .padding(horizontal = 9.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { dialogKind = null; scheduleHideHud() }) { Text(L.t("done"), color = Ui.AccentEnd, fontWeight = FontWeight.Bold) } },
        )
    }

    @Composable
    private fun AudioTracksDialog() {
        AlertDialog(
            onDismissRequest = { dialogKind = null; scheduleHideHud() },
            containerColor = Ui.Card,
            title = { Text("🎵 " + L.t("audio_track"), color = Ui.Ink, fontWeight = FontWeight.ExtraBold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    audioTracks.forEach { (idx, name) ->
                        val on = idx == selectedAudioTrack
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (on) Ui.Select else Ui.Soft)
                                .clickable { selectAudioTrack(idx); dialogKind = null; scheduleHideHud() }
                                .padding(horizontal = 14.dp, vertical = 11.dp),
                        ) {
                            Text((if (on) "✓ " else "") + name, color = if (on) Ui.AccentEnd else Ui.Ink, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { dialogKind = null; scheduleHideHud() }) { Text(L.t("cancel"), color = Ui.Muted) } },
        )
    }

    @Composable
    private fun MoreToolsDialog() {
        AlertDialog(
            onDismissRequest = { dialogKind = null; scheduleHideHud() },
            containerColor = Ui.Card,
            title = { Text(L.t("player_tools"), color = Ui.Ink, fontWeight = FontWeight.ExtraBold) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ToolOptionRow("🔄", L.t(rotateMode.key)) {
                        cycleRotation()
                        dialogKind = null
                        scheduleHideHud()
                    }
                    ToolOptionRow("📷", L.t("take_screenshot")) {
                        dialogKind = null
                        main.postDelayed({ takeScreenshot() }, 120)
                    }
                    ToolOptionRow("🔁", when {
                        abPointA < 0L -> L.t("ab_set_a")
                        abPointB < 0L -> L.t("ab_set_b", AudioEngine.formatTime(abPointA))
                        else -> L.t("ab_clear")
                    }) {
                        when {
                            abPointA < 0L -> abPointA = positionMs
                            abPointB < 0L -> {
                                if (positionMs > abPointA + 500L) abPointB = positionMs
                            }
                            else -> {
                                abPointA = -1L
                                abPointB = -1L
                            }
                        }
                        dialogKind = null
                        scheduleHideHud()
                    }
                    ToolOptionRow("🕶", L.t("night_mode") + if (nightFilter) " ✓" else "") {
                        nightFilter = !nightFilter
                        dialogKind = null
                        scheduleHideHud()
                    }
                    ToolOptionRow("🌙", L.t("sleep_timer")) { dialogKind = "sleep" }
                    ToolOptionRow("⏮", L.t("restart_beginning")) {
                        seekAccurate(0L)
                        dialogKind = null
                        scheduleHideHud()
                    }
                    ToolOptionRow("ℹ", L.t("video_info")) { dialogKind = "info" }
                }
            },
            confirmButton = { TextButton(onClick = { dialogKind = null; scheduleHideHud() }) { Text(L.t("done"), color = Ui.AccentEnd, fontWeight = FontWeight.Bold) } },
        )
    }

    @Composable
    private fun ToolOptionRow(icon: String, label: String, onClick: () -> Unit) {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Ui.Soft)
                .clickable(onClick = onClick)
                .padding(horizontal = 14.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(icon, fontSize = 17.sp)
            Text(label, color = Ui.Ink, fontWeight = FontWeight.Bold, fontSize = 14.sp)
        }
    }

    @Composable
    private fun VideoSleepDialog() {
        AlertDialog(
            onDismissRequest = { dialogKind = null; scheduleHideHud() },
            containerColor = Ui.Card,
            title = { Text("🌙 " + L.t("sleep_timer"), color = Ui.Ink, fontWeight = FontWeight.ExtraBold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(0, 15, 30, 45, 60).forEach { mins ->
                        ToolOptionRow(if (mins == 0) "✕" else "🌙", if (mins == 0) L.t("sleep_off") else L.t("sleep_mins", mins)) {
                            sleepEndAtMs = if (mins == 0) 0L else System.currentTimeMillis() + mins * 60_000L
                            dialogKind = null
                            scheduleHideHud()
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { dialogKind = null; scheduleHideHud() }) { Text(L.t("cancel"), color = Ui.Muted) } },
        )
    }

    @Composable
    private fun VideoInfoDialog() {
        val it = currentItem
        AlertDialog(
            onDismissRequest = { dialogKind = null; scheduleHideHud() },
            containerColor = Ui.Card,
            title = { Text("ℹ " + L.t("video_info"), color = Ui.Ink, fontWeight = FontWeight.ExtraBold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (it != null) {
                        Text(it.title, color = Ui.Ink, fontWeight = FontWeight.ExtraBold, fontSize = 14.sp)
                        Text("${videoW}×${videoH} · ${AudioEngine.formatTime(durationMs)} · ${Format.size(it.size)}", color = Ui.AccentEnd, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        if (it.path != null) Text(it.path, color = Ui.Muted, fontSize = 11.sp, style = TextStyle(textDirection = TextDirection.Ltr))
                    }
                }
            },
            confirmButton = { TextButton(onClick = { dialogKind = null; scheduleHideHud() }) { Text(L.t("done"), color = Ui.AccentEnd, fontWeight = FontWeight.Bold) } },
        )
    }
}
