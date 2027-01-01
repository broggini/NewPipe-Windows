/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import java.awt.Point
import java.awt.Toolkit
import java.awt.image.BufferedImage
import kotlinx.coroutines.delay
import net.newpipe.desktop.player.PlayerState
import net.newpipe.desktop.player.Repeat
import net.newpipe.desktop.player.VideoFrames
import newpipe.desktopapp.generated.resources.Res
import newpipe.desktopapp.generated.resources.ic_close
import newpipe.desktopapp.generated.resources.ic_fullscreen
import newpipe.desktopapp.generated.resources.ic_fullscreen_exit
import newpipe.desktopapp.generated.resources.ic_headset
import newpipe.desktopapp.generated.resources.ic_next
import newpipe.desktopapp.generated.resources.ic_pause
import newpipe.desktopapp.generated.resources.ic_play_arrow
import newpipe.desktopapp.generated.resources.ic_previous
import newpipe.desktopapp.generated.resources.ic_repeat
import newpipe.desktopapp.generated.resources.ic_replay
import newpipe.desktopapp.generated.resources.ic_subtitles
import newpipe.desktopapp.generated.resources.ic_volume_off
import newpipe.desktopapp.generated.resources.ic_volume_up
import org.jetbrains.skia.FilterMipmap
import org.jetbrains.skia.FilterMode
import org.jetbrains.skia.Image
import org.jetbrains.skia.MipmapMode
import org.jetbrains.skia.Rect

private const val CONTROLS_TIMEOUT_MS = 2500L
private const val DOUBLE_CLICK_MS = 400L
private const val VOLUME_STEP = 5
private val SPEEDS = listOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f)

const val VLC_URL = "https://www.videolan.org/vlc/"

private val NO_CURSOR = PointerIcon(
    Toolkit.getDefaultToolkit().createCustomCursor(
        BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB),
        Point(0, 0),
        "none"
    )
)

/** Draws the current picture, as large as possible. */
@Composable
fun VideoSurface(frames: VideoFrames, modifier: Modifier = Modifier) {
    val number = frames.number.collectAsState()
    val aspectRatio = frames.aspectRatio.collectAsState()
    Canvas(modifier) {
        // Read here and not above, so that a new frame only means to draw again
        if (number.value == 0L) return@Canvas
        val image = frames.read { bitmap -> if (bitmap.isEmpty) null else Image.makeFromBitmap(bitmap) }
            ?: return@Canvas
        val ratio = aspectRatio.value ?: (image.width.toFloat() / image.height)
        val width = minOf(size.width, size.height * ratio)
        val height = width / ratio
        val left = (size.width - width) / 2
        val top = (size.height - height) / 2
        val mipmaps = if (width < image.width / 2f) MipmapMode.LINEAR else MipmapMode.NONE
        drawIntoCanvas { canvas ->
            canvas.skiaCanvas.drawImageRect(
                image,
                Rect.makeWH(image.width.toFloat(), image.height.toFloat()),
                Rect.makeXYWH(left, top, width, height),
                FilterMipmap(FilterMode.LINEAR, mipmaps),
                null,
                true
            )
        }
        image.close()
    }
}

/** The video with its controls on top of it. */
@Composable
fun PlayerView(modifier: Modifier = Modifier) {
    val app = LocalApp.current
    val player = app.player
    val state by player.state.collectAsState()
    var activity by remember { mutableIntStateOf(0) }
    var visible by remember { mutableStateOf(true) }
    var openMenus by remember { mutableIntStateOf(0) }
    var lastClick by remember { mutableLongStateOf(0L) }

    LaunchedEffect(activity, state.playing, openMenus) {
        visible = true
        if (state.playing && openMenus == 0) {
            delay(CONTROLS_TIMEOUT_MS)
            visible = false
        }
    }

    Box(
        modifier.background(Color.Black)
            .onPointerEvent(PointerEventType.Move) { activity++ }
            .onPointerEvent(PointerEventType.Scroll) { event ->
                if (app.fullscreen) {
                    activity++
                    val up = event.changes.first().scrollDelta.y < 0
                    player.setVolume(player.state.value.volume + if (up) VOLUME_STEP else -VOLUME_STEP)
                }
            }
            .pointerHoverIcon(if (visible) PointerIcon.Default else NO_CURSOR)
            .focusProperties { canFocus = false }
            .clickable(remember { MutableInteractionSource() }, indication = null) {
                // Reacts at once; the second click of a double click undoes what the first one did
                val now = System.currentTimeMillis()
                player.togglePlaying()
                if (now - lastClick < DOUBLE_CLICK_MS) {
                    app.fullscreen = !app.fullscreen
                    lastClick = 0
                } else {
                    lastClick = now
                }
            },
        Alignment.Center
    ) {
        val video = state.current
        val frames = player.frames
        if (state.audioOnly || state.info == null || video?.isAudio == true) {
            AsyncImage(video?.thumbnailUrl, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit, alpha = 0.6f)
        }
        if (frames != null && !state.audioOnly) VideoSurface(frames, Modifier.fillMaxSize())

        CompositionLocalProvider(LocalContentColor provides Color.White) {
            val error = state.error
            when {
                !player.isAvailable -> PlayerMessage(
                    "NewPipe needs VLC media player (64-bit) to play videos. It is free. " +
                        "Please install it and start NewPipe again.",
                    "Get VLC"
                ) { app.openInBrowser(VLC_URL) }

                error != null -> PlayerMessage(error, "Try again", player::retry)
                state.buffering -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = Color.White)
                    if (state.usesYtDlp && !state.playing) {
                        Text("Trying it with yt-dlp…", Modifier.padding(top = 12.dp))
                    }
                }
            }
            if (player.isAvailable) {
                AnimatedVisibility(
                    visible,
                    Modifier.align(Alignment.BottomCenter),
                    enter = fadeIn(),
                    exit = fadeOut()
                ) {
                    Controls(state) { opened -> openMenus += if (opened) 1 else -1 }
                }
                AnimatedVisibility(
                    visible && app.fullscreen,
                    Modifier.align(Alignment.TopCenter),
                    enter = fadeIn(),
                    exit = fadeOut()
                ) {
                    Text(
                        video?.title.orEmpty(),
                        Modifier.fillMaxWidth()
                            .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.7f), Color.Transparent)))
                            .padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 40.dp),
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun PlayerMessage(text: String, action: String, onAction: () -> Unit) = Column(
    Modifier.background(Color.Black.copy(alpha = 0.7f), MaterialTheme.shapes.medium).padding(24.dp),
    Arrangement.spacedBy(16.dp),
    Alignment.CenterHorizontally
) {
    Text(text, Modifier.width(420.dp), textAlign = TextAlign.Center)
    Button(onAction) { Text(action) }
}

