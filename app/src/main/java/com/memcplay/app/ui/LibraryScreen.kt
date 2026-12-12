package com.memcplay.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.memcplay.app.data.*

/** Everything the library screen can ask the activity to do. */
class LibraryActions(
    val play: (MediaItem) -> Unit,
    val importFiles: () -> Unit,
    val importGallery: () -> Unit,
    val addStream: () -> Unit,
    val openSettings: () -> Unit = {},
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(store: LibraryStore, actions: LibraryActions, importing: Boolean) {
    val items by store.items.collectAsState()
    var openSeries by remember { mutableStateOf<Pair<String, String>?>(null) }
    var renaming by remember { mutableStateOf<MediaItem?>(null) }

    BackHandler(enabled = openSeries != null) { openSeries = null }

    Scaffold(
        containerColor = Palette.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Palette.background),
                title = {
                    if (openSeries != null) Text(openSeries!!.second, maxLines = 1, overflow = TextOverflow.Ellipsis)
                },
                navigationIcon = {
                    if (openSeries != null) {
                        IconButton(onClick = { openSeries = null }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    }
                },
                actions = {
                    if (openSeries == null) {
                        IconButton(onClick = actions.openSettings) {
                            Icon(Icons.Filled.Settings, contentDescription = "Settings", tint = Palette.textSecondary)
                        }
                        AddMenu(actions)
                    }
                },
            )
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            val series = openSeries
            if (series != null) {
                SeriesList(items.episodesOf(series.first), store, actions, onRename = { renaming = it })
            } else {
                LibraryList(items, store, actions, onOpenSeries = { openSeries = it }, onRename = { renaming = it })
            }
            if (importing) {
                Surface(
                    Modifier.align(Alignment.Center),
                    shape = RoundedCornerShape(16.dp),
                    color = Palette.surfaceHighlight,
                ) {
                    Row(Modifier.padding(24.dp), verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 3.dp)
                        Spacer(Modifier.width(14.dp))
                        Text("Importing…")
                    }
                }
            }
        }
    }

    renaming?.let { item ->
        RenameDialog(item, onDismiss = { renaming = null }) { title ->
            store.rename(item, title)
            renaming = null
        }
    }
}

@Composable
private fun AddMenu(actions: LibraryActions) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) {
            Box(Modifier.size(32.dp).clip(RoundedCornerShape(50)).background(Palette.gradient), contentAlignment = Alignment.Center) {
                Icon(Icons.Filled.Add, contentDescription = "Add videos", tint = Color.White)
            }
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text("Import from Files") }, leadingIcon = { Icon(Icons.Outlined.Folder, null) },
                onClick = { open = false; actions.importFiles() })
            DropdownMenuItem(text = { Text("Choose from Gallery") }, leadingIcon = { Icon(Icons.Outlined.PhotoLibrary, null) },
                onClick = { open = false; actions.importGallery() })
            DropdownMenuItem(text = { Text("Add Stream URL") }, leadingIcon = { Icon(Icons.Outlined.Podcasts, null) },
                onClick = { open = false; actions.addStream() })
        }
    }
}

@Composable
private fun LibraryList(
    items: List<MediaItem>,
    store: LibraryStore,
    actions: LibraryActions,
    onOpenSeries: (Pair<String, String>) -> Unit,
    onRename: (MediaItem) -> Unit,
) {
    val continuing = remember(items) { items.continueWatching() }
    val shelf = remember(items) { items.shelf() }
    // One column on phones, two or more on tablets.
    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = 380.dp),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 32.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) { BrandHeader() }
        if (items.isEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }) { EmptyLibrary(actions) }
            return@LazyVerticalGrid
        }
        if (continuing.isNotEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }) { SectionTitle("Continue watching") }
            item(span = { GridItemSpan(maxLineSpan) }) {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(continuing, key = { it.id }) { item ->
                        ItemMenuHost(item, store, onRename) { showMenu ->
                            ContinueCard(item, Modifier.combinedClickableCompat({ actions.play(item) }, showMenu))
                        }
                    }
                }
            }
        }
        item(span = { GridItemSpan(maxLineSpan) }) { SectionTitle("Library") }
        items(shelf, key = { it.key }) { entry ->
            when (entry) {
                is LibraryEntry.Video -> ItemMenuHost(entry.item, store, onRename) { showMenu ->
                    MediaRow(entry.item, Modifier.combinedClickableCompat({ actions.play(entry.item) }, showMenu))
                }
                is LibraryEntry.Series -> SeriesRow(entry.name, entry.episodes) {
                    onOpenSeries(entry.seriesKey to entry.name)
                }
            }
        }
    }
}

