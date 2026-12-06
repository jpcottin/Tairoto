package com.jpcottin.tairoto.world

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random
import kotlin.time.Duration.Companion.minutes

class SharedTankTest {
    private val phone = ScreenMm(68f, 150f)
    private val fold = ScreenMm(118f, 150f)

    /** Bytes a second each way on a guest's link in the narrow-link tests: Bluetooth between emulators, before compression. */
    private val NARROW = 40_000L

    private fun chromis(n: Int, seed: Int = 4): (TankSize) -> TankScene = { size ->
        TankScene(size, Population.release(SpeciesCatalog.GreenChromis, n, size, EntityIdAllocator(0), Random(seed)).map {
            // Spread out over the whole table, not schooled in one spot.
            val r = Random(it.seed)
            it.copy(spawnAt = Vec2(10f + r.nextFloat() * (size.widthMm - 20f), 10f + r.nextFloat() * (size.heightMm - 20f)))
        })
    }

    private fun TestScope.lagoon(
        screens: List<ScreenMm>,
        scene: (TankSize) -> TankScene,
        latencyMs: Long = 15,
        jitterMs: Long = 10,
    ): FakeLagoon {
        val net = FakeNetwork(backgroundScope, { testScheduler.currentTime }, latencyMs, jitterMs)
        return FakeLagoon(backgroundScope, { testScheduler.currentTime }, net, screens, scene)
    }

    private fun FakeLagoon.assertNeverTwice() =
        assertTrue(monitor.violations.take(5).joinToString("\n"), monitor.violations.isEmpty())

    private fun FakeLagoon.assertEachSimulatedOnce() {
        val sims = simulators()
        val wrong = sims.filter { it.value.size != 1 }
        assertTrue("not simulated exactly once: $wrong", wrong.isEmpty())
    }

    @Test fun `a device joining gets the lagoon, who owns what and where every screen lies`() = runTest {
        val lagoon = lagoon(listOf(phone, phone), chromis(10))
        lagoon.start()
        advanceTimeBy(1_000)
        val (host, peer) = lagoon.devices
        assertEquals(host.session!!.scene.value.creatures.map { it.id }, peer.session!!.scene.value.creatures.map { it.id })
        val layout = peer.shared!!.layout.value
        assertEquals(2, layout.placements.size)
        assertEquals(layout, host.shared!!.layout.value)
        // Side by side, both frames between them, the tank around both.
        val (a, b) = layout.placements.map { it.rect }
        assertEquals(2 * ScreenMm.PHONE_BEZEL_MM, b.x - a.right, 0.01f)
        assertTrue(layout.tank.widthMm > b.right && layout.tank.heightMm > a.bottom)
        assertEquals(layout.tank, peer.session!!.scene.value.size)
        assertEquals(layout.tank, host.session!!.scene.value.size)
        peer.session!!.scene.value.creatures.forEach { assertEquals(host.shared!!.ownerOf(it.id), peer.shared!!.ownerOf(it.id)) }
    }

    @Test fun `the shared clock is the host's, whatever each device's own clock says`() = runTest {
        val lagoon = lagoon(listOf(phone, phone, phone), chromis(4), latencyMs = 40, jitterMs = 30)
        lagoon.start()
        advanceTimeBy(5_000)
        val host = lagoon.devices[0].shared!!
        for (d in lagoon.devices.drop(1)) {
            // 40-70 ms each way: the estimate is within the jitter, not off by the devices' 1000 s.
            assertEquals(host.sharedNow(), d.shared!!.sharedNow(), 0.035)
        }
    }

    @Test fun `a fish swimming onto the next screen changes hands, once`() = runTest {
        val lagoon = lagoon(listOf(phone, phone), { size -> TankScene(size, listOf(CreatureSpec(EntityId(1), "green_chromis", 3, 20f, Vec2(0f, 0f), 20f))) })
        lagoon.start()
        val (host, peer) = lagoon.devices
        advanceTimeBy(500)
        val layout = host.shared!!.layout.value
        val start = layout.rectOf(host.link.self)!!.center
        val fish = host.sim.bodies.getValue(EntityId(1))
        fish.x = start.x; fish.y = start.y; fish.heading = 0f; fish.speed = 30f
        assertEquals("dev0", lagoon.monitor.simulator(EntityId(1)))
        advanceTimeBy(4_000)
        assertEquals("dev1", lagoon.monitor.simulator(EntityId(1)))
        assertEquals(peer.link.self, host.shared!!.ownerOf(EntityId(1)))
        assertEquals(peer.link.self, peer.shared!!.ownerOf(EntityId(1)))
        assertEquals(1, peer.events.count { it is ShareEvent.Took })
        assertEquals(1, host.events.count { it is ShareEvent.Released && it.to == peer.link.self })
        // It carried on from where it was, not from where it was released.
        assertTrue(peer.sim.bodies.getValue(EntityId(1)).x > layout.rectOf(peer.link.self)!!.x)
        lagoon.assertNeverTwice()
    }

