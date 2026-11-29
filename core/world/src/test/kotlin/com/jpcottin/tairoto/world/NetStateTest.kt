package com.jpcottin.tairoto.world

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NetStateTest {
    private val full = NetCreature(
        EntityId((1L shl 40) + 7), 123.456f, 78.9f, 30.1f, heading = 1.2345f, speed = 22.2f, vz = 0.5f, behavior = 2,
        stateTimer = 1.5f, hunger = 0.61f, cover = 0.2f, rest = 0.1f, alarm = 0.3f, tx = 140f, ty = 90f, tz = 25f, eatenMg = 1.2f,
    )

    @Test fun `a pose moves a full state on and keeps the rest`() {
        val p = full.copy(x = 130f, y = 80f, heading = 1.3f, speed = 25f, behavior = 3).pose()
        val c = full.withPose(p, heardAt = 10.0, poseAt = 10.4)
        assertEquals(130f, c.x, 0f)
        assertEquals(80f, c.y, 0f)
        assertEquals(1.3f, c.heading, 1e-6f)
        assertEquals(25f, c.speed, 0f)
        assertEquals(3, c.behavior)
        // What the pose does not carry stays as the full state said, its timer run down meanwhile.
        assertEquals(full.hunger, c.hunger, 0f)
        assertEquals(full.tx, c.tx, 0f)
        assertEquals(full.eatenMg, c.eatenMg, 0f)
        assertEquals(1.1f, c.stateTimer, 1e-5f)
        assertEquals(0f, full.withPose(p, 10.0, 12.0).stateTimer, 0f)
    }

    @Test fun `poses take about half the bytes of full states`() {
        val many = List(60) { i -> full.copy(id = EntityId(full.id.raw + i), x = full.x + i * 1.37f, y = full.y - i * 0.71f) }
        val states = Wire.encode(Msg.States(1234.5678, many.map { it.compact() })).length
        val poses = Wire.encode(Msg.Poses(1234.5678, many.map { it.pose() })).length
        assertTrue("poses $poses bytes, states $states", poses < states * 0.55)
        val back = Wire.decode(Wire.encode(Msg.Poses(1.0, many.take(1).map { it.pose() }))) as Msg.Poses
        assertEquals(many[0].pose(), back.creatures[0])
    }
}