@Composable
private fun SeriesList(
    episodes: List<SeriesEpisode>,
    store: LibraryStore,
    actions: LibraryActions,
    onRename: (MediaItem) -> Unit,
) {
    val seasons = episodes.map { it.season }.distinct().sorted()
    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = 380.dp),
        contentPadding = PaddingValues(16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        for (season in seasons) {
            if (seasons.size > 1) {
                item(span = { GridItemSpan(maxLineSpan) }, key = "season-$season") {
                    Text("Season $season", fontWeight = FontWeight.SemiBold, fontSize = 17.sp,
                        modifier = Modifier.padding(top = 8.dp))
                }
            }
            items(episodes.filter { it.season == season }, key = { it.item.id }) { ep ->
                ItemMenuHost(ep.item, store, onRename) { showMenu ->
                    MediaRow(ep.item, Modifier.combinedClickableCompat({ actions.play(ep.item) }, showMenu))
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
private fun Modifier.combinedClickableCompat(onClick: () -> Unit, onLongClick: () -> Unit) =
    this.combinedClickable(onClick = onClick, onLongClick = onLongClick)

/** Wraps a row with the long-press menu: watched, rename, copy URL, delete. */
@Composable
private fun ItemMenuHost(
    item: MediaItem,
    store: LibraryStore,
    onRename: (MediaItem) -> Unit,
    content: @Composable (showMenu: () -> Unit) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    val context = LocalContext.current
    Box {
        content { open = true }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(
                text = { Text(if (item.watched) "Mark as not watched" else "Mark as watched") },
                leadingIcon = { Icon(if (item.watched) Icons.Outlined.VisibilityOff else Icons.Outlined.CheckCircle, null) },
                onClick = { open = false; store.setWatched(item, !item.watched) },
            )
            DropdownMenuItem(text = { Text("Rename") }, leadingIcon = { Icon(Icons.Outlined.Edit, null) },
                onClick = { open = false; onRename(item) })
            if (item.source == MediaItem.Source.STREAM) {
                DropdownMenuItem(text = { Text("Copy URL") }, leadingIcon = { Icon(Icons.Outlined.ContentCopy, null) },
                    onClick = {
                        open = false
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("URL", item.location))
                        Toast.makeText(context, "URL copied", Toast.LENGTH_SHORT).show()
                    })
            }
            DropdownMenuItem(
                text = { Text("Remove", color = Color(0xFFFF6B6B)) },
                leadingIcon = { Icon(Icons.Outlined.Delete, null, tint = Color(0xFFFF6B6B)) },
                onClick = { open = false; confirmDelete = true },
            )
        }
    }
    if (confirmDelete) {
        val ownCopy = item.source == MediaItem.Source.FILE && item.uri.scheme == "file"
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Remove “${item.title}”?") },
            text = {
                Text(
                    if (ownCopy) "This video was copied into MEMC Play. Removing it deletes that copy."
                    else "It's removed from the library. The video file itself stays on your device."
                )
            },
            confirmButton = {
                TextButton(onClick = { confirmDelete = false; store.delete(item) }) { Text("Remove") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun RenameDialog(item: MediaItem, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by remember { mutableStateOf(item.title) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename") },
        text = { OutlinedTextField(value = text, onValueChange = { text = it }, singleLine = true, label = { Text("Title") }) },
        confirmButton = { TextButton(onClick = { onSave(text) }, enabled = text.isNotBlank()) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Color.White, modifier = Modifier.padding(top = 8.dp))
}

@Composable
private fun BrandHeader() {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp, bottom = 4.dp)) {
        AppLogo()
        Spacer(Modifier.width(14.dp))
        Column {
            Text("MEMC Play", fontSize = 30.sp, fontWeight = FontWeight.Black, color = Color.White)
            Text("SMOOTH MOTION PLAYER", fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 3.sp,
                color = Palette.accent)
        }
    }
}

@Composable
private fun EmptyLibrary(actions: LibraryActions) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(Icons.Outlined.VideoLibrary, null, tint = Palette.accent, modifier = Modifier.padding(top = 40.dp).size(60.dp))
        Spacer(Modifier.height(18.dp))
        Text("Your library is empty", fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        Text("Import videos from Files or the Gallery, or add a stream link.", color = Palette.textSecondary)
        Spacer(Modifier.height(16.dp))
        Column(Modifier.widthIn(max = 480.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            EmptyButton("Import from Files", Icons.Outlined.Folder, actions.importFiles)
            EmptyButton("Choose from Gallery", Icons.Outlined.PhotoLibrary, actions.importGallery)
            EmptyButton("Add Stream URL", Icons.Outlined.Podcasts, actions.addStream)
        }
    }
}

@Composable
private fun EmptyButton(title: String, icon: ImageVector, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = Palette.surface,
        modifier = Modifier.fillMaxWidth().border(1.dp, Palette.gradient, RoundedCornerShape(14.dp)),
    ) {
        Row(Modifier.padding(vertical = 14.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null)
            Spacer(Modifier.width(8.dp))
            Text(title, fontWeight = FontWeight.SemiBold)
        }
    }
}

// region Rows and cards

@Composable
fun Thumbnail(item: MediaItem, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var bitmap by remember(item.id) { mutableStateOf<Bitmap?>(Thumbnails.cached(item)) }
    LaunchedEffect(item.id) { if (bitmap == null) bitmap = Thumbnails.load(context, item) }
    Box(modifier.background(Palette.surfaceHighlight), contentAlignment = Alignment.Center) {
        val bmp = bitmap
        if (bmp != null) {
            Image(bmp.asImageBitmap(), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        } else {
            Icon(if (item.source == MediaItem.Source.FILE) Icons.Outlined.Movie else Icons.Outlined.Podcasts,
                null, tint = Color.White.copy(alpha = 0.5f))
        }
    }
}

@Composable
private fun MediaRow(item: MediaItem, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Palette.surface).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Thumbnail(item, Modifier.size(112.dp, 64.dp).clip(RoundedCornerShape(10.dp)))
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(item.title, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(if (item.source == MediaItem.Source.FILE) Icons.Outlined.Movie else Icons.Outlined.Podcasts,
                    null, tint = Palette.textSecondary, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(4.dp))
                Text(item.subtitle, fontSize = 12.sp, color = Palette.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false))
                if (item.watched) {
                    Spacer(Modifier.width(6.dp))
                    Icon(Icons.Filled.CheckCircle, null, tint = Palette.accent, modifier = Modifier.size(14.dp))
                    Text(" Watched", fontSize = 12.sp, color = Palette.accent)
                }
            }
            if (item.progress > 0.01) {
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(progress = { item.progress.toFloat() }, color = Palette.accent,
                    trackColor = Color.White.copy(alpha = 0.15f), modifier = Modifier.fillMaxWidth().height(3.dp))
            }
        }
        Spacer(Modifier.width(8.dp))
        Icon(Icons.Filled.PlayCircle, null, tint = Palette.accent, modifier = Modifier.size(34.dp))
    }
}

@Composable
private fun ContinueCard(item: MediaItem, modifier: Modifier = Modifier) {
    Column(modifier.width(168.dp)) {
        Box(Modifier.size(168.dp, 94.dp).clip(RoundedCornerShape(10.dp)), contentAlignment = Alignment.BottomCenter) {
            Thumbnail(item, Modifier.fillMaxSize())
            LinearProgressIndicator(progress = { item.progress.toFloat() }, color = Palette.accent,
                trackColor = Color.White.copy(alpha = 0.25f),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 5.dp).height(3.dp))
        }
        Spacer(Modifier.height(6.dp))
        Text(item.title, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (item.duration > 0) {
            Text("${formatTime(maxOf(item.duration - item.lastPosition, 0.0))} left", fontSize = 11.sp, color = Palette.textSecondary)
        }
    }
}

@Composable
private fun SeriesRow(name: String, episodes: List<MediaItem>, onClick: () -> Unit) {
    val next = remember(episodes) { nextUp(episodes)?.let { SeriesParser.parse(it.title) } }
    val watched = episodes.count { it.watched }
    Surface(onClick = onClick, shape = RoundedCornerShape(16.dp), color = Palette.surface, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(112.dp, 64.dp).clip(RoundedCornerShape(10.dp)).background(Palette.surfaceHighlight),
                contentAlignment = Alignment.Center) {
                Icon(Icons.Filled.VideoLibrary, null, tint = Palette.accent)
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(name, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text("${episodes.size} episodes" + if (watched > 0) " · $watched watched" else "",
                    fontSize = 12.sp, color = Palette.textSecondary)
                if (next != null) {
                    Text("Next: S${next.season} E${next.episode}", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Palette.accent)
                }
            }
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = Palette.textSecondary)
        }
    }
}

// endregion

/** Sheet for adding an HLS / http(s) link. */
@Composable
fun AddStreamDialog(initialUrl: String, onDismiss: () -> Unit, onAdd: (title: String, url: String) -> Unit) {
    var url by remember { mutableStateOf(initialUrl) }
    var title by remember { mutableStateOf("") }
    val valid = remember(url) {
        val u = android.net.Uri.parse(url.trim())
        (u.scheme?.lowercase() == "http" || u.scheme?.lowercase() == "https") && !u.host.isNullOrEmpty()
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add Stream") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(value = url, onValueChange = { url = it }, singleLine = true,
                    label = { Text("Stream URL") }, placeholder = { Text("https://example.com/live.m3u8") })
                OutlinedTextField(value = title, onValueChange = { title = it }, singleLine = true,
                    label = { Text("Title (optional)") })
                Text("Works with HLS (.m3u8) live streams and direct video links.", fontSize = 12.sp, color = Palette.textSecondary)
            }
        },
        confirmButton = { TextButton(onClick = { onAdd(title, url.trim()) }, enabled = valid) { Text("Add") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