    @Test fun `exactly once, with three screens, sixty fish and a jittery network`() = runTest(timeout = 2.minutes) {
        val lagoon = lagoon(listOf(phone, fold, phone), chromis(60), latencyMs = 30, jitterMs = 60)
        lagoon.start()
        advanceTimeBy(60_000)
        // Hold still, so the offers on the way are settled.
        lagoon.devices.forEach { it.sim.frozen = true }
        advanceTimeBy(1_500)
        lagoon.assertNeverTwice()
        lagoon.assertEachSimulatedOnce()
        val handoffs = lagoon.devices.sumOf { d -> d.events.count { it is ShareEvent.Took } }
        assertTrue("only $handoffs handoffs", handoffs > 60)
        // Every device simulated some of them at the end.
        lagoon.devices.forEach { assertTrue("${it.sim.name} owns none", it.sim.ownedCount() > 0) }
    }

    @Test fun `an offer nobody answers is cancelled and the fish carries on where it was`() = runTest {
        val lagoon = lagoon(listOf(phone, phone), { size -> TankScene(size, listOf(CreatureSpec(EntityId(1), "green_chromis", 3, 20f, Vec2(0f, 0f), 20f))) })
        lagoon.start()
        val (host, peer) = lagoon.devices
        advanceTimeBy(500)
        // The peer hears nothing more from the host, so it never sees the offer.
        lagoon.net!!.setCut(host.link.self, peer.link.self, isCut = true, bothWays = false)
        val layout = host.shared!!.layout.value
        val fish = host.sim.bodies.getValue(EntityId(1))
        val r = layout.rectOf(peer.link.self)!!
        fish.x = r.center.x; fish.y = r.center.y; fish.speed = 0f
        advanceTimeBy(300)
        // Offered: nobody simulates it for now.
        assertEquals(null, lagoon.monitor.simulator(EntityId(1)))
        advanceTimeBy(700)
        // The offer ran out: back with the host.
        assertEquals("dev0", lagoon.monitor.simulator(EntityId(1)))
        assertEquals(host.link.self, host.shared!!.ownerOf(EntityId(1)))
        lagoon.assertNeverTwice()
    }

    @Test fun `a device cut off stops simulating before the host takes its fish over`() = runTest(timeout = 2.minutes) {
        val lagoon = lagoon(listOf(phone, phone, phone), chromis(40))
        lagoon.start()
        advanceTimeBy(8_000)
        val (host, peer, _) = lagoon.devices
        assertTrue(peer.sim.ownedCount() > 0)
        lagoon.net!!.setCut(host.link.self, peer.link.self, isCut = true)
        advanceTimeBy(1_500)
        assertTrue("still connected before its lease ran out", peer.shared!!.status.value.connected)
        advanceTimeBy(500)
        // Its lease ran out: it simulates nothing, and the host has not taken anything over yet.
        assertEquals(0, peer.sim.ownedCount())
        assertTrue(host.events.none { it is ShareEvent.DeviceLost })
        advanceTimeBy(1_000)
        val lost = host.events.filterIsInstance<ShareEvent.DeviceLost>().single()
        assertEquals(peer.link.self, lost.device)
        advanceTimeBy(4_000)
        lagoon.assertNeverTwice()
        // Everything is simulated once, by the host and the other screen.
        val ids = host.session!!.scene.value.creatures.map { it.id }
        ids.forEach { id -> assertTrue("$id", lagoon.monitor.simulator(id) in setOf("dev0", "dev2")) }
        assertEquals(2, host.shared!!.layout.value.placements.size)
    }

