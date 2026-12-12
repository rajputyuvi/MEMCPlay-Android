package com.memcplay.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import com.memcplay.app.data.CrashReports
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.memcplay.app.memc.DeviceProfile
import com.memcplay.app.memc.MemcEngine
import com.memcplay.app.memc.RifeEngine
import com.memcplay.app.memc.RifeModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Settings: default MEMC engine, RIFE speed test, About. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(onClose: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences(RifeModel.PREFS, Context.MODE_PRIVATE) }
    var engine by remember { mutableStateOf(MemcEngine.from(prefs.getInt(ENGINE_KEY, 0))) }
    val scope = rememberCoroutineScope()
    var testing by remember { mutableStateOf<RifeModel?>(null) }
    var results by remember { mutableStateOf(RifeModel.entries.associateWith { it.savedMillis(context) }) }
    var tested by remember { mutableStateOf(results.values.any { it != null }) }
    var failed by remember { mutableStateOf(setOf<RifeModel>()) }
    var device by remember { mutableStateOf(prefs.getString(DEVICE_KEY, null)) }

    BackHandler(enabled = testing == null, onBack = onClose)

    Scaffold(
        containerColor = Palette.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Palette.background),
                title = { Text("Settings") },
                navigationIcon = {
                    IconButton(onClick = onClose, enabled = testing == null) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp).widthIn(max = 720.dp),
        ) {
            // region Engine
            SectionHeader("MEMC ENGINE")
            Card {
                MemcEngine.entries.forEach { e ->
                    ChoiceRow(e.label, e.detail, selected = e == engine) {
                        engine = e
                        prefs.edit().putInt(ENGINE_KEY, e.value).apply()
                    }
                }
            }
            Footer(
                "Fast is light on battery and runs on every device. AI uses RIFE ${RifeModel.VERSION}, an open-source AI " +
                    "model that looks better on fast or complex motion, but it is heavier and warms the device. RIFE works " +
                    "out the motion on a small copy of each pair of frames and the full-size picture is rebuilt on the GPU, " +
                    "so it stays sharp. Any frame RIFE can't finish in time is made by the Fast engine, so playback never " +
                    "stutters. Also changeable for each video in the player's MEMC panel.",
            )
            // endregion

            // region Size
            SectionHeader("RIFE SIZE")
            var chosen by remember { mutableStateOf(RifeModel.chosen(context)) }
            Card {
                ChoiceRow("Auto (recommended)", "Largest size the speed test says keeps up; smaller if it falls behind",
                    selected = chosen == null) { chosen = null; RifeModel.choose(context, null) }
                RifeModel.entries.reversed().forEach { m ->
                    val ms = results[m]
                    ChoiceRow("${m.label} (${m.kind})", if (ms != null) "${ms.toInt()} ms per frame pair on this device (${if (m.runOnGpu(context)) "GPU" else "CPU"})" else "Not tested yet",
                        selected = chosen == m) { chosen = m; RifeModel.choose(context, m) }
                }
            }
            Footer(
                "RIFE works out the motion at this size; the picture itself is always rebuilt at full size (up to " +
                    "1080p). Auto moves between sizes while you watch: down when RIFE falls behind, up when it has time to spare. A fixed size is used even if this device is too " +
                    "slow for it: the Fast engine then makes the frames RIFE misses.",
            )
            // endregion

            // region Speed test
            SectionHeader("RIFE SPEED")
            Card {
                Row(
                    Modifier.fillMaxWidth().clickable(enabled = testing == null) {
                        scope.launch {
                            val engineForTest = RifeEngine(context.assets)
                            val newFailed = mutableSetOf<RifeModel>()
                            for (m in RifeModel.entries) {
                                testing = m
                                // Timed on the GPU and on the CPU's fast cores; playback uses the faster one.
                                val gpuMs = withContext(Dispatchers.IO) { engineForTest.measure(m, gpu = true) }
                                m.saveMillis(context, true, gpuMs)
                                if (gpuMs != null) results = results + (m to gpuMs)
                                val cpuMs = withContext(Dispatchers.IO) { engineForTest.measure(m, gpu = false) }
                                m.saveMillis(context, false, cpuMs)
                                val ms = m.savedMillis(context)
                                if (ms == null) newFailed += m
                                results = results + (m to ms)
                            }
                            engineForTest.release()
                            device = engineForTest.device.ifEmpty { null }
                            prefs.edit().putString(DEVICE_KEY, device).apply()
                            failed = newFailed
                            tested = true
                            testing = null
                        }
                    }.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (testing != null) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(Icons.Filled.Speed, null, tint = Palette.accent)
                    }
                    Spacer(Modifier.width(12.dp))
                    Text(
                        if (testing != null) "Testing ${testing!!.label}…" else "Test RIFE speed on this device",
                        color = Palette.accent, fontWeight = FontWeight.SemiBold,
                    )
                }
                if (tested || testing != null) {
                    HorizontalDivider(color = Color.White.copy(alpha = 0.08f))
                    RifeModel.entries.forEach { m ->
                        val ms = results[m]
                        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("${m.label} (${m.kind})", color = Color.White)
                                val g = m.savedMillis(context, true)
                                val c = m.savedMillis(context, false)
                                val detail = listOfNotNull(g?.let { "GPU ${it.toInt()} ms" }, c?.let { "CPU ${it.toInt()} ms" })
                                    .joinToString(" · ").ifEmpty { device ?: "" }
                                if (testing != m && detail.isNotEmpty()) Text(detail, fontSize = 12.sp, color = Palette.textSecondary)
                            }
                            when {
                                testing == m -> Text("…", color = Palette.textSecondary)
                                ms != null -> {
                                    val band = RifeModel.band(ms)
                                    Box(Modifier.size(10.dp).clip(CircleShape).background(bandColor(band)))
                                    Spacer(Modifier.width(8.dp))
                                    Text("${ms.toInt()} ms per frame pair", color = Color.White, fontWeight = FontWeight.SemiBold)
                                }
                                m in failed -> Text("couldn't run", color = Color(0xFFFF6B6B))
                                else -> Text("not tested", color = Palette.textSecondary)
                            }
                        }
                    }
                }
            }
            Footer(
                "Each size is timed on this device's GPU and on its fast CPU cores; playback uses whichever is faster. " +
                    "Every size gives a full-size picture (up to 1080p): the size is only how finely RIFE maps the motion. RIFE runs once per pair of real frames whatever the MEMC rate " +
                    "(60, 90, 120 or 144 fps), so the time only has to fit the gap between the video's own frames. " +
                    "Green (28 ms or less) keeps up with film (24 fps) and 30 fps videos; orange (35 ms or less) keeps up " +
                    "with film; red means RIFE makes part of the frames and the Fast engine the rest. During playback " +
                    "the app starts at the larger size when the test says it fits the video, and moves to the faster size " +
                    "if it falls behind. Run the test again after updating the app.",
            )
            // endregion

            // region Crash report
            var crash by remember { mutableStateOf(CrashReports.latest(context)) }
            SectionHeader("CRASH REPORT")
            Card {
                val c = crash
                if (c == null) {
                    InfoRow("Last crash", "None")
                } else {
                    InfoRow("Last crash", c.whenText)
                    Text(c.summary, fontSize = 13.sp, color = Palette.textSecondary, modifier = Modifier.padding(horizontal = 16.dp))
                    Row(Modifier.fillMaxWidth().padding(8.dp)) {
                        TextButton(onClick = {
                            val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                                .putExtra(Intent.EXTRA_SUBJECT, "MEMC Play crash report")
                                .putExtra(Intent.EXTRA_TEXT, c.text)
                            context.startActivity(Intent.createChooser(send, "Share crash report"))
                        }) { Text("Share report", color = Palette.accent) }
                        TextButton(onClick = {
                            val cm = context.getSystemService(ClipboardManager::class.java)
                            cm?.setPrimaryClip(ClipData.newPlainText("MEMC Play crash report", c.text))
                        }) { Text("Copy", color = Palette.accent) }
                        TextButton(onClick = { CrashReports.clear(context); crash = null }) { Text("Clear", color = Palette.textSecondary) }
                    }
                }
            }
            Footer("If the app closes by itself, open this after restarting it and share the report: it shows where it failed.")
            // endregion

            // region About
            SectionHeader("ABOUT")
            Card {
                val version = remember {
                    runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: "?"
                }
                InfoRow("Version", version)
                HorizontalDivider(color = Color.White.copy(alpha = 0.08f))
                InfoRow("Device", DeviceProfile.summary)
                HorizontalDivider(color = Color.White.copy(alpha = 0.08f))
                Text(
                    "RIFE v4.6 by hzwer (ECCV 2022), ncnn port by nihui (rife-ncnn-vulkan), MIT licence.\n" +
                        "ncnn by Tencent, BSD 3-Clause licence.\n" +
                        "libVLC by VideoLAN, LGPL 2.1 licence.",
                    fontSize = 13.sp, color = Palette.textSecondary, modifier = Modifier.padding(16.dp),
                )
            }
            Spacer(Modifier.height(32.dp))
            // endregion
        }
    }
}