@Composable
private fun Controls(state: PlayerState, onMenu: (opened: Boolean) -> Unit) {
    val app = LocalApp.current
    val player = app.player
    val isLive = state.current?.isLive == true
    BoxWithConstraints { // The row with all buttons does not fit into a narrow player
        val isNarrow = maxWidth < 640.dp
        Column(
            Modifier.fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.8f))))
                // A click between two buttons should not pause the video
                .clickable(remember { MutableInteractionSource() }, indication = null) {}
                .padding(start = 12.dp, end = 12.dp, top = 32.dp, bottom = 4.dp)
        ) {
            if (!isLive) PositionSlider(Modifier.fillMaxWidth().padding(horizontal = 8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconAction(Res.drawable.ic_previous, "Previous (P)") { player.previous() }
                PlayButton(state)
                IconAction(Res.drawable.ic_next, "Next (N)", enabled = state.hasNext) { player.next() }
                IconAction(
                    if (state.muted || state.volume == 0) Res.drawable.ic_volume_off else Res.drawable.ic_volume_up,
                    "Mute (M)"
                ) { player.toggleMuted() }
                if (!isNarrow) {
                    ThinSlider(
                        if (state.muted) 0f else state.volume / 100f,
                        { player.setVolume((it * 100).toInt()) },
                        Modifier.width(88.dp)
                    )
                    Spacer(Modifier.width(12.dp))
                }
                if (isLive) {
                    Text("LIVE", style = MaterialTheme.typography.labelLarge)
                } else {
                    val position by player.position.collectAsState()
                    Text(
                        "${formatTime(position / 1000)} / ${formatTime(state.duration / 1000)}",
                        style = MaterialTheme.typography.labelLarge
                    )
                }
                Spacer(Modifier.weight(1f))
                ControlMenus(state, onMenu)
                IconAction(
                    if (app.fullscreen) Res.drawable.ic_fullscreen_exit else Res.drawable.ic_fullscreen,
                    "Fullscreen (F)"
                ) { app.fullscreen = !app.fullscreen }
            }
        }
    }
}

@Composable
private fun ControlMenus(state: PlayerState, onMenu: (opened: Boolean) -> Unit) {
    val player = LocalApp.current.player
    val info = state.info
    val subtitles = info?.subtitles.orEmpty()
    if (subtitles.isNotEmpty() && !state.audioOnly) {
        ControlMenu(
            { open ->
                IconAction(
                    Res.drawable.ic_subtitles,
                    "Subtitles",
                    tint = if (state.subtitle != null) MaterialTheme.colorScheme.inversePrimary else Color.White,
                    onClick = open
                )
            },
            onMenu
        ) {
            listOf(MenuEntry(checked("Off", state.subtitle == null)) { player.setSubtitle(null) }) +
                subtitles.map {
                    val name = it.displayLanguageName + if (it.isAutoGenerated) " (automatic)" else ""
                    MenuEntry(checked(name, it === state.subtitle)) { player.setSubtitle(it) }
                }
        }
    }
    val label = @Composable { text: String, open: () -> Unit ->
        TextButton(open) { Text(text, color = Color.White) }
    }
    ControlMenu({ label(speedLabel(state.speed), it) }, onMenu) {
        SPEEDS.map { MenuEntry(checked(speedLabel(it), it == state.speed)) { player.setSpeed(it) } }
    }
    val qualities = state.qualities
    if (qualities.isNotEmpty() && !state.audioOnly) {
        ControlMenu({ label(state.quality?.label ?: "…", it) }, onMenu) {
            qualities.map {
                MenuEntry(checked(it.label, it.label == state.quality?.label)) { player.setMaxHeight(it.height) }
            }
        }
    }
    IconAction(
        Res.drawable.ic_headset,
        "Audio only",
        tint = if (state.audioOnly) MaterialTheme.colorScheme.inversePrimary else Color.White
    ) { player.setAudioOnly(!state.audioOnly) }
    RepeatButton(state.repeat, Color.White, MaterialTheme.colorScheme.inversePrimary)
}

