package com.jpcottin.tairoto.world

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext

/** The timings of a shared lagoon. */
data class ShareConfig(
    /** How often a device swaps states with its neighbours: 15 times a second. */
    val tickS: Double = 1.0 / 15.0,
    /** Every so many ticks every creature goes to every device, not only those near its screen. */
    val farEveryTicks: Int = 4,
    /** Every so many ticks a device pings the host, renewing its lease. */
    val pingEveryTicks: Int = 4,
    val scentEveryTicks: Int = 8,
    /** Every so many ticks a device says where its food near other screens is: it drifts, and is dead-reckoned between. */
    val foodEveryTicks: Int = 3,
    /**
     * When some device's pings come back slower than [slowRttS], every device
     * sends its states, food and scents half as often (down to a [maxPace]th),
     * until they come back faster than [easyRttS] again: a narrow link
     * (Bluetooth) that falls behind then catches up, instead of the delay
     * growing until its device is given up on. Pings and hand-overs are never
     * slowed down.
     */
    val maxPace: Int = 4,
    val slowRttS: Double = 0.35,
    val easyRttS: Double = 0.15,
    /** A screen hears about everything this close to it at the full rate. */
    val interestMm: Float = 45f,
    /** A creature has to be this far inside the next screen before it is handed over, so an edge is no coin toss. */
    val insetMm: Float = 3f,
    /** An offer nobody claims is cancelled after this. */
    val handoffTimeoutS: Double = 0.5,
    /** After an offer was not taken up, the creature is not offered again for this long. */
    val offerBackoffS: Double = 2.0,
    /**
     * A device simulates only while the host answered a ping sent less than
     * this long ago. The host takes over a device's creatures only after not
     * hearing from it for [lostS], longer, so the two never both simulate a
     * creature, even when the network splits them apart.
     */
    val leaseS: Double = 2.0,
    val lostS: Double = 2.5,
    /**
     * The longest lease the host grants. Over a slow link, or to a device that
     * stalls, it grants more than [leaseS]: its round trip twice over and its
     * longest stall, and waits as much longer before taking over.
     */
    val maxLeaseS: Double = 8.0,
    val maxFoodPerMessage: Int = 300,
    /** A finger leaving one screen and coming onto another this close in time is one swipe across both. */
    val swipePairS: Double = 0.5,
) {
    init {
        require(lostS > leaseS + 2 * tickS) { "the host must wait longer than a lease" }
        require(maxLeaseS >= leaseS) { "the longest lease is at least the usual one" }
    }
}

/** What happened, for logs and for the tests that follow creatures across screens. */
sealed interface ShareEvent {
    val t: Double

    data class Took(override val t: Double, val id: EntityId, val epoch: Int) : ShareEvent
    data class Released(override val t: Double, val id: EntityId, val to: DeviceId?) : ShareEvent
    data class FoodSent(override val t: Double, val id: Long, val to: DeviceId, val mg: Float) : ShareEvent
    data class FoodTaken(override val t: Double, val id: Long, val mg: Float) : ShareEvent
    data class DeviceLost(override val t: Double, val device: DeviceId, val taken: Int) : ShareEvent
    data class Fenced(override val t: Double, val fenced: Boolean) : ShareEvent
    /** A swipe across two screens laid [to] beside [from]. */
    data class Stitched(override val t: Double, val from: DeviceId, val to: DeviceId) : ShareEvent
}

/** How the shared lagoon is doing, for the screen. */
data class ShareStatus(
    val self: DeviceId,
    val isHost: Boolean,
    val devices: Int,
    /** True while this device may simulate (it has the host's word): false after losing touch. */
    val connected: Boolean = true,
    /** True once the host has given up on this device. */
    val gone: Boolean = false,
    val rttMs: Float? = null,
    val owned: Int = 0,
    val handoffsOut: Int = 0,
    val handoffsIn: Int = 0,
)

/**
 * One device's part in a lagoon shared by several.
 *
 * Every creature has exactly one owner, the only device that simulates it;
 * the others show a ghost that follows the owner's states. When a creature
 * swims onto another screen its owner stops simulating it and offers it
 * (epoch + 1); the receiver claims it, and the host, the referee, confirms
 * with [Msg.Owner]. The receiver starts only on that confirmation, so there
 * is a moment when nobody simulates it (its ghosts drift on), never one when
 * two do. Food changes hands the same way, but straight from owner to
 * receiver, and a bite at food another device owns is decided by that device.
 *
 * Single-threaded: [handle] and [tick] run on the same dispatcher.
 */