const val ENGINE_KEY = "engine"
private const val DEVICE_KEY = "rifeDevice"

private fun bandColor(band: RifeModel.Band) = when (band) {
    RifeModel.Band.GREEN -> Color(0xFF34C759)
    RifeModel.Band.ORANGE -> Color(0xFFFF9F0A)
    RifeModel.Band.RED -> Color(0xFFFF453A)
}

@Composable
private fun SectionHeader(text: String) {
    Text(text, fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.2.sp, color = Palette.textSecondary,
        modifier = Modifier.padding(start = 4.dp, top = 20.dp, bottom = 8.dp))
}

@Composable
private fun Card(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Palette.surface), content = content)
}

@Composable
private fun Footer(text: String) {
    Text(text, fontSize = 12.sp, color = Palette.textSecondary, modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 8.dp))
}

@Composable
private fun ChoiceRow(title: String, detail: String, selected: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = Color.White, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
            Text(detail, fontSize = 12.sp, color = Palette.textSecondary)
        }
        if (selected) Icon(Icons.Filled.Check, null, tint = Palette.accent)
    }
}

@Composable
private fun InfoRow(title: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(16.dp)) {
        Text(title, color = Color.White, modifier = Modifier.weight(1f))
        Text(value, color = Palette.textSecondary)
    }
}
