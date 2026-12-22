package vn.thanhnguyen.karaokekqc

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class SongItem(
    val key: String,
    val id: String,
    val title: String,
    val channel: String,
    val len: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("key", key)
        put("id", id)
        put("title", title)
        put("channel", channel)
        put("len", len)
    }
}

class KaraokeState {
    @Volatile var current: SongItem? = null
    @Volatile var paused: Boolean = false
    @Volatile var posSec: Int = 0
    @Volatile var durSec: Int = 0
    @Volatile var tone: Int = 0
    @Volatile var scoring: Boolean = false
    private val waiting = mutableListOf<SongItem>()

    @Synchronized
    fun addSong(id: String, title: String, channel: String, len: String): SongItem {
        val song = SongItem(
            key = UUID.randomUUID().toString().substring(0, 8),
            id = id,
            title = if (title.isBlank()) "Bài hát $id" else title,
            channel = channel,
            len = len
        )
        if (current == null) {
            current = song
            paused = false
            posSec = 0
        } else {
            waiting.add(song)
        }
        return song
    }

    @Synchronized
    fun nextSong(): SongItem? {
        current = if (waiting.isNotEmpty()) waiting.removeAt(0) else null
        paused = false
        posSec = 0
        durSec = 0
        return current
    }

    @Synchronized
    fun playByKey(key: String): SongItem? {
        val idx = waiting.indexOfFirst { it.key == key }
        if (idx >= 0) {
            val s = waiting.removeAt(idx)
            current = s
            paused = false
            posSec = 0
            return s
        }
        return current
    }

    @Synchronized
    fun prioritize(key: String) {
        val idx = waiting.indexOfFirst { it.key == key }
        if (idx > 0) {
            val s = waiting.removeAt(idx)
            waiting.add(0, s)
        }
    }

    @Synchronized
    fun removeByKey(key: String) {
        waiting.removeAll { it.key == key }
    }

    @Synchronized
    fun waitingCount(): Int = waiting.size

    @Synchronized
    fun toStateJson(): JSONObject {
        val arr = JSONArray()
        waiting.forEach { arr.put(it.toJson()) }
        return JSONObject().apply {
            put("current", current?.toJson() ?: JSONObject.NULL)
            put("waiting", arr)
            put("paused", paused)
            put("pos", posSec * 1000L)
            put("dur", durSec * 1000L)
            put("tone", tone)
            put("scoring", scoring)
        }
    }
}
