package app.yuyue.reader

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DiagCaptureTest {
    @get:Rule val cache = TemporaryFolder()

    private val window = DiagWindow()

    private fun sample(ms: Long, busy: Boolean, frames: Int, startMs: Long = 0L) =
        window.afterFrame(ms * 1_000_000L, startMs * 1_000_000L, frames, busy)

    @Test
    fun dragAndCurlRunPastOriginalCutoffThenKeepFourHundredMillisecondsOfIdle() {
        assertEquals(DiagWindow.Action.Record, sample(0, false, 1))
        assertEquals(DiagWindow.Action.Record, sample(300, true, 26))
        assertEquals(DiagWindow.Action.Record, sample(1250, true, 118))
        assertEquals(DiagWindow.Action.Record, sample(2100, true, 197))
        assertEquals(DiagWindow.Action.Record, sample(2110, false, 198))
        assertEquals(DiagWindow.Action.Record, sample(2509, false, 238))
        assertEquals(DiagWindow.Action.Finish, sample(2510, false, 239))
    }

    @Test
    fun queuedTurnOrFreshInputRestartsTheTail() {
        sample(0, false, 1)
        assertEquals(DiagWindow.Action.Record, sample(375, true, 34))
        assertEquals(DiagWindow.Action.Record, sample(780, false, 79))
        window.onActivity()
        assertEquals(DiagWindow.Action.Record, sample(1185, false, 115))
        assertEquals(DiagWindow.Action.Finish, sample(1585, false, 149))
    }

    @Test
    fun rollsLongTurnsOverWithoutLosingTheLastIdleFrames() {
        assertEquals(DiagWindow.Action.Record, sample(2900, true, 299))
        assertEquals(DiagWindow.Action.NextSegment, sample(2910, true, 300))
        assertEquals(DiagWindow.Action.Record, sample(8800, false, 271, 2910))
        assertEquals(DiagWindow.Action.NextSegment, sample(8910, false, 282, 2910))
        assertEquals(DiagWindow.Action.Record, sample(9199, false, 26, 8910))
        assertEquals(DiagWindow.Action.Finish, sample(9200, false, 27, 8910))
    }

    @Test
    fun shareAndCounterIgnoreOtherBuildsAndUnfinishedSessions() {
        fun session(name: String, version: String): File {
            val dir = cache.newFolder(name)
            File(dir, "manifest.json").writeText(version)
            return dir
        }
        val current = session("turn-current", "35")
        session("turn-previous", "34")
        session("turn-corrupt", "broken")
        cache.newFolder("turn-incomplete")
        val sessions = currentDiagSessions(cache.root, 35) { it.readText().toInt() }
        assertEquals(listOf(current), sessions)
    }
}
