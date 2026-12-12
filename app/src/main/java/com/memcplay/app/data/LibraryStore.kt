package com.memcplay.app.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.util.Locale

/** The saved library (JSON in the app's private folder). One shared instance for the app. */
class LibraryStore private constructor(private val context: Context) {

    private val _items = MutableStateFlow<List<MediaItem>>(emptyList())
    val items: StateFlow<List<MediaItem>> = _items

    private val libraryFile = File(context.filesDir, "library.json")

    /** Videos shared to the app that it can't keep a link to are copied here. */
    val mediaFolder: File = File(context.filesDir, "Media").apply { mkdirs() }

    init {
        load()
    }

    // region Persistence

    private fun load() {
        val text = runCatching { libraryFile.readText() }.getOrNull() ?: return
        val array = runCatching { JSONArray(text) }.getOrNull() ?: return
        val list = (0 until array.length()).mapNotNull { MediaItem.fromJson(array.getJSONObject(it)) }
        // Drop copied files that no longer exist.
        _items.value = list.filter { item ->
            item.source == MediaItem.Source.STREAM || item.uri.scheme != "file" ||
                File(item.uri.path ?: "").exists()
        }
    }

    @Synchronized
    private fun save() {
        val array = JSONArray()
        _items.value.forEach { array.put(it.toJson()) }
        val tmp = File(libraryFile.path + ".tmp")
        runCatching {
            tmp.writeText(array.toString())
            tmp.renameTo(libraryFile)
        }
    }

    private fun update(transform: (List<MediaItem>) -> List<MediaItem>) {
        _items.value = transform(_items.value)
        save()
    }

    private fun updateItem(id: String, transform: (MediaItem) -> MediaItem) {
        update { list -> list.map { if (it.id == id) transform(it) else it } }
    }

    // endregion

    // region Adding

    /**
     * Adds videos the user picked. The app keeps a lasting link to each file when Android
     * allows it (no copy, no extra space); otherwise the video is copied into the app.
     * Returns the added items and the number that failed.
     */
    suspend fun importUris(uris: List<Uri>): Pair<List<MediaItem>, Int> = withContext(Dispatchers.IO) {
        val added = mutableListOf<MediaItem>()
        var failed = 0
        for (uri in uris) {
            val existing = _items.value.firstOrNull { it.location == uri.toString() }
            if (existing != null) { added += existing; continue }
            val item = runCatching { addOne(uri) }.getOrNull()
            if (item != null) added += item else failed++
        }
        val fresh = added.filter { a -> _items.value.none { it.id == a.id } }
        if (fresh.isNotEmpty()) withContext(Dispatchers.Main) { update { fresh + it } }
        added to failed
    }

    private fun addOne(uri: Uri): MediaItem {
        val name = displayName(uri) ?: uri.lastPathSegment ?: "Video"
        val title = name.substringBeforeLast('.', name).ifBlank { name }
        if (uri.scheme == "file") {
            return MediaItem(title = title, source = MediaItem.Source.FILE, location = uri.toString())
        }
        val kept = runCatching {
            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            true
        }.getOrDefault(false)
        if (kept) {
            return MediaItem(title = title, source = MediaItem.Source.FILE, location = uri.toString())
        }
        // No lasting permission (for example a video shared from a chat app): copy it.
        val copy = uniqueFile(name)
        context.contentResolver.openInputStream(uri)!!.use { input ->
            copy.outputStream().use { input.copyTo(it, 1 shl 20) }
        }
        return MediaItem(title = title, source = MediaItem.Source.FILE, location = Uri.fromFile(copy).toString())
    }

