package app.yuyue.reader

import kotlin.math.roundToLong

internal sealed interface CurlInput {
    data class Turn(val forward: Boolean, val swipe: ReleasedCurlSwipe? = null) : CurlInput
    data class Tap(val x: Float, val y: Float) : CurlInput
}

internal data class ReleasedCurlSwipe(val corner: PageCurlCorner, val velocity: Float)

/** Preserve each input until the previous turn has landed and its target is ready. */
internal class CurlTurnQueue {
    private val pending = ArrayDeque<CurlInput>()
    val size: Int get() = pending.size
    fun canResumeWaitingDrag(): Boolean = pending.isEmpty()

    fun enqueue(input: CurlInput, resolvedTap: Boolean = false) {
        if (resolvedTap) pending.addFirst(input) else pending.addLast(input)
    }

    /** A cold neighbouring section leaves the same request at the head of the queue. */
    fun startNext(busy: Boolean, start: (CurlInput) -> Boolean): Boolean {
        if (busy) return false
        val input = pending.removeFirstOrNull() ?: return false
        if (start(input)) return true
        pending.addFirst(input)
        return false
    }

    fun clear() = pending.clear()
}

/** A shorter schedule for the unplayed part of the same curl trajectory. */
internal class CurlSettleTail private constructor(
    private val start: Float,
    private val startRate: Float,
    val durationMs: Long,
) {
    fun fractionAt(elapsedFraction: Float): Float {
        if (elapsedFraction >= 1f) return 1f
        val t = elapsedFraction.coerceAtLeast(0f)
        val travel = t * (startRate + (1f - startRate) * t)
        return start + (1f - start) * travel
    }

    companion object {
        fun shorten(fraction: Float, originalDurationMs: Long, limitMs: Long): CurlSettleTail? {
            val remainingMs = (1f - fraction) * originalDurationMs
            if (remainingMs.roundToLong() <= limitMs) return null
            // Match the current playback rate at the handoff, then speed up along the same path.
            return CurlSettleTail(fraction, limitMs / remainingMs, limitMs)
        }
    }
}
