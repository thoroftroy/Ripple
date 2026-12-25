package dev.wonderdesk.ripple

import org.junit.Assert.*
import org.junit.Test

class PointerSyncTest {
    /** A finger moving steadily right over a connection that takes 120 ms each way, with a computer that numbers its reports or doesn't. */
    private fun drag(numbered: Boolean): List<Float> {
        var t = 0L; val s = PointerSync { t }; var x = 100f
        val toPc = ArrayDeque<Triple<Long, Int, Float>>(); val toPhone = ArrayDeque<Triple<Long, Int, Float>>()
        var done = 0; var pc = 100f; val seen = ArrayList<Float>()
        while (t < 3000) {
            t += 8
            if (t < 1500) { x += 2.3f; toPc += Triple(t + 120, s.moved(), x) }
            while (toPc.firstOrNull()?.let { it.first <= t } == true) toPc.removeFirst().let { done = it.second; pc = Math.round(it.third).toFloat() }
            if (t % 40 == 0L) toPhone += Triple(t + 120, done, pc)
            while (toPhone.firstOrNull()?.let { it.first <= t } == true) toPhone.removeFirst().let { r -> s.heard(r.third, 0f, if (numbered) r.second else null, x, 0f)?.let { x = it.first } }
            if (!numbered) s.settled(x, 0f)?.let { x = it.first }
            seen += x
        }
        return seen
    }

    @Test fun neverThrownBackByOldReports() {
        for (numbered in listOf(true, false)) {
            val x = drag(numbered)
            x.zipWithNext { a, b -> assertTrue("went back from $a to $b", b >= a - .01f) }
            assertEquals(100f + 2.3f * 187, x.last(), 1.6f)
        }
    }

    @Test fun followsTheComputersOwnMouse() {
        var t = 5000L; val s = PointerSync { t }; s.moved()
        assertNull(s.heard(900f, 500f, 0, 10f, 10f))
        assertEquals(900f to 500f, s.heard(900f, 500f, 1, 10f, 10f))
        // Without numbers: only after a quiet moment, and what was said meanwhile isn't lost.
        s.moved(); t += 100
        assertNull(s.heard(300f, 200f, null, 10f, 10f)); assertNull(s.settled(10f, 10f))
        t += PointerSync.QUIET; assertEquals(300f to 200f, s.settled(10f, 10f)); assertNull(s.settled(10f, 10f))
    }

    @Test fun aNewConnectionStartsCountingAgain() { val s = PointerSync { 0 }; repeat(9) { s.moved() }; s.reset(); assertEquals(5f to 5f, s.heard(5f, 5f, 0, 90f, 90f)) }

    @Test fun slowIsPreciseAndTheTouchRateDoesNotMatter() {
        fun run(step: Float, ms: Long): Float { val g = PointerGain(); var sum = 0f; repeat((400 / ms).toInt()) { sum += step * g.of(step, ms) }; return sum }
        assertTrue(run(.2f, 8) < .2f * 50 * .75f)
        val at120 = run(4f, 8); val at60 = run(8f, 16)
        assertEquals(1f, at120 / at60, .05f)
        assertTrue(at120 > 200f * 1.1f)
    }

    @Test fun stickRestsInTheMiddleAndIsGentleFirst() {
        assertEquals(0f to 0f, stickSpeed(.05f, .05f))
        assertTrue(stickSpeed(.3f, 0f).first < 60f); assertEquals(950f, stickSpeed(1f, 0f).first, 1f); assertTrue(stickSpeed(0f, -.5f).second < 0)
    }
}
