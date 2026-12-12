package com.memcplay.app.screens

import android.graphics.BitmapFactory
import androidx.activity.ComponentActivity
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import com.memcplay.app.data.LibraryStore
import com.memcplay.app.data.MediaItem
import com.memcplay.app.data.Thumbnails
import com.memcplay.app.memc.AspectMode
import com.memcplay.app.memc.MemcSmoothness
import com.memcplay.app.memc.MemcStatus
import com.memcplay.app.memc.MemcTarget
import com.memcplay.app.player.Panel
import com.memcplay.app.player.PlayerController
import com.memcplay.app.player.PlayerScreen
import com.memcplay.app.player.PlayerUi
import com.memcplay.app.ui.LibraryActions
import com.memcplay.app.ui.LibraryScreen
import com.memcplay.app.ui.MemcTheme
import org.json.JSONArray
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Renders the real screens with sample content into build/screens/ (not part of the app).
 * Run: ./gradlew testDebugUnitTest --tests '*ScreenshotTest*' -Droborazzi.test.record=true
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp-land-xhdpi")
class ScreenshotTest {

    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val out = File("build/screens").apply { mkdirs() }

    private fun shot(name: String) = javaClass.getResourceAsStream("/shots/$name.jpg")!!.use { BitmapFactory.decodeStream(it) }

    private val now = System.currentTimeMillis()

    private fun sampleLibrary(): List<MediaItem> = listOf(
        MediaItem("m1", "Megamind – Official Trailer", MediaItem.Source.FILE, "file:///x/megamind.mkv",
            lastPosition = 74.0, duration = 152.0, lastPlayedAt = now - 60_000, memcTarget = 120),
        MediaItem("e1", "City Lights S01E01", MediaItem.Source.FILE, "file:///x/e1.mkv", duration = 2580.0, watched = true, lastPlayedAt = now - 9e6.toLong()),
        MediaItem("e2", "City Lights S01E02", MediaItem.Source.FILE, "file:///x/e2.mkv", duration = 2610.0, watched = true, lastPlayedAt = now - 8e6.toLong()),
        MediaItem("e3", "City Lights S01E03", MediaItem.Source.FILE, "file:///x/e3.mkv",
            lastPosition = 1450.0, duration = 2595.0, lastPlayedAt = now - 3_600_000),
        MediaItem("e4", "City Lights S01E04", MediaItem.Source.FILE, "file:///x/e4.mkv", duration = 2620.0),
        MediaItem("v1", "Fractal Zoom 60fps", MediaItem.Source.FILE, "file:///x/fractal.mp4", duration = 95.0),
        MediaItem("v2", "Fast Pan Test", MediaItem.Source.FILE, "file:///x/pan.mp4", duration = 42.0, watched = true),
        MediaItem("s1", "Live News", MediaItem.Source.STREAM, "https://live.example.com/news/index.m3u8"),
        MediaItem("v3", "Street Camera", MediaItem.Source.FILE, "file:///x/street.avi",
            lastPosition = 30.0, duration = 79.0, lastPlayedAt = now - 86_400_000),
    )

    private fun library(): LibraryStore {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val array = JSONArray()
        // The library hides files that no longer exist, so give each sample a real (empty) file.
        val dir = File(ctx.cacheDir, "samples").apply { mkdirs() }
        sampleLibrary().map { item ->
            if (item.source == MediaItem.Source.FILE) {
                val f = File(dir, item.location.substringAfterLast('/')).apply { writeText("") }
                item.copy(location = android.net.Uri.fromFile(f).toString())
            } else item
        }.forEach { array.put(it.toJson()) }
        File(ctx.filesDir, "library.json").writeText(array.toString())
        mapOf("m1" to "t7", "e1" to "t3", "e2" to "t4", "e3" to "t3", "e4" to "t4", "v1" to "t5", "v2" to "t6", "v3" to "t4")
            .forEach { (id, img) -> Thumbnails.put(id, shot(img)) }
        return LibraryStore.get(ctx)
    }

    private val noActions = LibraryActions({}, {}, {}, {})

