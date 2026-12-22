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
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.io.ByteArrayInputStream
import java.net.Inet4Address
import java.net.NetworkInterface

class MainActivity : AppCompatActivity(), PlayerCommandListener {

    private lateinit var playerWebView: WebView
    private lateinit var idleOverlay: LinearLayout
    private lateinit var miniQrCard: LinearLayout
    private lateinit var ivQrLarge: ImageView
    private lateinit var ivQrMini: ImageView
    private lateinit var tvLanUrl: TextView
    private lateinit var tvQueueInfo: TextView
    private lateinit var tvToastOverlay: TextView

    private val state = KaraokeState()
    private lateinit var lanServer: LanHttpServer
    private val mainHandler = Handler(Looper.getMainLooper())
    private val hideToastRunnable = Runnable { tvToastOverlay.visibility = View.GONE }
    private val port = 8080

    private val emptyPosterBitmap: Bitmap by lazy {
        Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
    }

    // Only pure third-party ad networks — never interfere with YouTube's internal endpoints
    private val blockedHosts = listOf(
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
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

    private inner class KqcBridge {
        @JavascriptInterface
        fun onVideoEnded() {
            mainHandler.post {
                val next = state.nextSong()
                if (next != null) onPlaySong(next) else onNext()
            }
        }

        @JavascriptInterface
        fun onProgress(sec: Int, dur: Int) {
            if (sec >= 0) state.posSec = sec
            if (dur > 0) state.durSec = dur
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableImmersiveFullscreen()
        setContentView(R.layout.activity_main)

        playerWebView = findViewById(R.id.playerWebView)
        idleOverlay = findViewById(R.id.idleOverlay)
        miniQrCard = findViewById(R.id.miniQrCard)
        ivQrLarge = findViewById(R.id.ivQrLarge)
        ivQrMini = findViewById(R.id.ivQrMini)
        tvLanUrl = findViewById(R.id.tvLanUrl)
        tvQueueInfo = findViewById(R.id.tvQueueInfo)
        tvToastOverlay = findViewById(R.id.tvToastOverlay)

        playerWebView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            cacheMode = WebSettings.LOAD_DEFAULT
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            loadWithOverviewMode = true
            useWideViewPort = true
            userAgentString = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"
        }

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(playerWebView, true)

        playerWebView.setBackgroundColor(Color.BLACK)
        playerWebView.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        playerWebView.addJavascriptInterface(KqcBridge(), "KqcBridge")

        // Remove Android WebView's giant white/black default video play poster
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
                val isBlocked = blockedHosts.any { host == it || host.endsWith(".$it") }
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
        updateQueueUi()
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

    private fun injectCleanHdPlayerJs() {
        val js = """
            (function(){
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
                if (v && v.style.position !== 'fixed') {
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

              // Gentle single-shot ad skip (never spams 16x/currentTime every tick so TV decoder stays healthy)
              function handleActiveAd() {
                clickSkipAds();
                var v = document.querySelector('video');
                if (!v) return;
                if (!v.muted) v.muted = true;
                if (!window.__kqcAdJumped && isFinite(v.duration) && v.duration > 1 && v.currentTime < v.duration - 0.5) {
                  window.__kqcAdJumped = true;
                  try { v.currentTime = v.duration - 0.25; } catch (e) {}
                }
                if (v.paused) v.play().catch(function(){});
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

              // In-place resume only — NEVER reloads the entire WebView page mid-song!
              function tryInPlacePlay() {
                var p = document.getElementById('movie_player');
                if (p && typeof p.playVideo === 'function') {
                  try { p.playVideo(); } catch (e) {}
                }
              }

              ensureFullscreenStyle();
              if (window.__kqcTimer) clearInterval(window.__kqcTimer);
              window.__kqcTimer = setInterval(function(){
                ensureFullscreenStyle();
                clickContinueWatching();
                clickSkipAds();

                var cc = document.querySelector('.ytp-subtitles-button[aria-pressed="true"]');
                if (cc) cc.click();
                var unmute = document.querySelector('.ytm-unmute-button, .ytp-unmute, button[aria-label*="Unmute"], button[aria-label*="Bật tiếng"]');
                if (unmute) unmute.click();

                var p = document.getElementById('movie_player');
                if (p && !window.__kqcHdSet) {
                  try {
                    if (typeof p.setPlaybackQuality === 'function') p.setPlaybackQuality('hd720');
                    if (typeof p.unMute === 'function') p.unMute();
                    if (typeof p.setVolume === 'function') p.setVolume(100);
                    window.__kqcHdSet = true;
                  } catch (e) {}
                }

                var v = document.querySelector('video');
                if (v) {
                  var adShowing = document.querySelector('.ad-showing, .ad-interrupting');
                  if (adShowing) {
                    handleActiveAd();
                    return;
                  }
                  window.__kqcAdJumped = false;
                  if (v.playbackRate !== 1.0) { try { v.playbackRate = 1.0; } catch (e) {} }
                  if (v.currentTime > 0.5) {
                    var curSec = Math.floor(v.currentTime);
                    var durSec = (isFinite(v.duration) && v.duration > 0) ? Math.floor(v.duration) : 0;
                    if (window.KqcBridge && (window.__kqcLastSentSec !== curSec || window.__kqcLastSentDur !== durSec)) {
                      window.__kqcLastSentSec = curSec;
                      window.__kqcLastSentDur = durSec;
                      window.KqcBridge.onProgress(curSec, durSec);
                    }
                  }
                  if (v.muted) v.muted = false;
                  if (v.volume !== 1.0) v.volume = 1.0;
                  if (v.paused && !window.__kqcUserPaused) {
                    v.play().catch(function(){ tryInPlacePlay(); });
                  }
                  if (!v.__kqcBound) {
                    v.__kqcBound = true;
                    v.addEventListener('ended', function(){
                      if (!document.querySelector('.ad-showing, .ad-interrupting') && window.KqcBridge) {
                        window.KqcBridge.onVideoEnded();
                      }
                    });
                  }
                }
              }, 600);
            })();
        """.trimIndent()
        playerWebView.evaluateJavascript(js, null)
    }

    override fun onDestroy() {
        super.onDestroy()
        lanServer.stop()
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
        mainHandler.post {
            state.posSec = 0
            state.durSec = 0
            state.paused = false

            idleOverlay.visibility = View.GONE
            playerWebView.visibility = View.VISIBLE
            miniQrCard.visibility = View.VISIBLE
            miniQrCard.bringToFront()
            playerWebView.evaluateJavascript(
                "window.__kqcUserPaused = false; window.__kqcHdSet = false; window.__kqcAdJumped = false; window.__kqcLastSentSec = -1; window.__kqcLastSentDur = -1;",
                null
            )
            playerWebView.loadUrl("https://www.youtube.com/watch?v=${song.id}&vq=hd720")
            showBanner("Đang phát: ${song.title}")
            updateQueueUi()
        }
    }

    override fun onPauseToggle() {
        mainHandler.post {
            val pausedFlag = if (state.paused) "true" else "false"
            val action = if (state.paused) "v.pause();" else "v.play().catch(function(){});"
            playerWebView.evaluateJavascript(
                "(function(){window.__kqcUserPaused=$pausedFlag;var v=document.querySelector('video');if(v){$action}})();",
                null
            )
            showBanner(if (state.paused) "Đã tạm dừng" else "Tiếp tục phát")
        }
    }

    override fun onNext() {
        mainHandler.post {
            if (state.current == null) {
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
            state.posSec = posSec
            playerWebView.evaluateJavascript(
                "(function(){var v=document.querySelector('video');if(v){v.currentTime=$posSec;}})();",
                null
            )
        }
    }

    override fun onToneChanged(tone: Int) {
        mainHandler.post {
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
