package vn.thanhnguyen.karaokekqc

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.io.ByteArrayInputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.pow

@OptIn(UnstableApi::class)
class MainActivity : AppCompatActivity(), PlayerCommandListener {

    private lateinit var exoPlayerView: PlayerView
    private lateinit var playerWebView: WebView
    private lateinit var idleOverlay: LinearLayout
    private lateinit var miniQrCard: LinearLayout
    private lateinit var ivQrLarge: ImageView
    private lateinit var ivQrMini: ImageView
    private lateinit var tvLanUrl: TextView
    private lateinit var tvQueueInfo: TextView
    private lateinit var tvToastOverlay: TextView

    private var exoPlayer: ExoPlayer? = null
    private var usingNativePlayer = false
    private val streamExecutor = Executors.newSingleThreadExecutor()
    private val playRequestSeq = AtomicInteger(0)

    private val state = KaraokeState()
    private lateinit var lanServer: LanHttpServer
    private val mainHandler = Handler(Looper.getMainLooper())
    private val hideToastRunnable = Runnable { tvToastOverlay.visibility = View.GONE }
    private val port = 8080

    private var currentSongId: String? = null
    private var lastKnownSec: Int = 0
    private var errorRetryCount: Int = 0
    private var lastErrorReloadAt: Long = 0L
    private val emptyPosterBitmap: Bitmap by lazy {
        Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
    }

    private val progressRunnable = object : Runnable {
        override fun run() {
            val player = exoPlayer
            if (usingNativePlayer && player != null && player.isPlaying) {
                val posSec = (player.currentPosition / 1000L).toInt().coerceAtLeast(0)
                val durSec = (player.duration / 1000L).toInt().coerceAtLeast(0)
                lastKnownSec = posSec
                state.posSec = posSec
                if (durSec > 0) state.durSec = durSec
            }
            mainHandler.postDelayed(this, 1000L)
        }
    }

    // Fallback WebView Layer 1: Ad-network host filter
    private val blockedHosts = listOf(
        "doubleclick.net",
        "ad.doubleclick.net",
        "googleads.g.doubleclick.net",
        "stats.g.doubleclick.net",
        "static.doubleclick.net",
        "pubads.g.doubleclick.net",
        "securepubads.g.doubleclick.net",
        "cm.g.doubleclick.net",
        "googlesyndication.com",
        "pagead2.googlesyndication.com",
        "tpc.googlesyndication.com",
        "googleadservices.com",
        "www.googleadservices.com",
        "adservice.google.com",
        "adservice.google.com.vn",
        "ads.youtube.com",
        "s0.2mdn.net",
        "adclick.g.doubleclick.net",
        "fundingchoicesmessages.google.com",
        "imasdk.googleapis.com",
        "criteo.com",
        "criteo.net",
        "taboola.com",
        "outbrain.com",
        "adnxs.com",
        "rubiconproject.com",
        "pubmatic.com",
        "openx.net",
        "popads.net",
        "propellerads.com",
        "mgid.com",
        "exoclick.com",
        "adsrvr.org",
        "scorecardresearch.com"
    )

    private val jsonAdPaths = listOf(
        "/youtubei/v1/player/ad_break",
        "/get_midroll_info"
    )

    private val blockedPathKeywords = listOf(
        "/pagead/",
        "/api/stats/ads",
        "/pagead/interaction",
        "/pagead/conversion",
        "/pcs/activeview",
        "/aclk?",
        "&ad_type=",
        "&adformat=",
        "?adformat=",
        "&oad="
    )

