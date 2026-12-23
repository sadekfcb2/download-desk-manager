package com.sabou.ddm

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.util.Base64
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.webkit.ScriptHandler
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.sabou.ddm.engine.AdBlock
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.URLDecoder
import java.util.Locale

/** A file or stream seen on the page (a video it plays, a sound...). */
data class Media(val url: String, val kind: String, val referer: String)

/** Something the browser stopped, with a way to open it all the same. */
data class Notice(val text: String, val url: String?)

/**
 * Custom WebView that keeps HTML5 audio/video (e.g. YouTube) playing when
 * Background Play ([Web.bgPlay]) is enabled and the screen turns off or the
 * user switches apps/tabs. Overrides all three visibility hooks used by
 * Chromium WebView on Android 7-15 so WebContentsImpl::WasHidden() is not
 * triggered while background playback is enabled.
 */
class DdmWebView(context: Context) : WebView(context) {
    override fun onWindowVisibilityChanged(visibility: Int) {
        if (Web.bgPlay && visibility != View.VISIBLE) {
            super.onWindowVisibilityChanged(View.VISIBLE)
        } else {
            super.onWindowVisibilityChanged(visibility)
        }
    }

    override fun dispatchWindowVisibilityChanged(visibility: Int) {
        if (Web.bgPlay && visibility != View.VISIBLE) {
            super.dispatchWindowVisibilityChanged(View.VISIBLE)
        } else {
            super.dispatchWindowVisibilityChanged(visibility)
        }
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        if (Web.bgPlay && !isVisible) {
            super.onVisibilityAggregated(true)
        } else {
            super.onVisibilityAggregated(isVisible)
        }
    }
}

/**
 * One page of the browser inside the app (a tab): the protection on every
 * request, and every download goes to the app's own downloads. [incognito]:
 * a private page (nothing in the history; its cookies and data go away
 * when the private pages are closed).
 */
@SuppressLint("SetJavaScriptEnabled")
class Browser(private val activity: Activity, val incognito: Boolean, private val onDownload: (Adding) -> Unit) {
    /** A tapped link that opens a new window: a new page (set by [Tabs]). */
    var onNewTab: ((String) -> Unit)? = null

    /** A window the page opens on a tap (a sign-in, say): a new page that stays tied to it. */
    var onPopup: (() -> Browser)? = null

    /** The page closes its own window. */
    var onClosed: (() -> Unit)? = null

    /** The tab's URL, title, or home state changed (so [Tabs] can persist it). */
    var onChanged: (() -> Unit)? = null

    /** HTML5 media (<video>/<audio>) playback state reported by this page. */
    var onMediaState: ((Boolean, String) -> Unit)? = null

    /** True while a <video> or <audio> element on this page is playing. */
    var mediaPlaying by mutableStateOf(false)
        private set

    /** Saved URL from a previous session, loaded lazily when this tab is shown. */
    private var pendingUrl: String? = null

    /** The start page shows (the page under it stays). */
    var home by mutableStateOf(false)
        private set

    /** The site is shown as on a computer. */
    var desktop by mutableStateOf(false)
        private set

    /** Find in the page: which match (from 1) of how many. */
    var found by mutableStateOf(0 to 0)
        private set
    private val main = Handler(Looper.getMainLooper())

    var url by mutableStateOf("")
        private set
    var title by mutableStateOf("")
        private set
    var progress by mutableFloatStateOf(0f)
        private set
    var canBack by mutableStateOf(false)
        private set
    var canForward by mutableStateOf(false)
        private set
    /** Ads and trackers stopped on this page. */
    var blockedHere by mutableIntStateOf(0)
        private set
    var media by mutableStateOf(listOf<Media>())
        private set
    var notice by mutableStateOf<Notice?>(null)
    /** Full screen video (the page's own player). */
    var fullscreen by mutableStateOf<View?>(null)
        private set
    private var fullscreenDone: WebChromeClient.CustomViewCallback? = null

    @Volatile private var pageUrl = ""
    @Volatile private var pageHost: String? = null
    /** The page finished loading once (later page moves by themselves are watched). */
    @Volatile private var settled = false

    /** The bridge's name: different on every phone, so pages can't look for it. */
    private val bridge = "_" + (1..9).map { "abcdefghijklmnopqrstuvwxyz".random() }.joinToString("")
    private val docStart = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
    private var globalScript: ScriptHandler? = null
    private var startScript: ScriptHandler? = null
    private var startOrigin: String? = null

    /** Private pages live apart (their own cookies and data), where the phone can. */
    private val apart = incognito && Tabs.privateApart

