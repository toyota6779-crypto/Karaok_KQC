package vn.thanhnguyen.karaokekqc

import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.Base64
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLServerSocket

interface PlayerCommandListener {
    fun onPlaySong(song: SongItem)
    fun onPauseToggle()
    fun onNext()
    fun onPrev()
    fun onSeek(posSec: Int)
    fun onToneChanged(tone: Int)
    fun onQueueUpdated()
    fun onCheer(message: String)
    fun onScoringToggle(enabled: Boolean)
}

class LanHttpServer(
    private val context: Context,
    private val port: Int,
    private val state: KaraokeState,
    private val listener: PlayerCommandListener,
    @Volatile var lanIp: String = "0.0.0.0",
    private val httpsPort: Int = 8443,
    private val onStatusChanged: (() -> Unit)? = null
) {
    private var serverSocket: ServerSocket? = null
    private var sslServerSocket: SSLServerSocket? = null
    private val pool = Executors.newFixedThreadPool(24)
    private val wsExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "KQC-WS").apply { isDaemon = true }
    }
    private var broadcaster: ScheduledExecutorService? = null
    private val wsClients = CopyOnWriteArrayList<WsClient>()

    @Volatile private var running = false
    @Volatile var httpReady: Boolean = false
        private set
    @Volatile var httpsReady: Boolean = false
        private set
    @Volatile var httpsError: String = ""
        private set

    private val remoteHtmlBytes: ByteArray by lazy {
        context.assets.open("remote.html").use { it.readBytes() }
    }

    private class WsClient(val socket: Socket, val out: OutputStream) {
        private val writeLock = Any()
        fun sendText(text: String): Boolean = sendFrame(0x81, text.toByteArray(Charsets.UTF_8))
        fun sendPong(payload: ByteArray): Boolean = sendFrame(0x8A, payload)
        fun sendPing(): Boolean = sendFrame(0x89, ByteArray(0))

        private fun sendFrame(firstByte: Int, payload: ByteArray): Boolean {
            return synchronized(writeLock) {
                try {
                    out.write(firstByte)
                    val len = payload.size
                    when {
                        len <= 125 -> out.write(len)
                        len <= 65535 -> {
                            out.write(126)
                            out.write((len shr 8) and 0xFF)
                            out.write(len and 0xFF)
                        }
                        else -> {
                            out.write(127)
                            for (shift in 56 downTo 0 step 8) {
                                out.write(((len.toLong() shr shift) and 0xFFL).toInt())
                            }
                        }
                    }
                    if (payload.isNotEmpty()) out.write(payload)
                    out.flush()
                    true
                } catch (_: Exception) {
                    false
                }
            }
        }

        fun close() {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    fun start() {
        if (running) return
        running = true
        SmartTubeBridge.onStateChanged = {
            if (running && wsClients.isNotEmpty()) {
                wsExecutor.execute { broadcastState() }
            }
        }

        // 1. HTTP + WS server on port 8080
        pool.execute {
            var retries = 0
            while (running && serverSocket == null && retries < 20) {
                try {
                    val ss = ServerSocket()
                    ss.reuseAddress = true
                    ss.bind(InetSocketAddress("0.0.0.0", port), 128)
                    serverSocket = ss
                    httpReady = true
                    onStatusChanged?.invoke()
                } catch (_: Exception) {
                    retries++
                    try { Thread.sleep(500L) } catch (_: InterruptedException) { break }
                }
            }
            while (running) {
                try {
                    val client = serverSocket?.accept() ?: break
                    pool.execute { handleClient(client) }
                } catch (_: Exception) {
                    if (!running) break
                    try { Thread.sleep(150L) } catch (_: InterruptedException) { break }
                }
            }
        }

        // 2. HTTPS + WSS server on port 8443
        pool.execute {
            var retries = 0
            while (running && sslServerSocket == null && retries < 10) {
                try {
                    val bundle = LocalCertManager.loadOrCreate(context, lanIp)
                    if (bundle == null) {
                        httpsError = LocalCertManager.lastError.ifEmpty { "Cert err" }
                        onStatusChanged?.invoke()
                        break
                    }
                    val sslFactory = bundle.sslContext.serverSocketFactory
                    val sslSocket = sslFactory.createServerSocket() as SSLServerSocket
                    sslSocket.reuseAddress = true
                    sslSocket.bind(InetSocketAddress("0.0.0.0", httpsPort), 128)
                    sslSocket.enabledProtocols = sslSocket.supportedProtocols.filter {
                        it == "TLSv1.2" || it == "TLSv1.3"
                    }.toTypedArray().ifEmpty { sslSocket.supportedProtocols }
                    sslServerSocket = sslSocket
                    httpsReady = true
                    httpsError = ""
                    onStatusChanged?.invoke()
                } catch (e: Exception) {
                    httpsError = e.javaClass.simpleName + ": " + (e.message ?: "bind err")
                    onStatusChanged?.invoke()
                    retries++
                    try { Thread.sleep(800L) } catch (_: InterruptedException) { break }
                }
            }
            while (running && sslServerSocket != null) {
                try {
                    val client = sslServerSocket?.accept() ?: break
                    pool.execute { handleClient(client) }
                } catch (_: Exception) {
                    if (!running) break
                    try { Thread.sleep(150L) } catch (_: InterruptedException) { break }
                }
            }
        }

        // 3. Push live SmartTube state to all WebSocket clients every 1s + heartbeat ping every 15s
        var tick = 0
        broadcaster = Executors.newSingleThreadScheduledExecutor().also { sched ->
            sched.scheduleAtFixedRate({
                if (!running || wsClients.isEmpty()) return@scheduleAtFixedRate
                try {
                    broadcastState()
                    tick++
                    if (tick % 10 == 0) {
                        for (c in wsClients) {
                            if (!c.sendPing()) {
                                wsClients.remove(c)
                                c.close()
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }, 1L, 1L, TimeUnit.SECONDS)
        }
    }

    fun stop() {
        running = false
        SmartTubeBridge.onStateChanged = null
        httpReady = false
        httpsReady = false
        try { broadcaster?.shutdownNow() } catch (_: Exception) {}
        broadcaster = null
        for (c in wsClients) c.close()
        wsClients.clear()
        try { serverSocket?.close() } catch (_: Exception) {}
        try { sslServerSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        sslServerSocket = null
        wsExecutor.shutdownNow()
        pool.shutdownNow()
    }

    private fun refreshLiveStateJson(): JSONObject {
        val access = SmartTubeBridge.isNotificationAccessEnabled(context)
        state.controlAccess = access
        state.overlayGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)
        val snap = if (access) SmartTubeBridge.getPlaybackSnapshot(context) else null
        if (snap != null) {
            state.controlMode = "smarttube_full"
            state.posMsOverride = snap.posMs
            state.durMsOverride = snap.durMs
            state.posSec = (snap.posMs / 1000L).toInt()
            state.durSec = (snap.durMs / 1000L).toInt()
            if (state.current != null) {
                state.paused = snap.isPaused
            }
        } else if (state.controlMode != "smarttube_full") {
            state.controlMode = if (access) "smarttube_wait" else "basic"
            state.posMsOverride = -1L
            state.durMsOverride = -1L
        }
        return state.toStateJson()
            .put("serverTimeMs", System.currentTimeMillis())
            .put("isBuffering", snap?.isBuffering ?: false)
            .put("speed", snap?.speed?.toDouble() ?: 1.0)
            .put("wsCount", wsClients.size)
    }

    fun broadcastState() {
        if (wsClients.isEmpty()) return
        val payload = refreshLiveStateJson().put("type", "state").toString()
        for (c in wsClients) {
            if (!c.sendText(payload)) {
                wsClients.remove(c)
                c.close()
            }
        }
    }

    private fun executeCommand(path: String, j: JSONObject): JSONObject {
        return when (path) {
            "/add" -> {
                val rawId = j.optString("id", j.optString("url", ""))
                val vid = YouTubeSearcher.extractVideoId(rawId)
                if (vid.isEmpty()) {
                    JSONObject().put("ok", false).put("error", "Link hoặc mã bài hát không hợp lệ")
                } else {
                    val wasEmpty = (state.current == null)
                    val song = state.addSong(
                        vid,
                        j.optString("title", "Bài hát $vid"),
                        j.optString("channel", ""),
                        j.optString("len", "")
                    )
                    if (wasEmpty) listener.onPlaySong(song) else listener.onQueueUpdated()
                    broadcastState()
                    JSONObject().put("ok", true).put("song", song.toJson())
                }
            }
            "/play" -> {
                val song = state.playByKey(j.optString("key"))
                if (song != null) listener.onPlaySong(song)
                broadcastState()
                JSONObject().put("ok", true)
            }
            "/priority" -> {
                state.prioritize(j.optString("key"))
                listener.onQueueUpdated()
                broadcastState()
                JSONObject().put("ok", true)
            }
            "/remove" -> {
                state.removeByKey(j.optString("key"))
                listener.onQueueUpdated()
                broadcastState()
                JSONObject().put("ok", true)
            }
            "/pause" -> {
                state.paused = !state.paused
                listener.onPauseToggle()
                broadcastState()
                JSONObject().put("ok", true).put("paused", state.paused)
            }
            "/next" -> {
                val next = state.nextSong()
                if (next != null) {
                    listener.onPlaySong(next)
                } else {
                    state.paused = true
                    listener.onNext()
                }
                broadcastState()
                JSONObject().put("ok", true).put("paused", state.paused)
            }
            "/prev" -> {
                val prev = state.prevSong()
                if (prev != null) listener.onPlaySong(prev) else listener.onPrev()
                broadcastState()
                JSONObject().put("ok", true).put("hasPrev", state.hasPrev())
            }
            "/restart" -> {
                state.posSec = 0
                state.posMsOverride = 0L
                listener.onSeek(0)
                broadcastState()
                JSONObject().put("ok", true)
            }
            "/seek" -> {
                val pos = if (j.has("ms")) {
                    (j.optLong("ms", 0L) / 1000L).toInt().coerceAtLeast(0)
                } else {
                    j.optInt("pos", 0).coerceAtLeast(0)
                }
                state.posSec = pos
                state.posMsOverride = pos * 1000L
                listener.onSeek(pos)
                broadcastState()
                JSONObject().put("ok", true)
            }
            "/tone" -> {
                val delta = j.optInt("delta", 0)
                val absTone = if (j.has("tone")) j.optInt("tone", state.tone) else state.tone + delta
                state.tone = absTone.coerceIn(-6, 6)
                listener.onToneChanged(state.tone)
                broadcastState()
                JSONObject().put("ok", true).put("tone", state.tone)
            }
            "/scoring" -> {
                state.scoring = if (j.has("on")) j.optBoolean("on") else !state.scoring
                listener.onScoringToggle(state.scoring)
                broadcastState()
                JSONObject().put("ok", true).put("scoring", state.scoring)
            }
            "/cheer" -> {
                listener.onCheer("Hoan hô! Hát hay quá!")
                JSONObject().put("ok", true)
            }
            "/disconnect" -> JSONObject().put("ok", true)
            else -> JSONObject().put("ok", false).put("error", "Not found")
        }
    }

    private fun handleWebSocket(socket: Socket, input: BufferedInputStream, out: OutputStream, wsKey: String) {
        val acceptRaw = MessageDigest.getInstance("SHA-1")
            .digest((wsKey.trim() + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.UTF_8))
        val acceptKey = Base64.encodeToString(acceptRaw, Base64.NO_WRAP)

        val handshake = buildString {
            append("HTTP/1.1 101 Switching Protocols\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Accept: $acceptKey\r\n\r\n")
        }.toByteArray(Charsets.UTF_8)
        out.write(handshake)
        out.flush()

        socket.keepAlive = true
        socket.tcpNoDelay = true
        socket.soTimeout = 45000 // Reap half-open dead sockets automatically after 45s
        val wsClient = WsClient(socket, out)
        wsClients.add(wsClient)
        wsClient.sendText(refreshLiveStateJson().put("type", "state").toString())

        val dis = DataInputStream(input)
        try {
            while (running && !socket.isClosed) {
                val b0 = dis.read()
                if (b0 == -1) break
                val b1 = dis.read()
                if (b1 == -1) break
                val opcode = b0 and 0x0F
                val masked = (b1 and 0x80) != 0
                var len = (b1 and 0x7F).toLong()
                if (len == 126L) {
                    len = dis.readUnsignedShort().toLong()
                } else if (len == 127L) {
                    len = dis.readLong()
                }
                if (len < 0L || len > 1024L * 1024L) break
                val mask = if (masked) ByteArray(4).also { dis.readFully(it) } else null
                val data = ByteArray(len.toInt())
                if (data.isNotEmpty()) dis.readFully(data)
                if (mask != null) {
                    for (i in data.indices) {
                        data[i] = (data[i].toInt() xor mask[i and 3].toInt()).toByte()
                    }
                }
                when (opcode) {
                    0x8 -> break // Close frame
                    0x9 -> wsClient.sendPong(data) // Ping -> Pong
                    0xA -> {} // Pong received
                    0x1 -> {
                        val text = String(data, Charsets.UTF_8)
                        val msg = parseJson(text)
                        val reqId = msg.optString("reqId", "")
                        val cmd = msg.optString("cmd", "")
                        when (cmd) {
                            "ping" -> wsClient.sendText(JSONObject().put("type", "pong").put("reqId", reqId).toString())
                            "state" -> wsClient.sendText(refreshLiveStateJson().put("type", "state").put("reqId", reqId).toString())
                            else -> {
                                val res = executeCommand(cmd, msg.optJSONObject("data") ?: msg)
                                res.put("type", "ack").put("reqId", reqId)
                                wsClient.sendText(res.toString())
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            wsClients.remove(wsClient)
            wsClient.close()
        }
    }

    private fun handleClient(socket: Socket) {
        var handedOffToWs = false
        try {
            val s = socket
            run {
                s.soTimeout = 15000
                s.tcpNoDelay = true
                val input = BufferedInputStream(s.getInputStream())
                val out = s.getOutputStream()

                val headerBytes = readHeaders(input) ?: return@run
                val headerText = String(headerBytes, Charsets.UTF_8)
                val lines = headerText.split("\r\n")
                if (lines.isEmpty()) return@run
                val firstLine = lines[0].split(" ")
                if (firstLine.size < 2) return@run
                val method = firstLine[0].uppercase()
                val fullPath = firstLine[1]

                val headers = mutableMapOf<String, String>()
                for (h in lines.drop(1)) {
                    val idx = h.indexOf(":")
                    if (idx > 0) {
                        headers[h.substring(0, idx).trim().lowercase()] = h.substring(idx + 1).trim()
                    }
                }

                val path = fullPath.substringBefore("?")
                val queryMap = parseQuery(fullPath.substringAfter("?", ""))

                // Upgrade to 2-way WebSocket on /ws
                val wsKey = headers["sec-websocket-key"]
                if (path == "/ws" && !wsKey.isNullOrEmpty() &&
                    (headers["upgrade"] ?: "").equals("websocket", ignoreCase = true)
                ) {
                    handedOffToWs = true
                    wsExecutor.execute {
                        try {
                            handleWebSocket(s, input, out, wsKey)
                        } finally {
                            try { s.close() } catch (_: Exception) {}
                        }
                    }
                    return@run
                }

                val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
                val bodyStr = if (contentLength > 0) {
                    val buf = ByteArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val n = input.read(buf, read, contentLength - read)
                        if (n <= 0) break
                        read += n
                    }
                    String(buf, 0, read, Charsets.UTF_8)
                } else ""

                if (method == "OPTIONS") {
                    sendResponse(out, "204 No Content", "text/plain", ByteArray(0))
                    return@run
                }

                try {
                    when (path) {
                        "/", "/remote.html", "/index.html" -> {
                            sendResponse(out, "200 OK", "text/html; charset=utf-8", remoteHtmlBytes)
                        }
                        "/ping" -> {
                            sendJson(out, JSONObject().put("ok", true).put("ip", lanIp).put("ws", wsClients.size))
                        }
                        "/kqc-ca.cer" -> {
                            val caBytes = LocalCertManager.readCaBytes(context)
                            if (caBytes != null && caBytes.isNotEmpty()) {
                                sendResponse(
                                    out,
                                    "200 OK",
                                    "application/x-x509-ca-cert",
                                    caBytes,
                                    mapOf("Content-Disposition" to "attachment; filename=\"KaraokeKQC-CA.cer\"")
                                )
                            } else {
                                sendJson(out, JSONObject().put("error", "Chưa tạo được chứng chỉ HTTPS"), "503 Service Unavailable")
                            }
                        }
                        "/https-info" -> {
                            sendJson(
                                out,
                                JSONObject()
                                    .put("ok", true)
                                    .put("enabled", httpsReady)
                                    .put("httpsPort", httpsPort)
                                    .put("httpsUrl", "https://$lanIp:$httpsPort")
                                    .put("certUrl", "http://$lanIp:$port/kqc-ca.cer")
                            )
                        }
                        "/state" -> {
                            sendJson(out, refreshLiveStateJson())
                        }
                        "/search" -> {
                            val q = queryMap["q"] ?: ""
                            val mode = queryMap["mode"] ?: "karaoke"
                            val results = YouTubeSearcher.search(q, mode = mode)
                            sendJson(out, JSONObject().put("results", results))
                        }
                        "/add", "/play", "/priority", "/remove", "/pause", "/next", "/prev", "/restart", "/seek", "/tone", "/scoring", "/cheer", "/disconnect" -> {
                            val res = executeCommand(path, parseJson(bodyStr))
                            val status = if (res.optBoolean("ok", true)) "200 OK" else "400 Bad Request"
                            sendJson(out, res, status)
                        }
                        else -> {
                            sendJson(out, JSONObject().put("error", "Not found"), "404 Not Found")
                        }
                    }
                } catch (e: Exception) {
                    sendJson(out, JSONObject().put("error", e.message ?: "Server error"), "500 Internal Server Error")
                }
            }
        } catch (_: Exception) {
        } finally {
            if (!handedOffToWs) {
                try { socket.close() } catch (_: Exception) {}
            }
        }
    }

    private fun readHeaders(input: BufferedInputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        var matched = 0
        val target = byteArrayOf(13, 10, 13, 10)
        while (out.size() < 16384) {
            val b = input.read()
            if (b == -1) return null
            out.write(b)
            if (b.toByte() == target[matched]) {
                matched++
                if (matched == 4) return out.toByteArray()
            } else {
                matched = if (b.toByte() == 13.toByte()) 1 else 0
            }
        }
        return out.toByteArray()
    }

    private fun parseQuery(q: String): Map<String, String> {
        val map = mutableMapOf<String, String>()
        if (q.isEmpty()) return map
        q.split("&").forEach { pair ->
            val idx = pair.indexOf("=")
            if (idx > 0) {
                val k = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                val v = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                map[k] = v
            }
        }
        return map
    }

    private fun parseJson(s: String): JSONObject =
        try { if (s.isBlank()) JSONObject() else JSONObject(s) } catch (_: Exception) { JSONObject() }

    private fun sendJson(out: OutputStream, json: JSONObject, status: String = "200 OK") {
        sendResponse(out, status, "application/json; charset=utf-8", json.toString().toByteArray(Charsets.UTF_8))
    }

    private fun sendResponse(
        out: OutputStream,
        status: String,
        contentType: String,
        body: ByteArray,
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        val header = buildString {
            append("HTTP/1.1 $status\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Cache-Control: no-store, no-cache, must-revalidate\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Headers: Content-Type\r\n")
            append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
            for ((k, v) in extraHeaders) {
                append("$k: $v\r\n")
            }
            append("Connection: close\r\n\r\n")
        }.toByteArray(Charsets.UTF_8)
        out.write(header)
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }
}