    private inner class KqcBridge {
        @JavascriptInterface
        fun onVideoEnded() {
            mainHandler.post {
                val next = state.nextSong()
                if (next != null) onPlaySong(next) else onNext()
            }
        }

        @JavascriptInterface
        fun onProgress(sec: Int) {
            if (sec >= 0 && !usingNativePlayer) {
                lastKnownSec = sec
                state.posSec = sec
            }
        }

        @JavascriptInterface
        fun onPlayerError(secFromJs: Int) {
            mainHandler.post {
                if (usingNativePlayer) return@post
                val song = state.current ?: return@post
                val now = System.currentTimeMillis()
                if (now - lastErrorReloadAt < 10_000L) return@post
                if (errorRetryCount >= 3) return@post
                lastErrorReloadAt = now
                errorRetryCount++
                val resumeSec = if (secFromJs > lastKnownSec) secFromJs else lastKnownSec
                val timeParam = if (resumeSec > 3) "&t=${resumeSec}s" else ""
                playerWebView.loadUrl("https://www.youtube.com/watch?v=${song.id}${timeParam}&vq=hd720")
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableImmersiveFullscreen()
        setContentView(R.layout.activity_main)

        exoPlayerView = findViewById(R.id.exoPlayerView)
        playerWebView = findViewById(R.id.playerWebView)
        idleOverlay = findViewById(R.id.idleOverlay)
        miniQrCard = findViewById(R.id.miniQrCard)
        ivQrLarge = findViewById(R.id.ivQrLarge)
        ivQrMini = findViewById(R.id.ivQrMini)
        tvLanUrl = findViewById(R.id.tvLanUrl)
        tvQueueInfo = findViewById(R.id.tvQueueInfo)
        tvToastOverlay = findViewById(R.id.tvToastOverlay)

        initNativeExoPlayer()
        initFallbackWebView()

        val ip = getLocalIpAddress()
        val lanUrl = "http://$ip:$port"
        tvLanUrl.text = lanUrl
        val qrBitmap = generateQrBitmap(lanUrl, 512)
        if (qrBitmap != null) {
            ivQrLarge.setImageBitmap(qrBitmap)
            ivQrMini.setImageBitmap(qrBitmap)
        }

        lanServer = LanHttpServer(this, port, state, this)
        lanServer.start()
        mainHandler.post(progressRunnable)
        updateQueueUi()
    }

    private fun initNativeExoPlayer() {
        val player = ExoPlayer.Builder(this).build()
        player.playWhenReady = true
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (usingNativePlayer && playbackState == Player.STATE_ENDED) {
                    val next = state.nextSong()
                    if (next != null) onPlaySong(next) else onNext()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (!usingNativePlayer) return
                val song = state.current ?: return
                val resumeSec = lastKnownSec
                // Seamless fallback to 4-layer ad-blocking WebView if native stream fails
                switchToWebViewFallback(song, resumeSec)
            }
        })
        exoPlayer = player
        exoPlayerView.player = player
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun initFallbackWebView() {
        playerWebView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            cacheMode = WebSettings.LOAD_DEFAULT
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            loadWithOverviewMode = true
            useWideViewPort = true
            userAgentString = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
        }

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(playerWebView, true)

        playerWebView.setBackgroundColor(Color.BLACK)
        playerWebView.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        playerWebView.addJavascriptInterface(KqcBridge(), "KqcBridge")

        playerWebView.webChromeClient = object : WebChromeClient() {
            override fun getDefaultVideoPoster(): Bitmap {
                return emptyPosterBitmap
            }
        }

        playerWebView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString()?.lowercase() ?: return false
                if (blockedHosts.any { url.contains(it) }) return true
                return false
            }

            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val uri = request?.url ?: return null
                val host = (uri.host ?: "").lowercase()
                val full = uri.toString().lowercase()

                if (jsonAdPaths.any { full.contains(it) }) {
                    return WebResourceResponse(
                        "application/json",
                        "utf-8",
                        200,
                        "OK",
                        mapOf("Access-Control-Allow-Origin" to "*"),
                        ByteArrayInputStream("{}".toByteArray())
                    )
                }

                if (host.endsWith("googlevideo.com") && full.contains("/videoplayback")) {
                    if (full.contains("&oad=") || full.contains("&adformat=")) {
                        return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                    }
                    return super.shouldInterceptRequest(view, request)
                }

