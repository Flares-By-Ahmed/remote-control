package com.example.remotecontrol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** JVM tests for the adaptive bitrate step logic (no Android framework). */
class AdaptiveBitrateTest {
    @Test
    fun highLossStepsDownOneStepAndRespectsCooldown() {
        val c = AdaptiveBitrate(startStep = 2)
        assertNull(c.sample(0L, 0, 0, Double.NaN))
        // Window 1: 20% loss -> one step down from High to Medium.
        assertEquals(QUALITY_STEPS[1], c.sample(2_000_000_000L, 80, 20, 20.0))
        // Still bad inside the 6 s cooldown -> no second change.
        assertNull(c.sample(4_000_000_000L, 50, 50, 20.0))
        assertNull(c.sample(5_900_000_000L, 50, 50, 20.0))
        // After the cooldown the next bad window steps down again, to Low.
        assertEquals(QUALITY_STEPS[0], c.sample(8_000_000_000L, 50, 50, 20.0))
        // At the lowest step it stays there.
        assertNull(c.sample(16_000_000_000L, 50, 50, 20.0))
        assertEquals(0, c.step)
    }

    @Test
    fun highRttStepsDownWithoutLoss() {
        val c = AdaptiveBitrate(startStep = 2)
        c.sample(0L, 0, 0, Double.NaN)
        assertEquals(QUALITY_STEPS[1], c.sample(2_000_000_000L, 120, 0, 250.0))
        assertEquals(1, c.step)
    }

    @Test
    fun goodLinkStepsUpOneStepAfterCooldown() {
        val c = AdaptiveBitrate(startStep = 0)
        c.sample(0L, 0, 0, Double.NaN)
        assertEquals(QUALITY_STEPS[1], c.sample(2_000_000_000L, 100, 0, 30.0))
        assertNull(c.sample(4_000_000_000L, 100, 0, 30.0))
        assertEquals(QUALITY_STEPS[2], c.sample(8_000_000_000L, 100, 0, 30.0))
        assertNull(c.sample(16_000_000_000L, 100, 0, 30.0))
        assertEquals(2, c.step)
    }

    @Test
    fun averageLinkHoldsTheStep() {
        val c = AdaptiveBitrate(startStep = 2)
        c.sample(0L, 0, 0, Double.NaN)
        // 4% loss and 120 ms RTT: above the "good" line, below the "bad" line.
        assertNull(c.sample(2_000_000_000L, 96, 4, 120.0))
        assertNull(c.sample(4_000_000_000L, 96, 4, 120.0))
        assertEquals(2, c.step)
    }

    @Test
    fun manualStepSetsControllerStep() {
        val c = AdaptiveBitrate(startStep = 2)
        c.setManual(0, 1_000L)
        assertEquals(0, c.step)
        assertEquals(QUALITY_STEPS[0], c.quality)
        c.setManual(99, 2_000L)
        assertEquals(QUALITY_STEPS.lastIndex, c.step)
    }
}
