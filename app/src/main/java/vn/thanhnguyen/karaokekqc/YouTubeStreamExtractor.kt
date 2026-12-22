package vn.thanhnguyen.karaokekqc

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

data class ResolvedStream(
    val videoUrl: String,
    val audioUrl: String? = null,
    val isHls: Boolean = false,
    val userAgent: String,
    val qualityLabel: String = "HD",
    val durationSec: Int = 0
)

/**
 * Extracts direct, ad-free YouTube video/audio streams via InnerTube API
 * (similar architecture to SmartTube / NewPipe) without loading the web page.
 */
object YouTubeStreamExtractor {

    private const val PLAYER_ENDPOINT = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false"

    private data class ClientProfile(
        val name: String,
        val clientName: String,
        val clientVersion: String,
        val userAgent: String,
        val buildContext: () -> JSONObject
    )

    private val clients = listOf(
        ClientProfile(
            name = "ANDROID_VR",
            clientName = "ANDROID_VR",
            clientVersion = "1.60.19",
            userAgent = "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
            buildContext = {
                JSONObject().apply {
                    put("clientName", "ANDROID_VR")
                    put("clientVersion", "1.60.19")
                    put("deviceMake", "Oculus")
                    put("deviceModel", "Quest 3")
                    put("osName", "Android")
                    put("osVersion", "12L")
                    put("androidSdkVersion", 32)
                    put("hl", "vi")
                    put("gl", "VN")
                }
            }
        ),
        ClientProfile(
            name = "IOS",
            clientName = "IOS",
            clientVersion = "19.29.1",
            userAgent = "com.google.ios.youtube/19.29.1 (iPhone16,2; U; CPU iOS 17_5_1 like Mac OS X;)",
            buildContext = {
                JSONObject().apply {
                    put("clientName", "IOS")
                    put("clientVersion", "19.29.1")
                    put("deviceMake", "Apple")
                    put("deviceModel", "iPhone16,2")
                    put("osName", "iPhone")
                    put("osVersion", "17.5.1.21F90")
                    put("hl", "vi")
                    put("gl", "VN")
                }
            }
        ),
        ClientProfile(
            name = "ANDROID",
            clientName = "ANDROID",
            clientVersion = "19.09.37",
            userAgent = "com.google.android.youtube/19.09.37 (Linux; U; Android 11) gzip",
            buildContext = {
                JSONObject().apply {
                    put("clientName", "ANDROID")
                    put("clientVersion", "19.09.37")
                    put("androidSdkVersion", 30)
                    put("hl", "vi")
                    put("gl", "VN")
                }
            }
        )
    )

    fun extract(videoId: String): ResolvedStream? {
        for (profile in clients) {
            val result = tryExtractWithClient(videoId, profile)
            if (result != null) return result
        }
        return null
    }