    @Test fun `a device that can hear the host but not reach it stops simulating too`() = runTest(timeout = 2.minutes) {
        val lagoon = lagoon(listOf(phone, phone), chromis(30))
        lagoon.start()
        advanceTimeBy(6_000)
        val (host, peer) = lagoon.devices
        assertTrue(peer.sim.ownedCount() > 0)
        lagoon.net!!.setCut(peer.link.self, host.link.self, isCut = true, bothWays = false)
        advanceTimeBy(2_000)
        assertEquals(0, peer.sim.ownedCount())
        advanceTimeBy(4_000)
        assertTrue(host.events.any { it is ShareEvent.DeviceLost })
        assertTrue(peer.shared!!.status.value.gone)
        lagoon.assertNeverTwice()
        lagoon.assertEachSimulatedOnce()
    }

    @Test fun `a device too busy to tick through its whole lease says it was out of touch, and when`() = runTest(timeout = 2.minutes) {
        val lagoon = lagoon(listOf(phone, phone), chromis(20))
        lagoon.start()
        advanceTimeBy(6_000)
        val (_, peer) = lagoon.devices
        assertTrue(peer.shared!!.status.value.connected)
        val before = peer.shared!!.sharedNow()
        val seen = peer.events.size
        // Stalled for 3 s: no tick ran, so it never saw its lease while it was running out.
        peer.clockOffsetS += 3.0
        advanceTimeBy(2_000)
        val fences = peer.events.drop(seen).filterIsInstance<ShareEvent.Fenced>()
        assertEquals("out of touch, then back: $fences", listOf(true, false), fences.map { it.fenced })
        val out = fences.first()
        // It ran out during the stall (6 s to 9 s on this device's clock), not when the next tick noticed.
        assertTrue("stamped when the lease ran out (${out.t}), during the stall from $before", out.t > before && out.t < before + 2.5)
        lagoon.assertNeverTwice()
    }

        @Test fun `a device that leaves hands everything over at once`() = runTest {
        val lagoon = lagoon(listOf(phone, phone), chromis(30))
        lagoon.start()
        advanceTimeBy(6_000)
        val (host, peer) = lagoon.devices
        assertTrue(peer.sim.ownedCount() > 0)
        peer.shared!!.leave()
        runCurrent()
        advanceTimeBy(300)
        assertEquals(0, peer.sim.ownedCount())
        assertTrue(host.events.any { it is ShareEvent.DeviceLost })
        advanceTimeBy(300)
        lagoon.assertNeverTwice()
        val odd = host.session!!.scene.value.creatures.filter { lagoon.monitor.simulator(it.id) != "dev0" }.map { it.id to lagoon.monitor.simulator(it.id) }
        assertTrue("odd $odd owners ${odd.map { host.shared!!.ownerOf(it.first) }}", odd.isEmpty())
    }

    @Test fun `creatures added or netted on any screen are added or netted on all`() = runTest {
        val lagoon = lagoon(listOf(phone, phone), chromis(4))
        lagoon.start()
        advanceTimeBy(1_000)
        val (host, peer) = lagoon.devices
        peer.session!!.add("green_sea_turtle", 1, around = peer.shared!!.layout.value.rectOf(peer.link.self)!!.center)
        advanceTimeBy(500)
        val turtle = host.session!!.scene.value.creatures.single { it.speciesId == "green_sea_turtle" }
        assertEquals(peer.link.self, host.shared!!.ownerOf(turtle.id))
        assertEquals("dev1", lagoon.monitor.simulator(turtle.id))
        host.session!!.net(turtle.id)
        advanceTimeBy(500)
        assertTrue(peer.session!!.scene.value.creatures.none { it.id == turtle.id })
        assertEquals(null, lagoon.monitor.simulator(turtle.id))
    }

