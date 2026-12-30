package app.yuyue.reader

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoPageTest {
    @Test fun speedUsesTenthsAndClampsInvalidPreferences() {
        assertEquals(listOf(60000L, 60000L, 30000L, 27273L, 20000L, 15000L, 10000L, 10000L),
            listOf(0, 5, 10, 11, 15, 20, 30, 31).map(AutoPage::interval))
    }

    @Test fun eachLandingGetsOneFullInterval() = runBlocking {
        val auto = AutoPage().apply { start() }
        var elapsed = 0L
        val turns = mutableListOf<Long>()
        for (speed in listOf(10, 15, 30)) {
            auto.cycle(speed, { AutoStep.Ready }, { turns.add(elapsed); auto.reset() }) { elapsed += it }
        }
        assertEquals(listOf(30000L, 50000L, 60000L), turns)
        assertEquals(AutoPage.Mode.Running, auto.mode)
    }

    @Test fun touchManualTurnPauseAndStopInvalidateDeadline() = runBlocking {
        val changes = listOf<AutoPage.() -> Unit>({ touch(true) }, { touch(true); touch(false) },
            { reset() }, { pause() }, { stop() }, { pause(); start() }, { show() })
        for (change in changes) {
            val auto = AutoPage().apply { start() }
            auto.cycle(10, { AutoStep.Ready }, { error("stale turn") }) { auto.change() }
        }
    }

    @Test fun slowNeighbourAdvancesOnceAndEndStops() = runBlocking {
        val auto = AutoPage().apply { start() }
        var elapsed = 0L
        var turns = 0
        auto.cycle(30, { if (elapsed < 10500) AutoStep.Waiting else AutoStep.Ready },
            { turns++; auto.reset() }) { elapsed += it }
        assertEquals(10500L, elapsed)
        assertEquals(1, turns)
        auto.cycle(30, { AutoStep.End }, { error("end") }) { error("extra interval") }
        assertEquals(AutoPage.Mode.Off, auto.mode)
    }

    @Test fun staleNeighbourAndBlockedReadingNeverAdvance() = runBlocking {
        for (step in listOf(AutoStep.Waiting, AutoStep.Blocked)) {
            val auto = AutoPage().apply { start() }
            auto.cycle(10, { step }, { error("unexpected advance") }) {}
            assertEquals(AutoPage.Mode.Paused, auto.mode)
        }
        val auto = AutoPage().apply { start() }
        auto.cycle(10, { AutoStep.Waiting }, { error("late turn") }) { if (it == 250L) auto.show() }
        assertTrue(auto.panel)
        assertEquals(AutoPage.Mode.Paused, auto.mode)
        auto.start()
        assertFalse(auto.panel)
    }
}
