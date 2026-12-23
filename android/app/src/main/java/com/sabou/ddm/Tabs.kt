package com.sabou.ddm

import android.app.Activity
import android.view.View
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * The browser's open pages: ordinary and private ones, one shown at a time.
 * Ordinary tabs are persisted to tabs.json and automatically restored across
 * full app restarts; private tabs are wiped when closed.
 */
class Tabs(private val activity: Activity, private val onDownload: (Adding) -> Unit) {
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val file = File(activity.filesDir, "tabs.json")
    private var restoring = false
    private val saveTask = Runnable { writeDisk() }

    val all = mutableStateListOf<Browser>()

    var current by mutableStateOf(loadInitial())
        private set

    /** The browser page shows on the screen. */
    private var shown = false

    /** Last tab that reported active HTML5 audio/video playback. */
    private var mediaTab: Browser? = null

    init {
        // private pages of a run that was cut short: nothing of them stays
        wipePrivate()
        activePause = { pauseAllMedia() }
        activeToggle = { toggleActiveMedia() }
        activeStop = { stopBackgroundMedia() }
    }

    private fun loadInitial(): Browser {
        restoring = true
        try {
            if (file.isFile) {
                val root = JSONObject(file.readText())
                val arr = root.optJSONArray("tabs")
                val active = root.optInt("active", 0)
                if (arr != null && arr.length() > 0) {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val u = o.optString("u", "")
                        val t = o.optString("t", "")
                        val h = o.optBoolean("h", u.isEmpty())
                        val b = make(false)
                        if (u.isNotEmpty() || t.isNotEmpty() || h) b.restore(u, t, h)
                        all += b
                    }
                    if (all.isNotEmpty()) {
                        return all[active.coerceIn(0, all.lastIndex)]
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            restoring = false
        }
        val first = make(false)
        all += first
        return first
    }

    private fun make(incognito: Boolean): Browser = Browser(activity, incognito, onDownload).also { b ->
        b.onNewTab = { link -> open(link, b.incognito) }
        b.onPopup = { add(b.incognito) }
        b.onClosed = { main.post { close(b) } }
        b.onMediaState = { playing, mediaTitle ->
            if (playing) {
                mediaTab = b
                // Pause local audio player cleanly if browser media starts playing
                if (AudioEngine.isPlaying) AudioEngine.pause()
                if (Web.bgPlay) {
                    MediaPlaybackService.updateBrowser(
                        ctx = activity,
                        title = mediaTitle.ifBlank { b.title.ifBlank { L.t("ddm_browser") } },
                        subtitle = b.site ?: L.t("bg_play"),
                        playing = true,
                    )
                }
            } else if (mediaTab === b) {
                if (Web.bgPlay && MediaPlaybackService.mode == MediaPlaybackService.Mode.BROWSER) {
                    MediaPlaybackService.updateBrowser(
                        ctx = activity,
                        title = mediaTitle.ifBlank { b.title.ifBlank { L.t("ddm_browser") } },
                        subtitle = b.site ?: L.t("bg_play"),
                        playing = false,
                    )
                }
            }
        }
        if (!incognito) b.onChanged = { scheduleSave() }
    }

    val ordinary: List<Browser> get() = all.filter { !it.incognito }
    val privates: List<Browser> get() = all.filter { it.incognito }

    /** A new page (empty: the start page), shown at once. */
    fun add(incognito: Boolean): Browser {
        val b = make(incognito)
        all += b
        select(b)
        scheduleSave()
        return b
    }

    /** A link in a new page. */
    fun open(link: String, incognito: Boolean) {
        add(incognito).open(link)
    }

    fun select(b: Browser) {
        if (b === current) {
            if (shown) b.ensureLoaded()
            return
        }
        current.findClear()
        if (!Web.bgPlay || !current.mediaPlaying) current.pause(force = true)
        current = b
        if (shown) {
            b.ensureLoaded()
            b.resume()
        }
        scheduleSave()
    }

    fun close(b: Browser) {
        val i = all.indexOf(b)
        if (i < 0) return
        all.removeAt(i)
        if (mediaTab === b) {
            mediaTab = null
            if (MediaPlaybackService.mode == MediaPlaybackService.Mode.BROWSER) {
                MediaPlaybackService.stopIf(activity, MediaPlaybackService.Mode.BROWSER)
            }
        }
        if (b === current) {
            val same = all.filter { it.incognito == b.incognito }
            current = same.getOrNull((same.size - 1).coerceAtMost(i)) ?: all.lastOrNull() ?: make(false).also { all += it }
            if (shown) {
                current.ensureLoaded()
                current.resume()
            }
        }
        b.destroy()
        if (all.none { it.incognito } && b.incognito) wipePrivate()
        scheduleSave()
    }

    /** Close all the ordinary pages, or all the private ones. */
    fun closeAll(incognito: Boolean) {
        all.filter { it.incognito == incognito }.forEach { close(it) }
        if (!incognito && all.none { !it.incognito }) {
            val b = make(false)
            all.add(0, b)
            select(b)
        }
        scheduleSave()
    }

    private fun scheduleSave() {
        if (restoring) return
        main.removeCallbacks(saveTask)
        main.postDelayed(saveTask, 200)
    }

    /** Persist all ordinary tabs synchronously (safe for onPause / onStop / app swipe-kill). */
    fun saveNow() {
        main.removeCallbacks(saveTask)
        writeDisk()
    }

    private fun writeDisk() {
        try {
            val ord = ordinary
            val arr = JSONArray()
            ord.forEach { t ->
                arr.put(JSONObject().put("u", t.url).put("t", t.title).put("h", t.home))
            }
            val activeIdx = ord.indexOf(current).let { if (it >= 0) it else 0 }
            val root = JSONObject().put("active", activeIdx).put("tabs", arr)
            val tmp = File(file.path + ".tmp")
            tmp.writeText(root.toString())
            if (!tmp.renameTo(file)) {
                file.writeText(root.toString())
                tmp.delete()
            }
        } catch (_: Exception) {
        }
    }

    /** What the private pages kept: gone. */
    private fun wipePrivate() {
        if (!privateApart) return
        try {
            val store = ProfileStore.getInstance()
            if (PRIVATE in store.allProfileNames) {
                store.getProfile(PRIVATE)?.let { p ->
                    p.cookieManager.removeAllCookies(null)
                    p.webStorage.deleteAllData()
                }
                store.deleteProfile(PRIVATE)
            }
        } catch (_: Exception) {
        }
    }

    val fullscreen: View? get() = current.fullscreen

    /** True when any open browser tab is actively playing HTML5 audio/video. */
    val anyMediaPlaying: Boolean get() = all.any { it.mediaPlaying }

    /** The tab currently playing media (for keeping it attached in background). */
    val activeMediaTab: Browser? get() = mediaTab?.takeIf { it in all && it.mediaPlaying } ?: all.firstOrNull { it.mediaPlaying }

    fun exitFullscreen() = current.exitFullscreen()

    /** Called on Activity ON_PAUSE / ON_STOP so YouTube / web audio survives going to background. */
    fun onAppBackgrounded() {
        saveNow()
        if (!Web.bgPlay) return
        val active = activeMediaTab ?: current.takeIf { it.url.startsWith("http") && (it.mediaPlaying || it.isVideoPage()) }
        if (active != null) {
            mediaTab = active
            active.keepPlayingInBackground()
            MediaPlaybackService.updateBrowser(
                ctx = activity,
                title = active.title.ifBlank { L.t("ddm_browser") },
                subtitle = active.site ?: L.t("bg_play"),
                playing = true,
            )
        }
    }

    fun pause() {
        shown = false
        if (!Web.bgPlay) {
            current.pause(force = true)
        } else {
            val active = activeMediaTab
                ?: current.takeIf { it.mediaPlaying || it.isVideoPage() }
            if (active != null && active.url.startsWith("http")) {
                mediaTab = active
                active.keepPlayingInBackground()
                MediaPlaybackService.updateBrowser(
                    ctx = activity,
                    title = active.title.ifBlank { L.t("ddm_browser") },
                    subtitle = active.site ?: L.t("bg_play"),
                    playing = active.mediaPlaying,
                )
            }
        }
        saveNow()
    }

    fun resume() {
        shown = true
        current.ensureLoaded()
        current.resume()
    }

    fun applyTextZoom() = all.forEach { it.applyTextZoom() }

    /** Toggle background playback live across all open tabs and service notification. */
    fun applyBgPlay() {
        all.forEach { it.applyBgPlay() }
        if (Web.bgPlay) {
            val active = mediaTab?.takeIf { it in all && it.mediaPlaying }
                ?: current.takeIf { it.url.startsWith("http") && (it.mediaPlaying || it.isVideoPage()) }
            if (active != null) {
                mediaTab = active
                MediaPlaybackService.updateBrowser(
                    ctx = activity,
                    title = active.title.ifBlank { L.t("ddm_browser") },
                    subtitle = active.site ?: L.t("bg_play"),
                    playing = active.mediaPlaying,
                )
            }
        } else {
            if (MediaPlaybackService.mode == MediaPlaybackService.Mode.BROWSER) {
                MediaPlaybackService.stopIf(activity, MediaPlaybackService.Mode.BROWSER)
            }
        }
    }

    fun pauseAllMedia() {
        all.forEach { it.controlMedia("pause") }
    }

    private fun toggleActiveMedia() {
        val target = mediaTab?.takeIf { it in all } ?: current
        target.controlMedia("toggle")
    }

    private fun stopBackgroundMedia() {
        pauseAllMedia()
        if (MediaPlaybackService.mode == MediaPlaybackService.Mode.BROWSER) {
            MediaPlaybackService.stopIf(activity, MediaPlaybackService.Mode.BROWSER)
        }
    }

    fun destroy() {
        saveNow()
        Shield.flush()
        if (MediaPlaybackService.mode == MediaPlaybackService.Mode.BROWSER) {
            MediaPlaybackService.stopIf(activity, MediaPlaybackService.Mode.BROWSER)
        }
        activePause = null
        activeToggle = null
        activeStop = null
        all.forEach { it.destroy() }
        all.clear()
        wipePrivate()
    }

    companion object {
        const val PRIVATE = "ddm-private"

        @Volatile var activePause: (() -> Unit)? = null
        @Volatile var activeToggle: (() -> Unit)? = null
        @Volatile var activeStop: (() -> Unit)? = null

        /** The phone's page view can keep private pages apart (their own cookies). */
        val privateApart: Boolean by lazy {
            try {
                WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
            } catch (_: Throwable) {
                false
            }
        }
    }
}
