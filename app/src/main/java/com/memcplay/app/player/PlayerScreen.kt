package com.memcplay.app.player

import android.app.Activity
import android.content.Context
import android.media.AudioManager
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.automirrored.outlined.NoteAdd
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.memcplay.app.data.formatTime
import com.memcplay.app.memc.DeviceProfile
import com.memcplay.app.memc.MemcSmoothness
import com.memcplay.app.memc.MemcStatus
import com.memcplay.app.memc.MemcTarget
import com.memcplay.app.ui.Palette
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot

enum class Panel { TRACKS, SPEED, MEMC }

private sealed class Hud {
    data class Brightness(val level: Float) : Hud()
    data class Volume(val level: Float) : Hud()
    data class Seek(val target: Double, val delta: Double) : Hud()
    data object HoldSpeed : Hud()
    data class Text(val text: String) : Hud()
}

private val speeds = listOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)

@Composable
fun PlayerScreen(
    controller: PlayerUi,
    title: String,
    subtitleFallback: String,
    inPip: Boolean,
    onClose: () -> Unit,
    onPip: () -> Unit,
    onLoadSubtitle: () -> Unit,
    onRotate: (landscape: Boolean) -> Unit,
    maxRefresh: Float,
    onMemcChanged: () -> Unit,
    onPlayingChanged: () -> Unit = {},
    initialPanel: Panel? = null,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var controlsVisible by remember { mutableStateOf(true) }
    var locked by remember { mutableStateOf(false) }
    var panel by remember { mutableStateOf(initialPanel) }
    var hud by remember { mutableStateOf<Hud?>(null) }
    var skipBadge by remember { mutableStateOf<Boolean?>(null) }
    var scrubbing by remember { mutableStateOf<Double?>(null) }
    var showRemaining by remember { mutableStateOf(true) }
    var landscape by remember { mutableStateOf(true) }
    var hideJob by remember { mutableStateOf<Job?>(null) }
    var hudJob by remember { mutableStateOf<Job?>(null) }
    val isPhone = LocalConfiguration.current.smallestScreenWidthDp < 600

    fun scheduleHide() {
        hideJob?.cancel()
        hideJob = scope.launch {
            delay(3500)
            if (controller.isPlaying && scrubbing == null && panel == null) controlsVisible = false
        }
    }

    fun showHud(value: Hud, autoHide: Boolean = true) {
        hudJob?.cancel()
        hud = value
        if (autoHide) hudJob = scope.launch { delay(800); hud = null }
    }

    LaunchedEffect(Unit) { scheduleHide() }
    LaunchedEffect(controller.isPlaying) { onPlayingChanged(); if (controller.isPlaying) scheduleHide() }
    BackHandler(enabled = panel != null) { panel = null; scheduleHide() }

    if (inPip) return  // Only the video in the small window.

    Box(Modifier.fillMaxSize()) {
        // Touch layer.
        GestureLayer(
            enabled = !locked && panel == null,
            controller = controller,
            onTap = {
                if (panel != null) { panel = null; scheduleHide() }
                else { controlsVisible = !controlsVisible; if (controlsVisible) scheduleHide() }
            },
            onDoubleTap = { forward ->
                controller.skip(if (forward) 10.0 else -10.0)
                skipBadge = forward
                scope.launch { delay(700); skipBadge = null }
            },
            onHold = { began ->
                if (began) {
                    controller.beginHoldSpeed()
                    if (controller.isHoldingSpeed) showHud(Hud.HoldSpeed, autoHide = false)
                } else {
                    controller.endHoldSpeed()
                    if (hud == Hud.HoldSpeed) hud = null
                }
            },
            onPinch = { zoomIn ->
                val mode = if (zoomIn) com.memcplay.app.memc.AspectMode.FILL else com.memcplay.app.memc.AspectMode.FIT
                controller.changeAspect(mode)
                showHud(Hud.Text(mode.label))
            },
            onHud = { value, ended -> showHud(value, autoHide = ended) },
        )

        if (controller.isBuffering && controller.errorMessage == null) {
            CircularProgressIndicator(Modifier.align(Alignment.Center).size(48.dp), color = Color.White, strokeWidth = 4.dp)
        }

        skipBadge?.let { forward ->
            Row(
                Modifier.fillMaxWidth().align(Alignment.Center).padding(horizontal = 70.dp),
                horizontalArrangement = if (forward) Arrangement.End else Arrangement.Start,
            ) {
                Row(Modifier.clip(CircleShape).background(Color.Black.copy(alpha = 0.55f)).padding(horizontal = 18.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Icon(if (forward) Icons.Filled.Forward10 else Icons.Filled.Replay10, null, tint = Color.White)
                    Spacer(Modifier.width(6.dp))
                    Text("10s", color = Color.White, fontWeight = FontWeight.SemiBold)
                }
            }
        }

        hud?.let { HudView(it, Modifier.align(Alignment.TopCenter).padding(top = 24.dp)) }

        AnimatedVisibility(controlsVisible && !locked, enter = fadeIn(), exit = fadeOut()) {
            Controls(
                controller = controller,
                title = title,
                subtitle = controller.memcStatus?.text ?: subtitleFallback,
                subtitleHighlighted = controller.memcStatus != null,
                scrubbing = scrubbing,
                showRemaining = showRemaining,
                isPhone = isPhone,
                onClose = onClose,
                onPip = { onPip(); scheduleHide() },
                onLock = { locked = true; panel = null; scheduleHide() },
                onScrub = { scrubbing = it; hideJob?.cancel() },
                onScrubEnd = { controller.seek(it); scrubbing = null; scheduleHide() },
                onToggleRemaining = { showRemaining = !showRemaining },
                onAny = { scheduleHide() },
                onRotate = { landscape = !landscape; onRotate(landscape); scheduleHide() },
                onPanel = { hideJob?.cancel(); panel = it },
            )
        }

        AnimatedVisibility(controlsVisible && locked, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.align(Alignment.Center)) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    Modifier.size(56.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.18f))
                        .clickable { locked = false; controlsVisible = true; scheduleHide() },
                    contentAlignment = Alignment.Center,
                ) { Icon(Icons.Filled.LockOpen, "Unlock", tint = Color.White) }
                Spacer(Modifier.height(10.dp))
                Text("Screen locked. Tap to unlock.", fontSize = 12.sp, color = Palette.textSecondary)
            }
        }

        // Side panels.
        AnimatedVisibility(panel != null, enter = fadeIn(), exit = fadeOut()) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f))
                .clickable(remember { MutableInteractionSource() }, null) { panel = null; scheduleHide() })
        }
        AnimatedVisibility(
            panel != null,
            modifier = Modifier.align(Alignment.CenterEnd),
            enter = slideInHorizontally { it } + fadeIn(),
            exit = slideOutHorizontally { it } + fadeOut(),
        ) {
            Column(
                Modifier.fillMaxHeight().width(340.dp).background(Palette.surface.copy(alpha = 0.97f))
                    .clickable(remember { MutableInteractionSource() }, null) {}
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.End + WindowInsetsSides.Vertical))
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 20.dp),
            ) {
                when (panel) {
                    Panel.TRACKS -> TracksPanel(controller, onLoadSubtitle)
                    Panel.SPEED -> SpeedPanel(controller)
                    Panel.MEMC -> MemcPanel(controller, maxRefresh, onMemcChanged)
                    null -> {}
                }
            }
        }

        controller.errorMessage?.let { message ->
            ErrorCard(message, Modifier.align(Alignment.Center), onDismiss = { controller.errorMessage = null }, onClose = onClose)
        }
    }
}

