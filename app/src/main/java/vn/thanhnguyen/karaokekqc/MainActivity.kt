package vn.thanhnguyen.karaokekqc

import android.annotation.SuppressLint
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.net.Inet4Address
import java.net.NetworkInterface

class MainActivity : AppCompatActivity(), PlayerCommandListener {

    private lateinit var playerWebView: WebView
    private lateinit var idleOverlay: LinearLayout
    private lateinit var tvLanUrl: TextView
    private lateinit var tvQueueInfo: TextView
    private lateinit var tvToastOverlay: TextView

    private val state = KaraokeState()
    private lateinit var lanServer: LanHttpServer
    private val mainHandler = Handler(Looper.getMainLooper())
    private val hideToastRunnable = Runnable { tvToastOverlay.visibility = View.GONE }
    private val port = 8080

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        playerWebView = findViewById(R.id.playerWebView)
        idleOverlay = findViewById(R.id.idleOverlay)
        tvLanUrl = findViewById(R.id.tvLanUrl)
        tvQueueInfo = findViewById(R.id.tvQueueInfo)
        tvToastOverlay = findViewById(R.id.tvToastOverlay)

        playerWebView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            userAgentString = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/124.0 Safari/537.36"
        }
        playerWebView.webChromeClient = WebChromeClient()
        playerWebView.webViewClient = WebViewClient()

        val ip = getLocalIpAddress()
        tvLanUrl.text = "http://$ip:$port"

        lanServer = LanHttpServer(this, port, state, this)
        lanServer.start()
        updateQueueUi()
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
            val embedHtml = """
                <!DOCTYPE html>
                <html><head><meta name="viewport" content="width=device-width,initial-scale=1">
                <style>html,body,iframe{margin:0;padding:0;width:100%;height:100%;background:#000;border:0;overflow:hidden}</style>
                </head><body>
                <iframe id="yt" src="https://www.youtube.com/embed/${song.id}?autoplay=1&rel=0&modestbranding=1&enablejsapi=1"
                    allow="autoplay; encrypted-media; fullscreen" allowfullscreen></iframe>
                </body></html>
            """.trimIndent()
            playerWebView.loadDataWithBaseURL("https://www.youtube.com", embedHtml, "text/html", "utf-8", null)
            showBanner("Đang phát: ${song.title}")
            updateQueueUi()
        }
    }

    override fun onPauseToggle() {
        mainHandler.post {
            val cmd = if (state.paused) "pauseVideo" else "playVideo"
            playerWebView.evaluateJavascript(
                "var f=document.getElementById('yt');if(f)f.contentWindow.postMessage('{\"event\":\"command\",\"func\":\"$cmd\",\"args\":\"\"}','*');",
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
                idleOverlay.visibility = View.VISIBLE
                showBanner("Đã hết bài trong hàng chờ")
            }
            updateQueueUi()
        }
    }

    override fun onSeek(posSec: Int) {
        mainHandler.post {
            playerWebView.evaluateJavascript(
                "var f=document.getElementById('yt');if(f)f.contentWindow.postMessage('{\"event\":\"command\",\"func\":\"seekTo\",\"args\":[$posSec,true]}','*');",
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
        mainHandler.removeCallbacks(hideToastRunnable)
        mainHandler.postDelayed(hideToastRunnable, 3000)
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
