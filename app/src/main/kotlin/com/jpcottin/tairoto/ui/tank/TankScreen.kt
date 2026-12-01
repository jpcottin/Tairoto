package com.jpcottin.tairoto.ui.tank

import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.layout.width
import com.jpcottin.tairoto.ui.share.ArrangeOverlay
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.ui.geometry.Rect

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.AndroidExternalSurface
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.ZoomIn
import androidx.compose.material.icons.outlined.ZoomOut
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.jpcottin.tairoto.engine.EngineStats
import com.jpcottin.tairoto.ui.share.SharePill
import com.jpcottin.tairoto.ui.theme.TairotoTheme
import com.jpcottin.tairoto.ui.theme.GlassBorder
import com.jpcottin.tairoto.ui.theme.Ocean
import com.jpcottin.tairoto.ui.theme.StatsText
import com.jpcottin.tairoto.world.QualityTier
import com.jpcottin.tairoto.world.ScreenMm
import com.jpcottin.tairoto.world.Vec2
import kotlinx.coroutines.delay
import java.util.Locale

object TankTags {
    const val SURFACE = "tank_surface"
    const val GESTURES = "tank_gestures"
    const val CURSOR = "tank_cursor"
    const val TITLE = "tank_title"
    const val COUNT = "tank_count"
    const val ADD = "tank_add"
    const val SETTINGS = "tank_settings"
    const val HINT = "tank_hint"
    const val STATS = "tank_stats"
    const val ZOOM = "tank_zoom"
    const val ZOOM_IN = "tank_zoom_in"
    const val ZOOM_OUT = "tank_zoom_out"
    const val UNSUPPORTED = "tank_unsupported"
    const val ARRANGE_HINT = "tank_arrange_hint"
}

