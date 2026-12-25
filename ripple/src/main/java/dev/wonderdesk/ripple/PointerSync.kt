package dev.wonderdesk.ripple

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.pow

/**
 * Who decides where the pointer is. The phone moves its own pointer at once and tells the computer; the computer reports where its
 * pointer is, but that report is as old as the connection is slow. Taking such a report for the truth threw the pointer back to where it
 * was a moment ago, and the next movement went on from there: it jittered and could hardly be steered.
 *
 * So every movement has a number, and the computer says which one it had done when it looked. Its report only counts once it has done all
 * of them. A computer with an older Ripple gives no numbers: there a report counts when nothing was moved for a while.
 */
class PointerSync(private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    var seq = 0; private set
    private var movedAt = Long.MIN_VALUE / 2
    private var waiting: Pair<Float, Float>? = null

    /** A new connection: the computer counts from the start again. */
    fun reset() { seq = 0; waiting = null }

    /** The phone moved the pointer. Returns the number to send along. */
    fun moved(): Int { movedAt = now(); waiting = null; return ++seq }

    /** The computer says its pointer is at [x], [y]. Returns that place when the phone should follow it, else null. */
    fun heard(x: Float, y: Float, done: Int?, mineX: Float, mineY: Float): Pair<Float, Float>? {
        if (done != null) return if (done >= seq) differs(x, y, mineX, mineY) else null
        waiting = x to y
        return settled(mineX, mineY)
    }

    /** For older computers: what was heard while the pointer was being moved, once that is over. */
    fun settled(mineX: Float, mineY: Float): Pair<Float, Float>? {
        val w = waiting ?: return null
        if (now() - movedAt < QUIET) return null
        waiting = null
        return differs(w.first, w.second, mineX, mineY)
    }

    // The computer rounds to whole pixels. Following that would eat the small steps of a slow movement.
    private fun differs(x: Float, y: Float, mx: Float, my: Float) = if (abs(x - mx) > 1.5f || abs(y - my) > 1.5f) x to y else null

    companion object { const val QUIET = 900L }
}

/** How far the pointer goes for a finger's movement: less than the finger when it is slow, to hit small things, and more when it is quick. */
class PointerGain {
    private var speed = 0f
    fun start() { speed = 0f }
    /** [dist] in dp, [ms] since the last event. Works out the same at 60 and 120 touches a second, unlike going by the distance alone. */
    fun of(dist: Float, ms: Long): Float {
        val v = dist / ms.coerceIn(1, 50)
        speed = if (speed == 0f) v else speed * .6f + v * .4f
        val f = ((speed - .06f) / 1.3f).coerceIn(0f, 1f)
        return .6f + 1.9f * f * f * (3 - 2 * f)
    }
}

/** What a joystick held at [dx], [dy] (-1 to 1 each) does: a speed in dp per second. Gentle near the middle, quick at the edge. */
fun stickSpeed(dx: Float, dy: Float, top: Float = 950f): Pair<Float, Float> {
    val d = hypot(dx, dy)
    if (d < STICK_REST) return 0f to 0f
    val v = 14f + (top - 14f) * ((d.coerceAtMost(1f) - STICK_REST) / (1f - STICK_REST)).pow(2.2f)
    return dx / d * v to dy / d * v
}
const val STICK_REST = .1f