                val isBlocked = blockedHosts.any { host == it || host.endsWith(".$it") } ||
                    blockedPathKeywords.any { full.contains(it) }
                return if (isBlocked) {
                    WebResourceResponse("text/plain", "utf-8", 204, "No Content", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                } else {
                    super.shouldInterceptRequest(view, request)
                }
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (url != null && url.contains("youtube.com/watch")) injectCleanHdPlayerJs()
            }

            override fun onPageCommitVisible(view: WebView?, url: String?) {
                super.onPageCommitVisible(view, url)
                if (url != null && url.contains("youtube.com/watch")) injectCleanHdPlayerJs()
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (url != null && url.contains("youtube.com/watch")) injectCleanHdPlayerJs()
            }
        }
    }

    private fun enableImmersiveFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enableImmersiveFullscreen()
    }

    private fun playWithNativeExo(song: SongItem, stream: ResolvedStream) {
        usingNativePlayer = true
        playerWebView.loadUrl("about:blank")
        playerWebView.visibility = View.GONE
        idleOverlay.visibility = View.GONE
        exoPlayerView.visibility = View.VISIBLE
        miniQrCard.visibility = View.VISIBLE
        miniQrCard.bringToFront()

        val dsFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(stream.userAgent)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(10_000)
            .setReadTimeoutMs(15_000)

        val mediaSource = when {
            stream.isHls -> {
                HlsMediaSource.Factory(dsFactory)
                    .createMediaSource(MediaItem.fromUri(stream.videoUrl))
            }
            stream.audioUrl != null -> {
                val videoSrc = ProgressiveMediaSource.Factory(dsFactory)
                    .createMediaSource(MediaItem.fromUri(stream.videoUrl))
                val audioSrc = ProgressiveMediaSource.Factory(dsFactory)
                    .createMediaSource(MediaItem.fromUri(stream.audioUrl))
                MergingMediaSource(videoSrc, audioSrc)
            }
            else -> {
                ProgressiveMediaSource.Factory(dsFactory)
                    .createMediaSource(MediaItem.fromUri(stream.videoUrl))
            }
        }

        if (stream.durationSec > 0) state.durSec = stream.durationSec
        state.posSec = 0
        state.paused = false

        exoPlayer?.apply {
            stop()
            clearMediaItems()
            setMediaSource(mediaSource)
            applyNativePitch(state.tone)
            prepare()
            playWhenReady = true
        }
        showBanner("Đang phát (${stream.qualityLabel} · Không QC): ${song.title}")
    }

    private fun switchToWebViewFallback(song: SongItem, resumeSec: Int = 0) {
        usingNativePlayer = false
        exoPlayer?.stop()
        exoPlayerView.visibility = View.GONE
        idleOverlay.visibility = View.GONE
        playerWebView.visibility = View.VISIBLE
        miniQrCard.visibility = View.VISIBLE
        miniQrCard.bringToFront()

        val timeParam = if (resumeSec > 3) "&t=${resumeSec}s" else ""
        playerWebView.evaluateJavascript(
            "window.__kqcUserPaused = false; window.__kqcHdSet = false; window.__kqcLastGoodSec = $resumeSec; window.__kqcLastSentSec = $resumeSec;",
            null
        )
        playerWebView.loadUrl("https://www.youtube.com/watch?v=${song.id}${timeParam}&vq=hd720")
        showBanner("Đang phát (Dự phòng): ${song.title}")
    }

    private fun applyNativePitch(semitones: Int) {
        val clamped = semitones.coerceIn(-6, 6)
        val pitchFactor = 2.0.pow(clamped / 12.0).toFloat()
        exoPlayer?.playbackParameters = PlaybackParameters(1.0f, pitchFactor)
    }

    private fun injectCleanHdPlayerJs() {
        val js = """
            (function(){
              function pruneAds(obj, depth){
                if (!obj || typeof obj !== 'object' || depth > 5) return obj;
                try {
                  if (Array.isArray(obj.adPlacements)) obj.adPlacements = [];
                  if (Array.isArray(obj.playerAds)) obj.playerAds = [];
                  if (Array.isArray(obj.adSlots)) obj.adSlots = [];
                  if (obj.adBreakHeartbeatParams) delete obj.adBreakHeartbeatParams;
                  if (obj.adParams) delete obj.adParams;
                  if (obj.playerResponse && typeof obj.playerResponse === 'object') pruneAds(obj.playerResponse, depth + 1);
                  if (obj.response && typeof obj.response === 'object') pruneAds(obj.response, depth + 1);
                } catch (e) {}
                return obj;
              }

              if (!window.__kqcJsonPatched) {
                window.__kqcJsonPatched = true;
                try {
                  var origParse = JSON.parse;
                  JSON.parse = function(text, reviver){
                    var parsed = origParse.call(this, text, reviver);
                    if (parsed && typeof parsed === 'object' && (parsed.adPlacements || parsed.playerAds || parsed.adSlots || parsed.playerResponse)) {
                      pruneAds(parsed, 0);
                    }
                    return parsed;
                  };
                } catch (e) {}
                try { if (window.ytInitialPlayerResponse) pruneAds(window.ytInitialPlayerResponse, 0); } catch (e) {}
                try {
                  var origFetch = window.fetch;
                  if (origFetch) {
                    window.fetch = function(input, init){
                      var url = (typeof input === 'string') ? input : (input && input.url ? input.url : '');
                      if (url && (url.indexOf('/player/ad_break') !== -1 || url.indexOf('/api/stats/ads') !== -1 || url.indexOf('/pagead/') !== -1 || url.indexOf('doubleclick.net') !== -1)) {
                        return Promise.resolve(new Response('{}', { status: 200, headers: { 'Content-Type': 'application/json' } }));
                      }
                      return origFetch.apply(this, arguments).then(function(res){
                        if (url && url.indexOf('/youtubei/v1/player') !== -1 && res && res.clone) {
                          return res.clone().json().then(function(data){
                            pruneAds(data, 0);
                            return new Response(JSON.stringify(data), { status: res.status, statusText: res.statusText, headers: res.headers });
                          }).catch(function(){ return res; });
                        }
                        return res;
                      });
                    };
                  }
                } catch (e) {}
              }

              var cssText = [
                'html,body{background:#000!important;overflow:hidden!important;margin:0!important;padding:0!important;width:100vw!important;height:100vh!important;}',
                'ytd-masthead,#masthead-container,#masthead,#masthead-ad,#guide,#guide-button,yt-icon-button#guide-button,ytd-mini-guide-renderer,#secondary,#below,#comments,#player-ads,ytd-ad-slot-renderer,ytd-in-feed-ad-layout-renderer,ytd-display-ad-renderer,ytd-banner-promo-renderer,ytd-promoted-sparkles-web-renderer,ytm-mobile-topbar-renderer,header,.mobile-topbar-header,.player-controls-top,.player-controls-bottom,ytm-pivot-bar-renderer,ytm-watch-next-secondary-results-renderer,ytm-slim-video-metadata-section-renderer,.ytp-chrome-top,.ytp-chrome-top-buttons,.ytp-chrome-bottom,.ytp-gradient-top,.ytp-gradient-bottom,.ytp-progress-bar-container,.ytp-left-controls,.ytp-right-controls,.ytp-title,.ytp-watermark,.ytp-paid-content-overlay,.ytp-ce-element,.ytp-cards-teaser,.ytp-large-play-button,.ytp-bezel,.ytp-spinner,.ytp-cued-thumbnail-overlay,.ytp-cued-thumbnail-overlay-image,.ytp-player-content,.ytp-iv-video-content,.ytp-suggested-action,.caption-window,.ytp-caption-window-container,.ytp-ad-overlay-container,.ytp-ad-module,.ad-container,.video-ads,ytm-promoted-sparkles-web-renderer,ytm-companion-ad-renderer,ytm-promoted-video-renderer,.ytp-ad-player-overlay,.ytp-ad-player-overlay-layout,.ytp-ad-action-interstitial,.ytm-unmute-button,.unmute-btn{display:none!important;visibility:hidden!important;opacity:0!important;pointer-events:none!important;}',
                '#player,.html5-video-player,.html5-video-container{position:fixed!important;inset:0!important;top:0!important;left:0!important;width:100vw!important;height:100vh!important;max-width:none!important;max-height:none!important;margin:0!important;padding:0!important;background:#000!important;transform:none!important;z-index:2147483640!important;}',
                'video{position:fixed!important;inset:0!important;top:0!important;left:0!important;width:100vw!important;height:100vh!important;max-width:none!important;max-height:none!important;object-fit:contain!important;background:#000!important;transform:none!important;z-index:2147483647!important;}',
                'video::-webkit-media-controls,video::-webkit-media-controls-enclosure,video::-webkit-media-controls-overlay-play-button,video::-webkit-media-controls-start-playback-button{display:none!important;-webkit-appearance:none!important;opacity:0!important;}'
              ].join('');

              function ensureFullscreenStyle() {
                var head = document.head || document.documentElement;
                if (!head) return;
                var style = document.getElementById('kqc-fs-style');
                if (!style) {
                  style = document.createElement('style');
                  style.id = 'kqc-fs-style';
                  style.textContent = cssText;
                  head.appendChild(style);
                }
                var v = document.querySelector('video');
                if (v) {
                  v.setAttribute('poster', 'data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7');
                  v.style.position = 'fixed';
                  v.style.top = '0';
                  v.style.left = '0';
                  v.style.width = '100vw';
                  v.style.height = '100vh';
                  v.style.objectFit = 'contain';
                  v.style.background = '#000';
                  v.style.transform = 'none';
                  v.style.zIndex = '2147483647';
                }
              }

              function clickSkipAds() {
                var selectors = ['.ytp-ad-skip-button','.ytp-ad-skip-button-modern','.ytp-skip-ad-button','.ytp-ad-overlay-close-button','.ytp-ad-skip-button-slot button','[class*="skip-ad"]','[class*="ad-skip"]'];
                for (var i = 0; i < selectors.length; i++) {
                  var el = document.querySelector(selectors[i]);
                  if (el) { try { el.click(); return true; } catch (e) {} }
                }
                var btns = document.querySelectorAll('button, [role="button"]');
                for (var j = 0; j < btns.length; j++) {
                  var txt = (btns[j].innerText || btns[j].textContent || '').trim().toLowerCase();
                  if (txt === 'bỏ qua' || txt === 'bỏ qua quảng cáo' || txt === 'skip' || txt === 'skip ad' || txt === 'skip ads') {
                    try { btns[j].click(); return true; } catch (e) {}
                  }
                }
                return false;
              }

              function handleActiveAd() {
                clickSkipAds();
                var v = document.querySelector('video');
                if (!v) return;
                v.muted = true;
                try { v.playbackRate = 16.0; } catch (e) {}
                try { if (isFinite(v.duration) && v.duration > 0.5 && v.currentTime < v.duration - 0.15) v.currentTime = v.duration - 0.1; } catch (e) {}
                v.play().catch(function(){});
              }

              function clickContinueWatching() {
                var confirmBtn = document.querySelector('#confirm-button button, yt-confirm-dialog-renderer #confirm-button button');
                if (confirmBtn) { confirmBtn.click(); return true; }
                var dialogs = document.querySelectorAll('tp-yt-paper-dialog, ytd-popup-container, .yt-dialog, [role="dialog"], ytm-dialog');
                for (var d = 0; d < dialogs.length; d++) {
                  var db = dialogs[d].querySelectorAll('button, [role="button"], yt-button-renderer');
                  for (var k = 0; k < db.length; k++) {
                    var t = (db[k].innerText || db[k].textContent || '').trim().toLowerCase();
                    if (t === 'có' || t === 'tiếp tục' || t === 'tiếp tục xem' || t === 'yes' || t === 'continue' || t === 'continue watching') {
                      db[k].click();
                      return true;
                    }
                  }
                }
                return false;
              }

              function recoverIfPlayerError() {
                var err = document.querySelector('.ytp-error, ytm-player-error-message-renderer');
                var errText = err ? (err.innerText || err.textContent || '').toLowerCase() : '';
                if (err && (errText.indexOf('lỗi') !== -1 || errText.indexOf('error') !== -1 || errText.indexOf('thử lại') !== -1)) {
                  if (window.KqcBridge && typeof window.KqcBridge.onPlayerError === 'function') {
                    window.KqcBridge.onPlayerError(Math.floor(window.__kqcLastGoodSec || 0));
                  }
                }
              }

              ensureFullscreenStyle();
              if (window.__kqcTimer) clearInterval(window.__kqcTimer);
              window.__kqcTimer = setInterval(function(){
                ensureFullscreenStyle();
                clickContinueWatching();
                clickSkipAds();
                recoverIfPlayerError();
                if (window.ytInitialPlayerResponse) pruneAds(window.ytInitialPlayerResponse, 0);
                var cc = document.querySelector('.ytp-subtitles-button[aria-pressed="true"]');
                if (cc) cc.click();
                var v = document.querySelector('video');
                if (v) {
                  if (document.querySelector('.ad-showing, .ad-interrupting')) { handleActiveAd(); return; }
                  if (v.playbackRate !== 1.0) { try { v.playbackRate = 1.0; } catch (e) {} }
                  if (v.currentTime > 1) {
                    var curSec = Math.floor(v.currentTime);
                    window.__kqcLastGoodSec = curSec;
                    if (window.KqcBridge && (!window.__kqcLastSentSec || curSec !== window.__kqcLastSentSec)) {
                      window.__kqcLastSentSec = curSec;
                      window.KqcBridge.onProgress(curSec);
                    }
                  }
                  if (v.muted) v.muted = false;
                  if (v.volume !== 1.0) v.volume = 1.0;
                  if (v.paused && !window.__kqcUserPaused) v.play().catch(function(){});
                  if (!v.__kqcBound) {
                    v.__kqcBound = true;
                    v.addEventListener('ended', function(){
                      if (!document.querySelector('.ad-showing, .ad-interrupting') && window.KqcBridge) window.KqcBridge.onVideoEnded();
                    });
                  }
                }
              }, 350);
            })();
        """.trimIndent()
        playerWebView.evaluateJavascript(js, null)
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacks(progressRunnable)
        lanServer.stop()
        streamExecutor.shutdownNow()
        exoPlayer?.release()
        exoPlayer = null
        playerWebView.destroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                state.paused = !state.paused
                onPauseToggle()
                true
            }
            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                val next = state.nextSong()
                if (next != null) onPlaySong(next) else onNext()
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    override fun onPlaySong(song: SongItem) {
        val reqId = playRequestSeq.incrementAndGet()
        mainHandler.post {
            currentSongId = song.id
            lastKnownSec = 0
            errorRetryCount = 0
            lastErrorReloadAt = 0L
            idleOverlay.visibility = View.GONE
            miniQrCard.visibility = View.VISIBLE
            miniQrCard.bringToFront()
            showBanner("Đang tải HD không quảng cáo: ${song.title}")
            updateQueueUi()
        }

        // Resolve direct ad-free stream off the main thread
        streamExecutor.execute {
            val stream = YouTubeStreamExtractor.extract(song.id)
            mainHandler.post {
                if (playRequestSeq.get() != reqId) return@post
                if (stream != null) {
                    playWithNativeExo(song, stream)
                } else {
                    switchToWebViewFallback(song, 0)
                }
            }
        }
    }

    override fun onPauseToggle() {
        mainHandler.post {
            if (usingNativePlayer) {
                exoPlayer?.let { p ->
                    if (state.paused) p.pause() else p.play()
                }
            } else {
                val pausedFlag = if (state.paused) "true" else "false"
                val action = if (state.paused) "v.pause();" else "v.play().catch(function(){});"
                playerWebView.evaluateJavascript(
                    "(function(){window.__kqcUserPaused=$pausedFlag;var v=document.querySelector('video');if(v){$action}})();",
                    null
                )
            }
            showBanner(if (state.paused) "Đã tạm dừng" else "Tiếp tục phát")
        }
    }

    override fun onNext() {
        mainHandler.post {
            if (state.current == null) {
                playRequestSeq.incrementAndGet()
                currentSongId = null
                lastKnownSec = 0
                errorRetryCount = 0
                usingNativePlayer = false
                exoPlayer?.stop()
                exoPlayer?.clearMediaItems()
                exoPlayerView.visibility = View.GONE
                playerWebView.loadUrl("about:blank")
                playerWebView.visibility = View.GONE
                miniQrCard.visibility = View.GONE
                idleOverlay.visibility = View.VISIBLE
                showBanner("Đã hết bài trong hàng chờ")
            }
            updateQueueUi()
        }
    }

    override fun onSeek(posSec: Int) {
        mainHandler.post {
            lastKnownSec = posSec
            state.posSec = posSec
            if (usingNativePlayer) {
                exoPlayer?.seekTo(posSec * 1000L)
            } else {
                playerWebView.evaluateJavascript(
                    "(function(){var v=document.querySelector('video');if(v){v.currentTime=$posSec;window.__kqcLastGoodSec=$posSec;}})();",
                    null
                )
            }
        }
    }

    override fun onToneChanged(tone: Int) {
        mainHandler.post {
            if (usingNativePlayer) {
                applyNativePitch(tone)
            }
            val label = if (tone > 0) "+$tone" else "$tone"
            showBanner("Tông nhạc: $label")
        }
    }

    override fun onScoringToggle(enabled: Boolean) {
        mainHandler.post {
            showBanner(if (enabled) "Đã bật chế độ chấm điểm" else "Đã tắt chế độ chấm điểm")
        }
    }

    override fun onCheer(message: String) {
        mainHandler.post { showBanner(message) }
    }

    override fun onQueueUpdated() {
        mainHandler.post { updateQueueUi() }
    }

    private fun updateQueueUi() {
        val count = state.waitingCount()
        tvQueueInfo.text = "Hàng chờ: $count bài · Sẵn sàng chọn bài từ điện thoại"
    }

    private fun showBanner(text: String) {
        tvToastOverlay.text = text
        tvToastOverlay.visibility = View.VISIBLE
        tvToastOverlay.bringToFront()
        mainHandler.removeCallbacks(hideToastRunnable)
        mainHandler.postDelayed(hideToastRunnable, 3000)
    }

    private fun generateQrBitmap(content: String, size: Int): Bitmap? {
        return try {
            val hints = mapOf(
                EncodeHintType.MARGIN to 1,
                EncodeHintType.CHARACTER_SET to "UTF-8"
            )
            val bitMatrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size, hints)
            val pixels = IntArray(size * size)
            for (y in 0 until size) {
                val offset = y * size
                for (x in 0 until size) {
                    pixels[offset + x] = if (bitMatrix[x, y]) Color.BLACK else Color.WHITE
                }
            }
            Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
        } catch (_: Exception) {
            null
        }
    }

    private fun getLocalIpAddress(): String {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            for (nif in interfaces) {
                if (!nif.isUp || nif.isLoopback) continue
                for (addr in nif.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (!ip.startsWith("169.254.")) return ip
                    }
                }
            }
        } catch (_: Exception) {
        }
        return "0.0.0.0"
    }
}