@Composable
fun TankScreen(
    viewModel: TankViewModel,
    state: TankUiState,
    onOpenSettings: () -> Unit,
    onOpenSpecies: () -> Unit,
    onOpenDecor: () -> Unit = {},
    onOpenShare: () -> Unit = {},
) {
    val vm by rememberUpdatedState(viewModel)
    val handler = remember {
        object : TankGestureHandler {
            override fun onTap(at: Vec2) = vm.tap(at)
            override fun onPan(delta: Vec2) = vm.pan(delta)
            override fun onZoom(focus: Vec2, factor: Float) = vm.zoom(focus, factor)
            override fun onSprinkle(at: Vec2, first: Boolean) = vm.sprinkle(at, first)
            override fun onSprinkleEnd() = vm.endSprinkle()
            override fun onLongPress(at: Vec2) = vm.dropPellet(at)
            override fun onDragStart(at: Vec2): Boolean = vm.beginDrag(at)
            override fun onDrag(at: Vec2) = vm.drag(at)
            override fun onRotate(radians: Float) = vm.rotateSelected(radians)
            override fun onGestureEnd() = vm.finishGesture()
            override fun onStrokeStart(start: Vec2, toward: Vec2, atMs: Long) = vm.strokeStart(start, toward, atMs)
            override fun onStrokeEnd(from: Vec2, end: Vec2, atMs: Long) = vm.strokeEnd(from, end, atMs)
            override fun onDown() = vm.touched()
        }
    }
    val actions = remember {
        object : EditActions {
            override fun done() = vm.setEditing(false)
            override fun undo() = vm.undo()
            override fun redo() = vm.redo()
            override fun tool(tool: EditTool) = vm.setTool(tool)
            override fun add() = onOpenDecor()
            override fun turn() = vm.turnSelected()
            override fun remove() = vm.removeSelected()
        }
    }
    // The lagoon is watched, not touched: the screen stays on while it shows. Turning off
    // would stop the app, which leaves a shared lagoon (and ends it, on the host).
    val view = LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    val context = LocalContext.current
    val metrics = context.resources.displayMetrics
    // A television is seen from across the room: its lagoon is drawn larger than life (ScreenMm.TELEVISION_WIDTH_MM).
    val television = remember(context) { context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK) }
    fun dpi(w: Int, h: Int, d: Float) = if (television) ScreenMm.televisionDpi(w, h) else d
    val remote = remember { RemoteState() }
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val remoteActions = remember {
        object : RemoteActions {
            override fun tap(at: Vec2) = vm.tap(at)
            override fun pellet(at: Vec2) = vm.dropPellet(at)
            override fun sprinkle(at: Vec2) {
                vm.sprinkle(at, true)
                vm.endSprinkle()
            }
            override fun pan(delta: Vec2) = vm.pan(delta)
            override fun zoom(at: Vec2, factor: Float) = vm.zoom(at, factor)
        }
    }
    // On a TV the water has the remote's keys from the start.
    androidx.compose.runtime.LaunchedEffect(television) { if (television) runCatching { remote.focus.requestFocus() } }
    val edgeBandPx = with(androidx.compose.ui.platform.LocalDensity.current) { 48.dp.toPx() }
    val edgeTallPx = with(androidx.compose.ui.platform.LocalDensity.current) { 200.dp.toPx() }

    Box(
        Modifier
            .fillMaxSize()
            .background(Ocean.Deep)
            // A key pressed is a touch too: on a TV the faded buttons come back with the remote.
            .onPreviewKeyEvent {
                vm.touched()
                false
            },
    ) {
        AndroidExternalSurface(Modifier.fillMaxSize().testTag(TankTags.SURFACE)) {
            onSurface { surface, width, height ->
                vm.onSurface(surface, width, height, dpi(width, height, metrics.xdpi), dpi(width, height, metrics.ydpi))
                surface.onChanged { w, h -> vm.onSurfaceSize(w, h, dpi(w, h, metrics.xdpi), dpi(w, h, metrics.ydpi)) }
                surface.onDestroyed { vm.onSurfaceGone() }
            }
        }
        // Gestures on a layer of their own: the SurfaceView underneath keeps its touches otherwise.
        Box(
            Modifier
                .fillMaxSize()
                .testTag(TankTags.GESTURES)
                .semantics {
                    contentDescription = if (state.edit.active) {
                        "The lagoon, being arranged. Tap a decoration to select it, drag it to move it; with the net, tap a creature."
                    } else {
                        "The lagoon. Tap the water; drag a finger to sprinkle food; hold for a pellet; pinch with two fingers to explore."
                    }
                }
                .then(if (state.share.arranging) Modifier.swipeEdgesForTheApp(edgeBandPx, edgeTallPx) else Modifier)
                .tankGestures(handler)
                .remoteControl(remote, remoteActions, focusManager),
        )
        RemoteCursorRing(remote)
        SelectionRing(state.edit.selection)
        NetSweepEffect(state.edit.sweep)
        if (state.share.arranging && state.share.phase == SharePhase.SHARED) {
            ArrangeOverlay(state.share, onDone = { vm.setArranging(false) })
        } else if (state.edit.active) {
            EditOverlay(
                state.edit, actions,
                Modifier
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(14.dp)
                    // As from the buttons: Down past the bar goes back to the water, to net or pick.
                    .onKeyEvent { e ->
                        if (e.type == KeyEventType.KeyDown && e.key == Key.DirectionDown && !focusManager.moveFocus(FocusDirection.Down)) {
                            runCatching { remote.focus.requestFocus() }
                            true
                        } else {
                            false
                        }
                    },
            )
        } else {
            // Shared and left alone, the buttons fade: the picture runs on across the screens without them.
            val hud = androidx.compose.animation.core.animateFloatAsState(if (state.hudHidden) 0f else 1f, androidx.compose.animation.core.tween(700), label = "hud")
            // The fade itself is read only in the layer; composition only asks whether anything shows.
            val shown by remember { androidx.compose.runtime.derivedStateOf { hud.value > 0f } }
            if (shown) TankHud(
                modifier = Modifier
                    .graphicsLayer { alpha = hud.value }
                    // Down past the last button goes back to the water (it fills the screen, so no button lies "below").
                    .onKeyEvent { e ->
                        if (e.type == KeyEventType.KeyDown && e.key == Key.DirectionDown && !focusManager.moveFocus(FocusDirection.Down)) {
                            runCatching { remote.focus.requestFocus() }
                            true
                        } else {
                            false
                        }
                    },
                state = state,
                keysHint = television || remote.at != null,
                television = television,
                // A TV remote has no + or -: the buttons zoom about the cursor, or the middle of the screen.
                onZoom = { factor ->
                    val at = remote.at ?: Vec2(remote.size.width / 2f, remote.size.height / 2f)
                    vm.zoom(at, factor)
                },
                onAdd = onOpenSpecies,
                onSettings = onOpenSettings,
                onArrange = { vm.setEditing(true) },
                onShare = onOpenShare,
                onArrangeScreens = {
                    vm.dismissArrangeHint()
                    vm.setArranging(true)
                },
            )
        }
    }
}

