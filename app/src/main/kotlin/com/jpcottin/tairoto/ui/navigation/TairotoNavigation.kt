package com.jpcottin.tairoto.ui.navigation

import com.jpcottin.tairoto.world.DeviceId
import com.jpcottin.tairoto.world.Vec2
import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import com.jpcottin.tairoto.ui.draw.DrawActions
import com.jpcottin.tairoto.ui.draw.DrawSheet
import com.jpcottin.tairoto.ui.draw.PhotoReader
import com.jpcottin.tairoto.ui.draw.TemplatePrint
import java.io.File
import androidx.activity.compose.BackHandler
import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfoV2
import androidx.compose.material3.adaptive.layout.PaneScaffoldDirective
import androidx.compose.material3.adaptive.layout.calculatePaneScaffoldDirective
import androidx.compose.material3.adaptive.navigation3.SupportingPaneSceneStrategy
import androidx.compose.material3.adaptive.navigation3.rememberSupportingPaneSceneStrategy
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.ui.NavDisplay
import com.jpcottin.tairoto.BuildConfig
import com.jpcottin.tairoto.share.JoinTarget
import com.jpcottin.tairoto.share.ShareRoute
import com.jpcottin.tairoto.ui.settings.SettingsScreen
import com.jpcottin.tairoto.ui.share.ShareActions
import com.jpcottin.tairoto.ui.share.ShareSheet
import com.jpcottin.tairoto.ui.share.rememberLocalNetworkAccess
import com.jpcottin.tairoto.ui.settings.SettingsUi
import com.jpcottin.tairoto.ui.tank.DrawPhase
import com.jpcottin.tairoto.ui.tank.SpeciesPicker
import com.jpcottin.tairoto.ui.tank.TankScreen
import com.jpcottin.tairoto.ui.tank.TankUiState
import com.jpcottin.tairoto.ui.tank.TankViewModel
import kotlinx.serialization.Serializable
import java.util.Locale

@Serializable
data object TankKey : NavKey

@Serializable
data object SpeciesKey : NavKey

@Serializable
data object SettingsKey : NavKey

/** The picker, open on its decorations. */
@Serializable
data object DecorKey : NavKey

/** Sharing the lagoon with other devices. */
@Serializable
data object ShareKey : NavKey

/** Drawing a fish of one's own. */
@Serializable
data object DrawKey : NavKey

/**
 * How many panes fit side by side: two on a tablet, an unfolded foldable or a
 * wide desktop window; one on a phone or a folded cover screen. Never stacked
 * one above the other: on a tall narrow window a pane takes the whole screen.
 *
 * With [paneOpen], two panes keep clear of a half-opened hinge, one on each
 * side. The lagoon alone runs across it: avoiding the hinge would leave it one
 * half of the screen and the other half empty.
 */
@OptIn(ExperimentalMaterial3AdaptiveApi::class)
@Composable
fun rememberLagoonDirective(paneOpen: Boolean): PaneScaffoldDirective {
    val info = currentWindowAdaptiveInfoV2()
    return remember(info, paneOpen) {
        val directive = calculatePaneScaffoldDirective(info).copy(maxVerticalPartitions = 1, horizontalPartitionSpacerSize = 0.dp)
        val sideBySide = paneOpen && directive.maxHorizontalPartitions > 1
        if (sideBySide) directive else directive.copy(excludedBounds = emptyList())
    }
}

/**
 * The app's places. The lagoon is always the main pane. The species picker
 * and the settings are supporting panes: beside the lagoon on a wide window,
 * so it keeps swimming while you choose; on a narrow one the picker is a sheet
 * over it and the settings take the screen. Folding or unfolding moves an open
 * picker or settings between the two without losing it.
 */
