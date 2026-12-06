package com.jpcottin.tairoto.ui.tank

import com.jpcottin.tairoto.engine.CreatureState
import com.jpcottin.tairoto.engine.EngineStats
import com.jpcottin.tairoto.engine.VulkanState
import com.jpcottin.tairoto.world.EntityId
import org.junit.Assert.assertEquals
import org.junit.Test

class PulseTest {
    private fun c(id: Long, x: Float, y: Float) = CreatureState(EntityId(id), x, y, 0f, 0f, 0)
    private val stats = EngineStats(frames = 120, simTimeS = 4.25f, vulkan = VulkanState.RENDERING)

    @Test fun `the first line has nothing to compare with`() {
        assertEquals(
            """{"ev":"pulse","frames":120,"sim":4.3,"vulkan":"RENDERING","creatures":2,"compared":0,"moved":0,"meanMm":0.0}""",
            Pulse.line(stats, null, listOf(c(1, 0f, 0f), c(2, 5f, 5f))),
        )
    }

    @Test fun `creatures that swam count as moved, a resting one does not, a newcomer is not compared`() {
        val before = listOf(c(1, 0f, 0f), c(2, 10f, 10f), c(3, 50f, 50f)).associateBy { it.id }
        val now = listOf(c(1, 30f, 40f), c(2, 10.5f, 10f), c(3, 50f, 56f), c(4, 0f, 0f))
        // Distances 50, 0.5 and 6 mm: two of three moved, 56.5 / 3 on average.
        assertEquals(
            """{"ev":"pulse","frames":120,"sim":4.3,"vulkan":"RENDERING","creatures":4,"compared":3,"moved":2,"meanMm":18.8}""",
            Pulse.line(stats, before, now),
        )
    }
}