/**
 * While the screens are arranged, a finger coming on over the left or right
 * edge is the app's, not the system's back gesture (which gives an app up to
 * 200 dp of each side, so: the middle of each side).
 */
private fun Modifier.swipeEdgesForTheApp(bandPx: Float, tallPx: Float): Modifier {
    fun side(left: Boolean) = { coords: androidx.compose.ui.layout.LayoutCoordinates ->
        val w = coords.size.width.toFloat()
        val h = coords.size.height.toFloat()
        val tall = minOf(h, tallPx)
        val top = (h - tall) / 2f
        if (left) Rect(0f, top, bandPx, top + tall) else Rect(w - bandPx, top, w, top + tall)
    }
    return systemGestureExclusion(side(true)).systemGestureExclusion(side(false))
}

@Composable
fun TankHud(
    state: TankUiState,
    onAdd: () -> Unit,
    onSettings: () -> Unit,
    modifier: Modifier = Modifier,
    /** The lagoon is driven by keys (a TV, or the water has had them): the hint is about the keys. */
    keysHint: Boolean = false,
    /** On a TV: zoom buttons in the bar, for a remote with no keys to zoom with, and a hint about them. */
    television: Boolean = false,
    onZoom: (factor: Float) -> Unit = {},
    onArrange: () -> Unit = {},
    onShare: () -> Unit = {},
    onArrangeScreens: () -> Unit = {},
) {
    Box(modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(14.dp)) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                Box(Modifier.weight(1f)) { TitlePill(state.total) }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (television) {
                        GlassIconButton({ onZoom(1f / HUD_ZOOM_STEP) }, "Zoom out", TankTags.ZOOM_OUT) {
                            Icon(Icons.Outlined.ZoomOut, null, Modifier.size(24.dp), tint = Ocean.Foam)
                        }
                        GlassIconButton({ onZoom(HUD_ZOOM_STEP) }, "Zoom in", TankTags.ZOOM_IN) {
                            Icon(Icons.Outlined.ZoomIn, null, Modifier.size(24.dp), tint = Ocean.Foam)
                        }
                    }
                    GlassIconButton(onArrange, "Arrange the lagoon", EditTags.ARRANGE) {
                        Icon(Icons.Outlined.Edit, null, Modifier.size(22.dp), tint = Ocean.Foam)
                    }
                    GlassIconButton(onAdd, "Release creatures", TankTags.ADD) {
                        Icon(Icons.Rounded.Add, null, Modifier.size(26.dp), tint = Ocean.Foam)
                    }
                    GlassIconButton(onSettings, "Settings", TankTags.SETTINGS) {
                        Icon(Icons.Outlined.Settings, null, Modifier.size(22.dp), tint = Ocean.Foam)
                    }
                }
            }
            // Below the bar, never beside it: a long GPU name must not push the buttons away.
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                Box(Modifier.weight(1f)) {
                    androidx.compose.animation.AnimatedVisibility(state.showStats, enter = fadeIn(), exit = fadeOut()) {
                        StatsPanel(state.stats, state.tier, state.gpu, state.thermalHeadroom, state.thermalIgnored)
                    }
                }
                SharePill(state.share, onShare, Modifier.padding(start = 8.dp))
            }
        }
        ZoomChip(state.zoom, Modifier.align(Alignment.BottomCenter).padding(bottom = 64.dp))
        AnimatedVisibility(
            visible = state.share.arrangeHint,
            enter = fadeIn() + slideInVertically { it / 2 },
            exit = fadeOut() + slideOutVertically { it / 2 },
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            Surface(
                onClick = onArrangeScreens,
                color = Ocean.GlassStrong,
                border = GlassBorder,
                shape = RoundedCornerShape(50),
                modifier = Modifier.testTag(TankTags.ARRANGE_HINT),
            ) {
                Row(Modifier.padding(start = 18.dp, end = 8.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "${state.share.devices.size} screens: line them up?",
                        style = MaterialTheme.typography.labelLarge,
                        color = Ocean.Foam,
                    )
                    Spacer(Modifier.width(10.dp))
                    Surface(color = Ocean.SeaGlass, shape = RoundedCornerShape(50)) {
                        Text("Arrange", style = MaterialTheme.typography.labelLarge, color = Ocean.Deep, modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp))
                    }
                }
            }
        }
        AnimatedVisibility(
            visible = state.hintVisible && state.ready,
            enter = fadeIn() + slideInVertically { it / 2 },
            exit = fadeOut() + slideOutVertically { it / 2 },
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            Surface(
                color = Ocean.Glass,
                border = GlassBorder,
                shape = RoundedCornerShape(50),
                modifier = Modifier.testTag(TankTags.HINT),
            ) {
                // With keys (a TV remote, a keyboard), the hint is about the keys.
                Text(
                    if (television) "Arrows move  ·  OK taps the glass  ·  Hold OK for a pellet  ·  Up for the zoom buttons"
                    else if (keysHint) "Arrows move  ·  OK taps the glass  ·  Hold OK for a pellet  ·  F feeds  ·  + − zoom"
                    else "Drag to sprinkle food  ·  Hold for a pellet  ·  Pinch to explore",
                    style = MaterialTheme.typography.labelLarge,
                    color = Ocean.Foam,
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                )
            }
        }
        if (state.vulkanUnsupported) {
            Surface(
                color = Ocean.GlassStrong,
                border = GlassBorder,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.align(Alignment.Center).widthIn(max = 360.dp).testTag(TankTags.UNSUPPORTED),
            ) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("This device cannot draw the lagoon", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Tairoto needs Vulkan graphics, which this device does not offer.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun TitlePill(total: Int) {
    Surface(color = Ocean.Glass, border = GlassBorder, shape = RoundedCornerShape(50)) {
        Row(
            Modifier.padding(start = 16.dp, end = 18.dp, top = 9.dp, bottom = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(Modifier.size(8.dp).background(Ocean.SeaGlass, CircleShape))
            Column {
                Text(
                    "Tairoto",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = Ocean.Foam,
                    modifier = Modifier.testTag(TankTags.TITLE),
                )
                Text(
                    if (total == 1) "1 creature" else "$total creatures",
                    style = MaterialTheme.typography.labelMedium,
                    color = Ocean.Mist,
                    modifier = Modifier.testTag(TankTags.COUNT),
                )
            }
        }
    }
}

@Composable
internal fun GlassIconButton(onClick: () -> Unit, label: String, tag: String, enabled: Boolean = true, icon: @Composable () -> Unit) {
    val interaction = androidx.compose.runtime.remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    Surface(
        onClick = onClick,
        enabled = enabled,
        color = Ocean.Glass,
        // Brighter when it has the focus (a TV remote, a keyboard).
        border = com.jpcottin.tairoto.ui.theme.glassBorder(interaction),
        interactionSource = interaction,
        shape = CircleShape,
        modifier = Modifier.size(48.dp).alpha(if (enabled) 1f else 0.4f).testTag(tag).semantics { contentDescription = label },
    ) {
        Box(contentAlignment = Alignment.Center) { icon() }
    }
}

@Composable
fun StatsPanel(stats: EngineStats, tier: QualityTier, gpu: String, thermalHeadroom: Float? = null, thermalIgnored: Boolean = false) {
    Surface(color = Ocean.GlassStrong, border = GlassBorder, shape = MaterialTheme.shapes.small, modifier = Modifier.widthIn(max = 420.dp).testTag(TankTags.STATS).semantics(mergeDescendants = true) {}) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text(String.format(Locale.US, "%.0f fps  ·  %.1f ms", stats.fps, stats.workMs), style = StatsText)
            Text("${tier.label}  ·  ${stats.sceneWidth}×${stats.sceneHeight} → ${stats.width}×${stats.height}", style = StatsText)
            Text("${stats.drawn}/${stats.creatures} drawn  ·  ${stats.frames} frames", style = StatsText)
            Text(
                String.format(Locale.US, "food %d  ·  %.1f mg  ·  eaten %.1f mg  ·  hunger %.2f", stats.food, stats.foodMg, stats.eatenMg, stats.hunger),
                style = StatsText,
            )
            if (stats.audio != com.jpcottin.tairoto.engine.AudioState.OFF) {
                Text(
                    if (stats.audio == com.jpcottin.tairoto.engine.AudioState.PLAYING) "sound ${stats.audioRateHz} Hz" else "sound: no output",
                    style = StatsText,
                )
            }
            Text(
                "thermal headroom " + (thermalHeadroom?.let { String.format(Locale.US, "%.2f", it) } ?: "n/a") +
                    if (thermalIgnored) "  (emulator: ignored)" else "",
                style = StatsText,
            )
            if (gpu.isNotEmpty()) Text(gpu, style = StatsText.copy(color = Ocean.Mist), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** One press of a zoom button: a quarter closer, or farther. */
private const val HUD_ZOOM_STEP = 1.25f

/** Shows the zoom for a moment after it changes. */
@Composable
private fun ZoomChip(zoom: Float, modifier: Modifier) {
    var visible by remember { mutableStateOf(false) }
    var first by remember { mutableStateOf(true) }
    LaunchedEffect(zoom) {
        if (first) {
            first = false
            return@LaunchedEffect
        }
        visible = true
        delay(1_100)
        visible = false
    }
    AnimatedVisibility(visible, enter = fadeIn(), exit = fadeOut(), modifier = modifier) {
        Surface(color = Ocean.Glass, border = GlassBorder, shape = RoundedCornerShape(50)) {
            Text(
                String.format(Locale.US, "%.1f×", zoom),
                style = MaterialTheme.typography.labelLarge,
                color = Ocean.Foam,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp).testTag(TankTags.ZOOM),
            )
        }
    }
}

@Preview(widthDp = 400, heightDp = 860)
@Composable
private fun TankHudPreview() {
    TairotoTheme {
        Box(Modifier.fillMaxSize().background(Ocean.Teal)) {
            TankHud(
                state = TankUiState(ready = true, total = 23, showStats = true, hintVisible = true,
                    stats = EngineStats(fps = 60f, workMs = 2.4f, creatures = 23, drawn = 19, frames = 1840,
                        sceneWidth = 918, sceneHeight = 2040, width = 1080, height = 2400),
                    gpu = "Adreno (TM) 750"),
                onAdd = {}, onSettings = {},
            )
        }
    }
}