@OptIn(ExperimentalMaterial3AdaptiveApi::class)
@Composable
fun TairotoNavigation(vm: TankViewModel) {
    val state by vm.ui.collectAsStateWithLifecycle()
    val backStack = rememberNavBackStack(TankKey)
    val directive = rememberLagoonDirective(paneOpen = backStack.size > 1)
    val twoPane = directive.maxHorizontalPartitions > 1
    val supportingPane = rememberSupportingPaneSceneStrategy<NavKey>(directive = directive)
    val sheet = remember(twoPane) { BottomSheetSceneStrategy<NavKey>(enabled = !twoPane) }

    // One supporting pane at a time: the picker replaces the settings and back.
    fun open(key: NavKey) {
        if (backStack.lastOrNull() == key) return
        while (backStack.size > 1) backStack.removeLastOrNull()
        backStack.add(key)
    }
    // Pops are idempotent: a double tap on close during the exit animation must not empty the stack.
    fun close(key: NavKey) {
        if (backStack.size > 1 && backStack.lastOrNull() == key) backStack.removeLastOrNull()
    }
    // Two panes side by side report no previous entries, which turns off
    // NavDisplay's own back handling; this one closes the supporting pane.
    BackHandler(enabled = backStack.size > 1) { backStack.removeLastOrNull() }
    // Back while arranging (with nothing open) finishes arranging.
    BackHandler(enabled = backStack.size == 1 && state.edit.active) { vm.setEditing(false) }
    // Lining the screens up: back ends it, for every device, rather than leaving the app mid-way.
    BackHandler(enabled = backStack.size == 1 && state.share.arranging) { vm.setArranging(false) }

    // The lagoon is immersive unless the settings take the whole screen.
    Immersive(!(backStack.lastOrNull() == SettingsKey && !twoPane))

    NavDisplay(
        backStack = backStack,
        onBack = { if (backStack.size > 1) backStack.removeLastOrNull() },
        sceneStrategies = listOf(sheet, supportingPane),
        entryProvider = entryProvider {
            entry<TankKey>(metadata = SupportingPaneSceneStrategy.mainPane()) {
                TankScreen(
                    viewModel = vm,
                    state = state,
                    onOpenSettings = { open(SettingsKey) },
                    onOpenSpecies = { vm.dismissHint(); open(SpeciesKey) },
                    onOpenDecor = { open(DecorKey) },
                    onOpenShare = { vm.dismissHint(); open(ShareKey) },
                )
            }
            entry<ShareKey>(metadata = SupportingPaneSceneStrategy.supportingPane() + BottomSheetSceneStrategy.bottomSheet()) {
                val localNetwork = rememberLocalNetworkAccess(
                    onGranted = { vm.setLocalNetworkAllowed(true) },
                    onRefused = vm::localNetworkRefused,
                )
                // Looks for lagoons nearby while the sheet is open (and the network may be reached).
                DisposableEffect(localNetwork.granted) {
                    vm.setLocalNetworkAllowed(localNetwork.granted)
                    if (localNetwork.granted) vm.lookForLagoons(true)
                    onDispose { vm.lookForLagoons(false) }
                }
                val actions = remember(vm, localNetwork) {
                    object : ShareActions {
                        override fun share(route: ShareRoute) = localNetwork.then { vm.shareLagoon(route) }
                        override fun join(target: JoinTarget) = localNetwork.then { vm.joinLagoon(target) }
                        override fun stop() = vm.stopSharing()
                        override fun relayChanged(text: String) = vm.setRelayAddress(text)
                        override fun dismissMessage() = vm.dismissShareMessage()
                        override fun allowLocalNetwork() = localNetwork.then { vm.lookForLagoons(true) }
                        override fun arrange(device: DeviceId, center: Vec2, turns: Int) = vm.arrangeScreen(device, center, turns)
                        override fun setArranging(on: Boolean) {
                            vm.setArranging(on)
                            // Swiping across the screens needs all of this one's glass.
                            if (on && !twoPane) close(ShareKey)
                        }
                    }
                }
                ShareSheet(state.share, actions, onClose = if (twoPane) ({ close(ShareKey) }) else null)
            }
            entry<DecorKey>(metadata = SupportingPaneSceneStrategy.supportingPane() + BottomSheetSceneStrategy.bottomSheet()) {
                Picker(vm, state, twoPane, startOnDecor = true, close = { close(DecorKey) }, draw = { open(DrawKey) })
            }
            entry<SpeciesKey>(metadata = SupportingPaneSceneStrategy.supportingPane() + BottomSheetSceneStrategy.bottomSheet()) {
                Picker(vm, state, twoPane, startOnDecor = false, close = { close(SpeciesKey) }, draw = { open(DrawKey) })
            }
            entry<DrawKey>(metadata = SupportingPaneSceneStrategy.supportingPane() + BottomSheetSceneStrategy.bottomSheet()) {
                DisposableEffect(Unit) { onDispose { vm.closeDrawing() } }
                val actions = rememberDrawActions(vm)
                // Closed once the fish is in the lagoon, not on the tap: a full lagoon says so here.
                LaunchedEffect(state.draw.phase) { if (state.draw.phase == DrawPhase.RELEASED && !twoPane) close(DrawKey) }
                DrawSheet(state.draw, actions, onClose = if (twoPane) ({ close(DrawKey) }) else null)
            }
            entry<SettingsKey>(metadata = SupportingPaneSceneStrategy.supportingPane()) {
                SettingsScreen(
                    ui = SettingsUi(
                        quality = state.qualityMode,
                        activeTier = state.tier,
                        showStats = state.showStats,
                        sound = state.sound,
                        soundVolume = state.soundVolume,
                        timeOfDay = state.timeOfDay,
                        soundUnavailable = state.sound && state.stats.audio == com.jpcottin.tairoto.engine.AudioState.UNAVAILABLE,
                        creatures = state.total,
                        gpu = state.gpu,
                        version = BuildConfig.VERSION_NAME,
                        tankMm = state.tankSize?.let { String.format(Locale.US, "%.0f × %.0f mm", it.widthMm, it.heightMm) } ?: "",
                    ),
                    onBack = { close(SettingsKey) },
                    onQuality = vm::setQualityMode,
                    onShowStats = vm::setShowStats,
                    onResetTank = vm::resetTank,
                    inPane = twoPane,
                    sound = remember(vm) {
                        object : com.jpcottin.tairoto.ui.settings.SoundActions {
                            override fun setOn(on: Boolean) = vm.setSound(on)
                            override fun preview(volume: Float) = vm.previewSoundVolume(volume)
                            override fun setVolume(volume: Float) = vm.setSoundVolume(volume)
                            override fun setTimeOfDay(time: com.jpcottin.tairoto.world.TimeOfDay) = vm.setTimeOfDay(time)
                        }
                    },
                    ambient = androidx.compose.ui.platform.LocalContext.current.let { context ->
                        remember(context) { com.jpcottin.tairoto.ambient.AmbientIntents(context) }
                    },
                )
            }
        },
    )
}

