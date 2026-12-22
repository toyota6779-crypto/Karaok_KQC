package vn.thanhnguyen.karaokekqc

import android.content.Context
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors

interface PlayerCommandListener {
    fun onPlaySong(song: SongItem)
    fun onPauseToggle()
    fun onNext()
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
    private val listener: PlayerCommandListener
) {
    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()
    @Volatile private var running = false
    private val remoteHtmlBytes: ByteArray by lazy {
        context.assets.open("remote.html").use { it.readBytes() }
    }

    fun start() {
        if (running) return
        running = true
        pool.execute {
            try {
                serverSocket = ServerSocket(port)
                while (running) {
                    val client = serverSocket?.accept() ?: break
                    pool.execute { handleClient(client) }
                }
            } catch (_: Exception) {
            }
        }
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: Exception) {}
        pool.shutdownNow()
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 10000
            val input = BufferedInputStream(s.getInputStream())
            val out = s.getOutputStream()

            val headerBytes = readHeaders(input) ?: return
            val headerText = String(headerBytes, Charsets.UTF_8)
            val lines = headerText.split("\r\n")
            if (lines.isEmpty()) return
            val firstLine = lines[0].split(" ")
            if (firstLine.size < 2) return
            val method = firstLine[0].uppercase()
            val fullPath = firstLine[1]

            var contentLength = 0
            for (h in lines.drop(1)) {
                if (h.lowercase().startsWith("content-length:")) {
                    contentLength = h.substringAfter(":").trim().toIntOrNull() ?: 0
                }
            }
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

            val path = fullPath.substringBefore("?")
            val queryMap = parseQuery(fullPath.substringAfter("?", ""))

            if (method == "OPTIONS") {
                sendResponse(out, "204 No Content", "text/plain", ByteArray(0))
                return
            }

            try {
                when (path) {
                    "/", "/remote.html", "/index.html" -> {
                        sendResponse(out, "200 OK", "text/html; charset=utf-8", remoteHtmlBytes)
                    }
                    "/state" -> {
                        sendJson(out, state.toStateJson())
                    }
                    "/search" -> {
                        val q = queryMap["q"] ?: ""
                        val mode = queryMap["mode"] ?: "karaoke"
                        val results = YouTubeSearcher.search(q, mode = mode)
                        sendJson(out, JSONObject().put("results", results))
                    }
                    "/add" -> {
                        val j = parseJson(bodyStr)
                        val rawId = j.optString("id", j.optString("url", ""))
                        val vid = YouTubeSearcher.extractVideoId(rawId)
                        if (vid.isEmpty()) {
                            sendJson(out, JSONObject().put("error", "Link hoặc mã bài hát không hợp lệ"), "400 Bad Request")
                            return
                        }
                        val wasEmpty = (state.current == null)
                        val song = state.addSong(
                            vid,
                            j.optString("title", "Bài hát $vid"),
                            j.optString("channel", ""),
                            j.optString("len", "")
                        )
                        if (wasEmpty) listener.onPlaySong(song) else listener.onQueueUpdated()
                        sendJson(out, JSONObject().put("ok", true).put("song", song.toJson()))
                    }
                    "/play" -> {
                        val key = parseJson(bodyStr).optString("key")
                        val song = state.playByKey(key)
                        if (song != null) listener.onPlaySong(song)
                        sendJson(out, JSONObject().put("ok", true))
                    }
                    "/priority" -> {
                        state.prioritize(parseJson(bodyStr).optString("key"))
                        listener.onQueueUpdated()
                        sendJson(out, JSONObject().put("ok", true))
                    }
                    "/remove" -> {
                        state.removeByKey(parseJson(bodyStr).optString("key"))
                        listener.onQueueUpdated()
                        sendJson(out, JSONObject().put("ok", true))
                    }
                    "/pause" -> {
                        state.paused = !state.paused
                        listener.onPauseToggle()
                        sendJson(out, JSONObject().put("ok", true).put("paused", state.paused))
                    }
                    "/next" -> {
                        val next = state.nextSong()
                        if (next != null) listener.onPlaySong(next) else listener.onNext()
                        sendJson(out, JSONObject().put("ok", true))
                    }
                    "/seek" -> {
                        val json = parseJson(bodyStr)
                        val pos = if (json.has("ms")) {
                            (json.optLong("ms", 0L) / 1000L).toInt().coerceAtLeast(0)
                        } else {
                            json.optInt("pos", 0).coerceAtLeast(0)
                        }
                        state.posSec = pos
                        listener.onSeek(pos)
                        sendJson(out, JSONObject().put("ok", true))
                    }
                    "/tone" -> {
                        val j = parseJson(bodyStr)
                        val delta = j.optInt("delta", 0)
                        val absTone = if (j.has("tone")) j.optInt("tone", state.tone) else state.tone + delta
                        state.tone = absTone.coerceIn(-6, 6)
                        listener.onToneChanged(state.tone)
                        sendJson(out, JSONObject().put("ok", true).put("tone", state.tone))
                    }
                    "/scoring" -> {
                        val j = parseJson(bodyStr)
                        state.scoring = if (j.has("on")) j.optBoolean("on") else !state.scoring
                        listener.onScoringToggle(state.scoring)
                        sendJson(out, JSONObject().put("ok", true).put("scoring", state.scoring))
                    }
                    "/cheer" -> {
                        listener.onCheer("Hoan hô! Hát hay quá!")
                        sendJson(out, JSONObject().put("ok", true))
                    }
                    "/disconnect" -> {
                        sendJson(out, JSONObject().put("ok", true))
                    }
                    else -> {
                        sendJson(out, JSONObject().put("error", "Not found"), "404 Not Found")
                    }
                }
            } catch (e: Exception) {
                sendJson(out, JSONObject().put("error", e.message ?: "Server error"), "500 Internal Server Error")
            }
        }
    }

    private fun readHeaders(input: BufferedInputStream): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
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

    private fun sendResponse(out: OutputStream, status: String, contentType: String, body: ByteArray) {
        val header = buildString {
            append("HTTP/1.1 $status\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Headers: Content-Type\r\n")
            append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
            append("Connection: close\r\n\r\n")
        }.toByteArray(Charsets.UTF_8)
        out.write(header)
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }
}
