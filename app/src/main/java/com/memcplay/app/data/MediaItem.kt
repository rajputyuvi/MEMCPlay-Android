package com.memcplay.app.data

import android.net.Uri
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

/** One video in the library: a file on the phone or a stream link. */
data class MediaItem(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val source: Source,
    /** content:// or file:// address for a file, the full URL for a stream. */
    val location: String,
    val addedAt: Long = System.currentTimeMillis(),
    val lastPosition: Double = 0.0,
    val duration: Double = 0.0,
    /** When it was last played (for "Continue watching"). */
    val lastPlayedAt: Long? = null,
    /** Watched to the end (or marked as watched). */
    val watched: Boolean = false,
    /** MEMC rate and smoothness last used for this video, if any. */
    val memcTarget: Int? = null,
    val memcSmoothness: Int? = null,
) {
    enum class Source { FILE, STREAM }

    val uri: Uri get() = Uri.parse(location)

    val progress: Double
        get() = if (duration > 0) (lastPosition / duration).coerceIn(0.0, 1.0) else 0.0

    /** Started but not finished. */
    val isInProgress: Boolean
        get() = !watched && lastPlayedAt != null && progress > 0.02 && progress < 0.95

    val subtitle: String
        get() = when (source) {
            Source.FILE -> if (duration > 0) "Video • ${formatTime(duration)}" else "Video"
            Source.STREAM -> {
                val host = uri.host ?: "Stream"
                if (duration > 0) "$host • ${formatTime(duration)}" else host
            }
        }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("title", title)
        put("source", source.name.lowercase(Locale.ROOT))
        put("location", location)
        put("addedAt", addedAt)
        put("lastPosition", lastPosition)
        put("duration", duration)
        lastPlayedAt?.let { put("lastPlayedAt", it) }
        put("watched", watched)
        memcTarget?.let { put("memcTarget", it) }
        memcSmoothness?.let { put("memcSmoothness", it) }
    }

    companion object {
        fun fromJson(o: JSONObject): MediaItem? = runCatching {
            MediaItem(
                id = o.optString("id").ifEmpty { UUID.randomUUID().toString() },
                title = o.getString("title"),
                source = if (o.optString("source") == "stream") Source.STREAM else Source.FILE,
                location = o.getString("location"),
                addedAt = o.optLong("addedAt", System.currentTimeMillis()),
                lastPosition = o.optDouble("lastPosition", 0.0),
                duration = o.optDouble("duration", 0.0),
                lastPlayedAt = if (o.has("lastPlayedAt")) o.getLong("lastPlayedAt") else null,
                watched = o.optBoolean("watched", false),
                memcTarget = if (o.has("memcTarget")) o.getInt("memcTarget") else null,
                memcSmoothness = if (o.has("memcSmoothness")) o.getInt("memcSmoothness") else null,
            )
        }.getOrNull()
    }
}

/** 75 -> "1:15", 3725 -> "1:02:05" */
fun formatTime(seconds: Double): String {
    if (!seconds.isFinite() || seconds < 0) return "--:--"
    val total = seconds.toLong()
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s)
    else String.format(Locale.ROOT, "%d:%02d", m, s)
}

/** Finds "Show Name S01E02", "Show.Name.1x02", "Show - Episode 3" and similar in a title. */
object SeriesParser {
    data class Episode(val show: String, val key: String, val season: Int, val episode: Int)

    private val patterns: List<Pair<Regex, Boolean>> = listOf(
        Regex("""^(.*?)[\s._\-\[(]*s(\d{1,2})[\s._\-]*e(\d{1,3})""", RegexOption.IGNORE_CASE) to true,
        Regex("""^(.*?)[\s._\-\[(]+(\d{1,2})x(\d{2,3})(?!\d)""", RegexOption.IGNORE_CASE) to true,
        Regex("""^(.*?)[\s._\-\[(]+(?:episode|ep|e)[\s._\-]*(\d{1,3})(?!\d)""", RegexOption.IGNORE_CASE) to false,
    )

    fun parse(title: String): Episode? {
        for ((regex, hasSeason) in patterns) {
            val match = regex.find(title) ?: continue
            var show = match.groupValues[1].replace('.', ' ').replace('_', ' ')
            while (show.contains("  ")) show = show.replace("  ", " ")
            show = show.trim { it.isWhitespace() || it in " -[(" }
            if (show.isEmpty()) continue
            val season: Int
            val episode: Int
            if (hasSeason) {
                season = match.groupValues[2].toIntOrNull() ?: continue
                episode = match.groupValues[3].toIntOrNull() ?: continue
            } else {
                season = 1
                episode = match.groupValues[2].toIntOrNull() ?: continue
            }
            return Episode(show, show.lowercase(Locale.ROOT), season, episode)
        }
        return null
    }
}
