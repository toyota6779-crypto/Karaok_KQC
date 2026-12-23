package vn.thanhnguyen.karaokekqc

import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.stream.StreamExtractor
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Extracts direct, ad-free YouTube video/HLS stream URLs natively inside Karaoke KQC
 * so ExoPlayer plays in the foreground with zero SmartTube dependency (VXM-style single app).
 */
object YouTubeStreamExtractor {

    @Volatile private var initialized = false

    private val simpleDownloader = object : Downloader() {
        override fun execute(request: Request): Response {
            val conn = (URL(request.url()).openConnection() as HttpURLConnection).apply {
                requestMethod = request.httpMethod()
                connectTimeout = 10000
                readTimeout = 12000
                useCaches = false
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/130.0.0.0 Safari/537.36")
                setRequestProperty("Accept-Language", "vi-VN,vi;q=0.9,en-US;q=0.7")
                request.headers().forEach { (k, vals) ->
                    if (vals.isNotEmpty()) setRequestProperty(k, vals.joinToString(", "))
                }
            }
            val body = request.dataToSend()
            if (body != null && body.isNotEmpty()) {
                conn.doOutput = true
                conn.outputStream.use { it.write(body) }
            }
            val code = conn.responseCode
            val stream = if (code >= 400) conn.errorStream else conn.inputStream
            val text = if (stream != null) {
                stream.use { ins ->
                    val buf = ByteArrayOutputStream()
                    val tmp = ByteArray(8192)
                    var n: Int
                    while (ins.read(tmp).also { n = it } != -1) buf.write(tmp, 0, n)
                    buf.toString("UTF-8")
                }
            } else ""
            val headers = mutableMapOf<String, List<String>>()
            conn.headerFields.forEach { (k, v) -> if (k != null) headers[k] = v }
            val latestUrl = conn.url?.toString() ?: request.url()
            conn.disconnect()
            return Response(code, conn.responseMessage ?: "", headers, text, latestUrl)
        }
    }

    @Synchronized
    private fun ensureInit() {
        if (!initialized) {
            NewPipe.init(simpleDownloader, Localization("vi", "VN"))
            initialized = true
        }
    }

    data class StreamResult(val url: String, val isHls: Boolean)

    fun extractPlayableUrl(videoId: String): StreamResult? {
        return try {
            ensureInit()
            val watchUrl = "https://www.youtube.com/watch?v=$videoId"
            val ext: StreamExtractor = ServiceList.YouTube.getStreamExtractor(watchUrl)
            ext.fetchPage()

            // 1. Prefer best muxed MP4 stream (720p/1080p audio+video together)
            val muxed = ext.videoStreams
                .filter { !it.isVideoOnly && !it.content.isNullOrBlank() }
                .sortedByDescending {
                    it.resolution?.filter { c -> c.isDigit() }?.toIntOrNull() ?: 0
                }
            val bestMp4 = muxed.firstOrNull { (it.resolution?.filter { c -> c.isDigit() }?.toIntOrNull() ?: 0) <= 1080 }
                ?: muxed.firstOrNull()
            if (bestMp4 != null && !bestMp4.content.isNullOrBlank()) {
                return StreamResult(bestMp4.content, isHls = false)
            }

            // 2. Fallback to HLS manifest if available
            val hls = ext.hlsUrl
            if (!hls.isNullOrBlank()) {
                return StreamResult(hls, isHls = true)
            }
            null
        } catch (_: Exception) {
            null
        }
    }
}