    @Test fun `food drifting across screens and eaten on all of them is never lost or doubled`() = runTest(timeout = 2.minutes) {
        val lagoon = lagoon(listOf(phone, fold, phone), chromis(50), latencyMs = 20, jitterMs = 30)
        lagoon.start()
        advanceTimeBy(2_000)
        val rnd = Random(9)
        repeat(40) { i ->
            val d = lagoon.devices[i % 3]
            val r = d.shared!!.layout.value.rectOf(d.link.self)!!
            d.sim.drop(Vec2(r.x + rnd.nextFloat() * r.w, r.y + rnd.nextFloat() * r.h), 2f, Vec2((rnd.nextFloat() - 0.5f) * 40f, (rnd.nextFloat() - 0.5f) * 10f))
            advanceTimeBy(500)
        }
        advanceTimeBy(10_000)
        // Stop everything, let what is on the way arrive.
        lagoon.devices.forEach { it.sim.frozen = true }
        advanceTimeBy(2_000)
        val total = lagoon.totalLedger()
        lagoon.devices.forEach { assertTrue(it.sim.problems.joinToString(), it.sim.problems.isEmpty()) }
        assertEquals(80.0, total.dropped, 1e-3)
        assertEquals("sent and received", total.sent, total.received, 1e-3)
        assertEquals("dropped = eaten + in the water", total.dropped, total.eaten + total.inWater, 1e-3)
        assertTrue("food crossed screens", total.sent > 1.0)
        assertTrue("some was eaten", total.eaten > 1.0)
        // What the food's owners count as eaten is what the creatures were credited, to the bite in flight.
        val credited = lagoon.devices.sumOf { it.sim.eatenByCreatures() }
        assertEquals(total.eaten, credited, 0.5)
        assertTrue("bites across screens", lagoon.devices.any { d -> d.sim.exchanges > 0 } && lagoon.net!!.sent > 0)
        lagoon.assertNeverTwice()
    }

    @Test fun `a device joining again after its link broke is let go at once, and brings all its own back`() = runTest(timeout = 2.minutes) {
        val own = Visitors(Population.release(SpeciesCatalog.GreenChromis, 10, TankSize(60f, 140f, TankSize.DEFAULT_DEPTH_MM), EntityIdAllocator(1), Random(5)))
        val net = FakeNetwork(backgroundScope, { testScheduler.currentTime }, 15, 10)
        // A lagoon all but full: the device's ten fill it.
        val lagoon = FakeLagoon(backgroundScope, { testScheduler.currentTime }, net, listOf(phone, phone), chromis(150), brings = { i -> own.takeIf { i == 1 } })
        lagoon.start()
        advanceTimeBy(3_000)
        val host = lagoon.devices[0]
        assertEquals(TankScene.MAX_CREATURES, host.session!!.scene.value.creatures.size)
        val old = lagoon.devices[1].link.self
        lagoon.rejoin(1, own)
        advanceTimeBy(300)
        // Let go at once, not after lostS: its creatures taken over, what it brought gone home...
        assertTrue("let go", host.events.any { it is ShareEvent.DeviceLost && it.device == old })
        val again = lagoon.devices[1].link.self
        // ...to come back with it, all ten.
        val scene = host.session!!.scene.value.creatures
        assertEquals(10, scene.count { it.home == again.slot })
        assertEquals(0, scene.count { it.home == old.slot })
        assertEquals(TankScene.MAX_CREATURES, scene.size)
        advanceTimeBy(5_000)
        lagoon.devices.forEach { it.sim.frozen = true }
        advanceTimeBy(1_500)
        lagoon.assertNeverTwice()
        lagoon.assertEachSimulatedOnce()
    }

    @Test fun `a key the host never gave lets nobody go`() = runTest {
        val lagoon = lagoon(listOf(phone, phone), chromis(10))
        lagoon.start()
        advanceTimeBy(2_000)
        val stranger = lagoon.net!!.join("stranger")
        val guessed = lagoon.devices[1].joinKey + 1
        assertTrue(SharedTank.requestJoin(stranger, phone, 5_000, was = guessed) != null)
        advanceTimeBy(1_000)
        assertTrue(lagoon.devices[0].events.none { it is ShareEvent.DeviceLost })
        assertEquals(3, lagoon.devices[0].shared!!.layout.value.placements.size)
    }

    @Test fun `a device whose ticks stall while its simulation runs on lets go when its lease ends`() = runTest(timeout = 2.minutes) {
        // As when Android starves the app's other threads but not its render thread: no tick for
        // 5 s, so nothing tells the simulation the lease ran out. It must stop by itself, in time
        // for the host taking over.
        val lagoon = lagoon(listOf(phone, phone), chromis(30))
        lagoon.start()
        advanceTimeBy(6_000)
        val (host, peer) = lagoon.devices
        assertTrue(peer.sim.ownedCount() > 0)
        peer.sim.stallNextExchangeMs = 5_000
        advanceTimeBy(3_000)
        assertEquals("let go while still stalled", 0, peer.sim.ownedCount())
        advanceTimeBy(6_000)
        assertTrue(host.events.any { it is ShareEvent.DeviceLost })
        lagoon.assertNeverTwice()
        lagoon.assertEachSimulatedOnce()
    }

