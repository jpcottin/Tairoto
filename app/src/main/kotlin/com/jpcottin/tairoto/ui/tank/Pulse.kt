package com.jpcottin.tairoto.ui.tank

import com.jpcottin.tairoto.engine.CreatureState
import com.jpcottin.tairoto.engine.EngineStats
import com.jpcottin.tairoto.world.EntityId
import java.util.Locale
import kotlin.math.hypot

/**
 * One line of JSON that says the lagoon is alive, for a test reading the log
 * from outside (launched with `--ez tairoto.pulse true`): frames drawn and time
 * simulated so far, and how many creatures moved since the last line, and how
 * far. A picture that changes may be only the light on the sand; creatures
 * that moved were simulated.
 *
 *     {"ev":"pulse","frames":1520,"sim":61.3,"vulkan":"RENDERING","creatures":42,"compared":42,"moved":39,"meanMm":48.2}
 */
internal object Pulse {
    /** Less than this between two lines is a creature resting, not swimming. */
    const val MOVED_MM = 1f

    fun line(stats: EngineStats, before: Map<EntityId, CreatureState>?, now: List<CreatureState>): String {
        var compared = 0
        var moved = 0
        var totalMm = 0.0
        if (before != null) {
            for (c in now) {
                val b = before[c.id] ?: continue
                compared++
                val d = hypot((c.x - b.x).toDouble(), (c.y - b.y).toDouble())
                totalMm += d
                if (d >= MOVED_MM) moved++
            }
        }
        val mean = if (compared > 0) totalMm / compared else 0.0
        return String.format(
            Locale.ROOT,
            """{"ev":"pulse","frames":%d,"sim":%.1f,"vulkan":"%s","creatures":%d,"compared":%d,"moved":%d,"meanMm":%.1f}""",
            stats.frames, stats.simTimeS, stats.vulkan.name, now.size, compared, moved, mean,
        )
    }
}
