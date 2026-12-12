package com.memcplay.app

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import com.memcplay.app.data.LibraryStore
import com.memcplay.app.data.MediaItem
import com.memcplay.app.player.PlayerActivity
import com.memcplay.app.ui.AddStreamDialog
import com.memcplay.app.ui.LibraryActions
import com.memcplay.app.ui.LibraryScreen
import com.memcplay.app.ui.MemcTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private lateinit var store: LibraryStore
    private var importing by mutableStateOf(false)
    private var streamDialogUrl by mutableStateOf<String?>(null)
    private var showSettings by mutableStateOf(false)

    private val pickFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        runImport(uris, playSingle = false)
    }

    private val pickGallery = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
        runImport(uris, playSingle = false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        com.memcplay.app.data.CrashReports.install(this)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        store = LibraryStore.get(this)

        val actions = LibraryActions(
            play = ::play,
            importFiles = {
                pickFiles.launch(arrayOf("video/*", "application/x-matroska", "application/mp4", "application/octet-stream"))
            },
            importGallery = {
                pickGallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
            },
            addStream = { streamDialogUrl = clipboardUrl() ?: "" },
            openSettings = { showSettings = true },
        )

        setContent {
            MemcTheme {
                if (showSettings) {
                    com.memcplay.app.ui.SettingsScreen(onClose = { showSettings = false })
                } else {
                    LibraryScreen(store, actions, importing)
                }
                streamDialogUrl?.let { initial ->
                    AddStreamDialog(initial, onDismiss = { streamDialogUrl = null }) { title, url ->
                        store.addStream(title, url)
                        streamDialogUrl = null
                    }
                }
            }
        }

        if (savedInstanceState == null) handleIncoming(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncoming(intent)
    }

    /** "Open with MEMC Play" and "Share → MEMC Play" from other apps. */
    private fun handleIncoming(intent: Intent?) {
        intent ?: return
        val uris = mutableListOf<Uri>()
        when (intent.action) {
            Intent.ACTION_VIEW -> intent.data?.let { uris += it }
            Intent.ACTION_SEND -> {
                streamOf(intent)?.let { uris += it }
                // A link shared as text (for example from a browser).
                if (uris.isEmpty()) {
                    val text = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()
                    if (text != null && (text.startsWith("http://") || text.startsWith("https://"))) {
                        play(store.addStream("", text))
                        return
                    }
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> uris += multipleOf(intent)
            else -> return
        }
        if (uris.isEmpty()) return
        val first = uris.first()
        if (first.scheme == "http" || first.scheme == "https" || first.scheme == "rtsp") {
            play(store.addStream("", first.toString()))
            return
        }
        runImport(uris, playSingle = uris.size == 1)
    }

    @Suppress("DEPRECATION")
    private fun streamOf(intent: Intent): Uri? =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else intent.getParcelableExtra(Intent.EXTRA_STREAM)

    @Suppress("DEPRECATION")
    private fun multipleOf(intent: Intent): List<Uri> =
        (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)) ?: emptyList()

    private fun runImport(uris: List<Uri>, playSingle: Boolean) {
        if (uris.isEmpty()) return
        importing = true
        lifecycleScope.launch {
            val (added, failed) = store.importUris(uris)
            importing = false
            if (failed > 0) {
                Toast.makeText(this@MainActivity,
                    if (failed == 1) "One video couldn't be added." else "$failed videos couldn't be added.",
                    Toast.LENGTH_LONG).show()
            }
            if (playSingle && added.size == 1) play(added.first())
        }
    }

    private fun play(item: MediaItem) {
        startActivity(Intent(this, PlayerActivity::class.java).putExtra(PlayerActivity.EXTRA_ID, item.id))
    }

    private fun clipboardUrl(): String? = runCatching {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim() ?: return null
        if (text.startsWith("http://") || text.startsWith("https://")) text else null
    }.getOrNull()
}
