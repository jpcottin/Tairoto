package com.jpcottin.tairoto.world

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QualityTest {
    private fun sample(t: Long, fps: Float = 60f, work: Float = 3f, headroom: Float? = 0.3f) =
        PerfSample(timeMs = t, fps = fps, targetFps = 60f, workMs = work, thermalHeadroom = headroom)

    @Test fun `tiers map to and from native ids`() {
        QualityTier.entries.forEach { assertEquals(it, QualityTier.fromNativeId(it.nativeId)) }
        assertEquals(QualityTier.HIGH, QualityTier.fromNativeId(99))
    }

    @Test fun `better tiers do more work`() {
        val l = QualityTier.ladder
        for (i in 1 until l.size) {
            assertTrue(l[i].renderScale > l[i - 1].renderScale)
            assertTrue(l[i].motes > l[i - 1].motes)
        }
    }

    @Test fun `dropped frames step down after two slow samples`() {
        val g = QualityGovernor(QualityTier.ULTRA)
        assertEquals(QualityTier.ULTRA, g.onSample(sample(0, fps = 40f)))
        assertEquals(QualityTier.HIGH, g.onSample(sample(2000, fps = 40f)))
    }

    @Test fun `about to throttle steps down at once`() {
        val g = QualityGovernor(QualityTier.ULTRA)
        assertEquals(QualityTier.HIGH, g.onSample(sample(0, headroom = 0.97f)))
    }

    @Test fun `step downs are spaced by the cooldown`() {
        val g = QualityGovernor(QualityTier.ULTRA)
        g.onSample(sample(0, headroom = 0.99f))
        assertEquals(QualityTier.HIGH, g.onSample(sample(1000, headroom = 0.99f)))
        assertEquals(QualityTier.LOW, g.onSample(sample(5000, headroom = 0.99f)))
        assertEquals(QualityTier.LOW, g.onSample(sample(10000, headroom = 0.99f))) // nothing lower
    }

    @Test fun `easy frames step up slowly`() {
        val g = QualityGovernor(QualityTier.LOW)
        var t = 0L
        repeat(4) { assertEquals(QualityTier.LOW, g.onSample(sample(t))); t += 2000 }
        assertEquals(QualityTier.HIGH, g.onSample(sample(t)))
    }

    @Test fun `no step up soon after a step down`() {
        val g = QualityGovernor(QualityTier.HIGH)
        g.onSample(sample(0, headroom = 0.99f))
        assertEquals(QualityTier.LOW, g.tier)
        var t = 2000L
        repeat(8) { g.onSample(sample(t)); t += 2000 } // 18 s of easy frames
        assertEquals(QualityTier.LOW, g.tier)
        repeat(3) { g.onSample(sample(t)); t += 2000 }
        assertEquals(QualityTier.HIGH, g.tier)
    }

    @Test fun `a warm device never steps up`() {
        val g = QualityGovernor(QualityTier.LOW)
        repeat(20) { g.onSample(sample(it * 2000L, headroom = 0.8f)) }
        assertEquals(QualityTier.LOW, g.tier)
    }

    @Test fun `heavy work per frame is not easy even at full rate`() {
        val g = QualityGovernor(QualityTier.LOW)
        repeat(20) { g.onSample(sample(it * 2000L, work = 12f)) }
        assertEquals(QualityTier.LOW, g.tier)
    }

    @Test fun `unknown headroom counts as cool`() {
        val g = QualityGovernor(QualityTier.LOW)
        repeat(5) { g.onSample(sample(it * 2000L, headroom = null)) }
        assertEquals(QualityTier.HIGH, g.tier)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `the governor does not start on the CI tier`() {
        QualityGovernor(QualityTier.CI)
    }

    @Test fun `a rolling mean forgets old values`() {
        val m = RollingMean(3)
        assertEquals(0f, m.mean, 0f)
        m.add(3f); m.add(6f)
        assertEquals(4.5f, m.mean, 1e-6f)
        m.add(9f); m.add(12f)
        assertEquals(9f, m.mean, 1e-6f)
        assertEquals(3, m.size)
    }

    @Test fun `a device that copes with one tier but not the next does not flip between them for ever`() {
        // It keeps up at LOW and drops frames at HIGH, sampled every 2 s for half an hour.
        val g = QualityGovernor(start = QualityTier.HIGH)
        var changes = 0
        var last = g.tier
        var t = 0L
        while (t < 30 * 60_000L) {
            val fps = if (g.tier == QualityTier.LOW) 60f else 40f
            val tier = g.onSample(sample(t, fps = fps))
            if (tier != last) changes++
            last = tier
            t += 2_000
        }
        // Without backing off, it went up and down every ~24 s: about 150 changes.
        assertTrue("$changes changes of tier in half an hour", changes <= 16)
        // And it still tries now and then, rather than giving up on HIGH for good.
        assertTrue(changes >= 4)
    }

    @Test fun `a step up that holds lets the next one come as soon as ever`() {
        val g = QualityGovernor(start = QualityTier.HIGH)
        var t = 0L
        // Slow at HIGH: down to LOW, then up again after the usual wait, where it holds.
        repeat(3) { g.onSample(sample(t, fps = 40f)); t += 2_000 }
        assertEquals(QualityTier.LOW, g.tier)
        while (g.tier == QualityTier.LOW && t < 60_000) { g.onSample(sample(t)); t += 2_000 }
        assertEquals(QualityTier.HIGH, g.tier)
        assertTrue("first step up after ${t / 1000} s", t <= 30_000)
    }
}