@Composable
private fun ControlMenu(
    button: @Composable (open: () -> Unit) -> Unit,
    onMenu: (opened: Boolean) -> Unit,
    entries: () -> List<MenuEntry>
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        button {
            expanded = true
            onMenu(true)
        }
        if (expanded) {
            EntriesMenu(true, entries()) {
                expanded = false
                onMenu(false)
            }
        }
    }
}

private fun checked(text: String, selected: Boolean) = if (selected) "✓  $text" else text

private fun speedLabel(speed: Float) = "${speed.toBigDecimal().stripTrailingZeros().toPlainString()}×"

@Composable
fun PlayButton(state: PlayerState) {
    val player = LocalApp.current.player
    when {
        state.finished -> IconAction(Res.drawable.ic_replay, "Play again") { player.togglePlaying() }
        state.playing -> IconAction(Res.drawable.ic_pause, "Pause (Space)") { player.togglePlaying() }
        else -> IconAction(Res.drawable.ic_play_arrow, "Play (Space)") { player.togglePlaying() }
    }
}

@Composable
fun RepeatButton(repeat: Repeat, color: Color, activeColor: Color) {
    val player = LocalApp.current.player
    Box(contentAlignment = Alignment.Center) {
        IconAction(
            Res.drawable.ic_repeat,
            when (repeat) {
                Repeat.OFF -> "Repeat"
                Repeat.ALL -> "Repeating the queue"
                Repeat.ONE -> "Repeating this video"
            },
            tint = if (repeat == Repeat.OFF) color else activeColor
        ) { player.cycleRepeat() }
        if (repeat == Repeat.ONE) {
            Text("1", color = activeColor, style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
fun PositionSlider(modifier: Modifier = Modifier) {
    val player = LocalApp.current.player
    val state by player.state.collectAsState()
    val position by player.position.collectAsState()
    var dragged by remember { mutableStateOf(false) }
    var target by remember { mutableFloatStateOf(0f) }
    val duration = state.duration
    ThinSlider(
        when {
            dragged -> target
            duration <= 0 -> 0f
            else -> position.toFloat() / duration
        },
        {
            dragged = true
            target = it
        },
        modifier,
        // Only when the button is released, because every jump has to load something
        onFinished = {
            player.seekTo((target * duration).toLong())
            dragged = false
        }
    )
}

@Composable
private fun ThinSlider(
    value: Float,
    onChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    height: Dp = 20.dp,
    onFinished: (() -> Unit)? = null
) {
    val color = Color(0xFFE53935)
    Slider(
        value.coerceIn(0f, 1f),
        onChange,
        modifier.height(height),
        onValueChangeFinished = onFinished,
        thumb = { Box(Modifier.size(12.dp).clip(CircleShape).background(color)) },
        track = { slider ->
            SliderDefaults.Track(
                slider,
                Modifier.height(4.dp),
                colors = SliderDefaults.colors(
                    activeTrackColor = color,
                    inactiveTrackColor = LocalContentColor.current.copy(alpha = 0.3f)
                ),
                drawStopIndicator = null,
                thumbTrackGapSize = 0.dp
            )
        }
    )
}

/** Shown at the bottom of all screens except for the one with the player itself. */
@Composable
fun MiniPlayer() {
    val app = LocalApp.current
    val player = app.player
    val state by player.state.collectAsState()
    val video = state.current ?: return
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerHigh)) {
        if (!video.isLive) PositionSlider(Modifier.fillMaxWidth().padding(horizontal = 12.dp))
        Row(
            Modifier.fillMaxWidth().clickable { app.navigator.open(Screen.Watch) }
                .padding(start = 12.dp, end = 12.dp, bottom = 8.dp),
            Arrangement.spacedBy(12.dp),
            Alignment.CenterVertically
        ) {
            Thumbnail(video.thumbnailUrl, Modifier.width(112.dp)) {
                val frames = player.frames
                if (frames != null && !state.audioOnly) VideoSurface(frames, Modifier.fillMaxSize())
            }
            Column(Modifier.weight(1f)) {
                Text(
                    video.title,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    state.error ?: video.uploader,
                    color = if (state.error != null) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (state.buffering) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
            IconAction(Res.drawable.ic_previous, "Previous (P)") { player.previous() }
            PlayButton(state)
            IconAction(Res.drawable.ic_next, "Next (N)", enabled = state.hasNext) { player.next() }
            IconAction(Res.drawable.ic_close, "Close player") { player.close() }
        }
    }
}