    @Test fun `over a slow link the host grants a longer lease, and waits that much longer`() = runTest(timeout = 2.minutes) {
        // Pings take 1.4 s to come back, as over emulated Bluetooth on a busy machine: with the
        // usual 2 s lease from when a ping left, every gap between answers would end it.
        val lagoon = lagoon(listOf(phone, phone), chromis(20), latencyMs = 700, jitterMs = 150)
        lagoon.start()
        advanceTimeBy(15_000)
        // Then for a few seconds 3 s, the link all but stalled.
        lagoon.net!!.latencyMs = 1_500
        advanceTimeBy(4_000)
        lagoon.net!!.latencyMs = 700
        advanceTimeBy(15_000)
        val lost = lagoon.devices.flatMap { d -> d.events.filterIsInstance<ShareEvent.DeviceLost>() }
        assertTrue("devices dropped: $lost", lost.isEmpty())
        val fenced = lagoon.devices.drop(1).flatMap { d -> d.events.filterIsInstance<ShareEvent.Fenced>().dropWhile { it.fenced }.filter { it.fenced } }
        assertTrue("leases ran out: $fenced", fenced.isEmpty())
        lagoon.assertNeverTwice()
    }

    @Test fun `the lease the host grants grows with the round trip and with stalls, up to a limit`() = runTest {
        val lagoon = lagoon(listOf(phone), chromis(1))
        lagoon.start()
        val host = lagoon.devices[0].shared!!
        val c = ShareConfig()
        assertEquals("a quick link, no stalls: the usual lease", c.leaseS, host.leaseFor(null, null), 1e-9)
        assertEquals(c.leaseS + 0.1, host.leaseFor(0.05, c.pingEveryTicks * c.tickS), 1e-9)
        assertEquals("a 1.2 s round trip", c.leaseS + 2.4, host.leaseFor(1.2, null), 1e-9)
        assertEquals("a 3 s stall", c.leaseS + 3.0 - c.pingEveryTicks * c.tickS, host.leaseFor(0.0, 3.0), 1e-9)
        assertEquals("never past the limit", c.maxLeaseS, host.leaseFor(5.0, 10.0), 1e-9)
    }

    @Test fun `every device slows down while a link is slow, and speeds up again after`() = runTest(timeout = 2.minutes) {
        val net = FakeNetwork(backgroundScope, { testScheduler.currentTime }, latencyMs = 15, jitterMs = 5)
        val lagoon = FakeLagoon(backgroundScope, { testScheduler.currentTime }, net, listOf(phone, phone, phone), chromis(20))
        lagoon.start()
        advanceTimeBy(5_000)
        assertEquals("full speed on a quick network", listOf(1, 1, 1), lagoon.devices.map { it.shared!!.pace })
        // Pings now take 500 ms to come back (well within a lease).
        net.latencyMs = 250
        advanceTimeBy(5_000)
        assertTrue("slowed down: ${lagoon.devices.map { it.shared!!.pace }}", lagoon.devices.all { it.shared!!.pace > 1 })
        net.latencyMs = 15
        advanceTimeBy(15_000)
        assertEquals("back to full speed", listOf(1, 1, 1), lagoon.devices.map { it.shared!!.pace })
        val lost = lagoon.devices.flatMap { d -> d.events.filterIsInstance<ShareEvent.DeviceLost>() }
        assertTrue("devices dropped: $lost", lost.isEmpty())
    }

