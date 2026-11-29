package com.reverie.alarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.exp
import kotlin.math.sqrt

/** 左右分頁（月曆換月、底部 5 大分頁）放開時要停在哪一頁 */
class SnapPagerTest {
    private fun slow(pos: Float, goal: Int = 11, origin: Float = goal.toFloat()) = snapTarget(goal, origin, pos, 0)

    @Test fun slowReleaseBelowThresholdGoesBack() {
        assertEquals(11, slow(11f)); assertEquals(11, slow(11.34f)); assertEquals(11, slow(10.66f))
    }

    @Test fun slowReleasePastThresholdChangesMonth() {
        assertEquals(12, slow(11.36f)); assertEquals(10, slow(10.64f)); assertEquals(12, slow(11.9f)); assertEquals(12, slow(12.2f))
    }

    @Test fun shortFlickChangesMonth() {
        assertEquals(12, snapTarget(11, 11f, 11.05f, 1)); assertEquals(10, snapTarget(11, 11f, 10.95f, -1))
    }

    @Test fun flickBackCancelsEvenAfterLongDrag() {
        assertEquals(11, snapTarget(11, 11f, 11.8f, -1)); assertEquals(11, snapTarget(11, 11f, 10.2f, 1))
    }

    @Test fun repeatedFlicksAdvanceOneMonthEach() {
        // 正要去 12 月（在 11.6 被接手）又往後甩 → 13
        assertEquals(13, snapTarget(12, 11.6f, 11.9f, 1))
        assertEquals(9, snapTarget(10, 10.4f, 10.1f, -1))
    }

    @Test fun neverMoreThanOnePageBeyondWhatIsOnScreen() {
        assertEquals(13, snapTarget(14, 11.2f, 11.5f, 1)); assertEquals(8, snapTarget(7, 9.8f, 9.5f, -1))
    }

    @Test fun caughtThenFlickedBackReturns() {
        assertEquals(11, snapTarget(12, 11.6f, 11.3f, -1))
    }

    @Test fun caughtThenReleasedGoesToNearest() {
        assertEquals(12, slow(11.6f, goal = 12, origin = 11.6f)); assertEquals(11, slow(11.4f, goal = 12, origin = 11.6f))
    }

    @Test fun relativePositionsGiveTheSameStep() {
        assertEquals(1, snapTarget(0, 0f, 0.36f, 0)); assertEquals(0, snapTarget(0, 0f, 0.34f, 0))
        assertEquals(-1, snapTarget(0, 0f, -0.36f, 0)); assertEquals(-1, snapTarget(0, 0f, -0.05f, -1))
        assertEquals(1, snapTarget(0, -0.4f, -0.1f, 1)); assertEquals(-1, snapTarget(0, -0.4f, -0.6f, 0))
    }

    @Test fun snapNeverOvershoots() {
        // 臨界阻尼：x(t) = d − (d + (w·d − v)t)·e^(−wt)，任何時刻都不能超過目標
        val k = 500f; val w = sqrt(k)
        for (d in listOf(40f, 400f, 1100f)) {
            val v = snapVelocity(20000f, d, k)
            var t = 0f
            while (t < 2f) { assertTrue(d - (d + (w * d - v) * t) * exp(-w * t) <= d + 0.5f); t += 0.008f }
        }
        assertEquals(-900f, snapVelocity(-900f, 300f, k), 0f) // 反方向的速度照用
    }
}
