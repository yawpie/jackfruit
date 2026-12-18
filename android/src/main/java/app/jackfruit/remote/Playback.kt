package app.jackfruit.remote

import org.json.JSONArray
import org.json.JSONObject

internal data class Song(val uid: String?, val title: String, val artists: String)

internal data class Playback(
    val song: Song? = null,
    val status: String = "idle",
    val position: Int = 0,
    val duration: Int = 0,
    val previous: List<Song> = emptyList(),
    val upcoming: List<Song> = emptyList(),
    val truncated: Boolean = false,
) {
    val playing get() = status == "playing"
    val loading get() = status == "loading"
    val canPlay get() = !loading && (song != null || upcoming.isNotEmpty())
    val seekUid get() = song?.uid?.takeIf { duration > 0 && (playing || status == "paused") }

    fun seek(uid: String, seconds: Int): Map<String, Any>? =
        if (uid == seekUid) mapOf("uid" to uid, "position" to seconds.coerceIn(0, duration)) else null
}

private fun JSONObject.uid() = if (isNull("uid")) null else optString("uid").takeIf { it.isNotBlank() }

private fun JSONObject.song(uid: String?): Song {
    val artists = optJSONArray("artists") ?: JSONArray()
    return Song(uid, optString("title"), (0 until artists.length()).joinToString(", ") { artists.optString(it) })
}

private fun JSONObject.rows(key: String): List<Song> {
    val rows = optJSONArray(key) ?: return emptyList()
    return (0 until rows.length()).mapNotNull { i -> rows.optJSONObject(i)?.let { it.song(it.uid()) } }
}

internal fun JSONObject.playback(): Playback {
    val now = optJSONObject("current")
    val song = now?.optJSONObject("track")?.song(now.uid())
    val duration = now?.optInt("duration", 0)?.coerceAtLeast(0) ?: 0
    val position = now?.optInt("position", 0)?.coerceAtLeast(0) ?: 0
    return Playback(
        song, now?.optString("state") ?: "idle",
        if (duration > 0) position.coerceAtMost(duration) else position, duration,
        rows("previous"), rows("upcoming"), optBoolean("truncated"),
    )
}
