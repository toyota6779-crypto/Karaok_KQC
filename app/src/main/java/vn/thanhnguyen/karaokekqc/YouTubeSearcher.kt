package vn.thanhnguyen.karaokekqc

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.regex.Pattern

object YouTubeSearcher {
    private val ID_REGEX = Pattern.compile("(?:youtu\\.be/|v=|embed/|shorts/)([A-Za-z0-9_-]{11})")
    private val INITIAL_DATA_REGEX = Pattern.compile("var ytInitialData\\s*=\\s*(\\{.*?\\});</script>", Pattern.DOTALL)

    private const val CACHE_TTL_MS = 5L * 60L * 1000L // 5 minutes
    private const val MAX_CACHE_ENTRIES = 40

    private data class CacheEntry(val json: String, val expiresAt: Long)

    private val searchCache = object : LinkedHashMap<String, CacheEntry>(MAX_CACHE_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean {
            return size > MAX_CACHE_ENTRIES
        }
    }

    fun extractVideoId(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.matches(Regex("[A-Za-z0-9_-]{11}"))) return trimmed
        val m = ID_REGEX.matcher(trimmed)
        return if (m.find()) m.group(1) ?: "" else ""
    }

    fun search(query: String, mode: String = "karaoke", limit: Int = 15): JSONArray {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) return JSONArray()
        val isKaraokeMode = !mode.equals("music", ignoreCase = true)
        val cacheKey = (if (isKaraokeMode) "k|" else "m|") + cleanQuery.lowercase()
        val now = System.currentTimeMillis()

        synchronized(searchCache) {
            val cached = searchCache[cacheKey]
            if (cached != null && cached.expiresAt > now) {
                return try { JSONArray(cached.json) } catch (_: Exception) { JSONArray() }
            }
        }

        val results = JSONArray()
        val effectiveQuery = if (isKaraokeMode && !cleanQuery.lowercase().contains("karaoke")) {
            "$cleanQuery karaoke"
        } else {
            cleanQuery
        }
        try {
            val encoded = URLEncoder.encode(effectiveQuery, "UTF-8")
            val url = URL("https://www.youtube.com/results?search_query=$encoded")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 6000
                setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/124.0 Safari/537.36")
                setRequestProperty("Accept-Language", "vi-VN,vi;q=0.9,en;q=0.8")
            }
            val html = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
            conn.disconnect()

            val m = INITIAL_DATA_REGEX.matcher(html)
            if (!m.find()) return results
            val root = JSONObject(m.group(1) ?: "{}")
            val sections = root
                .optJSONObject("contents")
                ?.optJSONObject("twoColumnSearchResultsRenderer")
                ?.optJSONObject("primaryContents")
                ?.optJSONObject("sectionListRenderer")
                ?.optJSONArray("contents") ?: return results

            for (i in 0 until sections.length()) {
                val items = sections.optJSONObject(i)
                    ?.optJSONObject("itemSectionRenderer")
                    ?.optJSONArray("contents") ?: continue
                for (j in 0 until items.length()) {
                    val v = items.optJSONObject(j)?.optJSONObject("videoRenderer") ?: continue
                    val id = v.optString("videoId")
                    if (id.length != 11) continue
                    val title = readText(v.optJSONObject("title"))
                    val channel = readText(v.optJSONObject("ownerText"))
                    val titleLower = title.lowercase()
                    val channelLower = channel.lowercase()
                    val hasKaraoke = titleLower.contains("karaoke") || channelLower.contains("karaoke")
                    if (isKaraokeMode && !hasKaraoke) continue
                    if (!isKaraokeMode && titleLower.contains("karaoke")) continue

                    val len = v.optJSONObject("lengthText")?.optString("simpleText") ?: ""
                    val views = v.optJSONObject("shortViewCountText")?.optString("simpleText")
                        ?: v.optJSONObject("viewCountText")?.optString("simpleText") ?: ""
                    results.put(JSONObject().apply {
                        put("id", id)
                        put("title", title)
                        put("channel", channel)
                        put("len", len)
                        put("views", views.replace(" views", "").replace(" lượt xem", ""))
                    })
                    if (results.length() >= limit) break
                }
                if (results.length() >= limit) break
            }
            if (results.length() > 0) {
                synchronized(searchCache) {
                    searchCache[cacheKey] = CacheEntry(results.toString(), System.currentTimeMillis() + CACHE_TTL_MS)
                }
            }
        } catch (_: Exception) {
        }
        return results
    }

    private fun readText(obj: JSONObject?): String {
        if (obj == null) return ""
        val simple = obj.optString("simpleText")
        if (simple.isNotEmpty()) return simple
        val runs = obj.optJSONArray("runs") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until runs.length()) {
            sb.append(runs.optJSONObject(i)?.optString("text") ?: "")
        }
        return sb.toString()
    }
}