// region Gestures

@Composable
private fun GestureLayer(
    enabled: Boolean,
    controller: PlayerUi,
    onTap: () -> Unit,
    onDoubleTap: (forward: Boolean) -> Unit,
    onHold: (began: Boolean) -> Unit,
    onPinch: (zoomIn: Boolean) -> Unit,
    onHud: (Hud, ended: Boolean) -> Unit,
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val audio = remember { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    val slop = LocalViewConfiguration.current.touchSlop
    val enabledState = rememberUpdatedState(enabled)

    Box(
        Modifier.fillMaxSize()
            // Taps, double-taps and press-and-hold.
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { onTap() },
                    onDoubleTap = { if (enabledState.value) onDoubleTap(it.x > size.width / 2) },
                    onLongPress = { if (enabledState.value) onHold(true) },
                    onPress = {
                        tryAwaitRelease()
                        onHold(false)
                    },
                )
            }
            // Swipes (seek, brightness, volume) and pinch.
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (!enabledState.value) return@awaitEachGesture
                    var kind = 0 // 1 seek, 2 brightness, 3 volume, 4 pinch
                    var startLevel = 0f
                    var seekBase = 0.0
                    var lastHud: Hud? = null
                    var pinchStart = 0f
                    var pinchLast = 0f
                    val start = down.position
                    while (true) {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.isEmpty()) break
                        if (pressed.size >= 2) {
                            val d = hypot(pressed[0].position.x - pressed[1].position.x, pressed[0].position.y - pressed[1].position.y)
                            if (kind != 4) { kind = 4; pinchStart = d }
                            pinchLast = d
                            event.changes.forEach { it.consume() }
                            continue
                        }
                        val change = pressed[0]
                        val total = change.position - start
                        if (kind == 0 && hypot(total.x, total.y) > slop * 1.5f) {
                            kind = when {
                                abs(total.x) > abs(total.y) -> 1
                                start.x < size.width / 2 -> 2
                                else -> 3
                            }
                            when (kind) {
                                1 -> seekBase = controller.currentTime
                                2 -> startLevel = currentBrightness(activity)
                                3 -> startLevel = audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() /
                                    audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                            }
                        }
                        if (kind in 1..3) {
                            change.consume()
                            val hud: Hud = when (kind) {
                                1 -> {
                                    // A full-width swipe moves 2 minutes.
                                    val target = (seekBase + total.x / size.width * 120.0)
                                        .coerceIn(0.0, if (controller.duration > 0) controller.duration else seekBase)
                                    Hud.Seek(target, target - seekBase)
                                }
                                2 -> {
                                    val level = (startLevel - total.y / (size.height * 0.8f)).coerceIn(0.01f, 1f)
                                    activity?.window?.let { w -> w.attributes = w.attributes.apply { screenBrightness = level } }
                                    Hud.Brightness(level)
                                }
                                else -> {
                                    val level = (startLevel - total.y / (size.height * 0.8f)).coerceIn(0f, 1f)
                                    val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                                    audio.setStreamVolume(AudioManager.STREAM_MUSIC, Math.round(level * max), 0)
                                    Hud.Volume(level)
                                }
                            }
                            if (kind != 1 || controller.duration > 0) onHud(hud, false)
                            lastHud = hud
                        }
                    }
                    when (kind) {
                        1 -> (lastHud as? Hud.Seek)?.let { controller.seek(it.target); onHud(it, true) }
                        2, 3 -> lastHud?.let { onHud(it, true) }
                        4 -> if (abs(pinchLast - pinchStart) > slop * 2) onPinch(pinchLast > pinchStart)
                    }
                }
            },
    )
}