    @Test
    fun library_tablet() {
        val store = library()
        compose.setContent { MemcTheme { LibraryScreen(store, noActions, importing = false) } }
        compose.onRoot().captureRoboImage(File(out, "1-library-tablet.png").path)
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp-port-xxhdpi")
    fun library_phone() {
        val store = library()
        compose.setContent { MemcTheme { LibraryScreen(store, noActions, importing = false) } }
        compose.onRoot().captureRoboImage(File(out, "6-library-phone.png").path)
    }

    private fun player(file: String, panel: Panel?) {
        val fake = FakePlayer()
        val frame = shot("movie").asImageBitmap()
        compose.setContent {
            MemcTheme {
                Box(Modifier.fillMaxSize().background(Color.Black)) {
                    Image(frame, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                    PlayerScreen(fake, "Megamind – Official Trailer", "Video • 2:32", inPip = false,
                        onClose = {}, onPip = {}, onLoadSubtitle = {}, onRotate = {}, maxRefresh = 144f,
                        onMemcChanged = {}, initialPanel = panel)
                }
            }
        }
        compose.onRoot().captureRoboImage(File(out, file).path)
    }

    @Test
    fun settings() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        com.memcplay.app.memc.RifeModel.FAST.saveMillis(ctx, true, 22f)
        com.memcplay.app.memc.RifeModel.BEST.saveMillis(ctx, true, 52f)
        ctx.getSharedPreferences("memc", android.content.Context.MODE_PRIVATE).edit()
            .putInt("engine", 1).putString("rifeDevice", "Adreno (TM) 650").apply()
        compose.setContent { MemcTheme { com.memcplay.app.ui.SettingsScreen(onClose = {}) } }
        compose.onRoot().captureRoboImage(File(out, "7-settings.png").path)
    }

    @Test fun player_controls() = player("2-player-controls.png", null)
    @Test fun player_memc() = player("3-player-memc-panel.png", Panel.MEMC)
    @Test fun player_tracks() = player("4-player-subtitles-audio.png", Panel.TRACKS)
    @Test fun player_speed() = player("5-player-speed.png", Panel.SPEED)
}

/** Sample player state for the screenshots. */
private class FakePlayer : PlayerUi {
    override val isPlaying = true
    override val isBuffering = false
    override val currentTime = 74.0
    override val duration = 152.0
    override val rate = 1f
    override val isHoldingSpeed = false
    override var errorMessage: String? by mutableStateOf(null)
    override val subtitleTracks = listOf(PlayerController.Track(1, "English"), PlayerController.Track(2, "Hindi"))
    override val audioTracks = listOf(PlayerController.Track(1, "English – AC3 5.1"), PlayerController.Track(2, "Hindi – AAC stereo"))
    override val selectedSubtitle = 1
    override val selectedAudio = 1
    override val externalSubtitleName: String? = null
    override val subtitleDelay = 0.0
    override val volumeBoost = 100
    override val aspect = AspectMode.FIT
    override val memcTarget = MemcTarget.FPS120
    override val memcSmoothness = MemcSmoothness.MEDIUM
    override val memcStatus = MemcStatus(MemcStatus.State.RUNNING, 23.976, 120, 1920, 1080,
        aiShare = 85, aiWidth = 384, aiHeight = 216, aiMillis = 30)
    override val memcEngine = com.memcplay.app.memc.MemcEngine.AI
    override fun changeMemcEngine(value: com.memcplay.app.memc.MemcEngine) {}
    override fun togglePlay() {}
    override fun seek(seconds: Double) {}
    override fun skip(by: Double) {}
    override fun changeRate(value: Float) {}
    override fun beginHoldSpeed() {}
    override fun endHoldSpeed() {}
    override fun changeAspect(mode: AspectMode) {}
    override fun selectSubtitle(id: Int) {}
    override fun selectAudio(id: Int) {}
    override fun adjustSubtitleDelay(by: Double) {}
    override fun changeVolumeBoost(percent: Int) {}
    override fun changeMemcTarget(target: MemcTarget) {}
    override fun changeMemcSmoothness(value: MemcSmoothness) {}
}