    @Test fun `a feeding frenzy over a narrow link drops no device`() = runTest(timeout = 3.minutes) {
        // Three phones in a row over Bluetooth-like links, the middle one full of food: everything
        // it says goes up its one link, and on down the third phone's.
        val net = FakeNetwork(backgroundScope, { testScheduler.currentTime }, latencyMs = 20, jitterMs = 10, bytesPerS = NARROW)
        val lagoon = FakeLagoon(backgroundScope, { testScheduler.currentTime }, net, listOf(phone, phone, phone), chromis(30))
        lagoon.start()
        advanceTimeBy(3_000)
        val mid = lagoon.devices[1]
        val r = mid.shared!!.layout.value.rectOf(mid.link.self)!!
        val rnd = Random(3)
        val paces = ArrayList<Int>()
        repeat(300) { i ->
            mid.sim.drop(Vec2(r.x + rnd.nextFloat() * r.w, r.y + rnd.nextFloat() * r.h), 1f, Vec2((rnd.nextFloat() - 0.5f) * 6f, (rnd.nextFloat() - 0.5f) * 6f))
            if (i % 10 == 9) {
                advanceTimeBy(500)
                paces += lagoon.devices.map { it.shared!!.pace }
            }
        }
        repeat(30) {
            advanceTimeBy(500)
            paces += lagoon.devices.map { it.shared!!.pace }
        }
        // It slowed down while the links were behind, and every device kept the host's pace.
        assertTrue("never slowed down: $paces", paces.any { it > 1 })
        val lost = lagoon.devices.flatMap { d -> d.events.filterIsInstance<ShareEvent.DeviceLost>() }
        assertTrue("devices dropped: $lost", lost.isEmpty())
        // A guest starts out of touch until its first answer; after that, its lease must never run out.
        val fenced = lagoon.devices.drop(1).flatMap { d -> d.events.filterIsInstance<ShareEvent.Fenced>().dropWhile { it.fenced }.filter { it.fenced } }
        assertTrue("leases ran out: $fenced", fenced.isEmpty())
        lagoon.devices.forEach { it.sim.frozen = true }
        advanceTimeBy(3_000)
        lagoon.assertNeverTwice()
        lagoon.assertEachSimulatedOnce()
    }

    @Test fun `a bite at food another device owns is decided by that device`() = runTest {
        val lagoon = lagoon(listOf(phone, phone), { size -> TankScene(size, listOf(CreatureSpec(EntityId(1), "green_chromis", 3, 20f, Vec2(0f, 0f), 20f))) })
        lagoon.start()
        val (host, peer) = lagoon.devices
        advanceTimeBy(500)
        val layout = host.shared!!.layout.value
        val edge = layout.rectOf(host.link.self)!!
        // The fish (the host's) hovers at the right edge of the host's screen; food lies just across, on the peer's.
        val fish = host.sim.bodies.getValue(EntityId(1))
        fish.x = edge.right - 1f; fish.y = edge.center.y; fish.speed = 0f
        val across = layout.rectOf(peer.link.self)!!
        // A gap lies between, so put the food within reach, owned by the peer (dropped there and drifted).
        peer.sim.drop(Vec2(edge.right + 2f, edge.center.y), 3f, Vec2.Zero)
        advanceTimeBy(3_000)
        assertTrue(across.x > edge.right)
        val peerLedger = peer.sim.ledgerNow()
        assertTrue("the peer counted it eaten: $peerLedger", peerLedger.eaten > 0.5)
        assertEquals(0.0, host.sim.ledgerNow().eaten, 1e-6)
        assertTrue("the fish was credited", fish.eaten > 0.5)
        assertEquals(peerLedger.eaten, fish.eaten.toDouble(), 0.3)
    }

    @Test fun `a screen near food sees the food, one further off only smells it`() = runTest {
        val lagoon = lagoon(listOf(phone, phone, phone), chromis(1))
        lagoon.start()
        advanceTimeBy(500)
        val (host, near, far) = lagoon.devices
        val r = host.shared!!.layout.value.rectOf(host.link.self)!!
        host.sim.drop(Vec2(r.right - 5f, r.center.y), 2f, Vec2.Zero)
        advanceTimeBy(1_500)
        assertTrue("the next screen has it as food", near.sim.food.values.any { !it.owned })
        assertTrue("the far screen does not", far.sim.food.isEmpty())
        assertTrue("the far screen smells it", far.sim.lastScents.orEmpty().any { it.waterMg > 1f })
        assertTrue("the next screen is not sent it twice", near.sim.lastScents.orEmpty().isEmpty())
    }