    private fun uniqueFile(name: String): File {
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "")
        var file = File(mediaFolder, name)
        var counter = 1
        while (file.exists()) {
            file = File(mediaFolder, if (ext.isEmpty()) "$base ($counter)" else "$base ($counter).$ext")
            counter++
        }
        return file
    }

    private fun displayName(uri: Uri): String? = runCatching {
        if (uri.scheme == "file") return@runCatching File(uri.path!!).name
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    fun addStream(title: String, url: String): MediaItem {
        val trimmed = title.trim()
        val fallback = Uri.parse(url).lastPathSegment?.substringBeforeLast('.') ?: ""
        val name = trimmed.ifEmpty { fallback }.ifEmpty { "Stream" }
        val existing = _items.value.firstOrNull { it.location == url }
        if (existing != null) return existing
        val item = MediaItem(title = name, source = MediaItem.Source.STREAM, location = url)
        update { listOf(item) + it }
        return item
    }

    // endregion

    // region Editing

    fun rename(item: MediaItem, title: String) {
        val trimmed = title.trim()
        if (trimmed.isEmpty()) return
        updateItem(item.id) { it.copy(title = trimmed) }
    }

    fun delete(item: MediaItem) {
        if (item.source == MediaItem.Source.FILE) {
            val uri = item.uri
            if (uri.scheme == "file") {
                val file = File(uri.path ?: "")
                // Only files the app copied itself are deleted; the user's own files stay.
                if (file.parentFile == mediaFolder) file.delete()
            } else {
                runCatching {
                    context.contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            Thumbnails.forget(context, item)
        }
        update { list -> list.filter { it.id != item.id } }
    }

    fun updateProgress(id: String, position: Double, duration: Double) {
        updateItem(id) { item ->
            val before = item.lastPosition
            val now = System.currentTimeMillis()
            // Near the end, or finished (the player reports 0 when a video ends).
            if (duration > 0 && (position >= duration * 0.95 || (position == 0.0 && before >= duration * 0.85))) {
                item.copy(watched = true, lastPosition = 0.0, duration = duration, lastPlayedAt = now)
            } else {
                item.copy(
                    lastPosition = position, duration = duration, lastPlayedAt = now,
                    watched = if (position > 5) false else item.watched,
                )
            }
        }
    }

    fun setWatched(item: MediaItem, watched: Boolean) {
        updateItem(item.id) {
            it.copy(watched = watched, lastPosition = 0.0, lastPlayedAt = if (watched) it.lastPlayedAt else null)
        }
    }

    /** Remembers the MEMC rate and smoothness used for this video. */
    fun saveMemc(id: String, target: Int, smoothness: Int) {
        val current = item(id) ?: return
        if (current.memcTarget == target && current.memcSmoothness == smoothness) return
        updateItem(id) { it.copy(memcTarget = target, memcSmoothness = smoothness) }
    }

    fun item(id: String): MediaItem? = _items.value.firstOrNull { it.id == id }

    // endregion

    companion object {
        @Volatile private var instance: LibraryStore? = null

        fun get(context: Context): LibraryStore =
            instance ?: synchronized(this) {
                instance ?: LibraryStore(context.applicationContext).also { instance = it }
            }

        val videoExtensions = setOf(
            "mp4", "m4v", "mov", "3gp", "mkv", "avi", "webm", "wmv", "flv", "ts", "m2ts", "mts",
            "mpg", "mpeg", "vob", "ogv", "rmvb", "divx", "asf",
        )

        fun isVideoName(name: String) = name.substringAfterLast('.', "").lowercase(Locale.ROOT) in videoExtensions
    }
}

// region Shelves (what the library screen shows)

sealed class LibraryEntry {
    abstract val key: String
    data class Video(val item: MediaItem) : LibraryEntry() { override val key get() = item.id }
    data class Series(val seriesKey: String, val name: String, val episodes: List<MediaItem>) : LibraryEntry() {
        override val key get() = "series-$seriesKey"
    }
}

data class SeriesEpisode(val item: MediaItem, val season: Int, val episode: Int)

/** Started, not finished, most recent first. */
fun List<MediaItem>.continueWatching(): List<MediaItem> =
    filter { it.isInProgress }.sortedByDescending { it.lastPlayedAt ?: 0 }.take(12)

/** Episodes of the same show (two or more) together, everything else on its own, in library order. */
fun List<MediaItem>.shelf(): List<LibraryEntry> {
    val parsed = associate { it.id to SeriesParser.parse(it.title) }
    val groups = mutableMapOf<String, MutableList<MediaItem>>()
    val names = mutableMapOf<String, String>()
    for (item in this) {
        val ep = parsed[item.id] ?: continue
        groups.getOrPut(ep.key) { mutableListOf() } += item
        names.putIfAbsent(ep.key, ep.show)
    }
    val entries = mutableListOf<LibraryEntry>()
    val placed = mutableSetOf<String>()
    for (item in this) {
        val key = parsed[item.id]?.key
        val group = key?.let { groups[it] }
        if (key != null && group != null && group.size >= 2) {
            if (placed.add(key)) entries += LibraryEntry.Series(key, names[key] ?: key, group)
        } else {
            entries += LibraryEntry.Video(item)
        }
    }
    return entries
}

/** Episodes of one show, in order. */
fun List<MediaItem>.episodesOf(seriesKey: String): List<SeriesEpisode> =
    mapNotNull { item ->
        val p = SeriesParser.parse(item.title) ?: return@mapNotNull null
        if (p.key == seriesKey) SeriesEpisode(item, p.season, p.episode) else null
    }.sortedWith(compareBy({ it.season }, { it.episode }))

/** The episode to watch next: one in progress, else the first not watched. */
fun nextUp(episodes: List<MediaItem>): MediaItem? {
    val ordered = episodes.sortedWith(compareBy(
        { SeriesParser.parse(it.title)?.season ?: 0 }, { SeriesParser.parse(it.title)?.episode ?: 0 },
    ))
    return ordered.firstOrNull { it.isInProgress } ?: ordered.firstOrNull { !it.watched }
}

// endregion