private fun currentBrightness(activity: Activity?): Float {
    val own = activity?.window?.attributes?.screenBrightness ?: -1f
    if (own >= 0) return own
    return runCatching {
        Settings.System.getInt(activity?.contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 255f
    }.getOrDefault(0.5f)
}

// endregion

// region Controls

@Composable
private fun Controls(
    controller: PlayerUi,
    title: String,
    subtitle: String,
    subtitleHighlighted: Boolean,
    scrubbing: Double?,
    showRemaining: Boolean,
    isPhone: Boolean,
    onClose: () -> Unit,
    onPip: () -> Unit,
    onLock: () -> Unit,
    onScrub: (Double) -> Unit,
    onScrubEnd: (Double) -> Unit,
    onToggleRemaining: () -> Unit,
    onAny: () -> Unit,
    onRotate: () -> Unit,
    onPanel: (Panel) -> Unit,
) {
    Box(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxWidth().height(140.dp).align(Alignment.TopCenter)
            .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.8f), Color.Transparent))))
        Box(Modifier.fillMaxWidth().height(180.dp).align(Alignment.BottomCenter)
            .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.85f)))))

        Column(
            Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 18.dp, vertical = 8.dp),
        ) {
            // Top bar.
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Color.White) }
                Column(Modifier.weight(1f).padding(start = 4.dp)) {
                    Text(title, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 17.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(subtitle, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1,
                        color = if (subtitleHighlighted) Palette.accent else Palette.textSecondary)
                }
                IconButton(onClick = onPip) { Icon(Icons.Filled.PictureInPictureAlt, "Picture-in-Picture", tint = Color.White) }
                IconButton(onClick = onLock) { Icon(Icons.Filled.Lock, "Lock screen", tint = Color.White) }
            }

            Spacer(Modifier.weight(1f))

            // Centre.
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { controller.skip(-10.0); onAny() }, modifier = Modifier.size(64.dp)) {
                    Icon(Icons.Filled.Replay10, "Back 10 seconds", tint = Color.White, modifier = Modifier.size(36.dp))
                }
                Spacer(Modifier.width(56.dp))
                IconButton(onClick = { controller.togglePlay(); onAny() }, modifier = Modifier.size(84.dp)) {
                    Icon(if (controller.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        if (controller.isPlaying) "Pause" else "Play", tint = Color.White, modifier = Modifier.size(56.dp))
                }
                Spacer(Modifier.width(56.dp))
                IconButton(onClick = { controller.skip(10.0); onAny() }, modifier = Modifier.size(64.dp)) {
                    Icon(Icons.Filled.Forward10, "Forward 10 seconds", tint = Color.White, modifier = Modifier.size(36.dp))
                }
            }

            Spacer(Modifier.weight(1f))

            // Bottom bar.
            val time = scrubbing ?: controller.currentTime
            if (controller.duration > 0) {
                if (scrubbing != null) {
                    Text(formatTime(scrubbing), color = Color.White, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace,
                        modifier = Modifier.align(Alignment.CenterHorizontally).clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.6f)).padding(horizontal = 10.dp, vertical = 4.dp))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(formatTime(time), color = Color.White, fontSize = 12.sp, fontFamily = FontFamily.Monospace,
                        modifier = Modifier.widthIn(min = 48.dp))
                    SeekBar(time, controller.duration, onScrub, onScrubEnd, Modifier.weight(1f).padding(horizontal = 10.dp))
                    Text(
                        if (showRemaining) "-" + formatTime(maxOf(controller.duration - time, 0.0)) else formatTime(controller.duration),
                        color = Color.White, fontSize = 12.sp, fontFamily = FontFamily.Monospace,
                        modifier = Modifier.widthIn(min = 54.dp).clickable { onToggleRemaining() },
                    )
                }
            } else if (!controller.isBuffering) {
                Text("LIVE", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Black,
                    modifier = Modifier.clip(CircleShape).background(Color.Red).padding(horizontal = 8.dp, vertical = 3.dp))
            }
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Chip(aspectIcon(controller.aspect), controller.aspect.label) {
                    controller.changeAspect(controller.aspect.next); onAny()
                }
                if (isPhone) Chip(Icons.Filled.ScreenRotation, "Rotate", onClick = onRotate)
                Spacer(Modifier.weight(1f))
                Chip(Icons.Outlined.Subtitles, "Subtitles & audio") { onPanel(Panel.TRACKS) }
                Chip(Icons.Outlined.Speed, speedLabel(controller.rate)) { onPanel(Panel.SPEED) }
                val memcOn = controller.memcTarget != MemcTarget.ORIGINAL
                Chip(Icons.Filled.AutoAwesome, if (memcOn) controller.memcTarget.label else "MEMC", highlighted = memcOn) {
                    onPanel(Panel.MEMC)
                }
            }
        }
    }
}