    @Test fun `exactly once, while the network keeps breaking and mending`() = runTest(timeout = 3.minutes) {
        for (seed in 1..4) {
            val net = FakeNetwork(backgroundScope, { testScheduler.currentTime }, latencyMs = 20, jitterMs = 80, seed = seed)
            val lagoon = FakeLagoon(backgroundScope, { testScheduler.currentTime }, net, listOf(phone, fold, phone), chromis(40, seed))
            lagoon.start()
            val rnd = Random(seed)
            val ids = lagoon.devices.map { it.link.self }
            repeat(30) {
                val a = ids.random(rnd)
                val b = (ids - a).random(rnd)
                net.setCut(a, b, isCut = rnd.nextInt(3) > 0, bothWays = rnd.nextBoolean())
                advanceTimeBy(300L + rnd.nextLong(2_700))
                lagoon.assertNeverTwice()
            }
            for (a in ids) for (b in ids) if (a != b) net.setCut(a, b, isCut = false)
            lagoon.devices.forEach { it.sim.frozen = true }
            advanceTimeBy(4_000)
            lagoon.assertNeverTwice()
            lagoon.assertEachSimulatedOnce()
            lagoon.devices.forEach { it.job?.cancel() }
        }
    }

    @Test fun `a device that can reach the host but not hear it is taken over too`() = runTest(timeout = 2.minutes) {
        val lagoon = lagoon(listOf(phone, phone), chromis(30))
        lagoon.start()
        advanceTimeBy(6_000)
        val (host, peer) = lagoon.devices
        assertTrue(peer.sim.ownedCount() > 0)
        // Only the way from the host to the guest breaks: the host still hears its pings.
        lagoon.net!!.setCut(host.link.self, peer.link.self, isCut = true, bothWays = false)
        advanceTimeBy(2_000)
        assertEquals("out of touch, it simulates nothing", 0, peer.sim.ownedCount())
        advanceTimeBy(3_000)
        // The host no longer counts its pings, so it takes the fish over: none is left unsimulated.
        assertTrue(host.events.any { it is ShareEvent.DeviceLost })
        lagoon.assertNeverTwice()
        val ids = host.session!!.scene.value.creatures.map { it.id }
        ids.forEach { id -> assertEquals("$id", "dev0", lagoon.monitor.simulator(id)) }
    }

    @Test fun `a goodbye counts only for the device that says it`() = runTest {
        val lagoon = lagoon(listOf(phone, phone, phone), chromis(30))
        lagoon.start()
        advanceTimeBy(6_000)
        val (host, a, b) = lagoon.devices
        // b says goodbye on a's behalf.
        b.link.send(Msg.Bye(a.link.self), host.link.self)
        advanceTimeBy(1_000)
        assertTrue(host.events.none { it is ShareEvent.DeviceLost && it.device == a.link.self })
        assertTrue(a.shared!!.status.value.connected)
        lagoon.assertNeverTwice()
    }

    @Test fun `food a guest leaves in the water stays in the lagoon`() = runTest {
        val lagoon = lagoon(listOf(phone, phone), chromis(4))
        lagoon.start()
        advanceTimeBy(3_000)
        val (host, peer) = lagoon.devices
        val mid = peer.shared!!.layout.value.rectOf(peer.link.self)!!.center
        peer.sim.drop(mid, 5f, Vec2.Zero)
        advanceTimeBy(500)
        peer.shared!!.leave()
        runCurrent()
        advanceTimeBy(500)
        val l = lagoon.totalLedger()
        assertEquals("nothing lost: $l", 0.0, l.imbalance, 1e-3)
        assertTrue("the host has it now", host.sim.ledgerNow().inWater > 0.0)
    }

    @Test fun `two devices adding a fish at once when one more fits leave none unsimulated`() = runTest(timeout = 2.minutes) {
        val lagoon = lagoon(listOf(phone, phone), chromis(TankScene.MAX_CREATURES - 1))
        lagoon.start()
        advanceTimeBy(3_000)
        val (host, peer) = lagoon.devices
        // Both at the same moment: each hears its own first and finds the lagoon full for the other's.
        launch { host.session!!.add("green_chromis", 1) }
        launch { peer.session!!.add("green_chromis", 1) }
        advanceTimeBy(20_000)
        lagoon.assertNeverTwice()
        // Whatever each device holds, every creature it holds is simulated by someone.
        for (d in lagoon.devices) {
            val unsimulated = d.session!!.scene.value.creatures.map { it.id }.filter { lagoon.monitor.simulator(it) == null }
            assertTrue("${d.sim.name}: unsimulated $unsimulated", unsimulated.isEmpty())
        }
    }
}
