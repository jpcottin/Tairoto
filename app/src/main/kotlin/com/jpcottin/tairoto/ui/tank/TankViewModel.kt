package com.jpcottin.tairoto.ui.tank

import android.view.Surface
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.jpcottin.tairoto.LaunchOptions
import com.jpcottin.tairoto.data.AppSettings
import com.jpcottin.tairoto.data.InMemoryLagoonStore
import com.jpcottin.tairoto.data.LagoonStore
import com.jpcottin.tairoto.data.SettingsStore
import com.jpcottin.tairoto.engine.CreatureState
import com.jpcottin.tairoto.engine.EngineStats
import com.jpcottin.tairoto.engine.FoodKind
import com.jpcottin.tairoto.engine.EngineSim
import com.jpcottin.tairoto.share.JoinTarget
import com.jpcottin.tairoto.share.NearbyLagoon
import com.jpcottin.tairoto.share.RelayAddress
import com.jpcottin.tairoto.share.ShareConnection
import com.jpcottin.tairoto.share.ShareConnector
import com.jpcottin.tairoto.share.ShareRoute
import com.jpcottin.tairoto.world.PageScanner
import com.jpcottin.tairoto.world.Picture
import com.jpcottin.tairoto.world.ScanResult
import com.jpcottin.tairoto.world.Skin
import com.jpcottin.tairoto.world.TimeOfDay
import com.jpcottin.tairoto.world.DeviceId
import com.jpcottin.tairoto.world.EdgeSwipes
import com.jpcottin.tairoto.world.Turns
import com.jpcottin.tairoto.world.Visitors
import com.jpcottin.tairoto.world.Layout
import com.jpcottin.tairoto.world.RectMm
import com.jpcottin.tairoto.world.ShareEvent
import com.jpcottin.tairoto.world.ShareStatus
import com.jpcottin.tairoto.world.SharedTank
import com.jpcottin.tairoto.world.SimInput
import com.jpcottin.tairoto.world.Take
import kotlinx.coroutines.SupervisorJob
import java.util.Locale
import com.jpcottin.tairoto.engine.SceneSync
import com.jpcottin.tairoto.engine.TankEngine
import com.jpcottin.tairoto.engine.VulkanState
import com.jpcottin.tairoto.world.Camera
import com.jpcottin.tairoto.world.CreaturePlace
import com.jpcottin.tairoto.world.DecorCatalog
import com.jpcottin.tairoto.world.DecorLayout
import com.jpcottin.tairoto.world.DecorSpec
import com.jpcottin.tairoto.world.DepthProjection
import com.jpcottin.tairoto.world.EntityId
import com.jpcottin.tairoto.world.EntityIdAllocator
import com.jpcottin.tairoto.world.LoopbackLink
import com.jpcottin.tairoto.world.PerfSample
import com.jpcottin.tairoto.world.Population
import com.jpcottin.tairoto.world.QualityGovernor
import com.jpcottin.tairoto.world.QualityMode
import com.jpcottin.tairoto.world.QualityTier
import com.jpcottin.tairoto.world.ScreenMm
import com.jpcottin.tairoto.world.SpeciesCatalog
import com.jpcottin.tairoto.world.TankScene
import com.jpcottin.tairoto.world.TankSession
import com.jpcottin.tairoto.world.TankSize
import com.jpcottin.tairoto.world.UndoState
import com.jpcottin.tairoto.world.Vec2
import com.jpcottin.tairoto.world.Viewport
import com.jpcottin.tairoto.world.withPlaces
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.math.PI
import kotlin.math.max
import kotlin.random.Random

/** What the device can tell about its own state; real on a phone, fixed in tests. */
interface DeviceSignals {
    /** PowerManager's thermal headroom forecast (1.0 = about to throttle), or null. */
    fun thermalHeadroom(): Float?
    fun refreshRateHz(): Float
    fun nowMs(): Long

    /**
     * True on an emulator: its thermal HAL is simulated (a fixed headroom,
     * unrelated to how hot the host really runs), so it must not steer quality.
     */
    val thermalIsSimulated: Boolean get() = false
}

data class TankUiState(
    val ready: Boolean = false,
    val counts: Map<String, Int> = emptyMap(),
    val total: Int = 0,
    val roomLeft: Int = TankScene.MAX_CREATURES,
    val tankSize: TankSize? = null,
    val zoom: Float = 1f,
    val showStats: Boolean = false,
    val stats: EngineStats = EngineStats(),
    val tier: QualityTier = QualityTier.HIGH,
    val qualityMode: QualityMode = QualityMode.Auto,
    /** The lagoon's sound, as set. */
    val sound: Boolean = true,
    val soundVolume: Float = com.jpcottin.tairoto.data.AppSettings.DEFAULT_SOUND_VOLUME,
    /** The lagoon's light, as the settings say. */
    val timeOfDay: TimeOfDay = TimeOfDay.LOCAL,
    val hintVisible: Boolean = true,
    /** Shared and left alone a while: the buttons fade, so the picture runs on across the screens. */
    val hudHidden: Boolean = false,
    val vulkanUnsupported: Boolean = false,
    val gpu: String = "",
    /** Thermal headroom as last read (1.0 = about to throttle), or null when the device does not say. */
    val thermalHeadroom: Float? = null,
    /** The headroom above is shown but not used (an emulator). */
    val thermalIgnored: Boolean = false,
    /** Decorations on the floor, by kind, and how many more fit. */
    val decorCounts: Map<String, Int> = emptyMap(),
    val decorRoomLeft: Int = TankScene.MAX_DECOR,
    /** Arranging the lagoon: moving decorations, netting creatures. */
    val edit: EditUi = EditUi(),
    /** The lagoon shared with other devices, or not. */
    val share: ShareUi = ShareUi(),
    /** Drawing a fish of one's own. */
    val draw: DrawUi = DrawUi(),
)

/** Where a drawing is on its way into the lagoon. */
enum class DrawPhase {
    /** Nothing scanned yet. */
    IDLE,
    SCANNING,
    /** The fish was cut out of the photo: [DrawUi.skin] is ready to release. */
    FOUND,
    /** The photo has no page in it (the four corner squares were not all found). */
    NO_PAGE,
    /** The photo could not be opened. */
    UNREADABLE,
    /** It swims in the lagoon now. */
    RELEASED,
    /** There is no camera app to take the photo with. */
    NO_CAMERA,
    /** No room for it: the lagoon is full, or holds as many drawn fish as it can. */
    FULL,
}

data class DrawUi(
    val phase: DrawPhase = DrawPhase.IDLE,
    val skin: Skin? = null,
    /** Drawn fish in the lagoon now. */
    val inLagoon: Int = 0,
    /** Whether another drawing can go in. */
    val room: Boolean = true,
)

enum class SharePhase { OFF, CONNECTING, SHARED }

/** Hosting: the lagoon is this device's and the others join it. Guest: in another device's lagoon. */
enum class ShareRole { HOST, GUEST }

/** One screen of a shared lagoon, where it lies on the table. */
data class ShareDeviceUi(
    val name: String,
    val rect: RectMm,
    val self: Boolean,
    val host: Boolean,
    val id: DeviceId = DeviceId.Solo,
    /** Quarter turns clockwise of the device on the table (see [com.jpcottin.tairoto.world.Turns]). */
    val turns: Int = 0,
)

data class ShareUi(
    val phase: SharePhase = SharePhase.OFF,
    val role: ShareRole? = null,
    val devices: List<ShareDeviceUi> = emptyList(),
    /** The shared tank, for drawing the table to scale. */
    val tank: TankSize? = null,
    val nearby: List<NearbyLagoon> = emptyList(),
    /** Where to find a relay (a computer, for emulators), as typed. */
    val relay: String = RelayAddress.EMULATOR_HOST.toString(),
    /** Something to tell: it could not connect, the lagoon ended. */
    val message: String? = null,
    /** False while this device has lost touch with the host (its creatures wait). */
    val connected: Boolean = true,
    val rttMs: Float? = null,
    /** Creatures swum here from other screens, and swum away. */
    val arrived: Int = 0,
    val left: Int = 0,
    /** Creatures this device simulates right now. */
    val here: Int = 0,
    /** May the app reach the local network (a runtime permission from Android 17)? */
    val localNetwork: Boolean = true,
    /** Someone is arranging the screens: each shows who it is, and a swipe across two lays them side by side. */
    val arranging: Boolean = false,
    /** A screen just came in: a moment's word on how to line them up. */
    val arrangeHint: Boolean = false,
    /** The link to the host broke: this device is trying to rejoin, for a while. */
    val rejoining: Boolean = false,
) {
    val hostName: String? get() = devices.firstOrNull { it.host }?.name
}