class SharedTank(
    val session: TankSession,
    private val link: Link,
    private val sim: SharedSim,
    /** The local monotonic clock, in seconds. */
    private val now: () -> Double,
    layout: Layout,
    owners: List<OwnerEntry>,
    private val config: ShareConfig = ShareConfig(),
    private val onEvent: (ShareEvent) -> Unit = {},
) {
    /** Every ownership message sent and received, for chasing a bug through the logs. */
    var trace: ((String) -> Unit)? = null

    val self: DeviceId = link.self
    val isHost: Boolean = self.slot == HOST_SLOT

    private val layoutState = MutableStateFlow(layout)
    val layout: StateFlow<Layout> = layoutState.asStateFlow()

    private val statusState = MutableStateFlow(ShareStatus(self, isHost, layout.placements.size))
    val status: StateFlow<ShareStatus> = statusState.asStateFlow()

    val clock = ClockSync()

    /** Who owns what, as far as this device knows: the host's word, newest epoch wins. */
    private val mirror = HashMap<EntityId, Ownership>()
    /** The host's referee (only used on the host). */
    private val registry = OwnershipRegistry(host = self)
    private val offeredAt = HashMap<EntityId, Double>()
    private val lastHeard = HashMap<DeviceId, Double>()
    private val lost = HashSet<DeviceId>()
    /** Devices whose last ping said their lease had run out (host only). */
    private val fencedPeers = HashSet<DeviceId>()
    /** When each piece of food was last heard of, here or from its owner: the map of owners is pruned by it. */
    private val foodSeenAt = HashMap<Long, Double>()
    /** This device's food as of the last exchange, to hand over when it leaves. */
    private var lastFood: List<NetFood> = emptyList()

    /** What the local simulation simulated at the last exchange. */
    private var simOwned: Set<EntityId> = emptySet()
    /** Decided to hand over: released at the next exchange, offered just after. */
    private val toRelease = LinkedHashMap<EntityId, DeviceId>()
    /** Offered, waiting for the host's word. */
    private val awaiting = HashMap<EntityId, DeviceId>()
    /** Creatures whose last offer went unclaimed, and until when they are not offered again. */
    private val backoff = HashMap<EntityId, Double>()
    /** The state a creature was handed over with, for when it becomes this device's. */
    private val handedState = HashMap<EntityId, NetCreature>()
    /** The latest state heard of every creature this device does not simulate. */
    private val lastState = HashMap<EntityId, Pair<NetCreature, Double>>()

    private val ghostIn = LinkedHashMap<EntityId, GhostUpdate>()
    private val foodIn = LinkedHashMap<Long, FoodUpdate>()
    private val adoptIn = ArrayList<NetFood>()
    private val foodToRelease = LinkedHashMap<Long, DeviceId>()
    private val foodOwner = HashMap<Long, DeviceId>()
    private val bitesIn = ArrayList<Pair<DeviceId, BiteWant>>()
    private val fedIn = ArrayList<Pair<Fed, Int>>()
    private val tapsIn = ArrayList<Vec2>()
    private val remoteScents = HashMap<DeviceId, List<NetScent>>()
    private var scentsDirty = false

    /** Until when (local time) the host's answers allow this device to simulate; null before the first. */
    private var leaseEnd: Double? = null
    /** When this device last pinged, and the longest it went between two pings lately, with when that was. */
    private var lastPingAt: Double? = null
    private val pingGaps = ArrayDeque<Pair<Double, Double>>()
    /** The leases granted to each guest (when, how long), while one may still run (host only). */
    private val granted = HashMap<DeviceId, ArrayDeque<Pair<Double, Double>>>()

    /** How much slower than usual states go out (1, 2, 4): the host's call, from the slowest link. */

    var pace = 1

        private set

    private var paceChangedAt = Double.NEGATIVE_INFINITY

    /** How long each guest's last ping took to come back, as it said, and when it said it (host only). */

    private val peerRtt = HashMap<DeviceId, Pair<Double, Double>>()

    /** Each guest's key to this lagoon, to let its old self go when it joins again (host only). */

    private val keys = HashMap<Long, DeviceId>()

    private val keyRandom = java.security.SecureRandom()

    private var lastRttS: Double? = null
    /** The last [ShareEvent.Fenced] said this device is out of touch (a guest starts out so, until its first pong). */
    private var fencedReported = false
    private var left = false
    private var gone = false
    private var ticks = 0L
    private var handoffsOut = 0
    private var handoffsIn = 0

    private var lastOwned: List<NetCreature> = emptyList()

    /** The food ledger as of the last exchange. */
    @Volatile var ledger: FoodLedger = FoodLedger()
        private set

    init {
        for (o in owners) {
            mirror[o.id] = Ownership(o.owner, o.epoch)
            if (isHost) registry.register(o.id, o.owner)
        }
        if (isHost) {
            // Creatures in the scene nobody claims (a fresh host): the host's.
            for (c in session.scene.value.creatures) {
                if (c.id !in mirror) {
                    mirror[c.id] = Ownership(self, 0)
                    registry.register(c.id, self)
                }
            }
        }
    }

    /** The shared time, in seconds: the host's clock. */
    fun sharedNow(): Double = if (isHost) now() else clock.sharedTime(now())

    fun ownerOf(id: EntityId): DeviceId? = mirror[id]?.owner

    /** Who owns what, for a device joining (host only). */
    fun ownersSnapshot(): List<OwnerEntry> =
        session.scene.value.creatures.mapNotNull { c -> mirror[c.id]?.let { OwnerEntry(c.id, it.owner, it.epoch) } }

    /** True while this device has the host's word that it may simulate. */
    fun leaseValid(): Boolean {
        if (isHost) return true
        if (left || gone) return false
        val end = leaseEnd ?: return false
        return now() < end
    }

    /** Until when this device may simulate (local time), for the simulation to enforce between ticks. */
    private fun leaseUntilS(): Double = when {
        isHost -> Double.POSITIVE_INFINITY
        left -> Double.NEGATIVE_INFINITY
        else -> leaseEnd ?: Double.NEGATIVE_INFINITY
    }

    /**
     * The lease granted to [device] for the ping it just sent: the usual one,
     * plus its round trip twice over and how much longer than usual it went
     * between pings lately, up to [ShareConfig.maxLeaseS]. Host only.
     */
    internal fun leaseFor(rttS: Double?, gapS: Double?): Double {
        val usualGap = config.pingEveryTicks * config.tickS
        val extra = 2 * (rttS ?: 0.0) + ((gapS ?: usualGap) - usualGap).coerceAtLeast(0.0)
        return (config.leaseS + extra).coerceIn(config.leaseS, config.maxLeaseS)
    }

    /** How long the host waits without a word from [device] before taking over: past any lease it may still hold. */
    private fun lostAfter(device: DeviceId, local: Double): Double {
        val q = granted[device] ?: return config.lostS
        while (q.isNotEmpty() && q.first().first + q.first().second < local - config.maxLeaseS) q.removeFirst()
        val longest = q.maxOfOrNull { it.second } ?: config.leaseS
        return config.lostS + (longest - config.leaseS).coerceAtLeast(0.0)
    }

    /** When the lease ran out, in shared time (no later than [now]); [now] if there never was one. */
    private fun lapsedAt(now: Double): Double {
        val end = leaseEnd ?: return now
        return minOf(now, clock.sharedTime(end))
    }

    /** Should the local simulation simulate this creature right now? */
    fun shouldSimulate(id: EntityId): Boolean =
        mirror[id]?.owner == self && id !in awaiting && leaseValid()

    /** Runs the shared lagoon: applies what arrives and ticks, until cancelled. */
    suspend fun run() = coroutineScope {
        launch {
            link.incoming.collect { env ->
                session.handle(env)
                handle(env)
                flush()
            }
        }
        // What the simulation already simulates (a host starting out simulates its whole lagoon).
        simOwned = sim.exchange(SimInput()).owned.mapTo(HashSet()) { it.id }
        if (!isHost) link.send(Msg.Ping(now()), hostOf())
        while (coroutineContext.isActive) {
            tick()
            delay((config.tickS * 1000).toLong())
        }
    }

    /** Leaves the lagoon: stops simulating everything, then says so. */
    suspend fun leave() {
        left = true
        // A guest's food stays in the lagoon: handed to the host before it says goodbye.
        val food = if (isHost) emptyList() else lastFood.map { it.id }
        val out = sim.exchange(SimInput(release = simOwned.toList(), releaseFood = food))
        simOwned = emptySet()
        if (!isHost) {
            val host = hostOf()
            val t = sharedNow()
            for (f in out.releasedFood) {
                foodOwner[f.id] = host
                send(Msg.FoodHandoff(t, f.compact(), host), host)
                onEvent(ShareEvent.FoodSent(t, f.id, host, f.massMg))
            }
            flush()
            link.send(Msg.Bye(self), host)
        }
        publishStatus()
    }

    private fun hostOf(): DeviceId =
        layoutState.value.placements.firstOrNull { it.device.slot == HOST_SLOT }?.device
            ?: link.peers.value.firstOrNull { it.slot == HOST_SLOT }
            ?: DeviceId(HOST_SLOT, "host")

    private fun members(): List<DeviceId> = layoutState.value.placements.map { it.device }.filter { it != self }

    // ------------------------------------------------------------ messages

    fun handle(env: Envelope) {
        val from = env.from
        trace?.let { t ->
            when (val m = env.msg) {
                is Msg.Handoff -> t("in handoff ${m.id.raw} ${m.from.slot}->${m.to.slot} e${m.epoch} from ${from.slot}")
                is Msg.Claim -> t("in claim ${m.id.raw} by ${m.by.slot} e${m.epoch}")
                is Msg.Owner -> t("in owner ${m.id.raw} ${m.owner.slot} e${m.epoch} mirror ${mirror[m.id]?.let { "${it.owner.slot}e${it.epoch}" }}")
                else -> Unit
            }
        }
        if (isHost && from != self) {
            if (from in lost) {
                // A device given up on: it must start over.
                if (env.msg !is Msg.Hello) return
            } else {
                // A device out of touch (it hears nothing from here) simulates nothing: hearing it is
                // no sign it is still there, so it is not counted, and if that lasts it is taken over.
                (env.msg as? Msg.Ping)?.let { if (it.fenced) fencedPeers += from else fencedPeers -= from }
                if (from !in fencedPeers) lastHeard[from] = now()
            }
        }
        // What only the referee says is believed only from the referee (slot 0, stamped by the relay).
        val fromHost = from.slot == HOST_SLOT
        when (val m = env.msg) {
            is Msg.Hello -> if (isHost) welcome(from, m.screen, m.brings, retire(m.was, from))
            is Msg.Arrange -> if (isHost) {
                val lay = layoutState.value
                apply(lay.moved(m.device, m.center, m.turns, baseSize()))
            }
            is Msg.EdgeSwipe -> if (isHost) onSwipe(m)
            is Msg.Arranging -> if (isHost && layoutState.value.arranging != m.on) apply(layoutState.value.copy(arranging = m.on))
            is Msg.LayoutChanged -> if (fromHost) {
                layoutState.value = m.layout
                session.growTo(m.layout.tank)
                publishStatus()
            }
            is Msg.Ping -> if (isHost) {
                if (m.rttMs >= 0) peerRtt[from] = m.rttMs / 1000.0 to now()
                val lease = leaseFor(m.rttMs.takeIf { it >= 0 }?.let { it / 1000.0 }, m.gapMs.takeIf { it >= 0 }?.let { it / 1000.0 })
                granted.getOrPut(from) { ArrayDeque() }.addLast(now() to lease)
                send(Msg.Pong(m.sent, now(), pace, lease), from)
            }
            is Msg.Pong -> if (fromHost) {
                clock.onPong(m.sent, m.host, now())
                lastRttS = now() - m.sent
                pace = m.pace.coerceIn(1, config.maxPace)
                val lease = if (m.leaseS > 0) minOf(m.leaseS, config.maxLeaseS) else config.leaseS
                val end = m.sent + lease - 2 * config.tickS
                leaseEnd = maxOf(leaseEnd ?: end, end)
                if (fencedReported && leaseValid()) {
                    fencedReported = false
                    onEvent(ShareEvent.Fenced(sharedNow(), false))
                }
            }
            is Msg.States -> {
                val age = (sharedNow() - m.t).toFloat().coerceAtLeast(0f)
                for (c in m.creatures) {
                    if (shouldSimulate(c.id)) continue
                    lastState[c.id] = c to m.t
                    ghostIn[c.id] = GhostUpdate(c, age)
                }
            }
            is Msg.Poses -> {
                val age = (sharedNow() - m.t).toFloat().coerceAtLeast(0f)
                for (p in m.creatures) {
                    if (shouldSimulate(p.id)) continue
                    // Moved on from the last full state; none yet, and the next full one comes soon.
                    val (base, heardAt) = lastState[p.id] ?: continue
                    if (m.t < heardAt) continue
                    val c = base.withPose(p, heardAt, m.t)
                    lastState[p.id] = c to m.t
                    ghostIn[p.id] = GhostUpdate(c, age)
                }
            }
            is Msg.Handoff -> onHandoff(m)
            is Msg.Claim -> if (isHost) {
                val r = registry.claim(m.id, m.by, m.epoch)
                if (r is OwnershipResult.Accepted) {
                    offeredAt.remove(m.id)
                    broadcast(Msg.Owner(m.id, r.ownership.owner, r.ownership.epoch))
                }
            }
            is Msg.Owner -> if (fromHost) onOwner(m)
            // Registered only if the lagoon here took it (it may have been full here, not elsewhere):
            // a creature this device does not hold must never be counted as one it could simulate.
            is Msg.Spawn -> if (session.scene.value.creature(m.creature.id) != null) {
                mirror[m.creature.id] = Ownership(m.owner, 0)
                if (isHost) registry.register(m.creature.id, m.owner)
            }
            is Msg.Remove -> forget(m.id)
            is Msg.Reset -> {
                mirror.keys.toList().forEach { forget(it) }
                for (c in m.scene.creatures) {
                    mirror[c.id] = Ownership(from, 0)
                    if (isHost) registry.register(c.id, from)
                }
            }
            is Msg.Foods -> {
                val age = (sharedNow() - m.t).toFloat().coerceAtLeast(0f)
                for (f in m.food) {
                    if (foodOwner[f.id] == self) continue // late news of food handed here since
                    foodOwner[f.id] = from
                    foodSeenAt[f.id] = now()
                    foodIn[f.id] = FoodUpdate(f, age)
                }
            }
            is Msg.FoodHandoff -> {
                foodOwner[m.food.id] = m.to
                foodSeenAt[m.food.id] = now()
                if (m.to == self) {
                    foodIn.remove(m.food.id)
                    adoptIn += m.food
                }
            }
            is Msg.Scents -> {
                remoteScents[from] = m.scents
                scentsDirty = true
            }
            is Msg.Bite -> bitesIn += from to m.want
            is Msg.FedMsg -> fedIn += m.fed to m.hops
            is Msg.Tap -> if (from != self) tapsIn += m.at
            // A device says goodbye for itself only: the relay stamps who it is from.
            is Msg.Bye -> if (isHost && m.device == from && from != self) deviceLost(from, now())
            is Msg.Gone -> if (fromHost && m.device == self) {
                gone = true
                if (!fencedReported) onEvent(ShareEvent.Fenced(sharedNow(), true))
                fencedReported = true
                publishStatus()
            }
            else -> Unit
        }
    }

    /**
     * This device's screen changed size (a foldable opened, a window was
     * stretched): the host lays the table out again, a guest asks it to.
     */
    suspend fun screenChanged(screen: ScreenMm) {
        if (layoutState.value.placement(self)?.screen == screen) return
        if (isHost) welcome(self, screen) else send(Msg.Hello(self, screen), hostOf())
        flush()
    }

    // ------------------------------------------------------------ the table

    /** Asks for [device]'s screen to lie at [center], turned [turns] (anyone may; the host decides). */
    suspend fun arrange(device: DeviceId, center: Vec2, turns: Int) = toHost(Msg.Arrange(device, center, turns))

    /**
     * A finger left this screen through [edge] (or came onto it, [entering]),
     * [alongMm] along it, [agoS] seconds ago (when the touch happened, not
     * when a busy device got round to it).
     */
    suspend fun edgeSwipe(edge: Edge, alongMm: Float, entering: Boolean, agoS: Double = 0.0) =
        toHost(Msg.EdgeSwipe(self, edge, alongMm, entering, sharedNow() - agoS.coerceAtLeast(0.0), clockErr()))

    /** How far this device's shared clock may be off: none on the host, half the round trip on a guest. */
    private fun clockErr(): Double = when {
        isHost -> 0.0
        clock.synced -> (clock.rttS / 2).coerceAtMost(MAX_CLOCK_ERR_S)
        else -> MAX_CLOCK_ERR_S
    }

    /** Starts or ends arranging the screens, for every device. */
    suspend fun setArranging(on: Boolean) = toHost(Msg.Arranging(on))

    private suspend fun toHost(msg: Msg) {
        if (isHost) handle(Envelope(self, self, msg)) else send(msg, hostOf())
        flush()
    }

    private fun baseSize(): TankSize = session.scene.value.size.grownTo(layoutState.value.tank)

    /** The host lays the table out anew and tells everyone. */
    private fun apply(next: Layout) {
        if (next == layoutState.value) return
        layoutState.value = next
        session.growTo(next.tank)
        broadcast(Msg.LayoutChanged(next))
        publishStatus()
    }

    private val swipes = ArrayList<Msg.EdgeSwipe>()

    /** Pairs a finger leaving one screen with one coming onto another, and lays the second beside the first. */
    private fun onSwipe(m: Msg.EdgeSwipe) {
        // Each half is stamped on its own device's estimate of the shared clock: on a slow link
        // (a long round trip) the two can seem further apart than the finger was.
        fun window(a: Msg.EdgeSwipe, b: Msg.EdgeSwipe) =
            config.swipePairS + a.clockErrS.coerceIn(0.0, MAX_CLOCK_ERR_S) + b.clockErrS.coerceIn(0.0, MAX_CLOCK_ERR_S)
        swipes.removeAll { kotlin.math.abs(m.t - it.t) > 4 * window(it, m) || (it.device == m.device && it.entering == m.entering) }
        val partner = swipes
            .filter { it.entering != m.entering && it.device != m.device && kotlin.math.abs(it.t - m.t) <= window(it, m) }
            .minByOrNull { kotlin.math.abs(it.t - m.t) }
        if (partner == null) {
            swipes += m
            return
        }
        swipes.remove(partner)
        // Either may seem first: each device's share of the clock is only as good as its round trip.
        val (out, into) = if (m.entering) partner to m else m to partner
        val next = layoutState.value.stitched(out.device, out.edge, out.alongMm, into.device, into.edge, into.alongMm, baseSize()) ?: return
        onEvent(ShareEvent.Stitched(sharedNow(), out.device, into.device))
        apply(next)
    }

    /**
     * A device joining again shows the key its old self was let in with: that
     * one's link broke (one device, one share), so it is let go now, its
     * creatures taken over and what it brought sent home, to come back with
     * it. Returns the old self, or null.
     */
    private fun retire(key: Long, by: DeviceId): DeviceId? {
        if (key == 0L) return null
        val old = keys.remove(key) ?: return null
        if (old == by) return null
        deviceLost(old, now())
        return old
    }

    private fun welcome(device: DeviceId, screen: ScreenMm, brings: Visitors? = null, retired: DeviceId? = null) {
        lost.remove(device)
        fencedPeers.remove(device)
        lastHeard[device] = now()
        val current = layoutState.value
        val next = current.withScreen(device, screen, baseSize())
        layoutState.value = next
        session.growTo(next.tank)
        broadcast(Msg.LayoutChanged(next))
        // The host itself, or a device already in that only changed size: the layout says it all.
        if (device == self || current.placement(device) != null) {
            publishStatus()
            return
        }
        // What it brings comes in under its screen, and is its own to simulate from the start.
        val visitors = brings?.takeIf { !it.isEmpty }?.let { v ->
            val p = next.placement(device)!!
            val half = Vec2(screen.widthMm / 2f, screen.heightMm / 2f)
            session.visitorsFrom(v, device, { at -> p.toTable(at + half) }, Turns.radians(p.turns), leaving = retired)
        } ?: Visitors()
        for (c in visitors.creatures) {
            mirror[c.id] = Ownership(device, 0)
            registry.register(c.id, device)
        }
        // The lagoon as it is this moment, every creature where it swims now.
        val places = HashMap<EntityId, CreaturePlace>()
        for ((id, st) in lastState) places[id] = CreaturePlace(st.first.at, st.first.z)
        for (st in lastOwned) places[st.id] = CreaturePlace(st.at, st.z)
        val scene = session.scene.value.withPlaces(places).withoutUnusedSkins().let {
            it.copy(creatures = it.creatures + visitors.creatures, decor = it.decor + visitors.decor, skins = it.skins + visitors.skins)
        }
        val key = generateSequence { keyRandom.nextLong() }.first { it != 0L && it !in keys }
        keys[key] = device
        send(Msg.Join(scene, ownersSnapshot() + visitors.creatures.map { OwnerEntry(it.id, device, 0) }, next, now(), key), device)
        // Everyone else (and this device) hears of them as of anything new.
        for (c in visitors.creatures) broadcast(Msg.Spawn(c, device, visitors.skins.firstOrNull { it.id == c.skin }))
        for (d in visitors.decor) broadcast(Msg.PlaceDecor(d))
        publishStatus()
    }

    /** What [device] brought goes home with it. */
    private fun sendHome(device: DeviceId) {
        val scene = session.scene.value
        for (c in scene.creatures) if (c.home == device.slot) broadcast(Msg.Remove(c.id))
        for (d in scene.decor) if (d.home == device.slot) broadcast(Msg.RemoveDecor(d.id))
    }

    private fun onHandoff(m: Msg.Handoff) {
        if (isHost) {
            val r = registry.handoff(m.id, m.from, m.to, m.epoch)
            if (r is OwnershipResult.Accepted) {
                offeredAt[m.id] = now()
            } else {
                // Refused (stale, or it changed hands meanwhile): tell the one who offered what is true.
                // One the host never took in (its lagoon was full): the offerer keeps it.
                val cur = registry[m.id]
                send(Msg.Owner(m.id, cur?.owner ?: m.from, cur?.epoch ?: (m.epoch - 1)), m.from)
            }
        }
        // Only a creature this device holds can be taken: claiming one it does not have would leave
        // it simulated by nobody once the host agreed. Unclaimed, the offer runs out and it stays put.
        if (m.to == self && session.scene.value.creature(m.id) != null) {
            m.state?.let {
                handedState[m.id] = it
                lastState[m.id] = it to m.t
            }
            if (leaseValid()) send(Msg.Claim(m.id, self, m.epoch), hostOf())
        }
    }

    private fun onOwner(m: Msg.Owner) {
        val cur = mirror[m.id]
        if (cur != null && m.epoch < cur.epoch) return // late: something newer is known
        if (session.scene.value.creature(m.id) == null && cur == null) return
        mirror[m.id] = Ownership(m.owner, m.epoch)
        // Still this device's after an offer: nobody took it up; give the other a rest.
        if (awaiting.containsKey(m.id) && m.owner == self) backoff[m.id] = now() + config.offerBackoffS
        awaiting.remove(m.id)
        toRelease.remove(m.id)
        if (m.owner != self) handedState.remove(m.id)
    }

    private fun forget(id: EntityId) {
        mirror.remove(id)
        if (isHost) registry.unregister(id)
        offeredAt.remove(id)
        toRelease.remove(id)
        awaiting.remove(id)
        handedState.remove(id)
        backoff.remove(id)
        lastState.remove(id)
        ghostIn.remove(id)
    }

    private fun deviceLost(device: DeviceId, at: Double) {
        if (device in lost) return
        lost += device
        keys.values.removeAll { it == device }
        lastHeard.remove(device)
        fencedPeers.remove(device)
        granted.remove(device)
        val results = registry.deviceLost(device)
        for (r in results) if (r is OwnershipResult.Accepted) {
            broadcast(Msg.Owner(r.id, r.ownership.owner, r.ownership.epoch))
            offeredAt.remove(r.id)
        }
        remoteScents.remove(device)
        scentsDirty = true
        val next = layoutState.value.without(device)
        layoutState.value = next
        broadcast(Msg.LayoutChanged(next))
        sendHome(device)
        send(Msg.Gone(device), device)
        onEvent(ShareEvent.DeviceLost(at, device, results.count { (it as? OwnershipResult.Accepted)?.ownership?.owner == self }))
        publishStatus()
    }

    // ------------------------------------------------------------ the tick

    /** One exchange with the local simulation, then what goes out. Public so tests can step it. */
    suspend fun tick() {
        val t = sharedNow()
        val local = now()
        if (isHost) housekeeping(local)

        // Those decided on last tick stop now, and are offered once stopped.
        val releasing = LinkedHashMap(toRelease)
        toRelease.clear()
        // Food decided on last tick for a device that has since left goes nowhere: it stays here.
        val live = members().toSet()
        val foodReleasing = LinkedHashMap(foodToRelease.filterValues { it in live })
        foodToRelease.clear()

        // What the simulation should simulate now, against what it does.
        val scene = session.scene.value
        val want = HashSet<EntityId>()
        if (leaseValid() && !left) {
            for (c in scene.creatures) {
                if (mirror[c.id]?.owner == self && c.id !in awaiting && c.id !in releasing) want += c.id
            }
        }
        val release = simOwned.filter { it !in want }
        trace?.let { t -> if (release.isNotEmpty() || want.any { it !in simOwned }) t("tick release ${release.map { it.raw }} take ${want.filter { it !in simOwned }.map { it.raw }}") }
        val take = want.filter { it !in simOwned }.map { id -> Take(id, handedState.remove(id) ?: lastState[id]?.first) }

        val bites = bitesIn.toList()
        bitesIn.clear()
        // What bites got goes to the creature where it is simulated: here, or on to its new owner.
        val fed = ArrayList<Fed>()
        val fedLater = ArrayList<Pair<Fed, Int>>()
        for ((f, hops) in fedIn) {
            val owner = mirror[f.creature]?.owner ?: continue
            when {
                owner == self && f.creature in want && f.creature in simOwned -> fed += f
                owner == self -> if (hops < MAX_FED_HOPS) fedLater += f to hops + 1 // changing hands: wait for the word
                hops < MAX_FED_HOPS -> send(Msg.FedMsg(f, hops + 1), owner)
            }
        }
        fedIn.clear()
        fedIn += fedLater
        val input = SimInput(
            release = release,
            take = take,
            ghosts = ghostIn.values.filter { it.state.id !in want }.toList(),
            ghostFood = foodIn.values.toList(),
            adoptFood = adoptIn.toList(),
            releaseFood = foodReleasing.keys.toList(),
            bites = bites.map { it.second },
            fed = fed,
            scents = if (scentsDirty) remoteScents.values.flatten() else null,
            taps = tapsIn.toList(),
            leaseUntilS = leaseUntilS(),
        )
        ghostIn.clear()
        foodIn.clear()
        adoptIn.clear()
        tapsIn.clear()
        scentsDirty = false

        val out = sim.exchange(input)
        ledger = out.ledger
        lastOwned = out.owned
        lastFood = out.food
        for (f in out.food) foodSeenAt[f.id] = local
        if (ticks % config.scentEveryTicks == 0L) forgetOldFood(local)
        simOwned = out.owned.mapTo(HashSet()) { it.id }
        for (tk in take) if (tk.id in simOwned) {
            handoffsIn++
            onEvent(ShareEvent.Took(t, tk.id, mirror[tk.id]?.epoch ?: 0))
        }
        for (f in input.adoptFood) {
            foodOwner[f.id] = self
            onEvent(ShareEvent.FoodTaken(t, f.id, f.massMg))
        }

        // Released this exchange: those decided on are offered, now that they have stopped.
        for (st in out.released) {
            lastState[st.id] = st to t
            val to = releasing[st.id]
            // Not asked for: the simulation let it go when the lease ran out, between two ticks.
            onEvent(ShareEvent.Released(if (st.id in release) t else lapsedAt(t), st.id, to))
            val cur = mirror[st.id] ?: continue
            if (to == null || cur.owner != self || !leaseValid()) continue
            // Gone since it was decided on: nobody to offer it to, so it simply swims on here.
            if (to != self && to !in members()) continue
            awaiting[st.id] = to
            handoffsOut++
            val msg = Msg.Handoff(st.id, self, to, cur.epoch + 1, st.compact(), t)
            val host = hostOf()
            send(msg, host)
            if (to != host) send(msg, to)
        }
        for (f in out.releasedFood) {
            val to = foodReleasing[f.id] ?: continue
            foodOwner[f.id] = to
            send(Msg.FoodHandoff(t, f.compact(), to), to)
            onEvent(ShareEvent.FoodSent(t, f.id, to, f.massMg))
        }
        // Bites decided here go back to whoever asked; bites taken here go to the food's owner.
        out.granted.forEachIndexed { i, fed -> bites.getOrNull(i)?.let { (who, _) -> send(Msg.FedMsg(fed), who) } }
        for (w in out.wants) {
            val owner = foodOwner[w.food] ?: continue
            if (owner != self) send(Msg.Bite(w), owner)
        }

        if (leaseValid() && !left) decideHandoffs(out)
        sendStates(t, out)
        if (isHost) adjustPace(local)
        if (!isHost && !left && ticks % config.pingEveryTicks == 0L) {
            val rtt = lastRttS?.let { (it * 1000).toInt().coerceAtLeast(0) } ?: -1
            lastPingAt?.let { pingGaps.addLast(local to local - it) }
            lastPingAt = local
            while (pingGaps.isNotEmpty() && local - pingGaps.first().first > GAP_MEMORY_S) pingGaps.removeFirst()
            val gap = pingGaps.maxOfOrNull { it.second }?.let { (it * 1000).toInt() } ?: -1
            send(Msg.Ping(local, fenced = !leaseValid(), rttMs = rtt, gapMs = gap), hostOf())
        }
        if (!isHost && !left && !leaseValid() && !fencedReported) {
            // Said once, however the lease ran out: between two ticks, if this device was too busy
            // to tick, as much as during one. Stamped with when it ran out, not when it was noticed.
            fencedReported = true
            onEvent(ShareEvent.Fenced(lapsedAt(t), true))
        }
        ticks++
        publishStatus()
        flush()
    }

    /** Food not heard of for a while was eaten, rotted or left with its device: its owner is forgotten. */
    private fun forgetOldFood(local: Double) {
        val old = foodSeenAt.filterValues { local - it > FOOD_FORGET_S }.keys
        for (id in old) {
            foodSeenAt.remove(id)
            foodOwner.remove(id)
        }
    }

    private fun housekeeping(local: Double) {
        for ((id, at) in offeredAt.entries.toList()) {
            if (local - at < config.handoffTimeoutS) continue
            offeredAt.remove(id)
            val r = registry.expire(id)
            if (r is OwnershipResult.Accepted) broadcast(Msg.Owner(id, r.ownership.owner, r.ownership.epoch))
        }
        for (d in members()) {
            val heard = lastHeard[d] ?: local.also { lastHeard[d] = it }
            if (local - heard > lostAfter(d, local)) deviceLost(d, local)
        }
    }

    private fun decideHandoffs(out: SimOutput) {
        val lay = layoutState.value
        val mine = lay.rectOf(self)
        val live = members().toSet()
        val t = now()
        backoff.entries.removeAll { it.value <= t }
        for (st in out.owned) {
            if (st.id in awaiting || st.id in toRelease || st.id in backoff) continue
            if (mine != null && mine.contains(lay.visibleAt(st.at, st.z))) continue
            val to = lay.deviceShowing(st.at, st.z, config.insetMm) ?: continue
            if (to != self && to in live) toRelease[st.id] = to
        }
        for (f in out.food) {
            if (f.id in foodToRelease) continue
            if (mine != null && mine.contains(lay.visibleAt(f.at, f.z))) continue
            val to = lay.deviceShowing(f.at, f.z, config.insetMm) ?: continue
            if (to != self && to in live) foodToRelease[f.id] = to
        }
    }

    /**
     * The host sets the pace for everyone from the slowest link it hears of:
     * twice as slow at once when a device's pings come back late, back up
     * only once they have been quick for a while.
     */
    private fun adjustPace(local: Double) {
        peerRtt.entries.removeAll { (d, v) -> local - v.second > PACE_MEMORY_S || d !in members() }
        val worst = peerRtt.values.maxOfOrNull { it.first } ?: 0.0
        val since = local - paceChangedAt
        when {
            worst > config.slowRttS && pace < config.maxPace && since > PACE_UP_WAIT_S -> {
                pace = minOf(pace * 2, config.maxPace)
                paceChangedAt = local
            }
            worst < config.easyRttS && pace > 1 && since > PACE_DOWN_WAIT_S -> {
                pace /= 2
                paceChangedAt = local
            }
        }
    }

    private fun sendStates(t: Double, out: SimOutput) {
        val lay = layoutState.value
        // Slowed down while some link is behind: everything but pings and hand-overs goes out less often.
        if (ticks % pace != 0L) return
        val far = ticks % (config.farEveryTicks * pace) == 0L
        val scentTick = ticks % (config.scentEveryTicks * pace) == 0L
        val foodTick = ticks % (config.foodEveryTicks * pace) == 0L
        val peers = members()
        // Creatures each screen should hear about. Said once to everyone when more than one screen
        // wants news: this device's own link is the narrow part (Bluetooth), the relay fans it out.
        val wanted = peers.associateWith { p -> out.owned.filter { far || lay.near(p, it.at, it.z, config.interestMm) } }
        val askers = wanted.filterValues { it.isNotEmpty() }.keys
        // Everything in full on the far ticks; in between, the near ones' poses only.
        fun said(creatures: List<NetCreature>): Msg =
            if (far) Msg.States(t, creatures.map { it.compact() }) else Msg.Poses(t, creatures.map { it.pose() })
        if (askers.size > 1 || (far && peers.size > 1)) {
            val union = out.owned.filter { c -> wanted.values.any { c in it } }
            broadcast(said(union))
        } else {
            for (p in peers) {
                val creatures = wanted.getValue(p)
                if (creatures.isNotEmpty() || far) send(said(creatures), p)
            }
        }
        if (foodTick) {
            // Like the creatures: said once to everyone when more than one screen wants it.
            val foodWanted = peers.associateWith { p -> out.food.filter { lay.near(p, it.at, it.z, config.interestMm) } }
            val foodAskers = foodWanted.filterValues { it.isNotEmpty() }
            if (foodAskers.size > 1) {
                val union = out.food.filter { f -> foodAskers.values.any { f in it } }
                broadcast(Msg.Foods(t, union.take(config.maxFoodPerMessage).map { it.compact() }))
            } else {
                for ((p, food) in foodAskers) send(Msg.Foods(t, food.take(config.maxFoodPerMessage).map { it.compact() }), p)
            }
        }
        for (p in peers) {
            if (scentTick) {
                // What is near that screen it sees as food; further off, only as a scent.
                val scents = out.scents.filter { !lay.near(p, it.at, it.z, config.interestMm) }.map { it.compact() }
                send(Msg.Scents(scents), p)
            }
        }
    }

    // ------------------------------------------------------------ out

    /** Sends a tap on this device's glass to the neighbours. */
    suspend fun tapped(at: Vec2) {
        for (p in members()) link.send(Msg.Tap(at), p)
    }

    private val outbox = ArrayList<Pair<Msg, DeviceId?>>()

    private fun send(msg: Msg, to: DeviceId) {
        traceOut(msg, to.slot)
        outbox += msg to to
    }

    private fun broadcast(msg: Msg) {
        traceOut(msg, -1)
        outbox += msg to null
    }

    private fun traceOut(msg: Msg, to: Int) {
        val t = trace ?: return
        when (msg) {
            is Msg.Handoff -> t("out handoff ${msg.id.raw} ${msg.from.slot}->${msg.to.slot} e${msg.epoch} to $to")
            is Msg.Claim -> t("out claim ${msg.id.raw} e${msg.epoch} to $to")
            is Msg.Owner -> t("out owner ${msg.id.raw} ${msg.owner.slot} e${msg.epoch} to $to")
            else -> Unit
        }
    }

    /** Sends what [handle] and [tick] queued: they decide without suspending, then this sends. */
    suspend fun flush() {
        while (outbox.isNotEmpty()) {
            val batch = outbox.toList()
            outbox.clear()
            for ((m, to) in batch) link.send(m, to)
        }
    }

    private fun publishStatus() {
        statusState.value = ShareStatus(
            self = self,
            isHost = isHost,
            devices = layoutState.value.placements.size,
            connected = leaseValid(),
            gone = gone,
            rttMs = if (clock.synced) (clock.rttS * 1000).toFloat() else null,
            owned = simOwned.size,
            handoffsOut = handoffsOut,
            handoffsIn = handoffsIn,
        )
    }

    companion object {
        const val HOST_SLOT = 0
        /** A bite's answer chases its creature across at most this many hand-overs (or ticks). */
        private const val MAX_FED_HOPS = 12
        /** Food not heard of for this long is forgotten (s). */
        private const val FOOD_FORGET_S = 10.0
        /** A device's clock is trusted to this, however slow its link: past it, a swipe is too uncertain to pair. */
        private const val MAX_CLOCK_ERR_S = 1.0
        /** A device's word on how slow its link is counts this long. */
        private const val PACE_MEMORY_S = 3.0
        /** A stall between two pings is remembered this long, for the lease the host grants (s). */
        private const val GAP_MEMORY_S = 20.0
        /** Between slowing down twice: long enough for the first to show in the pings. */
        private const val PACE_UP_WAIT_S = 1.0
        /** Quick pings for this long before speeding up again. */
        private const val PACE_DOWN_WAIT_S = 4.0

        /**
         * Asks the host of the session [link] is in to let this device in:
         * sends its screen, waits for the lagoon. Null if no answer in time.
         */
        suspend fun requestJoin(link: Link, screen: ScreenMm, timeoutMs: Long, brings: Visitors? = null, was: Long = 0): Msg.Join? = withTimeoutOrNull(timeoutMs) {
            val host = link.peers.first { peers -> peers.any { it.slot == HOST_SLOT } }.first { it.slot == HOST_SLOT }
            link.send(Msg.Hello(link.self, screen, brings, was), host)
            link.incoming.first { it.msg is Msg.Join }.msg as Msg.Join
        }

        /** The layout of a lagoon shared by one: the host's screen in the middle of its tank. */
        fun soloLayout(self: DeviceId, screen: ScreenMm, tank: TankSize): Layout =
            Layout.sideBySide(listOf(self to screen), tank)
    }
}