private fun aspectIcon(mode: com.memcplay.app.memc.AspectMode): ImageVector = when (mode) {
    com.memcplay.app.memc.AspectMode.FIT -> Icons.Filled.FitScreen
    com.memcplay.app.memc.AspectMode.FILL -> Icons.Filled.ZoomOutMap
    com.memcplay.app.memc.AspectMode.STRETCH -> Icons.Filled.AspectRatio
}

private fun speedLabel(speed: Float): String =
    if (speed == speed.toInt().toFloat()) "${speed.toInt()}x" else "${speed}x".replace(".0x", "x")

@Composable
private fun Chip(icon: ImageVector, label: String, highlighted: Boolean = false, onClick: () -> Unit) {
    Row(
        Modifier.clip(CircleShape)
            .then(if (highlighted) Modifier.background(Palette.gradient) else Modifier.background(Color.White.copy(alpha = 0.14f)))
            .clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = Color.White, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(6.dp))
        Text(label, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
private fun SeekBar(value: Double, duration: Double, onChange: (Double) -> Unit, onEnd: (Double) -> Unit, modifier: Modifier) {
    var dragging by remember { mutableStateOf(false) }
    val fraction = if (duration > 0) (value / duration).coerceIn(0.0, 1.0).toFloat() else 0f
    Box(
        modifier.height(30.dp)
            .pointerInput(duration) {
                detectTapGestures { offset -> onEnd((offset.x / size.width).coerceIn(0f, 1f) * duration) }
            }
            .pointerInput(duration) {
                detectHorizontalDragGestures(
                    onDragStart = { dragging = true; onChange((it.x / size.width).coerceIn(0f, 1f) * duration) },
                    onDragEnd = { dragging = false },
                    onDragCancel = { dragging = false },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        onChange((change.position.x / size.width).coerceIn(0f, 1f) * duration)
                    },
                )
            },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val bar = if (dragging) 6.dp.toPx() else 4.dp.toPx()
            val knob = if (dragging) 9.dp.toPx() else 6.5.dp.toPx()
            val y = size.height / 2
            drawRoundRect(Color.White.copy(alpha = 0.22f), Offset(0f, y - bar / 2), Size(size.width, bar), CornerRadius(bar / 2))
            drawRoundRect(Palette.accent, Offset(0f, y - bar / 2), Size(size.width * fraction, bar), CornerRadius(bar / 2))
            drawCircle(Color.White, knob, Offset(size.width * fraction, y))
        }
    }
    // When a drag ends, seek to where it stopped.
    var wasDragging by remember { mutableStateOf(false) }
    LaunchedEffect(dragging) {
        if (wasDragging && !dragging) onEnd(value)
        wasDragging = dragging
    }
}