/** What the hand does in edit mode. */
enum class EditTool { MOVE, NET }

/** Where on screen the selected decoration is, to draw a ring round it. */
data class SelectionUi(val id: EntityId, val centerPx: Vec2, val radiusPx: Float, val name: String)

/** The net's sweep, for the animation: where, how wide, whether it caught something. [seq] counts sweeps. */
data class NetSweep(val seq: Int, val centerPx: Vec2, val radiusPx: Float, val caught: String?)

data class EditUi(
    val active: Boolean = false,
    val tool: EditTool = EditTool.MOVE,
    val selection: SelectionUi? = null,
    val undo: UndoState = UndoState(),
    val sweep: NetSweep? = null,
)

/**
 * The tank on this device: the session (one way in for every change), the
 * native engine that draws it, the camera, and the quality governor. Lives as
 * long as the activity, so the tank carries on across rotation and settings.
 */
class TankViewModel(
    private val engine: TankEngine,
    private val settingsStore: SettingsStore,
    private val options: LaunchOptions,
    private val signals: DeviceSignals,
    private val background: CoroutineDispatcher = Dispatchers.Default,
    private val lagoonStore: LagoonStore = InMemoryLagoonStore(),
    private val connector: ShareConnector? = null,
    /** This device's name, as other devices of a shared lagoon see it. */
    private val deviceName: String = "This device",
    /** The frame around this screen, in mm: how far its picture sits from the next device's. */
    private val bezelMm: Float = ScreenMm.PHONE_BEZEL_MM,
    /** One line of JSON per thing that happens in a shared lagoon (handoffs, losses), for logs and tests. */
    private val netLog: (String) -> Unit = {},
    /** A monotonic clock in seconds, for the shared lagoon's timing. */
    private val clockS: () -> Double = { System.nanoTime() / 1e9 },
    /** The hour of the day where the device is, 0 until 24, for the lagoon's light. */
    private val localHours: () -> Float = {
        java.time.LocalTime.now().let { it.hour + it.minute / 60f + it.second / 3600f }
    },
) : ViewModel() {

    /**
     * Where a shared lagoon runs: its session and its SharedTank, one coroutine
     * at a time, off the main thread. A main thread held up (Android waits on
     * its render thread, a long first frame) must not stop the pings that keep
     * this device in the lagoon. A solo lagoon has no network and stays on the
     * main thread. Every call into a shared lagoon's session goes through here.
     */
    private val shareThread = background.limitedParallelism(1)

    private val state = MutableStateFlow(TankUiState(hintVisible = options.hints))
    val ui: StateFlow<TankUiState> = state.asStateFlow()

    private var session: TankSession? = null
    private val sync = SceneSync(engine)
    private var viewport: Viewport? = null
    var camera: Camera? = null
        private set
    private var governor = QualityGovernor(QualityTier.HIGH)
    private var settings = AppSettings()
    private var statsJob: Job? = null
    private var lastTap: Pair<Long, Vec2>? = null
    private var firstRenderMs: Long? = null
    private var lastSprinkle: Vec2? = null
    private var sprinkleCarry = 0f

    /** The saved lagoon, once read (null inside if there was none); the tank waits for it. */
    private var restored: Result<TankScene?>? = if (options.persist) null else Result.success(null)
    private var pendingSurface: IntArray? = null
    private var pendingDpi: FloatArray? = null

    // Sharing
    private var sessionJob: Job? = null
    private var shareJob: Job? = null
    private var connection: ShareConnection? = null
    // Read from the shared lagoon's own thread too (its events are logged there).
    @Volatile private var shared: SharedTank? = null
    private var role: ShareRole? = null
    private var screenMm: ScreenMm? = null
    private var autoShared = false
    private var lastStatusLog = 0.0

    // Edit mode
    private var selected: EntityId? = null
    private var dragBefore: DecorSpec? = null
    private var dragOffset = Vec2.Zero
    private var lastPanPx: Vec2? = null
    private var sweeps = 0

    init {
        if (options.deterministic) engine.setDeterministic(true, options.seed ?: 7L)
        options.maxFps?.let { engine.setMaxFps(it) }
        if (options.persist) {
            viewModelScope.launch {
                restored = Result.success(runCatching { lagoonStore.load() }.getOrNull())
                val size = pendingSurface ?: return@launch
                val dpi = pendingDpi ?: return@launch
                pendingSurface = null
                onSurfaceSize(size[0], size[1], dpi[0], dpi[1])
            }
        }
        viewModelScope.launch {
            settingsStore.settings.collect { s ->
                settings = s.copy(showStats = options.stats ?: s.showStats)
                state.update { it.copy(showStats = settings.showStats, qualityMode = s.quality, sound = s.sound, soundVolume = s.soundVolume) }
                applyQuality()
                applySound()
                applyDaylight()
            }
        }
        if (options.hints) {
            viewModelScope.launch {
                delay(HINT_MS)
                state.update { it.copy(hintVisible = false) }
            }
        }
    }

    // ------------------------------------------------------------ surface

    /** The tank's surface is ready (or changed size). Creates the tank the first time. */
    fun onSurface(surface: Surface, widthPx: Int, heightPx: Int, xdpi: Float, ydpi: Float) {
        engine.setSurface(surface)
        onSurfaceSize(widthPx, heightPx, xdpi, ydpi)
        startStats()
    }

    /** The biggest window the lagoon has been shown in, in mm². */
    private var largestScreenMm2 = 0f

    fun onSurfaceSize(widthPx: Int, heightPx: Int, xdpi: Float, ydpi: Float) {
        if (widthPx <= 0 || heightPx <= 0) return
        if (session == null && restored == null) {
            // The saved lagoon is still being read: make the tank when it is in.
            pendingSurface = intArrayOf(widthPx, heightPx)
            pendingDpi = floatArrayOf(xdpi, ydpi)
            return
        }
        val vp = Viewport(widthPx.toFloat(), heightPx.toFloat(), ScreenMm.pxPerMm((xdpi + ydpi) / 2f))
        viewport = vp
        val screen = ScreenMm.fromPixels(widthPx, heightPx, xdpi, ydpi, bezelMm)
        screenMm = screen
        val sh = shared
        if (sh != null) {
            // Shared: the table's layout sets the tank and where this screen looks.
            viewModelScope.launch(shareThread) { sh.screenChanged(screen) }
            applySharedCamera(sh.layout.value)
            return
        }
        val s = session ?: createSession(screen)
        // Unfolded, or in a much bigger window: the lagoon widens to fill it. Not
        // when the same screen is turned sideways: then the camera just pans.
        val area = screen.widthMm * screen.heightMm
        if (area > largestScreenMm2 * GROW_AREA_RATIO) s.growTo(TankSize.forScreen(screen))
        largestScreenMm2 = maxOf(largestScreenMm2, area)
        val size = s.scene.value.size
        camera = (camera ?: Camera.initial(vp, size).let { c ->
            options.zoom?.let { c.zoomedAbout(vp.center, it, vp, size) } ?: c
        }).clamped(vp, size)
        pushCamera()
        autoShare()
    }

    fun onSurfaceGone() {
        statsJob?.cancel()
        statsJob = null
        engine.setSurface(null)
    }

    private fun createSession(screen: ScreenMm): TankSession {
        val random = options.seed?.let { Random(it) } ?: Random.Default
        val size = TankSize.forScreen(screen)
        val saved = restored?.getOrNull()
        val ids = EntityIdAllocator(0)
        val scene = saved
            ?: options.population?.let { Population.sceneOf(it, size, ids, random) }?.let { sc ->
                // A close look: just these creatures, on just these decorations (or bare sand).
                val kinds = options.decor.orEmpty().flatMap { (id, n) -> List(n) { DecorCatalog.require(id) } }
                sc.copy(decor = DecorLayout.around(kinds, size, ids, random))
            }
            ?: Population.defaultScene(size, ids, random).let { sc ->
                options.decor?.let { d ->
                    val kinds = d.flatMap { (id, n) -> List(n) { DecorCatalog.require(id) } }
                    sc.copy(decor = DecorLayout.around(kinds, size, ids, random))
                } ?: sc
            }
        val s = TankSession(scene, LoopbackLink(), random)
        attach(s, persist = options.persist) { s.run() }
        return s
    }

    /** Where the current session's own calls run: the main thread for a solo lagoon, [shareThread] for a shared one. */
    private var sessionContext: CoroutineContext = EmptyCoroutineContext

    /** Calls into the session where it lives. */
    private suspend fun <T> onSession(block: suspend () -> T): T = withContext(sessionContext) { block() }

    /** A scope whose coroutines are children of [job]: cancelling it stops them all. */
    private fun within(job: Job) = CoroutineScope(viewModelScope.coroutineContext + job)

    /**
     * Makes [s] the session the screen shows: [runner] applies what comes in
     * (a loopback, or a shared lagoon's coordinator). Whatever ran for the
     * session before stops.
     */
    private fun attach(s: TankSession, persist: Boolean, context: CoroutineContext = EmptyCoroutineContext, runner: suspend () -> Unit) {
        sessionJob?.cancel()
        val job = SupervisorJob(viewModelScope.coroutineContext[Job])
        sessionJob = job
        session = s
        sync.apply(s.scene.value)
        sessionContext = context
        within(job).launch(context) { runner() }
        within(job).launch {
            s.scene.collect { sc ->
                sync.apply(sc)
                state.update {
                    it.copy(
                        ready = true,
                        counts = SpeciesCatalog.all.associate { sp -> sp.id to sc.count(sp.id) },
                        total = sc.creatures.size,
                        roomLeft = TankScene.MAX_CREATURES - sc.creatures.size,
                        tankSize = sc.size,
                        decorCounts = DecorCatalog.all.associate { k -> k.id to sc.countDecor(k.id) },
                        decorRoomLeft = TankScene.MAX_DECOR - sc.decor.size,
                        draw = it.draw.copy(
                            inLagoon = sc.count(SpeciesCatalog.Drawn.id),
                            room = sc.creatures.size < TankScene.MAX_CREATURES &&
                                sc.creatures.mapNotNullTo(HashSet()) { c -> c.skin }.size < TankScene.MAX_SKINS,
                        ),
                    )
                }
                if (selected != null && sc.decor(selected!!) == null) selected = null
                refreshSelection()
            }
        }
        within(job).launch {
            s.undo.collect { u -> state.update { it.copy(edit = it.edit.copy(undo = u)) } }
        }
        if (persist) {
            // Saved a moment after every change; [saveNow] catches the creatures' places on leaving.
            @OptIn(FlowPreview::class)
            within(job).launch { s.scene.drop(1).debounce(SAVE_DEBOUNCE_MS).collect { save() } }
        }
    }

    /**
     * Saves the lagoon now, every creature where it is this moment. Called as
     * the app goes to the background, which may be just before it is
     * destroyed: the places are read at once, and the writing is not
     * cancelled with the view model.
     */
    fun saveNow() {
        if (!options.persist || role == ShareRole.GUEST) return
        val s = session ?: return
        val scene = s.scene.value.withPlaces(places()).withoutVisitors()
        // Not cancelled with the view model: the app may be on its way out.
        CoroutineScope(viewModelScope.coroutineContext.minusKey(Job) + NonCancellable).launch { lagoonStore.save(scene) }
    }

    private suspend fun save() {
        if (role == ShareRole.GUEST) return // another device's lagoon: this one's own was saved on joining
        val s = session ?: return
        val places = withContext(background) { places() }
        lagoonStore.save(s.scene.value.withPlaces(places).withoutVisitors())
    }

    /** This device's own lagoon: what guests brought goes home with them, it is not saved here. */
    private fun TankScene.withoutVisitors() = copy(creatures = creatures.filter { it.home == null }, decor = decor.filter { it.home == null })

    private fun places() = runCatching { engine.snapshot() }.getOrDefault(emptyList())
        .associate { it.id to CreaturePlace(Vec2(it.x, it.y), it.z) }

    // ------------------------------------------------------------ gestures

    fun pan(deltaPx: Vec2) {
        if (shared != null) return // each screen is its own window onto the table
        val vp = viewport ?: return
        val size = session?.scene?.value?.size ?: return
        camera = camera?.panned(deltaPx, vp, size)
        pushCamera()
        dismissHint()
    }

    fun zoom(focusPx: Vec2, factor: Float) {
        if (shared != null) return // life size, so a fish keeps its size from screen to screen
        val vp = viewport ?: return
        val size = session?.scene?.value?.size ?: return
        camera = camera?.zoomedAbout(focusPx, factor, vp, size)
        pushCamera()
        dismissHint()
    }

    /** A tap on the glass: a ripple, and the fish nearby dart away. Two quick taps zoom. */
    fun tap(screenPx: Vec2) {
        val vp = viewport ?: return
        val cam = camera ?: return
        if (state.value.edit.active) {
            when (state.value.edit.tool) {
                EditTool.MOVE -> select(decorAt(screenPx)?.id)
                EditTool.NET -> sweepNet(screenPx)
            }
            return
        }
        val at = cam.screenToWorld(screenPx, 0f, vp)
        engine.tap(at)
        shared?.let { sh -> viewModelScope.launch(shareThread) { sh.tapped(at) } }
        val now = signals.nowMs()
        val previous = lastTap
        if (previous != null && now - previous.first < DOUBLE_TAP_MS && (screenPx - previous.second).length < DOUBLE_TAP_PX) {
            val target = if (cam.zoom < 1.5f) 2f else 1f
            zoom(screenPx, target / cam.zoom)
            lastTap = null
        } else {
            lastTap = now to screenPx
        }
        dismissHint()
    }

    /**
     * A finger dragging over the water sprinkles flakes along its path: a pinch
     * where it lands, then one flake every [SPRINKLE_SPACING_MM] of the way.
     */
    fun sprinkle(screenPx: Vec2, first: Boolean) {
        if (arrangingTable()) return // a finger swiped across screens lines them up, it does not feed
        if (state.value.edit.active) {
            // Arranging, a finger dragging over open water pans instead of feeding.
            val last = lastPanPx
            if (!first && last != null) pan(screenPx - last)
            lastPanPx = screenPx
            return
        }
        val vp = viewport ?: return
        val cam = camera ?: return
        val at = cam.screenToWorld(screenPx, 0f, vp)
        val previous = lastSprinkle
        if (first || previous == null) {
            engine.dropFood(at, FoodKind.FLAKE, FIRST_PINCH)
            sprinkleCarry = 0f
        } else {
            sprinkleCarry += (at - previous).length
            val n = (sprinkleCarry / SPRINKLE_SPACING_MM).toInt()
            if (n > 0) {
                engine.dropFood(at, FoodKind.FLAKE, n.coerceAtMost(MAX_FLAKES_PER_MOVE))
                sprinkleCarry -= n * SPRINKLE_SPACING_MM
            }
        }
        lastSprinkle = at
        dismissHint()
    }

    fun endSprinkle() {
        lastSprinkle = null
        lastPanPx = null
    }

    /** A long press drops a pellet: it sinks fast, and the turtle loves it. */
    fun dropPellet(screenPx: Vec2) {
        if (state.value.edit.active || arrangingTable()) return
        val vp = viewport ?: return
        val cam = camera ?: return
        engine.dropFood(cam.screenToWorld(screenPx, 0f, vp), FoodKind.PELLET, 1)
        dismissHint()
    }

    fun dismissHint() {
        if (state.value.hintVisible) state.update { it.copy(hintVisible = false) }
    }

    private fun pushCamera() {
        val cam = camera ?: return
        val vp = viewport ?: return
        engine.setCamera(cam, vp)
        state.update { it.copy(zoom = cam.zoom) }
        refreshSelection()
    }

    // ------------------------------------------------------------ arranging

    fun setEditing(on: Boolean) {
        if (!on) finishGesture()
        if (!on) selected = null
        state.update { it.copy(edit = it.edit.copy(active = on, tool = if (on) it.edit.tool else EditTool.MOVE)) }
        refreshSelection()
        if (on) dismissHint()
    }

    fun setTool(tool: EditTool) {
        if (tool == EditTool.NET) selected = null
        state.update { it.copy(edit = it.edit.copy(tool = tool)) }
        refreshSelection()
    }

    fun undo() {
        val s = session ?: return
        viewModelScope.launch { onSession { s.undo() } }
    }

    fun redo() {
        val s = session ?: return
        viewModelScope.launch { onSession { s.redo() } }
    }

    /** Puts a new decoration where the camera is looking, selected, and starts arranging. */
    fun placeDecor(kindId: String) {
        val s = session ?: return
        val at = camera?.center ?: s.scene.value.size.center
        viewModelScope.launch {
            val d = onSession { s.placeDecor(kindId, at) } ?: return@launch
            selected = d.id
            state.update { it.copy(edit = it.edit.copy(active = true, tool = EditTool.MOVE)) }
            refreshSelection()
        }
    }

    /** The decoration under a point of the screen, the tallest if several overlap. */
    fun decorAt(screenPx: Vec2): DecorSpec? {
        val vp = viewport ?: return null
        val cam = camera ?: return null
        val s = session ?: return null
        val depth = s.scene.value.size.depthMm
        val slop = TOUCH_SLOP_PX / cam.pxPerMm(vp)
        return s.scene.value.decor.sortedByDescending { it.heightMm }.firstOrNull { d ->
            // Seen from above, a decoration covers its footprint and, nearer the camera, its top.
            val onFoot = d.covers(cam.screenToWorld(screenPx, depth, vp), slop)
            val onTop = d.covers(cam.screenToWorld(screenPx, depth - d.heightMm, vp), slop)
            onFoot || onTop
        }
    }

    private fun select(id: EntityId?) {
        selected = id
        refreshSelection()
    }

    /** A drag starts: true if it picked up a decoration (it then follows the finger). */
    fun beginDrag(screenPx: Vec2): Boolean {
        if (!state.value.edit.active || state.value.edit.tool != EditTool.MOVE) return false
        val d = decorAt(screenPx) ?: return false
        val vp = viewport ?: return false
        val cam = camera ?: return false
        selected = d.id
        dragBefore = d
        dragOffset = d.at - cam.screenToWorld(screenPx, session!!.scene.value.size.depthMm, vp)
        refreshSelection()
        return true
    }

    fun drag(screenPx: Vec2) {
        val before = dragBefore ?: return
        val vp = viewport ?: return
        val cam = camera ?: return
        val s = session ?: return
        val at = cam.screenToWorld(screenPx, s.scene.value.size.depthMm, vp) + dragOffset
        val angle = s.scene.value.decor(before.id)?.angle ?: before.angle
        viewModelScope.launch { onSession { s.dragDecor(before.id, at, angle) } }
    }

    /** Two fingers twisting turn the selected decoration. */
    fun rotateSelected(radians: Float) {
        if (!state.value.edit.active) return
        val s = session ?: return
        val d = selected?.let { s.scene.value.decor(it) } ?: return
        if (dragBefore == null) dragBefore = d
        viewModelScope.launch { onSession { s.dragDecor(d.id, d.at, d.angle + radians) } }
    }

    /** The fingers are off the glass: a drag or a twist becomes one undoable move. */
    fun finishGesture() {
        val before = dragBefore ?: return
        dragBefore = null
        val s = session ?: return
        viewModelScope.launch {
            // After the moves already sent have come back.
            onSession {
                kotlinx.coroutines.yield()
                s.endDrag(before)
            }
        }
    }

    /** The "turn" button: a twelfth of a turn, one undoable move. */
    fun turnSelected() {
        val s = session ?: return
        val d = selected?.let { s.scene.value.decor(it) } ?: return
        viewModelScope.launch {
            onSession {
                s.dragDecor(d.id, d.at, d.angle + (PI / 6).toFloat())
                kotlinx.coroutines.yield()
                s.endDrag(d)
            }
        }
    }

    fun removeSelected() {
        val s = session ?: return
        val id = selected ?: return
        selected = null
        refreshSelection()
        viewModelScope.launch { onSession { s.removeDecor(id) } }
    }

    /**
     * The net sweeps where the finger tapped and takes the creature nearest
     * the middle of its sweep, seen from above at whatever depth it swims.
     */
    private fun sweepNet(screenPx: Vec2) {
        val vp = viewport ?: return
        val cam = camera ?: return
        val s = session ?: return
        val pxPerMm = cam.pxPerMm(vp)
        val radiusPx = max(NET_RADIUS_PX, 6f * pxPerMm)
        viewModelScope.launch {
            val now = withContext(background) { runCatching { engine.snapshot() }.getOrDefault(emptyList()) }
            val scene = s.scene.value
            val best = now.mapNotNull { c ->
                val spec = scene.creature(c.id) ?: return@mapNotNull null
                val onScreen = cam.worldToScreen(Vec2(c.x, c.y), c.z, vp)
                val reach = radiusPx + spec.lengthMm * 0.4f * pxPerMm * DepthProjection.DEFAULT.scaleAt(c.z)
                val d = (onScreen - screenPx).length
                if (d <= reach) Triple(c, spec, d / reach) else null
            }.minByOrNull { it.third }
            val caught = best?.let { (c, spec, _) ->
                if (onSession { s.net(c.id, Vec2(c.x, c.y), c.z) }) SpeciesCatalog[spec.speciesId]?.displayName ?: "creature" else null
            }
            sweeps++
            state.update { it.copy(edit = it.edit.copy(sweep = NetSweep(sweeps, screenPx, radiusPx, caught))) }
        }
    }

    private fun refreshSelection() {
        val id = selected
        val s = session
        val vp = viewport
        val cam = camera
        val d = if (id != null && s != null) s.scene.value.decor(id) else null
        val sel = if (d != null && vp != null && cam != null && state.value.edit.active) {
            val depth = s!!.scene.value.size.depthMm - d.heightMm * 0.5f
            SelectionUi(
                id = d.id,
                centerPx = cam.worldToScreen(d.at, depth, vp),
                radiusPx = d.radiusMm * cam.pxPerMm(vp) * DepthProjection.DEFAULT.scaleAt(depth) * 1.12f,
                name = d.kind.displayName,
            )
        } else {
            null
        }
        if (sel != state.value.edit.selection) state.update { it.copy(edit = it.edit.copy(selection = sel)) }
    }

    // ------------------------------------------------------------ sharing

    /** Shares this lagoon: the other devices join it, and the fish swim from screen to screen. */
    fun shareLagoon(route: ShareRoute) {
        val c = connector ?: return
        val s = session ?: return
        val screen = screenMm ?: return
        if (shared != null || state.value.share.phase == SharePhase.CONNECTING) return
        setShare { it.copy(phase = SharePhase.CONNECTING, message = null) }
        userStopped = false
        shareJob = viewModelScope.launch {
            val conn = try {
                c.host(deviceName, route)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failShare(e, "Could not share the lagoon")
                return@launch
            }
            // Stopped from here on: the connection made is closed, not left announcing a lagoon.
            try {
                // The same lagoon, every creature where it swims, now on the network.
                val scene = s.scene.value.withPlaces(withContext(background) { places() })
                val random = options.seed?.let { Random(it + 1) } ?: Random.Default
                val ns = TankSession(scene, conn.link, random)
                val sh = SharedTank(
                    ns, conn.link, EngineSim(engine, background), clockS,
                    SharedTank.soloLayout(conn.link.self, screen, scene.size), owners = emptyList(), onEvent = ::logEvent,
                )
                engine.setFoodSlot(conn.link.self.slot)
                begin(conn, ns, sh, ShareRole.HOST)
            } catch (e: CancellationException) {
                conn.close()
                throw e
            }
        }
    }

    /** Joins another device's lagoon. This device's own is saved and comes back on leaving. */
    fun joinLagoon(target: JoinTarget) = join(target, rejoining = false)

    private fun join(target: JoinTarget, rejoining: Boolean) {
        val c = connector ?: return
        val screen = screenMm ?: return
        if (shared != null || state.value.share.phase == SharePhase.CONNECTING) return
        if (!rejoining) {
            stopRejoining()
            userStopped = false
            // A lagoon joined afresh: no old self there to let go.
            joinKey = 0
        }
        lastTarget = target
        setShare { it.copy(phase = SharePhase.CONNECTING, message = if (rejoining) it.message else null) }
        shareJob = viewModelScope.launch {
            val conn = try {
                c.join(deviceName, target)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failShare(e, "Could not join the lagoon")
                return@launch
            }
            try {
                joined(conn, screen, was = if (rejoining) joinKey else 0)
            } catch (e: CancellationException) {
                // Stopped while waiting for the lagoon: the connection made is closed, not left half joined.
                conn.close()
                throw e
            }
        }
    }

    /** The connection is made: asks the host in, and on its answer joins its lagoon. */
    private suspend fun joined(conn: ShareConnection, screen: ScreenMm, was: Long) {
        val join = SharedTank.requestJoin(conn.link, screen, JOIN_TIMEOUT_MS, brings(), was)
        if (join == null) {
            conn.close()
            failShare(null, "The lagoon did not answer")
            return
        }
        joinKey = join.key
        saveNow()
        // This device's own lagoon stops feeding the engine before it is emptied for the shared one.
        sessionJob?.cancel()
        sync.reset()
        val random = options.seed?.let { Random(it + conn.link.self.slot) } ?: Random.Default
        val ns = TankSession(join.scene, conn.link, random)
        val sh = SharedTank(ns, conn.link, EngineSim(engine, background), clockS, join.layout, join.owners, onEvent = ::logEvent)
        engine.setFoodSlot(conn.link.self.slot)
        begin(conn, ns, sh, ShareRole.GUEST)
    }

    private fun begin(conn: ShareConnection, ns: TankSession, sh: SharedTank, r: ShareRole) {
        connection = conn
        shared = sh
        role = r
        selected = null
        // Every creature arrives in the engine as a ghost: the shared lagoon's next tick takes over
        // those this device simulates (it decides that on its own thread, not this one).
        sync.simulatesHere = { false }
        if (options.trace) sh.trace = { line -> netLog(json("trace", "t" to sh.sharedNow(), "self" to sh.self.slot, "m" to line)) }
        attach(ns, persist = options.persist && r == ShareRole.HOST, context = shareThread) {
            logShareStart(sh, ns, r)
            sh.run()
        }
        val job = sessionJob!!
        within(job).launch {
            var screens = 0
            sh.layout.collect { layout ->
                applySharedCamera(layout)
                setShare { it.copy(devices = devicesOnTable(layout, sh.self), tank = layout.tank, arranging = layout.arranging) }
                // Another screen came in: say how to line them up, for a moment.
                val n = layout.placements.size
                if (n > screens && n > 1 && !layout.arranging) offerToArrange()
                if (layout.arranging) setShare { it.copy(arrangeHint = false) }
                screens = n
            }
        }
        within(job).launch {
            sh.status.collect { st ->
                setShare {
                    it.copy(
                        phase = SharePhase.SHARED, role = r, connected = st.connected, rttMs = st.rttMs,
                        arrived = st.handoffsIn, left = st.handoffsOut, here = st.owned,
                    )
                }
                val now = clockS()
                if (now - lastStatusLog >= STATUS_LOG_S) {
                    lastStatusLog = now
                    logStatus(sh, st)
                }
                if (st.gone) endShare("The lagoon went on without this device", rejoin = r == ShareRole.GUEST)
            }
        }
        // Out of touch, nothing changes, so nothing is said: the time is checked on its own.
        if (r == ShareRole.GUEST) within(job).launch {
            var lostSince: Double? = null
            while (true) {
                delay(1_000)
                val now = clockS()
                if (sh.status.value.connected) {
                    lostSince = null
                } else {
                    val since = lostSince ?: now.also { lostSince = it }
                    if (now - since > GIVE_UP_S) endShare("Lost touch with ${state.value.share.hostName ?: "the lagoon"}", rejoin = true)
                }
            }
        }
        within(job).launch {
            conn.ended.collect { reason ->
                // What the link said, kept: a guest's message cannot tell a host that stopped from a link that broke.
                netLog(json("ended", "t" to sh.sharedNow(), "self" to sh.self.slot, "reason" to reason))
                // A guest cannot tell a host that stopped from a link that broke: it tries to rejoin, a while.
                endShare(
                    if (r == ShareRole.GUEST) "${state.value.share.hostName ?: "The host"} stopped sharing" else "Sharing stopped: $reason",
                    rejoin = r == ShareRole.GUEST,
                )
            }
        }
        if (options.arrange && r == ShareRole.HOST) within(job).launch(shareThread) { sh.setArranging(true) }
        within(job).launch { watchIdle() }
    }

    /** The screens on the table; two devices of the same name (two of one model) are told apart by number. */
    private fun devicesOnTable(layout: Layout, self: DeviceId): List<ShareDeviceUi> {
        val names = layout.placements.groupingBy { it.device.name }.eachCount()
        return layout.placements.map { p ->
            val name = p.device.name.replace('_', ' ')
            ShareDeviceUi(
                name = if ((names[p.device.name] ?: 0) > 1) "$name ${p.device.slot + 1}" else name,
                rect = p.rect,
                self = p.device == self,
                host = p.device.slot == SharedTank.HOST_SLOT,
                id = p.device,
                turns = p.turns,
            )
        }
    }

    // ------------------------------------------------------------ the table

    private fun arrangingTable() = shared != null && state.value.share.arranging

    private var lastTouchS = 0.0

    /** A finger on the glass: the buttons come back, for a while. */
    fun touched() {
        lastTouchS = clockS()
        if (state.value.hudHidden) state.update { it.copy(hudHidden = false) }
    }

    /** Fades the buttons of a shared screen nobody has touched for [HUD_IDLE_S], until it is touched. */
    private suspend fun watchIdle() {
        lastTouchS = clockS()
        while (true) {
            delay(1_000)
            val s = state.value
            val idle = clockS() - lastTouchS > HUD_IDLE_S && !s.share.arranging && !s.share.arrangeHint && !s.edit.active
            if (idle != s.hudHidden) state.update { it.copy(hudHidden = idle) }
        }
    }

    private var hintJob: Job? = null

    private fun offerToArrange() {
        setShare { it.copy(arrangeHint = true) }
        hintJob?.cancel()
        hintJob = viewModelScope.launch {
            delay(ARRANGE_HINT_MS)
            setShare { it.copy(arrangeHint = false) }
        }
    }

    fun dismissArrangeHint() {
        hintJob?.cancel()
        setShare { it.copy(arrangeHint = false) }
    }

    /** Lays [device]'s screen on the table at [center] (mm), turned [turns]: from the map, on any device. */
    fun arrangeScreen(device: DeviceId, center: Vec2, turns: Int) {
        val sh = shared ?: return
        viewModelScope.launch(shareThread) { sh.arrange(device, center, turns) }
    }

    /** Starts or ends arranging the screens, on every device. */
    fun setArranging(on: Boolean) {
        val sh = shared ?: return
        viewModelScope.launch(shareThread) { sh.setArranging(on) }
    }

    /** A finger began to move from [start]: while arranging, did it come onto this screen over an edge? */
    fun strokeStart(start: Vec2, toward: Vec2, atMs: Long = signals.nowMs()) {
        if (!arrangingTable()) return
        val k = glassPxPerMm() ?: return
        val vp = viewport ?: return
        val hit = EdgeSwipes.entering(start, toward, vp.widthPx, vp.heightPx, EdgeSwipes.MARGIN_MM * k) ?: return
        swipe(hit, entering = true, k, atMs)
    }

    /** A finger was lifted at [end]: while arranging, did it leave this screen over an edge? */
    fun strokeEnd(from: Vec2, end: Vec2, atMs: Long = signals.nowMs()) {
        if (!arrangingTable()) return
        val k = glassPxPerMm() ?: return
        val vp = viewport ?: return
        val hit = EdgeSwipes.leaving(from, end, vp.widthPx, vp.heightPx, EdgeSwipes.MARGIN_MM * k) ?: return
        swipe(hit, entering = false, k, atMs)
    }

    private fun swipe(hit: EdgeSwipes.AtEdge, entering: Boolean, pxPerMm: Float, atMs: Long) {
        val sh = shared ?: return
        // When the finger was there, not when this device got round to it.
        val agoS = ((signals.nowMs() - atMs).coerceAtLeast(0L)) / 1000.0
        netLog(json("swipe", "self" to sh.self.slot, "t" to sh.sharedNow() - agoS, "ago" to agoS, "edge" to hit.edge.name, "along" to hit.alongPx / pxPerMm, "entering" to entering))
        viewModelScope.launch(shareThread) { sh.edgeSwipe(hit.edge, hit.alongPx / pxPerMm, entering, agoS) }
    }

    /** Pixels per mm of glass, as the shared camera draws it (life size). */
    private fun glassPxPerMm(): Float? {
        val vp = viewport ?: return null
        return camera?.pxPerMm(vp)
    }

    /**
     * What this device's own lagoon brings to another's: every creature where
     * it swims and every decoration, from the middle of the screen. Its own
     * tank is bigger than its screen, so the places are drawn together (the
     * same way for all, keeping how they lie) to come in under its screen.
     * Only what is its own: visitors of a lagoon it hosted went home.
     */
    private suspend fun brings(): Visitors? {
        val s = session ?: return null
        val cam = camera ?: return null
        val screen = screenMm ?: return null
        val scene = s.scene.value.withPlaces(withContext(background) { places() }).withoutVisitors()
        val half = Vec2(screen.widthMm * 0.45f, screen.heightMm * 0.45f)
        fun underScreen(points: List<Vec2>): List<Vec2> {
            val rel = points.map { Turns.toScreen(it - cam.center, cam.turns) }
            val k = rel.fold(1f) { k, p -> minOf(k, half.x / maxOf(kotlin.math.abs(p.x), 1e-3f), half.y / maxOf(kotlin.math.abs(p.y), 1e-3f)) }
            return rel.map { it * k }
        }
        val creatures = underScreen(scene.creatures.map { it.spawnAt })
        val decor = underScreen(scene.decor.map { it.at })
        return Visitors(
            creatures = scene.creatures.mapIndexed { i, c -> c.copy(spawnAt = creatures[i]) },
            decor = scene.decor.mapIndexed { i, d -> d.copy(at = decor[i]) },
            skins = scene.withoutUnusedSkins().skins,
        ).takeIf { !it.isEmpty }
    }

    /** Stops sharing: a guest goes back to its own lagoon, a host keeps its lagoon with every creature in it. */
    fun stopSharing() {
        userStopped = true
        stopRejoining()
        if (shared == null) {
            shareJob?.cancel()
            setShare { it.copy(phase = SharePhase.OFF) }
            return
        }
        viewModelScope.launch { finish(graceful = true, message = null) }
    }

    /**
     * The app went to the background. Its lagoon only swims while it is on
     * screen, so a shared one would leave its creatures frozen: it leaves
     * instead, handing them over (a host ends the lagoon for everyone).
     */
    fun onBackground() {
        // Also a share still connecting, or a guest trying to rejoin: either would finish unseen.
        val busy = state.value.share.phase == SharePhase.CONNECTING || rejoinJob?.isActive == true
        if (shared != null || busy) stopSharing()
    }

    private fun endShare(message: String, rejoin: Boolean = false) {
        if (shared == null) return
        val host = state.value.share.hostName
        viewModelScope.launch {
            finish(graceful = false, message = message)
            // Not if Stop was tapped meanwhile: rejoining then would go against the user's choice.
            if (rejoin && !userStopped) startRejoining(host)
        }
    }

    // ------------------------------------------------------------ rejoining

    /** The lagoon this device last joined, to try again if the link breaks. */
    private var lastTarget: JoinTarget? = null
    /** The key the host let this device in with: shown when joining again, so its old self is let go at once. */
    private var joinKey = 0L
    /** Stop was tapped since the last share or join began: nothing tries again by itself. */
    private var userStopped = false
    private var rejoinJob: Job? = null

    /**
     * The link to the host broke (or the host stopped: a guest cannot tell).
     * Home again, it tries to join the same lagoon for [REJOIN_S], saying so;
     * a link that dropped for a moment (Bluetooth does) heals by itself.
     */
    private fun startRejoining(host: String?) {
        val target = lastTarget ?: return
        val who = host ?: "the lagoon"
        setShare { it.copy(rejoining = true, message = "Lost touch with $who: trying to rejoin") }
        rejoinJob?.cancel()
        rejoinJob = viewModelScope.launch {
            val until = clockS() + REJOIN_S
            while (shared == null && clockS() < until) {
                if (state.value.share.phase == SharePhase.OFF) join(target, rejoining = true)
                delay(REJOIN_RETRY_MS)
            }
            if (shared == null) {
                // A try still waiting for an answer would say something else, later: it stops here.
                shareJob?.cancel()
                setShare { it.copy(phase = SharePhase.OFF, rejoining = false, message = "Could not rejoin $who") }
            } else {
                setShare { it.copy(rejoining = false, message = null) }
            }
        }
    }

    private fun stopRejoining() {
        rejoinJob?.cancel()
        rejoinJob = null
        if (state.value.share.rejoining) setShare { it.copy(rejoining = false, message = null) }
    }

    private suspend fun finish(graceful: Boolean, message: String?) {
        val sh = shared ?: return
        val conn = connection
        val r = role
        shared = null
        connection = null
        role = null
        sessionJob?.cancel()
        // A guest's session is the host's lagoon: dropped at once, so nothing saves it as this
        // device's own while the goodbye goes out (the app may go to the background meanwhile).
        if (r == ShareRole.GUEST) session = null
        if (graceful) {
            runCatching { withContext(shareThread) { sh.leave() } }
            delay(GOODBYE_MS) // the goodbye goes out before the connection closes
        }
        conn?.close()
        // When it stopped simulating, so a log can close what it simulated there and then.
        netLog(json("left", "t" to sh.sharedNow(), "self" to sh.self.slot, "why" to (message ?: "stopped")))
        sync.simulatesHere = { true }
        engine.setFoodSlot(0)
        val screen = screenMm
        val vp = viewport
        if (r == ShareRole.HOST) {
            // Everything in the lagoon is this device's again, where it swims; what guests brought went home.
            val scene = sh.session.scene.value.withoutVisitors()
            withContext(background) { engine.exchange(SimInput(take = scene.creatures.map { Take(it.id, null) })) }
            val places = withContext(background) { places() }
            val random = options.seed?.let { Random(it + 2) } ?: Random.Default
            val s = TankSession(scene.withPlaces(places), LoopbackLink(), random)
            attach(s, persist = options.persist) { s.run() }
        } else {
            // Back to this device's own lagoon, as it was saved on joining.
            sync.reset()
            session = null
            restored = if (options.persist) Result.success(runCatching { lagoonStore.load() }.getOrNull()) else Result.success(null)
            if (screen != null) createSession(screen)
        }
        camera = null
        state.update { it.copy(hudHidden = false) }
        setShare { ShareUi(relay = it.relay, message = message) }
        if (vp != null && screen != null) {
            val size = session?.scene?.value?.size
            if (size != null) {
                camera = Camera.initial(vp, size)
                pushCamera()
            }
        }
    }

    private fun failShare(e: Exception?, what: String) {
        val why = e?.message?.takeIf { it.isNotBlank() }
        // While rejoining, a try that fails says nothing new: it tries again.
        setShare { it.copy(phase = SharePhase.OFF, message = if (it.rejoining) it.message else if (why != null) "$what: $why" else what) }
    }

    /** Starts looking for lagoons shared nearby (while the share sheet is open). */
    fun lookForLagoons(on: Boolean) {
        val c = connector ?: return
        if (on) {
            c.discover()
            if (nearbyJob == null) nearbyJob = viewModelScope.launch { c.nearby.collect { n -> setShare { it.copy(nearby = n) } } }
        } else {
            c.stopDiscovery()
            nearbyJob?.cancel()
            nearbyJob = null
        }
    }

    private var nearbyJob: Job? = null

    fun setRelayAddress(text: String) = setShare { it.copy(relay = text) }

    /** Whether the local network may be reached; without it, nothing can be shared. */
    fun setLocalNetworkAllowed(allowed: Boolean) {
        setShare { it.copy(localNetwork = allowed) }
        if (!allowed) lookForLagoons(false)
    }

    fun localNetworkRefused() = setShare {
        it.copy(localNetwork = false, message = "Sharing needs access to the local network: allow it in the app's settings.")
    }

    fun dismissShareMessage() = setShare { it.copy(message = null) }

    private fun setShare(f: (ShareUi) -> ShareUi) = state.update { it.copy(share = f(it.share)) }

    /** Shared, the camera looks life size at this screen's place on the table, around the parallax point all share. */
    private fun applySharedCamera(layout: Layout) {
        val vp = viewport ?: return
        val sh = shared ?: return
        val place = layout.placement(sh.self) ?: return
        val rect = place.rect
        // Turned on the table, the glass's width runs along the table's height: life size either way.
        val cam = Camera(
            center = rect.center, zoom = vp.widthPx / (vp.basePxPerMm * place.screen.widthMm),
            parallaxOrigin = layout.origin, turns = place.turns,
        )
        camera = cam
        pushCamera()
        // What this screen shows of the table, and what lies on its floor: logs from every device must agree.
        val scene = session?.scene?.value
        netLog(
            json(
                "view", "self" to sh.self.slot, "t" to sh.sharedNow(),
                "rect" to RawJson("[${rect.x},${rect.y},${rect.w},${rect.h}]"), "turns" to place.turns,
                "center" to RawJson("[${cam.center.x},${cam.center.y}]"), "origin" to RawJson("[${cam.origin.x},${cam.origin.y}]"),
                "pxPerMm" to cam.pxPerMm(vp), "vp" to RawJson("[${vp.widthPx},${vp.heightPx}]"),
                "tank" to RawJson(scene?.size?.let { "[${it.widthMm},${it.heightMm},${it.depthMm}]" } ?: "[]"),
                "decor" to RawJson(scene?.decor?.joinToString(",", "[", "]") { "[${it.id.raw},\"${it.kindId}\",${it.at.x},${it.at.y},${it.angle}]" } ?: "[]"),
            ),
        )
    }

    /** Shares or joins as the launch asked (tests across emulators), once the lagoon is up. */
    private fun autoShare() {
        val launch = options.share ?: return
        if (autoShared) return
        autoShared = true
        // "wifi" or "bluetooth" instead of an address: nearby, as from the share sheet.
        val nearbyVia = when (launch.relay?.lowercase()) {
            "wifi" -> NearbyLagoon.Via.WIFI
            "bluetooth" -> NearbyLagoon.Via.BLUETOOTH
            "wifidirect" -> NearbyLagoon.Via.WIFI_DIRECT
            else -> null
        }
        val relay = (if (nearbyVia == null) RelayAddress.parse(launch.relay) else null) ?: RelayAddress.EMULATOR_HOST
        if (nearbyVia == null) setShare { it.copy(relay = relay.toString()) }
        if (launch.host) {
            // The relay may not be up yet either: try for a while too.
            viewModelScope.launch {
                val until = clockS() + AUTO_JOIN_S
                while (shared == null && clockS() < until) {
                    if (state.value.share.phase == SharePhase.OFF) {
                        shareLagoon(if (nearbyVia != null) ShareRoute.Nearby else ShareRoute.Relay(relay, launch.session))
                    }
                    delay(AUTO_JOIN_RETRY_MS)
                }
            }
        } else {
            if (nearbyVia != null) lookForLagoons(true)
            // The host may not be up yet: try for a while.
            viewModelScope.launch {
                val until = clockS() + AUTO_JOIN_S
                while (shared == null && clockS() < until) {
                    if (state.value.share.phase == SharePhase.OFF) {
                        val target = if (nearbyVia == null) {
                            JoinTarget.Relay(relay, launch.session)
                        } else {
                            connector?.nearby?.value?.firstOrNull { it.via == nearbyVia }?.let { JoinTarget.Nearby(it) }
                        }
                        if (target != null) joinLagoon(target)
                    }
                    delay(AUTO_JOIN_RETRY_MS)
                }
            }
        }
    }

    /** The first lines of a shared lagoon's log, before it runs (on its own thread: it reads who owns what). */
    private fun logShareStart(sh: SharedTank, ns: TankSession, r: ShareRole) {
        netLog(json("share", "role" to r.name.lowercase(), "self" to sh.self.slot, "name" to sh.self.name, "t" to sh.sharedNow()))
        // Who is in the lagoon as it starts here, so a log can account for every one of them.
        netLog(json("scene", "self" to sh.self.slot, "ids" to RawJson(ns.scene.value.creatures.joinToString(",", "[", "]") { it.id.raw.toString() }),
                // What this device simulates from the start (a guest's own fish), for the checks across devices.
                "mine" to RawJson(ns.scene.value.creatures.filter { sh.ownerOf(it.id) == sh.self }.joinToString(",", "[", "]") { it.id.raw.toString() }),
            ),
        )
    }

    private fun logEvent(e: ShareEvent) {
        val self = shared?.self?.slot ?: -1
        netLog(
            when (e) {
                is ShareEvent.Took -> json("took", "t" to e.t, "self" to self, "id" to e.id.raw, "epoch" to e.epoch)
                is ShareEvent.Released -> json("released", "t" to e.t, "self" to self, "id" to e.id.raw, "to" to (e.to?.slot ?: -1))
                is ShareEvent.FoodSent -> json("food_sent", "t" to e.t, "self" to self, "id" to e.id, "to" to e.to.slot, "mg" to e.mg)
                is ShareEvent.FoodTaken -> json("food_taken", "t" to e.t, "self" to self, "id" to e.id, "mg" to e.mg)
                is ShareEvent.DeviceLost -> json("lost", "t" to e.t, "self" to self, "device" to e.device.slot, "taken" to e.taken)
                is ShareEvent.Fenced -> json("fenced", "t" to e.t, "self" to self, "fenced" to e.fenced)
                is ShareEvent.Stitched -> json("stitched", "t" to e.t, "self" to self, "from" to e.from.slot, "to" to e.to.slot)
            },
        )
    }

    private fun logStatus(sh: SharedTank, st: ShareStatus) {
        // What the scene says lies on the floor, against what the engine draws: they must be the same.
        val synced = sync.describeDecor()
        val t = sh.sharedNow()
        viewModelScope.launch {
            val drawn = withContext(background) { engine.describeDecor() }
            netLog(json("floor", "t" to t, "self" to sh.self.slot, "scene" to RawJson(synced), "engine" to RawJson(drawn)))
        }
        val l = sh.ledger
        netLog(
            json(
                "status", "t" to sh.sharedNow(), "self" to sh.self.slot, "devices" to st.devices, "owned" to st.owned,
                "creatures" to sh.session.scene.value.creatures.size,
                "bytesIn" to (connection?.bytesIn ?: 0L), "bytesOut" to (connection?.bytesOut ?: 0L),
                "queued" to (connection?.queued ?: 0), "relayQ" to (connection?.relayBacklog ?: 0),
                "sentBy" to RawJson((connection?.sentByKind ?: emptyMap()).entries.joinToString(",", "{", "}") { "\"${it.key}\":${it.value}" }),
                "in" to st.handoffsIn, "out" to st.handoffsOut, "connected" to st.connected,
                "rtt" to (st.rttMs ?: -1f), "dropped" to l.dropped, "eaten" to l.eaten, "decomposed" to l.decomposed,
                "sent" to l.sent, "received" to l.received, "water" to l.inWater,
            ),
        )
    }

    /** Already JSON (an array of numbers built here): written as it is, not as a string. */
    @JvmInline private value class RawJson(val text: String)

    private fun json(event: String, vararg fields: Pair<String, Any>): String = buildString {
        append("{\"ev\":\"").append(event).append('"')
        for ((k, v) in fields) {
            append(",\"").append(k).append("\":")
            when (v) {
                is RawJson -> append(v.text)
                is String -> {
                    // Every string a string: a device named "[Kitchen]" must not be taken for an array.
                    append('"')
                    for (ch in v) when {
                        ch == '"' -> append("\\\"")
                        ch == '\\' -> append("\\\\")
                        ch < ' ' -> append(String.format(Locale.US, "\\u%04x", ch.code))
                        else -> append(ch)
                    }
                    append('"')
                }
                is Double -> append(String.format(Locale.US, "%.4f", v))
                is Float -> append(String.format(Locale.US, "%.4f", v))
                else -> append(v)
            }
        }
        append('}')
    }

    // ------------------------------------------------------------ tank

    /** Releases a batch of a species where the camera is looking. */
    fun release(speciesId: String) {
        val s = session ?: return
        val species = SpeciesCatalog.require(speciesId)
        val around = camera?.center
        viewModelScope.launch { onSession { s.add(speciesId, species.addBatch, around = around) } }
    }

    // ------------------------------------------------------------ drawn fish

    private var scanJob: Job? = null

    /**
     * Reads a photo of the coloured-in page ([read] opens it; null or a
     * throw when it cannot be) and cuts the fish out of it, off the main
     * thread. The result waits in [DrawUi] for [releaseDrawing].
     */
    fun scanDrawing(read: suspend () -> Picture?) {
        scanJob?.cancel()
        state.update { it.copy(draw = it.draw.copy(phase = DrawPhase.SCANNING, skin = null)) }
        scanJob = viewModelScope.launch {
            val picture = withContext(background) {
                try {
                    read()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
            }
            if (picture == null) {
                state.update { it.copy(draw = it.draw.copy(phase = DrawPhase.UNREADABLE)) }
                return@launch
            }
            when (val r = withContext(background) { PageScanner.scan(picture) }) {
                is ScanResult.Found -> state.update { it.copy(draw = it.draw.copy(phase = DrawPhase.FOUND, skin = r.skin)) }
                ScanResult.NoPage -> state.update { it.copy(draw = it.draw.copy(phase = DrawPhase.NO_PAGE)) }
            }
        }
    }

    /** Lets the scanned fish into the lagoon where the camera looks. */
    fun releaseDrawing() {
        val s = session ?: return
        val skin = state.value.draw.skin ?: return
        viewModelScope.launch {
            val around = camera?.center
            val ok = onSession { s.addDrawn(skin, around = around) }
            state.update { it.copy(draw = it.draw.copy(phase = if (ok) DrawPhase.RELEASED else DrawPhase.FULL, skin = if (ok) null else skin)) }
        }
    }

    /** No camera app answered: choosing a photo is the way. */
    fun cameraUnavailable() {
        state.update { it.copy(draw = it.draw.copy(phase = DrawPhase.NO_CAMERA, skin = null)) }
    }

    /** The sheet closed: a fish found and not yet released waits for it to open again; messages go. */
    fun closeDrawing() {
        val phase = state.value.draw.phase
        if (phase != DrawPhase.FOUND && phase != DrawPhase.SCANNING) dismissDrawing()
    }

    /** Back to the start: another page, another photo. */
    fun dismissDrawing() {
        scanJob?.cancel()
        state.update { it.copy(draw = it.draw.copy(phase = DrawPhase.IDLE, skin = null)) }
    }

    fun resetTank() {
        val s = session ?: return
        selected = null
        viewModelScope.launch { onSession { s.reset() } }
    }

    // ------------------------------------------------------------ settings & quality

    fun setQualityMode(mode: QualityMode) {
        viewModelScope.launch { settingsStore.setQuality(mode) }
    }

    fun setShowStats(show: Boolean) {
        viewModelScope.launch { settingsStore.setShowStats(show) }
    }

    fun setSound(on: Boolean) {
        viewModelScope.launch { settingsStore.setSound(on) }
    }

    /** While a finger drags the slider the engine follows at once; the setting is kept when it lets go. */
    fun previewSoundVolume(volume: Float) {
        state.update { it.copy(soundVolume = volume.coerceIn(0f, 1f)) }
        if (options.sound == null && settings.sound) engine.setSound(volume.coerceIn(0f, 1f))
    }

    fun setSoundVolume(volume: Float) {
        viewModelScope.launch { settingsStore.setSoundVolume(volume) }
    }

    private fun applySound() = engine.setSound(soundVolume())

    // ------------------------------------------------------------ day and night

    private var lastDaylightMs = 0L

    /** Which light: the launch's word first (tests run at noon), then the settings. */
    internal fun timeOfDay(): TimeOfDay = options.timeOfDay ?: settings.timeOfDay

    private fun applyDaylight(nowMs: Long = lastDaylightMs) {
        lastDaylightMs = nowMs
        val time = timeOfDay()
        state.update { it.copy(timeOfDay = settings.timeOfDay) }
        engine.setDaylight(time.daylight(localHours()))
    }

    fun setTimeOfDay(time: TimeOfDay) {
        viewModelScope.launch { settingsStore.setTimeOfDay(time) }
    }

    /** What the engine plays at: the launch's word first (tests), then the settings. */
    internal fun soundVolume(): Float = options.sound ?: if (settings.sound) settings.soundVolume else 0f

    private fun applyQuality() {
        val tier = when {
            options.quality != null -> options.quality
            settings.quality is QualityMode.Fixed -> (settings.quality as QualityMode.Fixed).tier
            else -> governor.tier
        }
        engine.setQuality(tier)
        state.update { it.copy(tier = tier) }
    }

    private fun startStats() {
        if (statsJob != null) return
        statsJob = viewModelScope.launch {
            var lastGovernorMs = 0L
            var lastPulseMs = 0L
            var lastPositions: Map<EntityId, CreatureState>? = null
            while (isActive) {
                val stats = withContext(background) { engine.stats() }
                val gpu = if (state.value.gpu.isEmpty() && stats.vulkan == VulkanState.RENDERING) {
                    withContext(background) { engine.gpuName() }
                } else {
                    state.value.gpu
                }
                // Shown only in the statistics panel: while it is closed, a new state (and the whole lagoon
                // screen recomposed) only when what the screen does show changes, its sound or its Vulkan.
                state.update { cur ->
                    val shown = when {
                        cur.showStats -> stats
                        cur.stats.audio == stats.audio && cur.stats.vulkan == stats.vulkan -> cur.stats
                        else -> cur.stats.copy(audio = stats.audio, vulkan = stats.vulkan)
                    }
                    cur.copy(stats = shown, vulkanUnsupported = stats.vulkan == VulkanState.UNSUPPORTED, gpu = gpu)
                }
                val now = signals.nowMs()
                if (now - lastGovernorMs >= GOVERNOR_PERIOD_MS) {
                    lastGovernorMs = now
                    onPerfSample(stats, now)
                }
                if (options.pulse && now - lastPulseMs >= PULSE_PERIOD_MS) {
                    lastPulseMs = now
                    val creatures = withContext(background) { engine.snapshot() }
                    netLog(Pulse.line(stats, lastPositions, creatures))
                    lastPositions = creatures.associateBy { it.id }
                }
                delay(STATS_PERIOD_MS)
            }
        }
    }

    /** One governor step. Public for tests. */
    fun onPerfSample(stats: EngineStats, nowMs: Long) {
        // Following the clock, the light moves on (a twilight lasts about an hour: every half minute is smooth).
        if (timeOfDay() == TimeOfDay.LOCAL && nowMs - lastDaylightMs >= DAYLIGHT_EVERY_MS) applyDaylight(nowMs)
        if (options.quality != null || settings.quality !is QualityMode.Auto) return
        if (stats.vulkan != VulkanState.RENDERING || stats.fps <= 0f) return
        val headroom = signals.thermalHeadroom()
        val ignored = signals.thermalIsSimulated
        state.update { it.copy(thermalHeadroom = headroom, thermalIgnored = ignored) }
        // The first seconds include pipeline creation and shader warm-up: not a verdict on the device.
        val start = firstRenderMs ?: nowMs.also { firstRenderMs = it }
        if (nowMs - start < WARMUP_MS) return
        val before = governor.tier
        val sample = PerfSample(nowMs, stats.fps, signals.refreshRateHz(), stats.workMs, if (ignored) null else headroom)
        if (governor.onSample(sample) != before) applyQuality()
    }

    override fun onCleared() {
        connection?.close()
        connector?.stopDiscovery()
        engine.close()
    }

    companion object {
        /** How often the light is brought up to the clock. */
        const val DAYLIGHT_EVERY_MS = 30_000L
        const val HINT_MS = 7_000L
        const val ARRANGE_HINT_MS = 10_000L
        const val HUD_IDLE_S = 6.0
        const val STATS_PERIOD_MS = 500L
        const val GOVERNOR_PERIOD_MS = 2_000L
        const val PULSE_PERIOD_MS = 5_000L
        /** A window this much larger than any before (unfolding) widens the lagoon. */
        const val GROW_AREA_RATIO = 1.3f
        const val WARMUP_MS = 6_000L
        const val SPRINKLE_SPACING_MM = 3.5f
        const val FIRST_PINCH = 3
        const val MAX_FLAKES_PER_MOVE = 6
        const val DOUBLE_TAP_MS = 300L
        const val DOUBLE_TAP_PX = 60f
        const val SAVE_DEBOUNCE_MS = 1_500L
        const val JOIN_TIMEOUT_MS = 8_000L
        const val GOODBYE_MS = 150L
        /** A guest out of touch with the host this long gives up and goes back to its own lagoon. */
        const val GIVE_UP_S = 6.0
        const val REJOIN_S = 30.0
        const val REJOIN_RETRY_MS = 2_000L
        const val STATUS_LOG_S = 2.0
        const val AUTO_JOIN_S = 90.0
        const val AUTO_JOIN_RETRY_MS = 2_000L
        /** How far from a decoration's outline a finger still picks it up. */
        const val TOUCH_SLOP_PX = 24f
        /** The net's sweep, at least this wide on screen. */
        const val NET_RADIUS_PX = 70f
    }
}
