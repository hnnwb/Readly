package app.yuyue.reader

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import kotlin.math.roundToLong

internal enum class AutoStep { Ready, Waiting, End, Blocked }

/** One reader session. Preferences survive reopening. Deadlines and running state never do. */
internal class AutoPage(private val restore: () -> Unit = {}) {
    var remainingMs = 0L
    var timerChoice: Int? = null
    var session by mutableStateOf<ReadingOptions?>(null)
        private set
    var screen by mutableStateOf<ReadingScreen?>(null)
    var startedAt by mutableStateOf(0L)
    var released = false

    fun begin(options: ReadingOptions) {
        if (timerChoice != options.minutes) {
            timerChoice = options.minutes
            remainingMs = options.minutes.coerceAtLeast(0) * 60_000L
        }
        session = options
        released = false
        start()
    }

    enum class Mode { Off, Running, Paused }
    var mode by mutableStateOf(Mode.Off)
        private set
    var panel by mutableStateOf(false)
    var touching by mutableStateOf(false)
        private set
    var generation by mutableIntStateOf(0)
        private set

    fun start() {
        startedAt = 0L
        panel = false
        mode = Mode.Running
        generation++
    }

    fun pause() {
        if (mode == Mode.Running) mode = Mode.Paused
    }

    fun stop() {
        mode = Mode.Off
        panel = false
        val wasActive = session != null
        session = null
        timerChoice = null
        startedAt = 0L
        if (wasActive) restore()
    }

    fun show() {
        pause()
        panel = true
    }

    fun touch(down: Boolean) {
        if (touching && !down) released = true
        touching = down
        reset()
    }

    fun reset() {
        if (mode == Mode.Running) {
            startedAt = 0L
            generation++
        }
    }

    // One timer per settled screen. Never enqueue a manual turn on a loading neighbour.
    suspend fun cycle(
        speed: Int,
        inspect: () -> AutoStep,
        advance: () -> Unit,
        duration: Long = interval(speed),
        wait: suspend (Long) -> Unit = { delay(it) },
    ) {
        val token = generation
        fun active() = mode == Mode.Running && !touching && generation == token
        if (!active()) return
        if (inspect() == AutoStep.End) return stop()
        wait(duration)
        for (attempt in 0..32) {
            if (!active()) return
            when (inspect()) {
                AutoStep.End -> return stop()
                AutoStep.Blocked -> return pause()
                AutoStep.Waiting -> if (attempt < 32) wait(250)
                AutoStep.Ready -> {
                    advance()
                    // A successful landing invalidates this cycle, including instant turns.
                    if (active()) wait(3000)
                    break
                }
            }
        }
        if (active()) pause()
    }

    companion object {
        fun interval(speed: Int) = (300_000.0 / speed.coerceIn(5, 30)).roundToLong()
    }
}