@Composable
private fun HudView(hud: Hud, modifier: Modifier) {
    Row(
        modifier.clip(CircleShape).background(Color.Black.copy(alpha = 0.65f)).padding(horizontal = 18.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when (hud) {
            is Hud.Brightness -> LevelHud(Icons.Filled.LightMode, hud.level)
            is Hud.Volume -> LevelHud(if (hud.level == 0f) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp, hud.level)
            is Hud.Seek -> Text(
                "${if (hud.delta >= 0) "+" else "-"}${formatTime(abs(hud.delta))}  ·  ${formatTime(hud.target)}",
                color = Color.White, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace,
            )
            Hud.HoldSpeed -> {
                Icon(Icons.Filled.FastForward, null, tint = Color.White)
                Spacer(Modifier.width(6.dp))
                Text("2x", color = Color.White, fontWeight = FontWeight.SemiBold)
            }
            is Hud.Text -> Text(hud.text, color = Color.White, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun LevelHud(icon: ImageVector, level: Float) {
    Icon(icon, null, tint = Color.White, modifier = Modifier.size(22.dp))
    Spacer(Modifier.width(12.dp))
    Box(Modifier.width(140.dp).height(5.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.25f))) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(level.coerceIn(0f, 1f)).background(Color.White))
    }
}

@Composable
private fun ErrorCard(message: String, modifier: Modifier, onDismiss: () -> Unit, onClose: () -> Unit) {
    Column(
        modifier.padding(32.dp).widthIn(max = 460.dp).clip(RoundedCornerShape(20.dp)).background(Palette.surface).padding(28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(Icons.Filled.Warning, null, tint = Palette.accent, modifier = Modifier.size(40.dp))
        Spacer(Modifier.height(12.dp))
        Text("Something went wrong", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
        Spacer(Modifier.height(8.dp))
        Text(message, color = Palette.textSecondary, fontSize = 14.sp)
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = onDismiss) { Text("Dismiss") }
            Button(onClick = onClose) { Text("Close player") }
        }
    }
}

// endregion

// region Panels

@Composable
private fun PanelHeader(text: String) {
    Text(text, fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.2.sp, color = Palette.textSecondary,
        modifier = Modifier.padding(top = 10.dp, bottom = 4.dp))
}

@Composable
private fun PanelRow(title: String, selected: Boolean, detail: String? = null, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
            .background(if (selected) Palette.surfaceHighlight else Color.Transparent)
            .clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = Color.White, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
            if (detail != null) Text(detail, color = Palette.textSecondary, fontSize = 12.sp)
        }
        if (selected) Icon(Icons.Filled.Check, null, tint = Palette.accent)
    }
}

