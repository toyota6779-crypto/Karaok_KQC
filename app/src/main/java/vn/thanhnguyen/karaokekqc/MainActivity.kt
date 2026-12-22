package vn.thanhnguyen.karaokekqc

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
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

    // Safe ad-network hosts only (avoids breaking YouTube core playback)
    private val blockedHosts = listOf(
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "google-analytics.com",
        "googletagmanager.com",
        "adservice.google.com",
        "adservice.google.com.vn",
        "static.doubleclick.net",
        "pagead2.googlesyndication.com",
        "tpc.googlesyndication.com",
        "ads.youtube.com"
    )

    private val blockedPathKeywords = listOf(
        "/pagead/",
        "/api/stats/ads"
    )

    private inner class KqcBridge {
        @JavascriptInterface
        fun onVideoEnded() {
            mainHandler.post {
                val next = state.nextSong()
                if (next != null) onPlaySong(next) else onNext()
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
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            loadWithOverviewMode = true
            useWideViewPort = true
            userAgentString = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
        }
        playerWebView.setBackgroundColor(Color.BLACK)
        playerWebView.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        playerWebView.addJavascriptInterface(KqcBridge(), "KqcBridge")
        playerWebView.webChromeClient = WebChromeClient()
        playerWebView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                return false
            }

            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val uri = request?.url ?: return null
                val host = (uri.host ?: "").lowercase()
                val full = uri.toString().lowercase()
                val isBlocked = blockedHosts.any { host == it || host.endsWith(".$it") } ||
                    blockedPathKeywords.any { full.contains(it) }
                return if (isBlocked) {
                    WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                } else {
                    super.shouldInterceptRequest(view, request)
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (url != null && url.contains("youtube.com/watch")) {
                    injectCleanHdPlayerJs()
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

    private fun injectCleanHdPlayerJs() {
        val js = """
            (function(){
              if (window.__kqcTimer) clearInterval(window.__kqcTimer);
              var style = document.getElementById('kqc-fs-style');
              if (!style) {
                style = document.createElement('style');
                style.id = 'kqc-fs-style';
                style.textContent = [
                  'html,body{background:#000!important;overflow:hidden!important;margin:0!important;padding:0!important;width:100vw!important;height:100vh!important;}',
                  'ytd-masthead,#masthead-container,#secondary,#below,#comments,#guide,ytm-mobile-topbar-renderer,header,.mobile-topbar-header,.player-controls-top,.player-controls-bottom,ytm-pivot-bar-renderer,ytm-watch-next-secondary-results-renderer,ytm-slim-video-metadata-section-renderer,.ytp-chrome-top,.ytp-chrome-bottom,.ytp-gradient-top,.ytp-gradient-bottom,.ytp-watermark,.ytp-paid-content-overlay,.ytp-ce-element,.ytp-cards-teaser,.ytp-large-play-button,.caption-window,.ytp-caption-window-container,.ytp-ad-overlay-container,.ytp-ad-module,.ad-container,.video-ads,ytm-promoted-sparkles-web-renderer,ytm-companion-ad-renderer,ytm-promoted-video-renderer,ytd-ad-slot-renderer,.ytp-ad-player-overlay,.ytm-unmute-button,.unmute-btn{display:none!important;visibility:hidden!important;opacity:0!important;pointer-events:none!important;}',
                  'video{position:fixed!important;top:0!important;left:0!important;width:100vw!important;height:100vh!important;object-fit:contain!important;background:#000!important;z-index:2147483647!important;}',
                  'video::-webkit-media-controls-overlay-play-button{display:none!important;-webkit-appearance:none!important;}'
                ].join('');
                document.head.appendChild(style);
              }

              function clickSkipAds() {
                var selectors = [
                  '.ytp-ad-skip-button',
                  '.ytp-ad-skip-button-modern',
                  '.ytp-skip-ad-button',
                  '.ytp-ad-overlay-close-button',
                  '[class*="skip-ad"]',
                  '[class*="ad-skip"]'
                ];
                for (var i = 0; i < selectors.length; i++) {
                  var el = document.querySelector(selectors[i]);
                  if (el && el.offsetParent !== null) {
                    el.click();
                    return true;
                  }
                }
                var btns = document.querySelectorAll('button, [role="button"]');
                for (var j = 0; j < btns.length; j++) {
                  var txt = (btns[j].innerText || btns[j].textContent || '').trim().toLowerCase();
                  if (!txt) continue;
                  if (txt === 'bỏ qua' || txt === 'bỏ qua quảng cáo' || txt === 'skip' || txt === 'skip ad' || txt === 'skip ads') {
                    btns[j].click();
                    return true;
                  }
                }
                return false;
              }

              function clickContinueWatching() {
                var confirmBtn = document.querySelector('#confirm-button button, yt-confirm-dialog-renderer #confirm-button button');
                if (confirmBtn) {
                  confirmBtn.click();
                  return true;
                }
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
                  var now = Date.now();
                  if (!window.__kqcLastReload || now - window.__kqcLastReload > 8000) {
                    window.__kqcLastReload = now;
                    location.reload();
                  }
                }
              }

              window.__kqcTimer = setInterval(function(){
                clickContinueWatching();
                clickSkipAds();
                recoverIfPlayerError();

                var cc = document.querySelector('.ytp-subtitles-button[aria-pressed="true"]');
                if (cc) cc.click();
                var unmute = document.querySelector('.ytm-unmute-button, .ytp-unmute, button[aria-label*="Unmute"], button[aria-label*="Bật tiếng"]');
                if (unmute) unmute.click();

                var p = document.getElementById('movie_player');
                if (p && !window.__kqcHdSet) {
                  try {
                    if (typeof p.setPlaybackQualityRange === 'function') p.setPlaybackQualityRange('large', 'hd720');
                    if (typeof p.setPlaybackQuality === 'function') p.setPlaybackQuality('hd720');
                    if (typeof p.unMute === 'function') p.unMute();
                    if (typeof p.setVolume === 'function') p.setVolume(100);
                    window.__kqcHdSet = true;
                  } catch (e) {}
                }

                var adShowing = document.querySelector('.ad-showing, .ad-interrupting');
                var v = document.querySelector('video');
                if (v) {
                  if (adShowing) {
                    v.muted = true;
                    v.play().catch(function(){});
                    return;
                  }
                  if (v.muted) v.muted = false;
                  if (v.volume !== 1.0) v.volume = 1.0;
                  if (v.paused && !window.__kqcUserPaused) {
                    v.play().catch(function(){});
                  }
                  if (!v.__kqcBound) {
                    v.__kqcBound = true;
                    v.addEventListener('ended', function(){
                      if (window.KqcBridge) window.KqcBridge.onVideoEnded();
                    });
                  }
                }
              }, 700);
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
            idleOverlay.visibility = View.GONE
            playerWebView.visibility = View.VISIBLE
            miniQrCard.visibility = View.VISIBLE
            miniQrCard.bringToFront()
            playerWebView.evaluateJavascript("window.__kqcUserPaused = false; window.__kqcHdSet = false;", null)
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