    private fun tryExtractWithClient(videoId: String, profile: ClientProfile): ResolvedStream? {
        var conn: HttpURLConnection? = null
        return try {
            val payload = JSONObject().apply {
                put("videoId", videoId)
                put("contentCheckOk", true)
                put("racyCheckOk", true)
                put("context", JSONObject().apply {
                    put("client", profile.buildContext())
                })
            }

            conn = (URL(PLAYER_ENDPOINT).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8000
                readTimeout = 8000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("User-Agent", profile.userAgent)
                setRequestProperty("X-YouTube-Client-Version", profile.clientVersion)
            }

            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(payload.toString())
                writer.flush()
            }

            val code = conn.responseCode
            if (code !in 200..299) return null

            val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use {
                it.readText()
            }
            val root = JSONObject(body)

            val playability = root.optJSONObject("playabilityStatus")
            val status = playability?.optString("status") ?: ""
            if (status.isNotEmpty() && status != "OK") return null

            val durationSec = root.optJSONObject("videoDetails")
                ?.optString("lengthSeconds")
                ?.toIntOrNull() ?: 0

            val streamingData = root.optJSONObject("streamingData") ?: return null

            // 1. Prefer adaptive HD video (mp4/avc1 up to 1080p) + best audio (m4a/aac)
            val adaptiveFormats = streamingData.optJSONArray("adaptiveFormats")
            val bestAdaptive = pickBestAdaptivePair(adaptiveFormats, profile.userAgent, durationSec)
            if (bestAdaptive != null) return bestAdaptive

            // 2. Fallback to muxed progressive MP4 (itag 22 = 720p HD, itag 18 = 360p)
            val muxedFormats = streamingData.optJSONArray("formats")
            val bestMuxed = pickBestMuxed(muxedFormats, profile.userAgent, durationSec)
            if (bestMuxed != null) return bestMuxed

            // 3. Fallback to HLS manifest (common on iOS client)
            val hlsUrl = streamingData.optString("hlsManifestUrl", "")
            if (hlsUrl.startsWith("http")) {
                return ResolvedStream(
                    videoUrl = hlsUrl,
                    audioUrl = null,
                    isHls = true,
                    userAgent = profile.userAgent,
                    qualityLabel = "HLS HD",
                    durationSec = durationSec
                )
            }

            null
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun pickBestAdaptivePair(
        formats: JSONArray?,
        userAgent: String,
        durationSec: Int
    ): ResolvedStream? {
        if (formats == null) return null

        var bestVideoUrl: String? = null
        var bestVideoScore = -1
        var bestVideoLabel = "HD"

        var bestAudioUrl: String? = null
        var bestAudioBitrate = -1

        for (i in 0 until formats.length()) {
            val f = formats.optJSONObject(i) ?: continue
            val url = f.optString("url", "")
            if (!url.startsWith("http")) continue
            val mime = f.optString("mimeType", "").lowercase()

            if (mime.startsWith("video/")) {
                val height = f.optInt("height", 0)
                if (height !in 360..1080) continue
                val isMp4Avc = mime.contains("video/mp4") && mime.contains("avc1")
                val isMp4 = mime.contains("video/mp4")
                // Score prefers 720p/1080p H.264 MP4 for smoothest TV hardware decode
                var score = height
                if (height == 720) score += 200
                if (height == 1080) score += 180
                if (isMp4Avc) score += 1000
                else if (isMp4) score += 400
                if (score > bestVideoScore) {
                    bestVideoScore = score
                    bestVideoUrl = url
                    bestVideoLabel = "${height}p"
                }
            } else if (mime.startsWith("audio/")) {
                val bitrate = f.optInt("bitrate", f.optInt("averageBitrate", 0))
                val isM4a = mime.contains("audio/mp4")
                val weighted = bitrate + if (isM4a) 50_000 else 0
                if (weighted > bestAudioBitrate) {
                    bestAudioBitrate = weighted
                    bestAudioUrl = url
                }
            }
        }

        if (bestVideoUrl != null && bestAudioUrl != null) {
            return ResolvedStream(
                videoUrl = bestVideoUrl,
                audioUrl = bestAudioUrl,
                isHls = false,
                userAgent = userAgent,
                qualityLabel = bestVideoLabel,
                durationSec = durationSec
            )
        }
        return null
    }

    private fun pickBestMuxed(
        formats: JSONArray?,
        userAgent: String,
        durationSec: Int
    ): ResolvedStream? {
        if (formats == null) return null
        var bestUrl: String? = null
        var bestScore = -1
        var bestLabel = "HD"

        for (i in 0 until formats.length()) {
            val f = formats.optJSONObject(i) ?: continue
            val url = f.optString("url", "")
            if (!url.startsWith("http")) continue
            val mime = f.optString("mimeType", "").lowercase()
            if (!mime.contains("video/mp4")) continue
            val height = f.optInt("height", 0)
            val itag = f.optInt("itag", 0)
            var score = height
            if (itag == 22) score += 500
            if (itag == 18) score += 200
            if (score > bestScore) {
                bestScore = score
                bestUrl = url
                bestLabel = if (height > 0) "${height}p" else "MP4"
            }
        }

        return bestUrl?.let {
            ResolvedStream(
                videoUrl = it,
                audioUrl = null,
                isHls = false,
                userAgent = userAgent,
                qualityLabel = bestLabel,
                durationSec = durationSec
            )
        }
    }
}