@Composable
private fun TracksPanel(c: PlayerUi, onLoadSubtitle: () -> Unit) {
    PanelHeader("SUBTITLES")
    PanelRow("Off", selected = c.selectedSubtitle < 0) { c.selectSubtitle(-1) }
    c.subtitleTracks.forEach { t -> PanelRow(t.name, selected = c.selectedSubtitle == t.id) { c.selectSubtitle(t.id) } }
    if (c.selectedSubtitle >= 0) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Delay", color = Color.White, modifier = Modifier.weight(1f))
            StepButton(Icons.Filled.Remove) { c.adjustSubtitleDelay(-0.5) }
            Text(String.format(Locale.ROOT, "%+.1f s", c.subtitleDelay), color = Color.White, fontFamily = FontFamily.Monospace,
                modifier = Modifier.width(72.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            StepButton(Icons.Filled.Add) { c.adjustSubtitleDelay(0.5) }
        }
    }
    Row(Modifier.clickable(onClick = onLoadSubtitle).padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.AutoMirrored.Outlined.NoteAdd, null, tint = Palette.accent)
        Spacer(Modifier.width(8.dp))
        Text(c.externalSubtitleName?.let { "Loaded: $it" } ?: "Load subtitle file (.srt, .vtt, .ass)",
            color = Palette.accent, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
    }

    PanelHeader("AUDIO")
    if (c.audioTracks.isEmpty()) PanelRow("Default", selected = true) {}
    c.audioTracks.forEach { t -> PanelRow(t.name, selected = c.selectedAudio == t.id) { c.selectAudio(t.id) } }

    PanelHeader("SOUND")
    listOf(100, 150, 200).forEach { level ->
        PanelRow(if (level == 100) "Normal volume" else "Boost $level%", selected = c.volumeBoost == level) { c.changeVolumeBoost(level) }
    }
}

@Composable
private fun StepButton(icon: ImageVector, onClick: () -> Unit) {
    Box(Modifier.size(32.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.14f)).clickable(onClick = onClick),
        contentAlignment = Alignment.Center) { Icon(icon, null, tint = Color.White, modifier = Modifier.size(18.dp)) }
}

@Composable
private fun SpeedPanel(c: PlayerUi) {
    PanelHeader("PLAYBACK SPEED")
    speeds.forEach { s -> PanelRow(if (s == 1f) "Normal" else speedLabel(s), selected = s == c.rate) { c.changeRate(s) } }
    Text("Tip: press and hold on the video to play at 2x.", fontSize = 12.sp, color = Palette.textSecondary,
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
}

@Composable
private fun MemcPanel(c: PlayerUi, maxRefresh: Float, onChanged: () -> Unit) {
    PanelHeader("SMOOTH MOTION (MEMC)")
    // Only rates this screen can actually show.
    MemcTarget.entries.filter { it.fps <= maxRefresh + 1f }.forEach { t ->
        PanelRow(t.label, selected = t == c.memcTarget) { c.changeMemcTarget(t); onChanged() }
    }
    if (c.memcTarget != MemcTarget.ORIGINAL) {
        PanelHeader("ENGINE")
        com.memcplay.app.memc.MemcEngine.entries.forEach { e ->
            PanelRow(e.label, selected = e == c.memcEngine, detail = e.detail) { c.changeMemcEngine(e) }
        }
        PanelHeader("SMOOTHNESS")
        MemcSmoothness.entries.forEach { s ->
            PanelRow(s.label, selected = s == c.memcSmoothness) { c.changeMemcSmoothness(s); onChanged() }
        }
    }
    c.memcStatus?.let { status ->
        Text(status.text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Palette.accent,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
        if (status.state == MemcStatus.State.RUNNING && status.width > 0) {
            Text("Processing at ${status.width}×${status.height}", fontSize = 11.sp, color = Color.White.copy(alpha = 0.55f),
                modifier = Modifier.padding(horizontal = 12.dp))
        }
        if (status.state == MemcStatus.State.RUNNING && status.aiWidth > 0) {
            Text(
                "AI motion at ${status.aiWidth}×${status.aiHeight}, ~${status.aiMillis} ms per frame pair. " +
                    "${status.aiShare}% of new frames come from RIFE; the fast engine fills in the rest.",
                fontSize = 11.sp, color = Color.White.copy(alpha = 0.55f),
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
            )
        }
    }
    Text(
        "MEMC creates new in-between frames on the GPU, for example 24 → 120 fps. It uses more battery " +
            "and makes the device warmer; it lowers its detail or pauses by itself if needed.",
        fontSize = 11.sp, color = Color.White.copy(alpha = 0.55f), modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
    )
    Text("${DeviceProfile.summary} · up to ${Math.round(maxRefresh)} Hz", fontSize = 11.sp,
        color = Color.White.copy(alpha = 0.4f), modifier = Modifier.padding(horizontal = 12.dp))
}

// endregion