    val web: WebView = DdmWebView(activity).also {
        if (apart) WebViewCompat.setProfile(it, Tabs.PRIVATE)
    }.apply {
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            // the page as the phone's browser shows it: its own width, and a
            // page made only for computers fits the screen
            loadWithOverviewMode = true
            useWideViewPort = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = false
            mediaPlaybackRequiresUserGesture = !Web.bgPlay
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            // the phone's own browser engine, as it is: without the marks of
            // an app's page view, which some sites refuse
            userAgentString = userAgentString.replace("; wv)", ")").replace(Regex(""" Version/\d+(\.\d+)*"""), "")
            textZoom = Web.textZoom
            if (incognito && !apart) cacheMode = WebSettings.LOAD_NO_CACHE
        }
        cookies().setAcceptThirdPartyCookies(this, true)
        // as the phone's browser: no header naming the app on every request
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
                WebSettingsCompat.setRequestedWithHeaderOriginAllowList(settings, emptySet())
            }
        } catch (_: Throwable) {
        }
        setFindListener { active, count, _ -> found = (if (count > 0) active + 1 else 0) to count }
        addJavascriptInterface(Bridge(), bridge)
        webViewClient = Client()
        webChromeClient = Chrome()
        setDownloadListener { link, agent, disposition, mime, length -> download(link, agent, disposition, mime, length) }
    }

    // ------------------------------------------------------------ moving around

    fun open(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        val target = when {
            Regex("""^[a-zA-Z][a-zA-Z0-9+.-]*://""").containsMatchIn(t) -> t
            !t.contains(' ') && t.contains('.') -> "https://$t"
            else -> "https://www.google.com/search?q=" + Uri.encode(t)
        }
        go(target)
    }

    /** Restore a tab saved from an earlier session without loading it until viewed. */
    fun restore(savedUrl: String, savedTitle: String, savedHome: Boolean) {
        url = savedUrl
        pageUrl = savedUrl
        pageHost = hostOf(savedUrl)
        title = savedTitle
        home = savedHome
        pendingUrl = savedUrl.takeIf { it.isNotEmpty() }
    }

    /** Load a lazily-restored tab once it becomes visible. */
    fun ensureLoaded() {
        val p = pendingUrl ?: return
        if (home) return
        pendingUrl = null
        go(p)
    }

    private fun go(target: String) {
        pendingUrl = null
        home = false
        url = target
        pageUrl = target
        pageHost = hostOf(target)
        mode(target)
        prepare(target)
        web.loadUrl(target)
        onChanged?.invoke()
    }

    /** Back: navigate web history, or return to Browser Home from the first page; stop at Home. */
    val canGoBack: Boolean get() = !home && (canBack || url.isNotEmpty())

    /** Forward: return from Browser Home to the page under it, or go forward in web history. */
    val canGoForward: Boolean get() = (home && url.isNotEmpty()) || (!home && canForward)

    fun goHome() {
        home = true
        findClear()
        onChanged?.invoke()
    }

    fun back() {
        if (home) return
        if (canBack) {
            val list = web.copyBackForwardList()
            val prev = list.getItemAtIndex(list.currentIndex - 1)?.url
            if (prev.isNullOrEmpty() || prev == "about:blank") {
                goHome()
                return
            }
            prepare(prev)
            web.goBack()
        } else if (url.isNotEmpty()) {
            goHome()
        }
    }

    fun forward() {
        if (home && url.isNotEmpty()) {
            home = false
            ensureLoaded()
            onChanged?.invoke()
            return
        }
        val list = web.copyBackForwardList()
        list.getItemAtIndex(list.currentIndex + 1)?.url?.let { prepare(it) }
        web.goForward()
    }

    fun reload() {
        home = false
        if (pendingUrl != null) {
            ensureLoaded()
            return
        }
        prepare(pageUrl)
        web.reload()
    }

    // ------------------------------------------------------------ phone / computer

    private val phoneAgent: String = web.settings.userAgentString

    /** Chrome as on a computer (the same version as the phone's). */
    private val desktopAgent: String = run {
        val chrome = Regex("""Chrome/[\d.]+""").find(phoneAgent)?.value ?: "Chrome/130.0.0.0"
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) $chrome Safari/537.36"
    }

    /** What the page view says it is by default (brands, phone…). */
    private val baseHints: UserAgentMetadata? = try {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) WebSettingsCompat.getUserAgentMetadata(web.settings) else null
    } catch (_: Throwable) {
        null
    }

    /**
     * The same as the address line says, in the page's own questions
     * (client hints): a browser on a phone, or on a computer; not "an app's
     * page view", which some sites refuse or break on.
     */
    private fun hints(desktop: Boolean) {
        val base = baseHints ?: return
        try {
            val brands = base.brandVersionList.filter { !it.brand.contains("WebView", ignoreCase = true) }
            val b = UserAgentMetadata.Builder(base).setBrandVersionList(brands).setMobile(!desktop)
            if (desktop) b.setPlatform("Linux").setPlatformVersion("").setModel("")
            WebSettingsCompat.setUserAgentMetadata(web.settings, b.build())
        } catch (_: Throwable) {
        }
    }

    init {
        hints(false)
    }

    /** The way the site of [target] is shown: true when it changed. */
    private fun mode(target: String): Boolean {
        val want = Web.desktopFor(hostOf(target))
        if (want == desktop && web.settings.userAgentString == (if (want) desktopAgent else phoneAgent)) return false
        desktop = want
        web.settings.userAgentString = if (want) desktopAgent else phoneAgent
        hints(want)
        return true
    }

    /** This site as on a computer, or as on a phone (kept for the site). */
    fun pickDesktop(value: Boolean) {
        if (pageUrl.isEmpty()) return
        Web.setDesktop(pageHost, value)
        mode(pageUrl)
        prepare(pageUrl)
        web.loadUrl(pageUrl)
    }

    fun applyTextZoom() {
        web.settings.textZoom = Web.textZoom
    }

    /** Apply or disable Background Play visibility spoofing on this live tab immediately. */
    fun applyBgPlay() {
        web.settings.mediaPlaybackRequiresUserGesture = !Web.bgPlay
        if (pageUrl.startsWith("http")) {
            try {
                web.evaluateJavascript(bgHookJs(Web.bgPlay), null)
            } catch (_: Exception) {
            }
        }
        if (Web.bgPlay) {
            web.onResume()
        }
    }

    /** Play, pause, or toggle any HTML5 <video>/<audio> on this page (used by notification controls). */
    fun controlMedia(action: String) {
        val js = when (action) {
            "play" -> "(function(){window.__ddmBgGuardUntil=0;var m=Array.from(document.querySelectorAll('video,audio'));if(m.length){var t=m.find(function(x){return x.readyState>0;})||m[0];t.play().catch(function(){});}})();"
            "pause" -> "(function(){window.__ddmBgGuardUntil=0;window.__ddmWasPlaying=false;document.querySelectorAll('video,audio').forEach(function(x){try{x.__ddmOrigPause?x.__ddmOrigPause():x.pause();}catch(e){}});})();"
            else -> "(function(){window.__ddmBgGuardUntil=0;var m=Array.from(document.querySelectorAll('video,audio'));if(!m.length)return;var playing=m.some(function(x){return !x.paused&&!x.ended;});if(playing){window.__ddmWasPlaying=false;m.forEach(function(x){try{x.__ddmOrigPause?x.__ddmOrigPause():x.pause();}catch(e){}});}else{var t=m.find(function(x){return x.readyState>0;})||m[0];t.play().catch(function(){});}})();"
        }
        main.post {
            try {
                web.evaluateJavascript(js, null)
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Called when the activity moves to background while [Web.bgPlay] is ON:
     * keeps WebView timers alive and guards against YouTube / Chromium auto-pausing
     * an actively playing video during the background transition.
     */
    fun keepPlayingInBackground() {
        if (!Web.bgPlay || !pageUrl.startsWith("http")) return
        main.post {
            try {
                web.onResume()
                web.resumeTimers()
                web.evaluateJavascript(
                    "(function(){" +
                        "window.__ddmBgPlay=true;" +
                        "var list=Array.from(document.querySelectorAll('video,audio'));" +
                        "var active=list.find(function(x){return (!x.paused&&!x.ended&&x.readyState>0)||(window.__ddmWasPlaying&&!x.ended&&x.readyState>0);});" +
                        "if(!active)return;" +
                        "window.__ddmWasPlaying=true;" +
                        "window.__ddmBgGuardUntil=Date.now()+3500;" +
                        "var kick=function(){" +
                        "  if(!window.__ddmBgPlay||!window.__ddmWasPlaying)return;" +
                        "  if(active.paused&&!active.ended){try{active.play().catch(function(){});}catch(e){}}" +
                        "};" +
                        "setTimeout(kick,80);setTimeout(kick,250);setTimeout(kick,600);setTimeout(kick,1200);setTimeout(kick,2200);" +
                        "})();",
                    null,
                )
            } catch (_: Exception) {
            }
        }
    }

    // ------------------------------------------------------------ find in the page

    fun find(text: String) {
        if (text.isEmpty()) findClear() else web.findAllAsync(text)
    }

    fun findNext(forward: Boolean) = web.findNext(forward)

    fun findClear() {
        web.clearMatches()
        found = 0 to 0
    }

    /** The cookies of this page's kind (private pages have their own). */
    fun cookies(): CookieManager =
        if (apart) androidx.webkit.ProfileStore.getInstance().getOrCreateProfile(Tabs.PRIVATE).cookieManager
        else CookieManager.getInstance()

    fun exitFullscreen() {
        val cb = fullscreenDone
        fullscreen = null
        fullscreenDone = null
        try {
            cb?.onCustomViewHidden()
        } catch (_: Exception) {
        }
    }

    fun pause(force: Boolean = false) {
        if (!force && Web.bgPlay) return
        web.onPause()
    }

    fun resume() {
        web.onResume()
    }

    /** The site of the page now, without "www." */
    val site: String? get() = pageHost?.removePrefix("www.")

    /** Turn the protection off (or on again) for this site, and reload. */
    fun toggleSite() {
        val h = pageHost ?: return
        Shield.allow(h, !Shield.isAllowed(h))
        reload()
    }

    // ------------------------------------------------------------ protection

    /**
     * Before a page starts: what it gets at its very start (the lists' page
     * fixes run before the page's own scripts, the ad boxes are hidden
     * before they show).
     */
    private fun prepare(target: String) {
        if (!docStart) return
        val origin = originOf(target)
        globalScript?.remove()
        globalScript = null
        startScript?.remove()
        startScript = null
        startOrigin = null
        val host = hostOf(target)
        val popupOn = Shield.popups && !Shield.isAllowed(host)
        val globalJs = buildString {
            append(bgHookJs(Web.bgPlay))
            if (popupOn) {
                append('\n')
                append(stealthPopupJs())
            }
        }
        try {
            // Apply background-play & stealth pop-up shield across ALL frames ("*"),
            // including cross-origin streaming player iframes (uqload, vidoza, etc.).
            globalScript = WebViewCompat.addDocumentStartJavaScript(web, globalJs, setOf("*"))
            startOrigin = origin
        } catch (_: Exception) {
        }
        if (origin == null) return
        if (Shield.activeFor(host)) {
            try {
                startScript = WebViewCompat.addDocumentStartJavaScript(web, pageScript(target), setOf(origin))
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Undetectable (stealth) pop-up & pop-under blocker injected at document_start:
     *  - Zero exposed globals on `window` (all state kept in a sealed closure).
     *  - Native `[native code]` camouflage on `Function.prototype.toString` via WeakMap.
     *  - Intercepts `window.open()` and returns a realistic Proxy Window stub
     *    (`closed: false`, non-zero dimensions, writable `location`, non-throwing
     *    `document`, `Symbol.toStringTag === 'Window'`) so anti-popup-blocker scripts
     *    believe the pop-up succeeded.
     *  - Traps synthetic off-screen/cross-site `<a target="_blank">.click()`,
     *    hidden `<form target="_blank">.submit()`, and `about:blank` iframe `open` bypasses.
     *  - Neutralizes transparent fullscreen click-hijack overlays over video players.
     */
    private fun stealthPopupJs(): String = """(function(){
'use strict';
var B=window[${JSONObject.quote(bridge)}];
var fns=new WeakMap();
var origToString=Function.prototype.toString;
function mask(fn,name){
  var label='function '+(name||'')+'() { [native code] }';
  fns.set(fn,label);
  return fn;
}
var wrappedToString=mask(function toString(){
  if(fns.has(this))return fns.get(this);
  return origToString.call(this);
},'toString');
try{
  Object.defineProperty(Function.prototype,'toString',{value:wrappedToString,writable:true,configurable:true});
}catch(e){}

var TRUSTED_RE=/(^|\.)(accounts\.google\.com|appleid\.apple\.com|login\.microsoftonline\.com|login\.live\.com|github\.com|paypal\.com|stripe\.com|hcaptcha\.com|recaptcha\.net|challenges\.cloudflare\.com|mediafire\.com|mega\.nz|drive\.google\.com|t\.me|telegram\.org)$/i;
var AD_HOST_RE=/(^|\.)(popads\.net|popcash\.net|propellerads\.com|adsterra\.com|exoclick\.com|exosrv\.com|realsrv\.com|monetag\.com|hilltopads\.net|clickadu\.com|admaven\.com|trafficjunky\.net|juicyads\.com|mgid\.com|taboola\.com|outbrain\.com|doubleclick\.net|googlesyndication\.com|onclkds\.com|highrevenuegate\.com|profitablegate\.com|alwingulla\.com|acscdn\.com|onclickperformance\.com|pushame\.com|wpadmngr\.com|tsyndicate\.com|betteradsystem\.com|pemsrv\.com|magsrv\.com|bidgear\.com|galaksion\.com|richads\.com|evadav\.com|mybid\.io|adskeeper\.com)$/i;
var AD_PATH_RE=/(\/afu\.php|\/popunder|\/pop\.php|\/click\.php|\/redirect\.php|\/go\.php|[?&](zoneid|popunder|clickid|ad_id|subid)=)/i;

function rootSite(h){
  if(!h)return '';
  var p=String(h).toLowerCase().replace(/\.$/,'').split('.');
  if(p.length<=2)return p.join('.');
  var s=p[p.length-2],l=p[p.length-1];
  var keep=(l.length===2&&/^(co|com|net|org|gov|edu|ac|or|ne|go)$/.test(s))?3:2;
  return p.slice(-keep).join('.');
}
function parseUrl(u){
  try{return new URL(String(u||''),location.href);}catch(e){return null;}
}
function isTrusted(u){
  var p=parseUrl(u);
  if(!p)return false;
  if(TRUSTED_RE.test(p.hostname))return true;
  if(/(^|\.)facebook\.com$/i.test(p.hostname)&&/\/(dialog|login|oauth)/i.test(p.pathname))return true;
  if(/\/(oauth|oauth2|authorize|signin|sso)\b/i.test(p.pathname)&&rootSite(p.hostname)===rootSite(location.hostname))return true;
  return false;
}
function isAdUrl(u){
  var p=parseUrl(u);
  if(!p)return false;
  return AD_HOST_RE.test(p.hostname)||AD_PATH_RE.test(p.pathname+p.search);
}
function sameSite(u){
  var p=parseUrl(u);
  if(!p||!/^https?:$/.test(p.protocol))return false;
  return rootSite(p.hostname)===rootSite(location.hostname);
}
function notify(u){
  try{if(B&&B.p)B.p(String(u||''));}catch(e){}
}

var lastTapAt=0,lastTapOnControl=false,lastTapEl=null;
function isRealControl(el){
  if(!el||!el.closest)return false;
  if(el.closest('video,audio'))return false;
  var c=el.closest('a[href],button,input[type=submit],input[type=button],[role=button]');
  if(!c)return false;
  if(c.tagName==='A'){
    var txt=(c.innerText||c.textContent||'').trim();
    var hasImg=!!c.querySelector('img,svg');
    if(!txt&&!hasImg)return false;
    var r=c.getBoundingClientRect();
    if(r.width>window.innerWidth*0.75&&r.height>window.innerHeight*0.55)return false;
  }
  return true;
}
function recordTap(e){
  if(!e||!e.isTrusted)return;
  lastTapAt=Date.now();
  lastTapEl=e.target||null;
  lastTapOnControl=isRealControl(e.target);
}
function stripHijackOverlay(e){
  try{
    if(!e||!e.isTrusted)return;
    var el=e.target;
    if(!el||el.nodeType!==1)return;
    var tag=el.tagName;
    if(/^(VIDEO|AUDIO|BUTTON|INPUT|SELECT|TEXTAREA|CANVAS|IFRAME|HTML|BODY)$/.test(tag))return;
    var cs=window.getComputedStyle(el);
    if(!cs)return;
    if(cs.position!=='fixed'&&cs.position!=='absolute')return;
    var z=parseInt(cs.zIndex,10)||0;
    if(z<50)return;
    var r=el.getBoundingClientRect();
    if(r.width<window.innerWidth*0.55||r.height<window.innerHeight*0.4)return;
    var txt=(el.innerText||'').trim();
    if(txt.length>0)return;
    if(el.querySelector&&el.querySelector('video,audio,input,button,img,svg,canvas,iframe'))return;
    var op=parseFloat(cs.opacity);
    var bg=cs.backgroundColor||'';
    var invisible=(!isNaN(op)&&op<0.08)||bg==='transparent'||bg==='rgba(0, 0, 0, 0)'||/^rgba\([^)]*,\s*0(\.0+)?\s*\)$/.test(bg);
    if(!invisible)return;
    var badAnchor=(tag==='A'&&el.href&&(!sameSite(el.href)||isAdUrl(el.href)));
    var hasMedia=!!document.querySelector('video,iframe');
    if(!badAnchor&&!hasMedia)return;
    el.style.setProperty('pointer-events','none','important');
    e.stopImmediatePropagation();
    e.preventDefault();
    notify(el.href||'');
  }catch(err){}
}
document.addEventListener('pointerdown',stripHijackOverlay,true);
document.addEventListener('touchstart',stripHijackOverlay,true);
document.addEventListener('click',stripHijackOverlay,true);
document.addEventListener('pointerdown',recordTap,true);
document.addEventListener('touchstart',recordTap,true);
document.addEventListener('click',recordTap,true);

function makeFakeWindow(rawUrl,winName){
  var state={closed:false,href:String(rawUrl||'about:blank'),name:String(winName||'')};
  var noop=function(){};
  var fakeLoc=new Proxy({
    assign:function(u){state.href=String(u||'');},
    replace:function(u){state.href=String(u||'');},
    reload:noop,
    toString:function(){return state.href;}
  },{
    get:function(t,k){
      if(k==='href')return state.href;
      if(k==='toString'||k==='valueOf')return function(){return state.href;};
      var u=parseUrl(state.href);
      if(u&&k in u)return u[k];
      return t[k];
    },
    set:function(t,k,v){
      if(k==='href'){state.href=String(v||'');return true;}
      return true;
    }
  });
  var fakeNode={appendChild:function(x){return x;},removeChild:function(x){return x;},setAttribute:noop,style:{}};
  var fakeDoc=new Proxy({
    readyState:'complete',title:'',cookie:'',referrer:location.href,
    open:function(){return fakeDoc;},write:noop,writeln:noop,close:noop,
    createElement:function(){return fakeNode;},getElementById:function(){return null;},
    querySelector:function(){return null;},querySelectorAll:function(){return [];},
    body:fakeNode,head:fakeNode,documentElement:fakeNode
  },{
    get:function(t,k){if(k==='location')return fakeLoc;return k in t?t[k]:undefined;},
    set:function(t,k,v){if(k==='location'){state.href=String(v||'');return true;}t[k]=v;return true;}
  });
  var base={
    opener:window,length:0,
    innerWidth:window.innerWidth||1024,innerHeight:window.innerHeight||768,
    outerWidth:window.outerWidth||1024,outerHeight:window.outerHeight||768,
    screenX:0,screenY:0,screenLeft:0,screenTop:0,
    focus:noop,blur:noop,stop:noop,print:noop,postMessage:noop,
    addEventListener:noop,removeEventListener:noop,dispatchEvent:function(){return true;},
    moveTo:noop,moveBy:noop,resizeTo:noop,resizeBy:noop,scrollTo:noop,scrollBy:noop,
    close:function(){state.closed=true;},
    eval:noop,
    document:fakeDoc
  };
  var proxy;
  proxy=new Proxy(base,{
    get:function(t,k){
      if(k===Symbol.toStringTag)return 'Window';
      if(k==='closed')return state.closed;
      if(k==='name')return state.name;
      if(k==='location')return fakeLoc;
      if(k==='window'||k==='self'||k==='frames'||k==='parent'||k==='top')return proxy;
      if(k in t)return t[k];
      return undefined;
    },
    set:function(t,k,v){
      if(k==='location'){state.href=String(v||'');return true;}
      if(k==='name'){state.name=String(v||'');return true;}
      t[k]=v;
      return true;
    }
  });
  return proxy;
}

function shouldAllowOpen(rawUrl){
  var s=String(rawUrl||'').trim();
  if(!s||s==='about:blank'||/^javascript:/i.test(s))return false;
  if(isAdUrl(s))return false;
  if(isTrusted(s))return true;
  var recentTap=(Date.now()-lastTapAt)<900;
  if(recentTap&&lastTapOnControl&&sameSite(s))return true;
  return false;
}

function patchWindow(win){
  if(!win)return;
  try{
    var origOpen=win.open;
    if(!origOpen||fns.has(origOpen))return;
    var stealthOpen=mask(function open(url,target,features){
      if(shouldAllowOpen(url)){
        return origOpen.apply(this,arguments);
      }
      notify(url);
      return makeFakeWindow(url,target);
    },'open');
    Object.defineProperty(win,'open',{value:stealthOpen,writable:true,configurable:true});
  }catch(e){}
}
patchWindow(window);

// Trap synthetic off-screen / cross-site <a target="_blank">.click() pop-unders
try{
  var origAClick=HTMLAnchorElement.prototype.click;
  var stealthAClick=mask(function click(){
    try{
      var tgt=(this.target||'').toLowerCase();
      var newWin=tgt&&tgt!=='_self'&&tgt!=='_parent'&&tgt!=='_top';
      var href=this.href||'';
      if(newWin&&href&&!isTrusted(href)){
        var hidden=!this.isConnected||(this.offsetWidth===0&&this.offsetHeight===0);
        if(hidden||isAdUrl(href)||!sameSite(href)){
          notify(href);
          return;
        }
      }
    }catch(e){}
    return origAClick.apply(this,arguments);
  },'click');
  Object.defineProperty(HTMLAnchorElement.prototype,'click',{value:stealthAClick,writable:true,configurable:true});
}catch(e){}

// Trap hidden <form target="_blank">.submit() pop-unders
try{
  var origSubmit=HTMLFormElement.prototype.submit;
  var stealthSubmit=mask(function submit(){
    try{
      var tgt=(this.target||'').toLowerCase();
      var newWin=tgt&&tgt!=='_self'&&tgt!=='_parent'&&tgt!=='_top';
      var act=this.action||'';
      if(newWin&&act&&!isTrusted(act)&&(isAdUrl(act)||!this.isConnected||!sameSite(act))){
        notify(act);
        return;
      }
    }catch(e){}
    return origSubmit.apply(this,arguments);
  },'submit');
  Object.defineProperty(HTMLFormElement.prototype,'submit',{value:stealthSubmit,writable:true,configurable:true});
}catch(e){}

// Patch about:blank iframe contentWindow.open bypasses stealthily
try{
  var desc=Object.getOwnPropertyDescriptor(HTMLIFrameElement.prototype,'contentWindow');
  if(desc&&desc.get){
    var origGet=desc.get;
    var stealthGet=mask(function contentWindow(){
      var cw=origGet.call(this);
      try{if(cw&&cw!==window)patchWindow(cw);}catch(e){}
      return cw;
    },'get contentWindow');
    Object.defineProperty(HTMLIFrameElement.prototype,'contentWindow',{get:stealthGet,configurable:true});
  }
}catch(e){}
})();"""

    private fun bgHookJs(enabled: Boolean): String = """(function(){
var B=window[${JSONObject.quote(bridge)}];
window.__ddmBgPlay=${if (enabled) "true" else "false"};
if(!window.__ddmBgHooked){
  window.__ddmBgHooked=true;
  window.__ddmWasPlaying=false;
  window.__ddmBgGuardUntil=0;
  var origHidden=Object.getOwnPropertyDescriptor(Document.prototype,'hidden');
  var origVis=Object.getOwnPropertyDescriptor(Document.prototype,'visibilityState');
  var origWkHidden=Object.getOwnPropertyDescriptor(Document.prototype,'webkitHidden');
  var origWkVis=Object.getOwnPropertyDescriptor(Document.prototype,'webkitVisibilityState');
  var origHasFocus=Document.prototype.hasFocus;
  var defProp=function(obj,name,getter){
    try{Object.defineProperty(obj,name,{configurable:true,get:getter});}catch(e){}
  };
  var getHidden=function(){return window.__ddmBgPlay?false:(origHidden&&origHidden.get?origHidden.get.call(this):false);};
  var getVis=function(){return window.__ddmBgPlay?'visible':(origVis&&origVis.get?origVis.get.call(this):'visible');};
  var getWkHidden=function(){return window.__ddmBgPlay?false:(origWkHidden&&origWkHidden.get?origWkHidden.get.call(this):false);};
  var getWkVis=function(){return window.__ddmBgPlay?'visible':(origWkVis&&origWkVis.get?origWkVis.get.call(this):'visible');};
  defProp(Document.prototype,'hidden',getHidden);
  defProp(document,'hidden',getHidden);
  defProp(Document.prototype,'visibilityState',getVis);
  defProp(document,'visibilityState',getVis);
  defProp(Document.prototype,'webkitHidden',getWkHidden);
  defProp(document,'webkitHidden',getWkHidden);
  defProp(Document.prototype,'webkitVisibilityState',getWkVis);
  defProp(document,'webkitVisibilityState',getWkVis);
  try{
    Document.prototype.hasFocus=function(){return window.__ddmBgPlay?true:(origHasFocus?origHasFocus.call(this):true);};
  }catch(e){}
  try{
    var origPause=HTMLMediaElement.prototype.pause;
    HTMLMediaElement.prototype.pause=function(){
      if(window.__ddmBgPlay&&window.__ddmBgGuardUntil&&Date.now()<window.__ddmBgGuardUntil&&!this.paused&&!this.ended){
        return;
      }
      return origPause.apply(this,arguments);
    };
    HTMLMediaElement.prototype.__ddmOrigPause=origPause;
  }catch(e){}
  var stop=function(e){if(window.__ddmBgPlay){e.stopImmediatePropagation();e.stopPropagation();}};
  ['visibilitychange','webkitvisibilitychange','mozvisibilitychange','freeze'].forEach(function(ev){
    document.addEventListener(ev,stop,true);
    window.addEventListener(ev,stop,true);
  });
  ['pagehide','blur'].forEach(function(ev){
    window.addEventListener(ev,stop,true);
  });
  var lastBeat=0;
  var report=function(force){
    var now=Date.now();
    if(!force&&now-lastBeat<1200)return;
    lastBeat=now;
    try{
      var list=document.querySelectorAll('video,audio');
      var playing=false;
      for(var i=0;i<list.length;i++){var el=list[i];if(!el.paused&&!el.ended&&el.readyState>0){playing=true;break;}}
      if(playing)window.__ddmWasPlaying=true;
      else if(!window.__ddmBgGuardUntil||now>=window.__ddmBgGuardUntil)window.__ddmWasPlaying=false;
      if(B&&B.m)B.m(playing,document.title||'');
    }catch(e){}
  };
  document.addEventListener('play',function(){report(true);},true);
  document.addEventListener('playing',function(){report(true);},true);
  document.addEventListener('timeupdate',function(){report(false);},true);
  document.addEventListener('pause',function(){
    if(window.__ddmBgPlay&&window.__ddmBgGuardUntil&&Date.now()<window.__ddmBgGuardUntil){
      var list=document.querySelectorAll('video,audio');
      for(var i=0;i<list.length;i++){var el=list[i];if(el.paused&&!el.ended&&el.readyState>0){try{el.play().catch(function(){});}catch(e){}}}
      return;
    }
    setTimeout(function(){report(true);},220);
  },true);
  document.addEventListener('ended',function(){window.__ddmWasPlaying=false;setTimeout(function(){report(true);},150);},true);
  setTimeout(function(){report(true);},400);
}
})();"""

    private fun pageScript(target: String): String {
        val c = try {
            JSONObject(AdBlock.cosmetic(target))
        } catch (_: Exception) {
            JSONObject()
        }
        val css = JSONObject.quote(c.optString("css"))
        val script = c.optString("script")
        val generic = !c.optBoolean("generichide") && Shield.ads
        return """(function(){
var N=${JSONObject.quote(bridge)},B=window[N],U=${JSONObject.quote(target)};
function add(t){if(!t)return;try{var s=new CSSStyleSheet();s.replaceSync(t);document.adoptedStyleSheets=document.adoptedStyleSheets.concat([s]);}catch(e){try{var st=document.createElement('style');st.textContent=t;(document.head||document.documentElement).appendChild(st);}catch(e2){}}}
add($css);
try{
$script
}catch(e){}
if($generic&&B){var C=new Set(),I=new Set(),w=false;
function scan(){w=false;var c=[],i=[];var all=document.querySelectorAll('[class],[id]');for(var k=0;k<all.length&&k<20000;k++){var el=all[k];if(el.classList)for(var j=0;j<el.classList.length;j++){var x=el.classList[j];if(!C.has(x)){C.add(x);c.push(x);}}if(el.id&&!I.has(el.id)){I.add(el.id);i.push(el.id);}}if(c.length||i.length){try{add(B.g(U,c.join(' '),i.join(' ')));}catch(e){}}}
function later(){if(w)return;w=true;setTimeout(scan,250);}
if(document.readyState==='loading')document.addEventListener('DOMContentLoaded',scan);else scan();
try{new MutationObserver(later).observe(document.documentElement,{childList:true,subtree:true,attributes:true,attributeFilter:['class','id']});}catch(e){}}
})();"""
    }

    /** The bridge the page's start script asks (generic hiding + media playback state). */
    private inner class Bridge {
        @JavascriptInterface
        fun g(page: String, classes: String, ids: String): String = AdBlock.generic(page, classes, ids)

        @JavascriptInterface
        fun m(playing: Boolean, mediaTitle: String) {
            main.post {
                mediaPlaying = playing
                onMediaState?.invoke(playing, mediaTitle.ifBlank { title.ifBlank { site ?: "" } })
            }
        }

        @JavascriptInterface
        fun p(@Suppress("UNUSED_PARAMETER") blockedUrl: String) {
            main.post { Shield.countPopup() }
        }
    }

    private fun kindOf(r: WebResourceRequest): String {
        if (r.isForMainFrame) return "document"
        val accept = r.requestHeaders["Accept"] ?: r.requestHeaders["accept"] ?: ""
        val path = (r.url.path ?: "").lowercase(Locale.ROOT)
        val ext = path.substringAfterLast('.', "")
        return when {
            accept.contains("text/html") -> "sub_frame"
            ext == "js" || ext == "mjs" -> "script"
            ext == "css" || accept.startsWith("text/css") -> "stylesheet"
            ext in IMAGES || accept.startsWith("image/") -> "image"
            ext in FONTS -> "font"
            ext in MEDIA -> "media"
            accept.contains("application/json") -> "xmlhttprequest"
            accept == "*/*" -> "script"
            else -> "other"
        }
    }

    private fun stopped(kind: String): WebResourceResponse {
        // an empty answer of the kind asked: the page sees a file that is
        // there, not an error
        val (mime, body) = when (kind) {
            "script" -> "application/javascript" to ByteArray(0)
            "stylesheet" -> "text/css" to ByteArray(0)
            "image" -> "image/gif" to GIF
            "sub_frame" -> "text/html" to "<!doctype html><html><head></head><body></body></html>".toByteArray()
            "document" -> "text/html" to blockedPage().toByteArray()
            else -> "text/plain" to ByteArray(0)
        }
        return WebResourceResponse(mime, "utf-8", 200, "OK", mapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "no-store"), ByteArrayInputStream(body))
    }

    private fun standIn(dataUrl: String): WebResourceResponse? {
        // data:<mime>[;base64],<data>
        val comma = dataUrl.indexOf(',')
        if (!dataUrl.startsWith("data:") || comma < 0) return null
        val head = dataUrl.substring(5, comma)
        val mime = head.substringBefore(';').ifEmpty { "text/plain" }
        val data = dataUrl.substring(comma + 1)
        val bytes = if (head.endsWith(";base64")) Base64.decode(data, Base64.DEFAULT) else URLDecoder.decode(data, "UTF-8").toByteArray()
        return WebResourceResponse(mime, "utf-8", 200, "OK", mapOf("Access-Control-Allow-Origin" to "*"), ByteArrayInputStream(bytes))
    }

    private fun blockedPage(): String {
        val bg = if (Ui.dark) "#131720" else "#F1F5F9"
        val fg = if (Ui.dark) "#EEF2F9" else "#0F172A"
        val mut = if (Ui.dark) "#8B96AB" else "#64748B"
        return """<!doctype html><html dir="${if (L.rtl) "rtl" else "ltr"}"><head><meta name="viewport" content="width=device-width,initial-scale=1"><meta charset="utf-8"></head>
<body style="font-family:sans-serif;background:$bg;color:$fg;display:flex;align-items:center;justify-content:center;height:90vh;margin:0">
<div style="text-align:center;padding:24px"><div style="font-size:52px">🛡</div><h2>${L.t("blocked_page_title")}</h2>
<p style="color:$mut">${L.t("blocked_page_text")}</p></div></body></html>"""
    }

    // ------------------------------------------------------------ the page

    private inner class Client : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            val u = request.url.toString()
            if (!u.startsWith("http")) return null
            val frame = request.requestHeaders["Referer"] ?: request.requestHeaders["referer"]
            val source = if (request.isForMainFrame) u else frame ?: pageUrl
            val host = if (request.isForMainFrame) request.url.host else pageHost
            if (!Shield.activeFor(host)) {
                sniff(u, frame)
                return null
            }
            val kind = kindOf(request)
            val r = AdBlock.check(u, source, kind)
            if (r.isEmpty()) {
                sniff(u, frame)
                return null
            }
            main.post {
                blockedHere++
                Shield.countAd()
            }
            return if (r.startsWith("R")) standIn(r.substring(1)) ?: stopped(kind) else stopped(kind)
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val u = request.url
            val scheme = (u.scheme ?: "").lowercase(Locale.ROOT)
            if (scheme == "http" || scheme == "https") {
                if (request.isForMainFrame) {
                    val targetUrl = u.toString()
                    val popupShieldOn = Shield.popups && !Shield.isAllowed(pageHost)
                    val crossSite = siteOf(u.host) != siteOf(pageHost)
                    // 1) Auto redirect without tap to another site
                    // 2) Click-hijacked navigation to a known pop-up / ad domain
                    val autoRedirect = settled && !request.hasGesture() && !request.isRedirect && crossSite
                    val adHijack = crossSite && !isTrustedPopupHost(targetUrl) &&
                        (isPopupAdUrl(targetUrl) || (Shield.ready && AdBlock.check(targetUrl, pageUrl, "document").isNotEmpty()))
                    if (popupShieldOn && (autoRedirect || adHijack)) {
                        Shield.countPopup()
                        notice = Notice(L.t("redirect_blocked", u.host), targetUrl)
                        return true
                    }
                    // another site, shown the other way (phone / computer)
                    if (mode(targetUrl)) {
                        prepare(targetUrl)
                        view.loadUrl(targetUrl)
                        return true
                    }
                    prepare(targetUrl)
                }
                return false
            }
            if (scheme in setOf("about", "data", "blob", "javascript")) return false
            // apps' addresses (store, phone, mail, intent...): only on a tap
            if (!request.hasGesture()) {
                Shield.countPopup()
                return true
            }
            openOutside(u.toString())
            return true
        }

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            if (url != pageUrl) {
                val newPage = hostOf(url) != pageHost || url.substringBefore('#') != pageUrl.substringBefore('#')
                if (newPage) {
                    media = emptyList()
                    blockedHere = 0
                }
            }
            pageUrl = url
            pageHost = hostOf(url)
            this@Browser.url = url
            pendingUrl = null
            settled = false
            notice = null
            onChanged?.invoke()
            // a page this browser had no start script ready for (a server
            // sent it elsewhere): its fixes now, as early as it can
            if (!docStart || startOrigin != originOf(url)) {
                val hadGlobal = docStart && globalScript != null
                prepare(url)
                if (!hadGlobal) {
                    view.evaluateJavascript(bgHookJs(Web.bgPlay), null)
                    if (Shield.popups && !Shield.isAllowed(pageHost)) {
                        view.evaluateJavascript(stealthPopupJs(), null)
                    }
                }
                if (Shield.activeFor(pageHost)) {
                    view.evaluateJavascript(pageScript(url), null)
                }
            }
        }

        /** As on a computer: a page made to take the phone's width gets a computer's width. */
        override fun onPageCommitVisible(view: WebView, url: String) {
            if (!desktop || !url.startsWith("http")) return
            view.evaluateJavascript(
                "(function(){var m=document.querySelector('meta[name=viewport]');" +
                    "if(m)m.setAttribute('content','width=1024');})()",
                null,
            )
        }

        override fun onPageFinished(view: WebView, url: String) {
            if (!incognito) Web.visited(url, view.title ?: "")
            settled = true
            progress = 1f
            canBack = view.canGoBack()
            canForward = view.canGoForward()
            if (url.startsWith("http")) {
                view.evaluateJavascript(bgHookJs(Web.bgPlay), null)
            }
            onChanged?.invoke()
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
            this@Browser.url = url
            pageUrl = url
            pageHost = hostOf(url)
            canBack = view.canGoBack()
            canForward = view.canGoForward()
            onChanged?.invoke()
        }
    }

    private inner class Chrome : WebChromeClient() {
        override fun onCloseWindow(window: WebView) {
            onClosed?.invoke()
        }

        override fun onProgressChanged(view: WebView, newProgress: Int) {
            progress = newProgress / 100f
        }

        override fun onReceivedTitle(view: WebView, t: String?) {
            title = t ?: ""
            if (!incognito) Web.titled(view.url ?: pageUrl, title)
            onChanged?.invoke()
        }

        override fun onShowCustomView(view: View, callback: CustomViewCallback) {
            if (fullscreen != null) {
                try {
                    fullscreenDone?.onCustomViewHidden()
                } catch (_: Exception) {
                }
            }
            fullscreen = view
            fullscreenDone = callback
        }

        override fun onHideCustomView() {
            fullscreen = null
            fullscreenDone = null
        }

        /**
         * Stealth native pop-up/pop-under interceptor (Layer 2 backstop):
         *  - Genuine tapped links open in a new tab unless blocked by ad/popup rules.
         *  - Script-initiated pop-ups (even with `isUserGesture == true`, such as
         *    streaming-site click-hijackers) are routed into an invisible headless
         *    catcher WebView so Chromium hands the page a real non-null Window
         *    reference (preventing popup-blocker detection), while ad/pop-under
         *    navigations are silently discarded and legitimate OAuth/same-site
         *    windows still open cleanly.
         */
        override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
            val hit = view.hitTestResult
            val link = hit.extra
            val tappedLink = isUserGesture && link != null && link.startsWith("http") &&
                (hit.type == WebView.HitTestResult.SRC_ANCHOR_TYPE || hit.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE)
            val free = !Shield.popups || Shield.isAllowed(pageHost)
            if (tappedLink) {
                val safeLink = free || isTrustedPopupHost(link!!) ||
                    (!isPopupAdUrl(link) && (!Shield.ready || AdBlock.check(link, pageUrl, "document").isEmpty()))
                if (safeLink) {
                    onNewTab?.invoke(link!!) ?: go(link!!)
                } else {
                    Shield.countPopup()
                    notice = Notice(L.t("popup_blocked"), link)
                }
                return false
            }
            val popup = onPopup
            if (free && isUserGesture && popup != null) {
                val t = popup()
                (resultMsg.obj as WebView.WebViewTransport).webView = t.web
                resultMsg.sendToTarget()
                return true
            }
            // Invisible stealth catcher: inspect destination before ever showing a tab
            val catcher = WebView(activity).apply {
                settings.javaScriptEnabled = false
            }
            var handled = false
            fun disposeCatcher() {
                main.post { try { catcher.destroy() } catch (_: Exception) {} }
            }
            catcher.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                    if (handled) return true
                    handled = true
                    val target = r.url.toString()
                    disposeCatcher()
                    if (free) {
                        onNewTab?.invoke(target) ?: go(target)
                        return true
                    }
                    val allowedPopup = isUserGesture && (
                        isTrustedPopupHost(target) || (
                            siteOf(hostOf(target)) == siteOf(pageHost) &&
                                !isPopupAdUrl(target) &&
                                (!Shield.ready || AdBlock.check(target, pageUrl, "document").isEmpty())
                            )
                        )
                    if (allowedPopup) {
                        onNewTab?.invoke(target) ?: go(target)
                    } else {
                        Shield.countPopup()
                        notice = Notice(L.t("popup_blocked"), target)
                    }
                    return true
                }
            }
            (resultMsg.obj as WebView.WebViewTransport).webView = catcher
            resultMsg.sendToTarget()
            main.postDelayed({
                if (!handled) {
                    handled = true
                    if (!free) Shield.countPopup()
                    disposeCatcher()
                }
            }, 6_000)
            return true
        }
    }

    /** Opens a stopped address when the user asks for it. */
    fun openNotice() {
        val n = notice?.url ?: return
        notice = null
        go(n)
    }

    private fun openOutside(link: String) {
        try {
            val i = if (link.startsWith("intent:")) Intent.parseUri(link, Intent.URI_INTENT_SCHEME) else Intent(Intent.ACTION_VIEW, Uri.parse(link))
            i.addCategory(Intent.CATEGORY_BROWSABLE)
            i.component = null
            i.selector = null
            activity.startActivity(i)
        } catch (_: ActivityNotFoundException) {
            // an intent: address may carry a page for phones without the app
            try {
                val fallback = Intent.parseUri(link, Intent.URI_INTENT_SCHEME).getStringExtra("browser_fallback_url")
                if (fallback != null && fallback.startsWith("http")) go(fallback)
            } catch (_: Exception) {
            }
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------------ downloads

    private fun download(link: String, agent: String?, disposition: String?, mime: String?, length: Long) {
        if (!link.startsWith("http")) {
            notice = Notice(L.t("blob_dl"), null)
            return
        }
        val name = URLUtil.guessFileName(link, disposition, mime)
        onDownload(
            Adding(
                link = link,
                fromClipboard = false,
                referer = pageUrl.ifEmpty { null },
                cookies = cookies().getCookie(link),
                userAgent = agent ?: web.settings.userAgentString,
                fileName = name,
                size = length.takeIf { it > 0 },
                dialog = true,
                locked = true,
            )
        )
    }

    /** What the page plays: videos, sounds, streams. */
    private fun sniff(u: String, frame: String?) {
        val path = u.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        val ext = path.substringAfterLast('.', "")
        if (ext !in SNIFF) return
        // a stream's small pieces, or YouTube's (its page is the video)
        if (u.contains("googlevideo.com") || u.contains("/seg-") || u.contains("range=")) return
        val referer = frame ?: pageUrl
        main.post {
            if (media.none { it.url == u } && media.size < 40) media = media + Media(u, ext, referer)
        }
    }

    /** The page is a video page (yt-dlp knows the site). */
    /** The page shows one video (not a site's home, a profile, a search…). */
    fun isVideoPage(): Boolean = Video.isVideoSite(url) && Video.looksLikeVideo(url)

    /** The add sheet for this page's video and files. */
    fun videoSheet(): Adding = Adding(
        link = url,
        fromClipboard = false,
        referer = url,
        cookies = cookies().getCookie(url),
        userAgent = web.settings.userAgentString,
        videoPage = true,
        media = media,
        locked = true,
    )

    fun destroy() {
        try {
            (web.parent as? android.view.ViewGroup)?.removeView(web)
            web.stopLoading()
            web.destroy()
        } catch (_: Exception) {
        }
    }

    companion object {
        private val IMAGES = setOf("png", "jpg", "jpeg", "gif", "webp", "svg", "ico", "bmp", "avif")
        private val FONTS = setOf("woff", "woff2", "ttf", "otf", "eot")
        private val MEDIA = setOf("mp4", "webm", "m3u8", "mp3", "m4a", "ogg", "ts", "mpd")
        private val SNIFF = setOf("mp4", "webm", "m3u8", "mpd", "m4v", "mov", "mkv", "mp3", "m4a", "aac", "flac", "ogg", "opus", "wav")
        private val GIF = Base64.decode("R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7", Base64.DEFAULT)

        private val TRUSTED_POPUP_HOSTS = Regex(
            """(^|\.)(accounts\.google\.com|appleid\.apple\.com|login\.microsoftonline\.com|login\.live\.com|github\.com|paypal\.com|stripe\.com|hcaptcha\.com|recaptcha\.net|challenges\.cloudflare\.com|mediafire\.com|mega\.nz|drive\.google\.com|t\.me|telegram\.org)$""",
            RegexOption.IGNORE_CASE,
        )
        private val POPUP_AD_HOSTS = Regex(
            """(^|\.)(popads\.net|popcash\.net|propellerads\.com|adsterra\.com|exoclick\.com|exosrv\.com|realsrv\.com|monetag\.com|hilltopads\.net|clickadu\.com|admaven\.com|trafficjunky\.net|juicyads\.com|mgid\.com|taboola\.com|outbrain\.com|doubleclick\.net|googlesyndication\.com|onclkds\.com|highrevenuegate\.com|profitablegate\.com|alwingulla\.com|acscdn\.com|onclickperformance\.com|pushame\.com|wpadmngr\.com|tsyndicate\.com|betteradsystem\.com|pemsrv\.com|magsrv\.com|bidgear\.com|galaksion\.com|richads\.com|evadav\.com|mybid\.io|adskeeper\.com)$""",
            RegexOption.IGNORE_CASE,
        )
        private val POPUP_AD_PATH = Regex(
            """(/afu\.php|/popunder|/pop\.php|/click\.php|/redirect\.php|/go\.php|[?&](zoneid|popunder|clickid|ad_id|subid)=)""",
            RegexOption.IGNORE_CASE,
        )

        fun isTrustedPopupHost(u: String): Boolean {
            val p = try { Uri.parse(u) } catch (_: Exception) { return false }
            val h = p.host?.lowercase(Locale.ROOT) ?: return false
            if (TRUSTED_POPUP_HOSTS.containsMatchIn(h)) return true
            if ((h == "facebook.com" || h.endsWith(".facebook.com")) &&
                Regex("""/(dialog|login|oauth)""", RegexOption.IGNORE_CASE).containsMatchIn(p.path ?: "")
            ) return true
            return false
        }

        fun isPopupAdUrl(u: String): Boolean {
            val p = try { Uri.parse(u) } catch (_: Exception) { return false }
            val h = p.host?.lowercase(Locale.ROOT) ?: return false
            val pq = (p.path ?: "") + (p.query?.let { "?$it" } ?: "")
            return POPUP_AD_HOSTS.containsMatchIn(h) || POPUP_AD_PATH.containsMatchIn(pq)
        }

        fun hostOf(u: String): String? = try {
            Uri.parse(u).host?.lowercase(Locale.ROOT)
        } catch (_: Exception) {
            null
        }

        fun originOf(u: String): String? = try {
            val p = Uri.parse(u)
            val s = p.scheme?.lowercase(Locale.ROOT)
            if ((s == "http" || s == "https") && p.host != null) {
                val port = if (p.port > 0) ":${p.port}" else ""
                "$s://${p.host!!.lowercase(Locale.ROOT)}$port"
            } else null
        } catch (_: Exception) {
            null
        }

        /** The site of a host: "news.example.co.uk" -> "example.co.uk". */
        fun siteOf(host: String?): String? {
            val h = host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return null
            val parts = h.split('.')
            if (parts.size <= 2) return h
            val second = parts[parts.size - 2]
            val keep = if (parts.last().length == 2 && second in setOf("com", "co", "net", "org", "gov", "edu", "ac", "or", "ne", "go")) 3 else 2
            return parts.takeLast(keep).joinToString(".")
        }
    }
}
