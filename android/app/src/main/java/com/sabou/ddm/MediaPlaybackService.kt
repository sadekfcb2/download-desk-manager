package com.sabou.ddm

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Unified foreground media service with native MediaSession & lockscreen controls.
 * Powers:
 *  - Built-in Audio Player (Prev / Play-Pause / Next / Seek / Album Art)
 *  - Browser Background Playback (YouTube & web media when screen is off)
 *  - Video Player Background Audio mode
 */
class MediaPlaybackService : Service() {
    private var session: MediaSession? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var noisyRegistered = false

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                when (mode) {
                    Mode.AUDIO -> AudioEngine.pause()
                    Mode.BROWSER -> Tabs.activePause?.invoke()
                    Mode.VIDEO -> videoCallbacks?.onPause?.invoke()
                    Mode.NONE -> {}
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        wakeLock = getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ddm:media")
            ?.apply { setReferenceCounted(false) }

        session = MediaSession(this, "DdmMediaSession").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = dispatchPlayPause(forcePlay = true)
                override fun onPause() = dispatchPlayPause(forcePlay = false)
                override fun onSkipToNext() = dispatchNext()
                override fun onSkipToPrevious() = dispatchPrev()
                override fun onSeekTo(pos: Long) {
                    when (mode) {
                        Mode.AUDIO -> AudioEngine.seekTo(pos)
                        Mode.VIDEO -> videoCallbacks?.onSeek?.invoke(pos)
                        else -> {}
                    }
                }
                override fun onStop() = dispatchStop()
            })
            isActive = true
        }

        try {
            val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(noisyReceiver, filter, RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(noisyReceiver, filter)
            }
            noisyRegistered = true
        } catch (_: Exception) {
        }

        promoteForeground(buildNotification())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE -> dispatchToggle()
            ACTION_NEXT -> dispatchNext()
            ACTION_PREV -> dispatchPrev()
            ACTION_STOP -> {
                dispatchStop()
                return START_NOT_STICKY
            }
            ACTION_SYNC, null -> syncNow()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        instance = null
        releaseWake()
        if (noisyRegistered) {
            try {
                unregisterReceiver(noisyReceiver)
            } catch (_: Exception) {
            }
            noisyRegistered = false
        }
        try {
            session?.isActive = false
            session?.release()
        } catch (_: Exception) {
        }
        session = null
        super.onDestroy()
    }

    private fun dispatchToggle() {
        when (mode) {
            Mode.AUDIO -> AudioEngine.togglePlayPause()
            Mode.BROWSER -> Tabs.activeToggle?.invoke()
            Mode.VIDEO -> videoCallbacks?.onToggle?.invoke()
            Mode.NONE -> stopSelfClean()
        }
    }

    private fun dispatchPlayPause(forcePlay: Boolean) {
        when (mode) {
            Mode.AUDIO -> if (forcePlay) AudioEngine.play() else AudioEngine.pause()
            Mode.BROWSER -> Tabs.activeToggle?.invoke()
            Mode.VIDEO -> if (forcePlay) videoCallbacks?.onPlay?.invoke() else videoCallbacks?.onPause?.invoke()
            Mode.NONE -> {}
        }
    }

    private fun dispatchNext() {
        when (mode) {
            Mode.AUDIO -> AudioEngine.next()
            Mode.VIDEO -> videoCallbacks?.onNext?.invoke()
            else -> {}
        }
    }

    private fun dispatchPrev() {
        when (mode) {
            Mode.AUDIO -> AudioEngine.previous()
            Mode.VIDEO -> videoCallbacks?.onPrev?.invoke()
            else -> {}
        }
    }

    private fun dispatchStop() {
        when (mode) {
            Mode.AUDIO -> AudioEngine.stop()
            Mode.BROWSER -> Tabs.activeStop?.invoke()
            Mode.VIDEO -> videoCallbacks?.onStop?.invoke()
            Mode.NONE -> {}
        }
        mode = Mode.NONE
        stopSelfClean()
    }

    private fun stopSelfClean() {
        releaseWake()
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        stopSelf()
    }

    private fun syncNow() {
        if (mode == Mode.NONE) {
            stopSelfClean()
            return
        }
        if (currentPlaying) {
            try {
                wakeLock?.acquire(60 * 60 * 1000L)
            } catch (_: Exception) {
            }
        } else {
            releaseWake()
        }
        updateMediaSession()
        val notif = buildNotification()
        if (currentPlaying) {
            promoteForeground(notif)
        } else {
            try {
                getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, notif)
            } catch (_: Exception) {
            }
        }
    }

    private fun promoteForeground(notif: Notification) {
        try {
            val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0
            ServiceCompat.startForeground(this, NOTIF_ID, notif, type)
        } catch (_: Exception) {
            try {
                getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, notif)
            } catch (_: Exception) {
            }
        }
    }

    private fun releaseWake() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
    }

    private fun updateMediaSession() {
        val s = session ?: return
        val actions = PlaybackState.ACTION_PLAY or
            PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_STOP or
            (if (mode == Mode.AUDIO || mode == Mode.VIDEO) PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_SEEK_TO else 0L)

        val state = PlaybackState.Builder()
            .setActions(actions)
            .setState(
                if (currentPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                currentPositionMs,
                if (currentPlaying) currentSpeed else 0f,
            )
            .build()
        s.setPlaybackState(state)

        val meta = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, currentTitle.ifBlank { getString(R.string.app_name) })
            .putString(MediaMetadata.METADATA_KEY_ARTIST, currentSubtitle)
            .apply {
                if (currentDurationMs > 0L) putLong(MediaMetadata.METADATA_KEY_DURATION, currentDurationMs)
                currentArt?.let { putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it) }
            }
            .build()
        s.setMetadata(meta)
    }

    private fun servicePending(action: String, code: Int): PendingIntent = PendingIntent.getService(
        this,
        code,
        Intent(this, MediaPlaybackService::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun contentPending(): PendingIntent {
        val intent = when (mode) {
            Mode.VIDEO -> Intent(this, VideoPlayerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            Mode.AUDIO -> Intent(this, MainActivity::class.java)
                .putExtra(EXTRA_PAGE, "audio")
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            Mode.BROWSER -> Intent(this, MainActivity::class.java)
                .putExtra(EXTRA_PAGE, "browser")
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            Mode.NONE -> Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        return PendingIntent.getActivity(
            this,
            50,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    @Suppress("DEPRECATION")
    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, DdmApp.CH_MEDIA)
        } else {
            Notification.Builder(this)
        }
        val playPauseIcon = if (currentPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        val playPauseLabel = if (currentPlaying) L.t("pause") else L.t("resume")

        builder
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(currentTitle.ifBlank { getString(R.string.app_name) })
            .setContentText(currentSubtitle)
            .setContentIntent(contentPending())
            .setOngoing(currentPlaying)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)

        currentArt?.let { builder.setLargeIcon(it) }

        val style = Notification.MediaStyle()
        session?.let { style.setMediaSession(it.sessionToken) }

        if (mode == Mode.AUDIO || mode == Mode.VIDEO) {
            builder.addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_media_previous,
                    L.t("prev_track"),
                    servicePending(ACTION_PREV, 10),
                ).build()
            )
            builder.addAction(
                Notification.Action.Builder(
                    playPauseIcon,
                    playPauseLabel,
                    servicePending(ACTION_TOGGLE, 11),
                ).build()
            )
            builder.addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_media_next,
                    L.t("next_track"),
                    servicePending(ACTION_NEXT, 12),
                ).build()
            )
            builder.addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    L.t("close_short"),
                    servicePending(ACTION_STOP, 13),
                ).build()
            )
            style.setShowActionsInCompactView(0, 1, 2)
        } else {
            builder.addAction(
                Notification.Action.Builder(
                    playPauseIcon,
                    playPauseLabel,
                    servicePending(ACTION_TOGGLE, 11),
                ).build()
            )
            builder.addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    L.t("close_short"),
                    servicePending(ACTION_STOP, 13),
                ).build()
            )
            style.setShowActionsInCompactView(0, 1)
        }
        builder.setStyle(style)
        return builder.build()
    }

    enum class Mode { NONE, AUDIO, BROWSER, VIDEO }

    data class VideoCallbacks(
        val onPlay: () -> Unit,
        val onPause: () -> Unit,
        val onToggle: () -> Unit,
        val onNext: () -> Unit,
        val onPrev: () -> Unit,
        val onSeek: (Long) -> Unit,
        val onStop: () -> Unit,
    )

    companion object {
        private const val NOTIF_ID = 42
        private const val ACTION_SYNC = "com.sabou.ddm.media.SYNC"
        private const val ACTION_TOGGLE = "com.sabou.ddm.media.TOGGLE"
        private const val ACTION_NEXT = "com.sabou.ddm.media.NEXT"
        private const val ACTION_PREV = "com.sabou.ddm.media.PREV"
        private const val ACTION_STOP = "com.sabou.ddm.media.STOP"
        const val EXTRA_PAGE = "com.sabou.ddm.OPEN_PAGE"

        @Volatile private var instance: MediaPlaybackService? = null
        @Volatile var mode: Mode = Mode.NONE
            private set
        @Volatile private var currentTitle: String = ""
        @Volatile private var currentSubtitle: String = ""
        @Volatile private var currentPlaying: Boolean = false
        @Volatile private var currentDurationMs: Long = 0L
        @Volatile private var currentPositionMs: Long = 0L
        @Volatile private var currentSpeed: Float = 1f
        @Volatile private var currentArt: Bitmap? = null
        @Volatile var videoCallbacks: VideoCallbacks? = null

        fun updateAudio(
            ctx: Context,
            title: String,
            artist: String,
            playing: Boolean,
            positionMs: Long,
            durationMs: Long,
            speed: Float,
            art: Bitmap?,
        ) {
            mode = Mode.AUDIO
            currentTitle = title
            currentSubtitle = artist
            currentPlaying = playing
            currentPositionMs = positionMs
            currentDurationMs = durationMs
            currentSpeed = speed
            currentArt = art
            push(ctx)
        }

        fun updateBrowser(ctx: Context, title: String, subtitle: String, playing: Boolean) {
            // Don't overwrite active Audio Player if Audio is actively playing
            if (mode == Mode.AUDIO && AudioEngine.isPlaying) return
            mode = Mode.BROWSER
            currentTitle = title
            currentSubtitle = subtitle
            currentPlaying = playing
            currentPositionMs = 0L
            currentDurationMs = 0L
            currentSpeed = 1f
            currentArt = null
            push(ctx)
        }

        fun updateVideo(
            ctx: Context,
            title: String,
            playing: Boolean,
            positionMs: Long,
            durationMs: Long,
            speed: Float,
            callbacks: VideoCallbacks?,
        ) {
            mode = Mode.VIDEO
            videoCallbacks = callbacks
            currentTitle = title
            currentSubtitle = L.t("bg_video_playing")
            currentPlaying = playing
            currentPositionMs = positionMs
            currentDurationMs = durationMs
            currentSpeed = speed
            currentArt = null
            push(ctx)
        }

        fun stopIf(ctx: Context, expected: Mode) {
            if (mode != expected) return
            mode = Mode.NONE
            currentPlaying = false
            if (expected == Mode.VIDEO) videoCallbacks = null
            instance?.stopSelfClean() ?: try {
                ctx.stopService(Intent(ctx, MediaPlaybackService::class.java))
            } catch (_: Exception) {
            }
        }

        private fun push(ctx: Context) {
            val svc = instance
            if (svc != null) {
                svc.syncNow()
                return
            }
            val i = Intent(ctx, MediaPlaybackService::class.java).setAction(ACTION_SYNC)
            try {
                if (currentPlaying) {
                    ContextCompat.startForegroundService(ctx, i)
                } else {
                    ctx.startService(i)
                }
            } catch (_: Exception) {
            }
        }
    }
}