/**
 * What can go into the lagoon. Placing a decoration from a sheet closes it,
 * so the decoration can be seen and dragged into place; a pane beside the
 * lagoon stays open.
 */
@Composable
private fun Picker(vm: TankViewModel, state: TankUiState, twoPane: Boolean, startOnDecor: Boolean, close: () -> Unit, draw: () -> Unit) {
    SpeciesPicker(
        counts = state.counts,
        roomLeft = state.roomLeft,
        onRelease = vm::release,
        onClose = if (twoPane) close else null,
        decorCounts = state.decorCounts,
        decorRoomLeft = state.decorRoomLeft,
        onPlace = { id ->
            vm.placeDecor(id)
            if (!twoPane) close()
        },
        startOnDecor = startOnDecor,
        onDraw = draw,
    )
}

/**
 * The drawing sheet's actions: printing through the system, the camera app
 * writing into the app's cache, the photo picker, and the view model.
 */
@Composable
private fun rememberDrawActions(vm: TankViewModel): DrawActions {
    val context = LocalContext.current
    val photo = rememberSaveable { mutableStateOf<String?>(null) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val uri = photo.value
        if (ok && uri != null) vm.scanDrawing { PhotoReader.read(context.contentResolver, Uri.parse(uri)) }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) vm.scanDrawing { PhotoReader.read(context.contentResolver, uri) }
    }
    return remember(vm, context) {
        object : DrawActions {
            override fun print() = TemplatePrint.print(context)
            override fun takePhoto() {
                val file = File(context.cacheDir, "photos/page.jpg").apply { parentFile?.mkdirs() }
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.photos", file)
                photo.value = uri.toString()
                try {
                    camera.launch(uri)
                } catch (e: ActivityNotFoundException) {
                    vm.cameraUnavailable()
                }
            }
            override fun choosePhoto() = picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            override fun release() = vm.releaseDrawing()
            override fun again() = vm.dismissDrawing()
        }
    }
}

/** The lagoon fills the screen with the system bars hidden (they come back with a swipe). */
@Composable
private fun Immersive(on: Boolean) {
    val view = LocalView.current
    DisposableEffect(on) {
        val window = (view.context as? ComponentActivity)?.window
        if (window != null) {
            val controller = WindowCompat.getInsetsController(window, view)
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (on) controller.hide(WindowInsetsCompat.Type.systemBars()) else controller.show(WindowInsetsCompat.Type.systemBars())
        }
        onDispose { }
    }
}
