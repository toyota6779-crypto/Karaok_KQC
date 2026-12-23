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
    @Volatile var posMsOverride: Long = -1L
    @Volatile var durMsOverride: Long = -1L
    @Volatile var tone: Int = 0
    @Volatile var scoring: Boolean = false
    @Volatile var controlMode: String = "basic"
    @Volatile var controlAccess: Boolean = false
    @Volatile var overlayGranted: Boolean = false

    private val waiting = mutableListOf<SongItem>()
    private val history = mutableListOf<SongItem>()

    @Synchronized
    private fun pushHistory(song: SongItem?) {
        if (song == null) return
        if (history.lastOrNull()?.key == song.key) return
        history.add(song)
        if (history.size > 30) history.removeAt(0)
    }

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
            durSec = 0
            posMsOverride = 0L
            durMsOverride = 0L
        } else {
            waiting.add(song)
        }
        return song
    }

    @Synchronized
    fun nextSong(): SongItem? {
        pushHistory(current)
        val next = if (waiting.isNotEmpty()) waiting.removeAt(0) else null
        current = next
        paused = (next == null)
        posSec = 0
        durSec = 0
        posMsOverride = 0L
        durMsOverride = 0L
        return current
    }

    @Synchronized
    fun prevSong(): SongItem? {
        val prev = if (history.isNotEmpty()) history.removeAt(history.lastIndex) else return null
        current?.let { waiting.add(0, it) }
        current = prev
        paused = false
        posSec = 0
        durSec = 0
        posMsOverride = 0L
        durMsOverride = 0L
        return current
    }

    @Synchronized
    fun hasPrev(): Boolean = history.isNotEmpty()

    @Synchronized
    fun playByKey(key: String): SongItem? {
        val idx = waiting.indexOfFirst { it.key == key }
        if (idx >= 0) {
            pushHistory(current)
            val s = waiting.removeAt(idx)
            current = s
            paused = false
            posSec = 0
            durSec = 0
            posMsOverride = 0L
            durMsOverride = 0L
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
        val outPos = if (posMsOverride >= 0L) posMsOverride else posSec * 1000L
        val outDur = if (durMsOverride > 0L) durMsOverride else durSec * 1000L
        return JSONObject().apply {
            put("current", current?.toJson() ?: JSONObject.NULL)
            put("waiting", arr)
            put("paused", paused)
            put("pos", outPos)
            put("dur", outDur)
            put("tone", tone)
            put("scoring", scoring)
            put("hasPrev", history.isNotEmpty())
            put("controlMode", controlMode)
            put("controlAccess", controlAccess)
            put("overlayGranted", overlayGranted)
        }
    }
}
