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

    private var usingEmbedPlayer = true
    private var currentSong: SongItem? = null

    private val emptyPosterBitmap: Bitmap by lazy {
        Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
    }

    // Pure external ad networks only (safe for YouTube playback)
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

        @JavascriptInterface
        fun onEmbedBlocked(errorCode: Int) {
            mainHandler.post {
                val song = currentSong ?: return@post
                if (!usingEmbedPlayer) return@post
                // Only fall back to watch page if owner explicitly disabled embedding (101/150/152)
                if (errorCode == 101 || errorCode == 150) {
                    usingEmbedPlayer = false
                    loadWatchFallback(song)
                }
            }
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
        // Use default WebView compositor layer so Xiaomi/Redmi TV video surfaces never go black after ~60s
        playerWebView.setLayerType(View.LAYER_TYPE_NONE, null)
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
                val isBlocked = blockedHosts.any { host == it || host.endsWith(".$it") }
                return if (isBlocked) {
                    WebResourceResponse("text/plain", "utf-8", 204, "No Content", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                } else {
                    super.shouldInterceptRequest(view, request)
                }
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (!usingEmbedPlayer && url != null && url.contains("youtube.com/watch")) {
                    injectCleanWatchFallbackJs()
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (!usingEmbedPlayer && url != null && url.contains("youtube.com/watch")) {
                    injectCleanWatchFallbackJs()
                }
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

    /**
     * Primary TV engine: matches the laptop's clean youtube-nocookie.com/embed player
     * with a valid origin + Referer so YouTube does not return Error 152-4.
     */
    private fun loadCleanEmbedPlayer(song: SongItem) {
        val safeId = song.id.replace(Regex("[^a-zA-Z0-9_-]"), "")
        val html = """
            <!doctype html>
            <html>
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
              <meta name="referrer" content="strict-origin-when-cross-origin">
              <style>
                html,body{margin:0;padding:0;width:100vw;height:100vh;overflow:hidden;background:#000;}
                #player{position:fixed;inset:0;width:100vw;height:100vh;border:0;background:#000;}
              </style>
            </head>
            <body>
              <div id="player"></div>
              <script src="https://www.youtube.com/iframe_api"></script>
              <script>
                var kqcPlayer = null;
                var kqcTimer = null;
                function onYouTubeIframeAPIReady() {
                  kqcPlayer = new YT.Player('player', {
                    width: '100%',
                    height: '100%',
                    videoId: '$safeId',
                    host: 'https://www.youtube-nocookie.com',
                    playerVars: {
                      autoplay: 1,
                      controls: 0,
                      disablekb: 1,
                      fs: 0,
                      iv_load_policy: 3,
                      modestbranding: 1,
                      playsinline: 1,
                      rel: 0,
                      cc_load_policy: 0,
                      origin: 'https://www.youtube.com'
                    },
                    events: {
                      onReady: function(e) {
                        try {
                          e.target.unMute();
                          e.target.setVolume(100);
                          e.target.playVideo();
                        } catch (_) {}
                        if (kqcTimer) clearInterval(kqcTimer);
                        kqcTimer = setInterval(function() {
                          if (!kqcPlayer || typeof kqcPlayer.getCurrentTime !== 'function') return;
                          try {
                            var cur = Math.floor(kqcPlayer.getCurrentTime() || 0);
                            var dur = Math.floor(kqcPlayer.getDuration() || 0);
                            if (window.KqcBridge) window.KqcBridge.onProgress(cur, dur);
                          } catch (_) {}
                        }, 1000);
                      },
                      onStateChange: function(e) {
                        if (e.data === 0 && window.KqcBridge) {
                          window.KqcBridge.onVideoEnded();
                        }
                      },
                      onError: function(e) {
                        var code = e && typeof e.data === 'number' ? e.data : 0;
                        if (window.KqcBridge) window.KqcBridge.onEmbedBlocked(code);
                      }
                    }
                  });
                }
                window.__kqcPause = function(p) {
                  try { if (kqcPlayer) { if (p) kqcPlayer.pauseVideo(); else kqcPlayer.playVideo(); } } catch (_) {}
                };
                window.__kqcSeek = function(sec) {
                  try { if (kqcPlayer) kqcPlayer.seekTo(sec, true); } catch (_) {}
                };
              </script>
            </body>
            </html>
        """.trimIndent()
        playerWebView.loadDataWithBaseURL("https://www.youtube.com/", html, "text/html", "utf-8", null)
    }

    private fun loadWatchFallback(song: SongItem) {
        playerWebView.loadUrl("https://www.youtube.com/watch?v=${song.id}&vq=hd720")
    }

    private fun injectCleanWatchFallbackJs() {
        val js = """
            (function(){
              var cssText = [
                'html,body{background:#000!important;overflow:hidden!important;margin:0!important;padding:0!important;width:100vw!important;height:100vh!important;}',
                'ytd-masthead,#masthead-container,#masthead,#masthead-ad,#guide,#guide-button,ytd-mini-guide-renderer,#secondary,#below,#comments,#player-ads,ytd-ad-slot-renderer,.ytp-chrome-top,.ytp-chrome-bottom,.ytp-gradient-top,.ytp-gradient-bottom,.ytp-watermark,.ytp-paid-content-overlay,.ytp-ce-element,.ytp-cards-teaser,.ytp-large-play-button,.ytp-bezel,.ytp-spinner,.ytp-cued-thumbnail-overlay,.caption-window,.ytp-caption-window-container,.ytp-ad-overlay-container{display:none!important;visibility:hidden!important;opacity:0!important;pointer-events:none!important;}',
                '#player,.html5-video-player,.html5-video-container,video{position:fixed!important;inset:0!important;top:0!important;left:0!important;width:100vw!important;height:100vh!important;max-width:none!important;max-height:none!important;object-fit:contain!important;background:#000!important;transform:none!important;z-index:2147483640!important;}'
              ].join('');
              var s = document.getElementById('kqc-fs-style');
              if (!s && (document.head || document.documentElement)) {
                s = document.createElement('style');
                s.id = 'kqc-fs-style';
                s.textContent = cssText;
                (document.head || document.documentElement).appendChild(s);
              }
              if (window.__kqcTimer) clearInterval(window.__kqcTimer);
              window.__kqcTimer = setInterval(function(){
                var skip = document.querySelector('.ytp-ad-skip-button,.ytp-ad-skip-button-modern,.ytp-skip-ad-button');
                if (skip) try { skip.click(); } catch (_) {}
                var v = document.querySelector('video');
                if (v) {
                  if (document.querySelector('.ad-showing,.ad-interrupting')) {
                    v.muted = true;
                    if (!window.__kqcAdJumped && isFinite(v.duration) && v.duration > 1) {
                      window.__kqcAdJumped = true;
                      try { v.currentTime = v.duration - 0.2; } catch (_) {}
                    }
                    return;
                  }
                  window.__kqcAdJumped = false;
                  if (v.muted) v.muted = false;
                  if (v.currentTime > 0.5 && window.KqcBridge) {
                    window.KqcBridge.onProgress(Math.floor(v.currentTime), isFinite(v.duration) ? Math.floor(v.duration) : 0);
                  }
                  if (!v.__kqcBound) {
                    v.__kqcBound = true;
                    v.addEventListener('ended', function(){
                      if (!document.querySelector('.ad-showing,.ad-interrupting') && window.KqcBridge) window.KqcBridge.onVideoEnded();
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
            currentSong = song
            usingEmbedPlayer = true
            state.posSec = 0
            state.durSec = 0
            state.paused = false

            idleOverlay.visibility = View.GONE
            playerWebView.visibility = View.VISIBLE
            miniQrCard.visibility = View.VISIBLE
            miniQrCard.bringToFront()
            loadCleanEmbedPlayer(song)
            showBanner("Đang phát: ${song.title}")
            updateQueueUi()
        }
    }

    override fun onPauseToggle() {
        mainHandler.post {
            val pausedFlag = if (state.paused) "true" else "false"
            if (usingEmbedPlayer) {
                playerWebView.evaluateJavascript("if(window.__kqcPause)window.__kqcPause($pausedFlag);", null)
            } else {
                val action = if (state.paused) "v.pause();" else "v.play().catch(function(){});"
                playerWebView.evaluateJavascript("(function(){var v=document.querySelector('video');if(v){$action}})();", null)
            }
            showBanner(if (state.paused) "Đã tạm dừng" else "Tiếp tục phát")
        }
    }

    override fun onNext() {
        mainHandler.post {
            if (state.current == null) {
                currentSong = null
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
            if (usingEmbedPlayer) {
                playerWebView.evaluateJavascript("if(window.__kqcSeek)window.__kqcSeek($posSec);", null)
            } else {
                playerWebView.evaluateJavascript("(function(){var v=document.querySelector('video');if(v){v.currentTime=$posSec;}})();", null)
            }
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
