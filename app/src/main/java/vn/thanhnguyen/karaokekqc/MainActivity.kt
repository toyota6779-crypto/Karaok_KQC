package vn.thanhnguyen.karaokekqc

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import java.util.concurrent.Executors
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

    private lateinit var exoPlayerView: PlayerView
    private var exoPlayer: ExoPlayer? = null
    private val extractExecutor = Executors.newSingleThreadExecutor()
    @Volatile private var usingExoPlayer = false
    private lateinit var playerWebView: WebView
    private lateinit var idleOverlay: LinearLayout
    private lateinit var miniQrCard: LinearLayout
    private lateinit var ivQrLarge: ImageView
    private lateinit var ivQrMini: ImageView
    private lateinit var tvLanUrl: TextView
    private lateinit var tvQueueInfo: TextView
    private lateinit var tvPlayerEngine: TextView
    private lateinit var tvOverlayStatus: TextView
    private lateinit var tvControlStatus: TextView
    private lateinit var tvToastOverlay: TextView

    private val state = KaraokeState()
    private lateinit var lanServer: LanHttpServer
    private val mainHandler = Handler(Looper.getMainLooper())
    private val hideToastRunnable = Runnable { tvToastOverlay.visibility = View.GONE }
    private val port = 8080

    private var usingSmartTube = false
    private var currentSong: SongItem? = null
    private var qrBitmapCache: Bitmap? = null
    private var floatingQrView: View? = null
    private var askedOverlayPermission = false
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastKnownIp: String = ""
    private var lastAutoAdvancedKey = ""
    private val netRefreshRunnable = object : Runnable {
        override fun run() {
            refreshNetworkAndQrIfChanged()
            if (usingExoPlayer) {
                exoPlayer?.let { p ->
                    val pos = p.currentPosition.coerceAtLeast(0L)
                    val dur = p.duration.takeIf { it > 0L } ?: 0L
                    state.posMsOverride = pos
                    state.durMsOverride = dur
                    state.posSec = (pos / 1000L).toInt()
                    state.durSec = (dur / 1000L).toInt()
                    state.controlMode = "smarttube_full"
                    if (::lanServer.isInitialized) lanServer.broadcastState()
                }
            } else {
                checkSmartTubeAutoAdvance()
            }
            mainHandler.postDelayed(this, 800L)
        }
    }

    // SmartTube package names in priority order (v30.56+ changed to org.smarttube.stable)
    private val smartTubePackages = listOf(
        "org.smarttube.stable",
        "org.smarttube.beta",
        "com.teamsmart.videomanager.tv",
        "com.liskovsoft.smarttubetv.beta",
        "com.liskovsoft.videomanager"
    )

    private val emptyPosterBitmap: Bitmap by lazy {
        Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
    }

    // External ad networks blocked when using fallback WebView only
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

        exoPlayerView = findViewById(R.id.exoPlayerView)
        exoPlayerView.useController = false
        setupExoPlayer()
        playerWebView = findViewById(R.id.playerWebView)
        idleOverlay = findViewById(R.id.idleOverlay)
        miniQrCard = findViewById(R.id.miniQrCard)
        ivQrLarge = findViewById(R.id.ivQrLarge)
        ivQrMini = findViewById(R.id.ivQrMini)
        tvLanUrl = findViewById(R.id.tvLanUrl)
        tvQueueInfo = findViewById(R.id.tvQueueInfo)
        tvPlayerEngine = findViewById(R.id.tvPlayerEngine)
        tvOverlayStatus = findViewById(R.id.tvOverlayStatus)
        tvControlStatus = findViewById(R.id.tvControlStatus)
        tvToastOverlay = findViewById(R.id.tvToastOverlay)

        setupFallbackWebView()

        KeepAliveService.start(this)
        acquireKeepAliveLocks()
        val ip = getLocalIpAddress()
        lastKnownIp = ip
        updateLanUrlAndQr(ip)

        lanServer = LanHttpServer(this, port, state, this, lanIp = ip, httpsPort = 8443) { mainHandler.post { updateLanUrlAndQr(lastKnownIp) } }
        lanServer.start()
        mainHandler.postDelayed(netRefreshRunnable, 5000L)
        updateEngineStatusUi()
        updateOverlayStatusUi()
        updateControlStatusUi()
        updateQueueUi()
    }

    override fun onResume() {
        super.onResume()
        enableImmersiveFullscreen()
        hideFloatingQrOverlay()
        updateEngineStatusUi()
        updateOverlayStatusUi()
        updateControlStatusUi()
        updateQueueUi()
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacks(netRefreshRunnable)
        if (isFinishing) KeepAliveService.stop(this)
        releaseKeepAliveLocks()
        hideFloatingQrOverlay()
        lanServer.stop()
        try { exoPlayer?.release() } catch (_: Exception) {}
        exoPlayer = null
        extractExecutor.shutdownNow()
        playerWebView.destroy()
    }

    private fun acquireKeepAliveLocks() {
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val wlMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            val wl = wm.createWifiLock(wlMode, "KaraokeKQC:WifiLock")
            wl.setReferenceCounted(false)
            if (!wl.isHeld) wl.acquire()
            wifiLock = wl
        } catch (_: Exception) {}
        try {
            val pm = applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
            val kl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KaraokeKQC:CpuLock")
            kl.setReferenceCounted(false)
            if (!kl.isHeld) kl.acquire()
            wakeLock = kl
        } catch (_: Exception) {}
    }

    private fun releaseKeepAliveLocks() {
        try { wifiLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        try { wakeLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        wifiLock = null
        wakeLock = null
    }

    private fun updateLanUrlAndQr(ip: String) {
        val lanUrl = "http://$ip:$port"
        val httpOk = if (::lanServer.isInitialized && lanServer.httpReady) "HTTP ✓" else "HTTP ..."
        val httpsPart = if (::lanServer.isInitialized && lanServer.httpsReady) {
            "  ·  HTTPS: https://$ip:8443 ✓"
        } else {
            ""
        }
        tvLanUrl.text = "$lanUrl ($httpOk)$httpsPart"
        val qrBitmap = generateQrBitmap(lanUrl, 512)
        qrBitmapCache = qrBitmap
        if (qrBitmap != null) {
            ivQrLarge.setImageBitmap(qrBitmap)
            ivQrMini.setImageBitmap(qrBitmap)
        }
    }

    private fun refreshNetworkAndQrIfChanged() {
        val ip = getLocalIpAddress()
        if (ip != "0.0.0.0" && ip != lastKnownIp) {
            lastKnownIp = ip
            lanServer.lanIp = ip
            updateLanUrlAndQr(ip)
        }
    }

    private fun canDrawQrOverlay(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)
    }

    private fun updateControlStatusUi() {
        val granted = SmartTubeBridge.isNotificationAccessEnabled(this)
        if (granted) {
            SmartTubeBridge.refreshSessions(this)
            val connected = SmartTubeBridge.isBridgeConnected()
            tvControlStatus.text = if (connected) {
                "Toàn quyền điều khiển SmartTube: Đã kết nối ✓ (tua, tạm dừng, đồng bộ giờ)"
            } else {
                "Toàn quyền điều khiển SmartTube: Đã cấp quyền ✓ (tự kết nối khi phát bài)"
            }
            tvControlStatus.setTextColor(Color.parseColor("#4ade80"))
        } else {
            tvControlStatus.text = "Quyền điều khiển sâu SmartTube: Chưa bật 'Truy cập thông báo'"
            tvControlStatus.setTextColor(Color.parseColor("#fbbf24"))
        }
    }

    private fun checkSmartTubeAutoAdvance() {
        if (!usingSmartTube) return
        val cur = state.current ?: return
        val snap = SmartTubeBridge.getPlaybackSnapshot(this) ?: return
        if (snap.isEnded && lastAutoAdvancedKey != cur.key) {
            lastAutoAdvancedKey = cur.key
            val next = state.nextSong()
            if (next != null) {
                onPlaySong(next)
            } else {
                state.paused = true
                onNext()
            }
            if (::lanServer.isInitialized) lanServer.broadcastState()
        }
    }

    private fun updateOverlayStatusUi() {
        if (canDrawQrOverlay()) {
            tvOverlayStatus.text = "Mã QR nổi trên SmartTube: Đã bật"
            tvOverlayStatus.setTextColor(Color.parseColor("#4ade80"))
        } else {
            tvOverlayStatus.text = "Mã QR nổi trên SmartTube: Chưa cấp quyền 'Hiển thị trên ứng dụng khác'"
            tvOverlayStatus.setTextColor(Color.parseColor("#fbbf24"))
        }
    }

    private fun requestOverlayPermissionOnce() {
        if (askedOverlayPermission || canDrawQrOverlay()) return
        askedOverlayPermission = true
        try {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (_: Exception) {
            showBanner("Hãy bật quyền 'Hiển thị trên ứng dụng khác' cho Karaoke KQC trong Cài đặt TV")
        }
    }

    private fun dpToPx(dp: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    private fun showFloatingQrOverlay() {
        if (!canDrawQrOverlay()) {
            requestOverlayPermissionOnce()
            return
        }
        val bitmap = qrBitmapCache ?: return
        if (floatingQrView != null) return

        try {
            val wm = applicationContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val card = LinearLayout(applicationContext).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setBackgroundColor(Color.parseColor("#E6FFFFFF"))
                val pad = dpToPx(6)
                setPadding(pad, pad, pad, pad)
            }

            val imgSize = dpToPx(86)
            val qrView = ImageView(applicationContext).apply {
                setImageBitmap(bitmap)
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = LinearLayout.LayoutParams(imgSize, imgSize)
            }
            val label = TextView(applicationContext).apply {
                text = "Quét chọn bài"
                setTextColor(Color.parseColor("#0e0e11"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                typeface = Typeface.DEFAULT_BOLD
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dpToPx(2) }
                layoutParams = lp
            }

            card.addView(qrView)
            card.addView(label)

            val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = dpToPx(16)
                y = dpToPx(16)
            }

            wm.addView(card, params)
            floatingQrView = card
        } catch (_: Exception) {
            floatingQrView = null
        }
    }

    private fun hideFloatingQrOverlay() {
        val view = floatingQrView ?: return
        try {
            val wm = applicationContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            wm.removeView(view)
        } catch (_: Exception) {
        }
        floatingQrView = null
    }

    private fun setupFallbackWebView() {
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
                if (!usingSmartTube && url != null && url.contains("youtube.com/watch")) {
                    injectCleanWatchFallbackJs()
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (!usingSmartTube && url != null && url.contains("youtube.com/watch")) {
                    injectCleanWatchFallbackJs()
                }
            }
        }
    }

    private fun findInstalledSmartTube(): String? {
        for (pkg in smartTubePackages) {
            try {
                if (packageManager.getLaunchIntentForPackage(pkg) != null) {
                    return pkg
                }
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun updateEngineStatusUi() {
        val pkg = findInstalledSmartTube()
        if (pkg != null) {
            tvPlayerEngine.text = "Trình phát TV: ExoPlayer tích hợp sẵn (All-In-One · không cần SmartTube)"
            tvPlayerEngine.setTextColor(Color.parseColor("#4ade80"))
        } else {
            tvPlayerEngine.text = "Trình phát TV: ExoPlayer tích hợp sẵn (All-In-One · không cần SmartTube)"
            tvPlayerEngine.setTextColor(Color.parseColor("#fbbf24"))
        }
    }

    private fun launchInSmartTube(pkg: String, song: SongItem): Boolean {
        val safeId = song.id.replace(Regex("[^a-zA-Z0-9_-]"), "")
        return try {
            // Do NOT use FLAG_ACTIVITY_SINGLE_TOP: SmartTube ignores new video URLs on some builds
            // Use applicationContext + NEW_TASK | CLEAR_TOP so SYSTEM_ALERT_WINDOW grants BAL exemption
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=$safeId")).apply {
                setPackage(pkg)
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                )
            }
            applicationContext.startActivity(intent)
            true
        } catch (_: Exception) {
            try {
                val fallback = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=$safeId")).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                applicationContext.startActivity(fallback)
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun dispatchMediaKey(keyCode: Int) {
        try {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        } catch (_: Exception) {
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

    private fun loadWatchFallback(song: SongItem) {
        val safeId = song.id.replace(Regex("[^a-zA-Z0-9_-]"), "")
        playerWebView.loadUrl("https://www.youtube.com/watch?v=$safeId&vq=hd720")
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

    private fun setupExoPlayer() {
        val player = ExoPlayer.Builder(this).build()
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (!usingExoPlayer) return
                if (playbackState == Player.STATE_ENDED) {
                    val next = state.nextSong()
                    if (next != null) {
                        onPlaySong(next)
                    } else {
                        state.paused = true
                        onNext()
                    }
                    if (::lanServer.isInitialized) lanServer.broadcastState()
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!usingExoPlayer) return
                state.paused = !isPlaying
                if (::lanServer.isInitialized) lanServer.broadcastState()
            }

            override fun onPlayerError(error: PlaybackException) {
                if (!usingExoPlayer) return
                val cur = currentSong ?: return
                usingExoPlayer = false
                exoPlayerView.visibility = View.GONE
                playerWebView.visibility = View.VISIBLE
                loadWatchFallback(cur)
                showBanner("Chuyển sang trình phát dự phòng: ${cur.title}")
            }
        })
        exoPlayer = player
        exoPlayerView.player = player
    }

    override fun onPlaySong(song: SongItem) {
        mainHandler.post {
            currentSong = song
            lastAutoAdvancedKey = ""
            usingSmartTube = false
            usingExoPlayer = true
            state.posSec = 0
            state.durSec = 0
            state.posMsOverride = 0L
            state.durMsOverride = 0L
            state.paused = false
            state.controlMode = "smarttube_full"
            hideFloatingQrOverlay()
            showBanner("Đang nạp: ${song.title}")
            updateQueueUi()

            extractExecutor.execute {
                val stream = YouTubeStreamExtractor.extractPlayableUrl(song.id)
                mainHandler.post {
                    if (currentSong?.key != song.key) return@post
                    val player = exoPlayer
                    if (stream != null && player != null) {
                        usingExoPlayer = true
                        playerWebView.loadUrl("about:blank")
                        playerWebView.visibility = View.GONE
                        idleOverlay.visibility = View.GONE
                        exoPlayerView.visibility = View.VISIBLE
                        miniQrCard.visibility = View.VISIBLE
                        miniQrCard.bringToFront()
                        player.setMediaItem(MediaItem.fromUri(stream.url))
                        player.prepare()
                        player.playWhenReady = true
                        showBanner("Đang phát: ${song.title}")
                    } else {
                        usingExoPlayer = false
                        exoPlayerView.visibility = View.GONE
                        idleOverlay.visibility = View.GONE
                        playerWebView.visibility = View.VISIBLE
                        miniQrCard.visibility = View.VISIBLE
                        miniQrCard.bringToFront()
                        loadWatchFallback(song)
                        showBanner("Phát dự phòng: ${song.title}")
                    }
                    if (::lanServer.isInitialized) lanServer.broadcastState()
                }
            }
        }
    }

        override fun onPauseToggle() {
        mainHandler.post {
            if (usingExoPlayer) {
                exoPlayer?.let { p -> if (state.paused) p.pause() else p.play() }
            } else if (usingSmartTube) {
                val ok = if (state.paused) SmartTubeBridge.pause() else SmartTubeBridge.play()
                if (!ok) dispatchMediaKey(if (state.paused) KeyEvent.KEYCODE_MEDIA_PAUSE else KeyEvent.KEYCODE_MEDIA_PLAY)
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
                state.paused = true
                state.posSec = 0
                state.durSec = 0
                state.posMsOverride = 0L
                state.durMsOverride = 0L
                hideFloatingQrOverlay()
                try { exoPlayer?.pause(); exoPlayer?.stop(); exoPlayer?.clearMediaItems() } catch (_: Exception) {}
                exoPlayerView.visibility = View.GONE
                playerWebView.loadUrl("about:blank")
                playerWebView.visibility = View.GONE
                miniQrCard.visibility = View.GONE
                idleOverlay.visibility = View.VISIBLE
                if (usingSmartTube) {
                    // Always stop/pause SmartTube immediately so TV never keeps singing an old song
                    if (!SmartTubeBridge.pause()) {
                        dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
                    }
                    try {
                        val backIntent = Intent(applicationContext, MainActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                        }
                        applicationContext.startActivity(backIntent)
                    } catch (_: Exception) {
                    }
                }
                showBanner("Đã hết bài trong hàng chờ")
            }
            updateQueueUi()
        }
    }

    override fun onPrev() {
        mainHandler.post {
            if (usingSmartTube) {
                val ok = SmartTubeBridge.seekTo(0L)
                if (!ok && !SmartTubeBridge.skipToPrevious()) {
                    dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                }
                state.posSec = 0
                state.posMsOverride = 0L
                showBanner("Hát lại từ đầu bài")
            } else {
                onSeek(0)
            }
        }
    }

    override fun onSeek(posSec: Int) {
        mainHandler.post {
            state.posSec = posSec
            state.posMsOverride = posSec * 1000L
            if (usingExoPlayer) {
                exoPlayer?.seekTo(posSec * 1000L)
            } else if (usingSmartTube) {
                val ok = SmartTubeBridge.seekTo(posSec * 1000L)
                if (!ok && posSec == 0) {
                    SmartTubeBridge.skipToPrevious()
                }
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
        val now = currentSong?.title
        tvQueueInfo.text = if (!now.isNullOrBlank()) {
            "Đang phát: $now · Hàng chờ: $count bài"
        } else {
            "Hàng chờ: $count bài · Sẵn sàng chọn bài từ điện thoại"
        }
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
