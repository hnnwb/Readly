package app.yuyue.reader

import app.yuyue.me.General
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.yuyue_core.LayoutMode

class PagerSettleMathTest {

    @Test
    fun failedCurlDragDoesNotRetryAfterSwipeFallbackBegins() {
        assertTrue(PagerTouchPolicy.shouldAttemptCurlForDrag(curlOwnsViewport = false, fallbackForDrag = false, distancePx = 3f))
        assertFalse(PagerTouchPolicy.shouldAttemptCurlForDrag(curlOwnsViewport = false, fallbackForDrag = true, distancePx = 83f))
        assertFalse(PagerTouchPolicy.shouldAttemptCurlForDrag(curlOwnsViewport = true, fallbackForDrag = false, distancePx = 83f))
        assertFalse(PagerTouchPolicy.shouldAttemptCurlForDrag(curlOwnsViewport = false, fallbackForDrag = false, distancePx = 2f))
    }

    @Test
    fun curlCaptureResetsPositionOnlyWhenDragMovedAwayFromCurrentPage() {
        assertTrue(PagerTouchPolicy.shouldResetPositionBeforeCurlCapture(position = 0.058f, currentPage = 0))
        assertTrue(PagerTouchPolicy.shouldResetPositionBeforeCurlCapture(position = Float.NaN, currentPage = 2))
        assertFalse(PagerTouchPolicy.shouldResetPositionBeforeCurlCapture(position = 2f, currentPage = 2))
    }

    @Test
    fun forwardChapterBoundaryResolvesNextSectionEvenWhenSpringUndershoots() {
        // Critically damped spring from page 4 -> 5 stops at ~4.9787f at t=0.32s.
        assertEquals(
            PagerSettleMath.Landing.NextSection,
            PagerSettleMath.resolveLanding(position = 4.9787f, pageCount = 5, hasPrev = true, hasNext = true),
        )
        assertEquals(
            PagerSettleMath.Landing.NextSection,
            PagerSettleMath.resolveLanding(position = 5.0f, pageCount = 5, hasPrev = true, hasNext = true),
        )
    }

    @Test
    fun backwardChapterBoundaryResolvesPreviousSectionEvenWhenSpringUndershoots() {
        assertEquals(
            PagerSettleMath.Landing.PreviousSection,
            PagerSettleMath.resolveLanding(position = -0.9787f, pageCount = 5, hasPrev = true, hasNext = true),
        )
        assertEquals(
            PagerSettleMath.Landing.PreviousSection,
            PagerSettleMath.resolveLanding(position = -1.0f, pageCount = 5, hasPrev = true, hasNext = true),
        )
    }

    @Test
    fun missingNeighboursClampInsideValidPageRange() {
        assertEquals(
            PagerSettleMath.Landing.Page(4),
            PagerSettleMath.resolveLanding(position = 5.0f, pageCount = 5, hasPrev = false, hasNext = false),
        )
        assertEquals(
            PagerSettleMath.Landing.Page(0),
            PagerSettleMath.resolveLanding(position = -1.0f, pageCount = 5, hasPrev = false, hasNext = false),
        )
    }

    @Test
    fun normalPageSettlesStayInsideCurrentSection() {
        assertEquals(
            PagerSettleMath.Landing.Page(2),
            PagerSettleMath.resolveLanding(position = 1.98f, pageCount = 5, hasPrev = true, hasNext = true),
        )
        assertEquals(
            PagerSettleMath.Landing.Page(0),
            PagerSettleMath.resolveLanding(position = 0.02f, pageCount = 1, hasPrev = true, hasNext = true),
        )
    }

    @Test
    fun reopenLastBookDefaultsOnAndOnlyReopensWhenExitedInAvailableBook() {
        assertTrue(General.REOPEN_LAST_DEFAULT)
        assertEquals(
            "book-1",
            General.bookToReopen(reopenLast = General.REOPEN_LAST_DEFAULT, lastBook = "book-1", availableIds = setOf("book-1", "book-2")),
        )
        assertNull(
            General.bookToReopen(reopenLast = true, lastBook = "", availableIds = setOf("book-1")),
        )
        assertNull(
            General.bookToReopen(reopenLast = false, lastBook = "book-1", availableIds = setOf("book-1")),
        )
        assertNull(
            General.bookToReopen(reopenLast = true, lastBook = "deleted-book", availableIds = setOf("book-1")),
        )
    }

    @Test
    fun paginatedModeIgnoresSpuriousChildDisallowInterceptWhenIdle() {
        assertFalse(
            PagerTouchPolicy.shouldYieldHorizontalToWebView(
                hasTextSelection = false,
                isDraggingMark = false,
                actionModeInTouch = false,
                overScrollableTable = false,
            ),
        )
        assertFalse(
            PagerTouchPolicy.shouldAllowChildDisallowIntercept(
                mode = LayoutMode.PAGINATED,
                disallowIntercept = true,
                shouldYieldHorizontal = false,
            ),
        )
        // Releasing disallow-intercept is always allowed.
        assertTrue(
            PagerTouchPolicy.shouldAllowChildDisallowIntercept(
                mode = LayoutMode.PAGINATED,
                disallowIntercept = false,
                shouldYieldHorizontal = false,
            ),
        )
    }

    @Test
    fun paginatedModeYieldsHorizontalTouchForSelectionMarkDragActionModeOrTable() {
        assertTrue(PagerTouchPolicy.shouldYieldHorizontalToWebView(hasTextSelection = true, isDraggingMark = false, actionModeInTouch = false, overScrollableTable = false))
        assertTrue(PagerTouchPolicy.shouldYieldHorizontalToWebView(hasTextSelection = false, isDraggingMark = true, actionModeInTouch = false, overScrollableTable = false))
        assertTrue(PagerTouchPolicy.shouldYieldHorizontalToWebView(hasTextSelection = false, isDraggingMark = false, actionModeInTouch = true, overScrollableTable = false))
        assertTrue(PagerTouchPolicy.shouldYieldHorizontalToWebView(hasTextSelection = false, isDraggingMark = false, actionModeInTouch = false, overScrollableTable = true))
        assertTrue(
            PagerTouchPolicy.shouldAllowChildDisallowIntercept(
                mode = LayoutMode.PAGINATED,
                disallowIntercept = true,
                shouldYieldHorizontal = true,
            ),
        )
    }

    @Test
    fun scrolledModeAlwaysAllowsChildDisallowIntercept() {
        assertTrue(
            PagerTouchPolicy.shouldAllowChildDisallowIntercept(
                mode = LayoutMode.SCROLLED,
                disallowIntercept = true,
                shouldYieldHorizontal = false,
            ),
        )
    }

    @Test
    fun resumeReconcilesStaleSelectionAndMarkDragFlags() {
        assertEquals(
            PagerTouchPolicy.ReconciledFlags(keepTextSelection = false, keepMarkDrag = false),
            PagerTouchPolicy.reconcileWebViewFlags(hasActiveSelection = false, isDraggingMark = false),
        )
        assertEquals(
            PagerTouchPolicy.ReconciledFlags(keepTextSelection = true, keepMarkDrag = false),
            PagerTouchPolicy.reconcileWebViewFlags(hasActiveSelection = true, isDraggingMark = false),
        )
        assertEquals(
            PagerTouchPolicy.ReconciledFlags(keepTextSelection = false, keepMarkDrag = true),
            PagerTouchPolicy.reconcileWebViewFlags(hasActiveSelection = false, isDraggingMark = true),
        )
    }

    @Test
    fun cancelPositionClampsNonFiniteAndOutOfRangeValues() {
        assertEquals(2f, PagerTouchPolicy.resolveCancelPosition(startPosition = 2.0f, currentPage = 0, pageCount = 5))
        assertEquals(3f, PagerTouchPolicy.resolveCancelPosition(startPosition = Float.NaN, currentPage = 3, pageCount = 5))
        assertEquals(4f, PagerTouchPolicy.resolveCancelPosition(startPosition = Float.POSITIVE_INFINITY, currentPage = 9, pageCount = 5))
        assertEquals(0f, PagerTouchPolicy.resolveCancelPosition(startPosition = -2f, currentPage = 1, pageCount = 5))
    }

    @Test
    fun curlReleaseCommitsOnDistanceOrVelocityAndCancelsOnReverseFling() {
        assertTrue(PagerTouchPolicy.shouldCommitCurl(progress = 0.32f, velocityTowardTarget = 0f, flingThreshold = 1000f))
        assertFalse(PagerTouchPolicy.shouldCommitCurl(progress = 0.31f, velocityTowardTarget = 0f, flingThreshold = 1000f))
        assertTrue(PagerTouchPolicy.shouldCommitCurl(progress = 0.05f, velocityTowardTarget = 1001f, flingThreshold = 1000f))
        assertFalse(PagerTouchPolicy.shouldCommitCurl(progress = 0.9f, velocityTowardTarget = -1001f, flingThreshold = 1000f))
    }

    @Test
    fun instantTurnHoldsForRasterOnlyInPaginatedInstantEInkModeWithLiveViewport() {
        assertTrue(
            InstantTurnPolicy.shouldHoldForRaster(
                mode = LayoutMode.PAGINATED,
                instantTurn = true,
                einkMode = true,
                width = 1264,
                height = 1680,
                curtainVisible = false,
                overlayActive = false,
            ),
        )
        assertFalse(
            InstantTurnPolicy.shouldHoldForRaster(
                mode = LayoutMode.PAGINATED,
                instantTurn = true,
                einkMode = false,
                width = 1264,
                height = 1680,
                curtainVisible = false,
                overlayActive = false,
            ),
        )
        assertFalse(
            InstantTurnPolicy.shouldHoldForRaster(
                mode = LayoutMode.PAGINATED,
                instantTurn = false,
                einkMode = true,
                width = 1264,
                height = 1680,
                curtainVisible = false,
                overlayActive = false,
            ),
        )
        assertFalse(
            InstantTurnPolicy.shouldHoldForRaster(
                mode = LayoutMode.SCROLLED,
                instantTurn = true,
                einkMode = true,
                width = 1264,
                height = 1680,
                curtainVisible = false,
                overlayActive = false,
            ),
        )
        assertFalse(
            InstantTurnPolicy.shouldHoldForRaster(
                mode = LayoutMode.PAGINATED,
                instantTurn = true,
                einkMode = true,
                width = 0,
                height = 1680,
                curtainVisible = false,
                overlayActive = false,
            ),
        )
        assertFalse(
            InstantTurnPolicy.shouldHoldForRaster(
                mode = LayoutMode.PAGINATED,
                instantTurn = true,
                einkMode = true,
                width = 1264,
                height = 1680,
                curtainVisible = true,
                overlayActive = false,
            ),
        )
        assertFalse(
            InstantTurnPolicy.shouldHoldForRaster(
                mode = LayoutMode.PAGINATED,
                instantTurn = true,
                einkMode = true,
                width = 1264,
                height = 1680,
                curtainVisible = false,
                overlayActive = true,
            ),
        )
    }

    @Test
    fun instantSwipeResolvesHorizontalLtrAndVerticalRtlDirectionsWithoutSliding() {
        // Horizontal LTR: swipe left (dx < 0) goes forward (+1), swipe right (dx > 0) goes back (-1).
        assertEquals(1, InstantTurnPolicy.resolveInstantSwipeStep(dx = -200f, velocityX = 0f, width = 1000, minFlingVelocity = 150, isVertical = false))
        assertEquals(-1, InstantTurnPolicy.resolveInstantSwipeStep(dx = 200f, velocityX = 0f, width = 1000, minFlingVelocity = 150, isVertical = false))
        // Vertical RTL: swipe right (dx > 0) goes forward (+1), swipe left (dx < 0) goes back (-1).
        assertEquals(1, InstantTurnPolicy.resolveInstantSwipeStep(dx = 200f, velocityX = 0f, width = 1000, minFlingVelocity = 150, isVertical = true))
        assertEquals(-1, InstantTurnPolicy.resolveInstantSwipeStep(dx = -200f, velocityX = 0f, width = 1000, minFlingVelocity = 150, isVertical = true))
        // Fast fling commits even on short drag distance.
        assertEquals(1, InstantTurnPolicy.resolveInstantSwipeStep(dx = -30f, velocityX = -500f, width = 1000, minFlingVelocity = 150, isVertical = false))
        assertEquals(-1, InstantTurnPolicy.resolveInstantSwipeStep(dx = 30f, velocityX = 500f, width = 1000, minFlingVelocity = 150, isVertical = false))
        // Small accidental nudge below both drag and fling thresholds does not turn.
        assertEquals(0, InstantTurnPolicy.resolveInstantSwipeStep(dx = -80f, velocityX = -100f, width = 1000, minFlingVelocity = 150, isVertical = false))
        assertEquals(0, InstantTurnPolicy.resolveInstantSwipeStep(dx = -200f, velocityX = -500f, width = 0, minFlingVelocity = 150, isVertical = false))
    }

    @Test
    fun openReadinessRequiresPositiveWidthHeightAndWindowAttachment() {
        assertTrue(OpenReadinessPolicy.canOpenNow(width = 1080, height = 2400, attached = true))
        assertFalse(OpenReadinessPolicy.canOpenNow(width = 0, height = 2400, attached = true))
        assertFalse(OpenReadinessPolicy.canOpenNow(width = 1080, height = 0, attached = true))
        assertFalse(OpenReadinessPolicy.canOpenNow(width = 1080, height = 2400, attached = false))
        assertFalse(OpenReadinessPolicy.canOpenNow(width = 0, height = 0, attached = false))
    }

    @Test
    fun stalledLoadPolicyCapsCacheBypassRetries() {
        assertTrue(StalledLoadPolicy.shouldRetry(0))
        assertFalse(StalledLoadPolicy.shouldRetry(1))
        assertFalse(StalledLoadPolicy.shouldRetry(3))
    }

    @Test
    fun configuredTapDurationUsesTheWholeSettingWhileDragsUseRemainingTravel() {
        assertEquals(800, PagerSettleMath.durationMs(800, 1f, isTap = true))
        assertEquals(800, PagerSettleMath.durationMs(800, 0.1f, isTap = true))
        assertEquals(600, PagerSettleMath.durationMs(800, -0.75f, isTap = false))
        assertEquals(200, PagerSettleMath.durationMs(800, 0.25f, isTap = false))
        assertEquals(110, PagerSettleMath.durationMs(800, 0.01f, isTap = false))
        assertEquals(100, PagerSettleMath.durationMs(100, 0.01f, isTap = false))
        assertEquals(800, PagerSettleMath.durationMs(800, 2f, isTap = false))
        assertEquals(0, PagerSettleMath.durationMs(0, 1f, isTap = true))
    }

    @Test
    fun rapidCurlTapsAccelerateRelativeToTheSelectedDuration() {
        assertEquals(576, PagerSettleMath.durationMs(800, 0.95f, isTap = true, rapidTapStreak = 1))
        assertEquals(400, PagerSettleMath.durationMs(800, 0.95f, isTap = true, rapidTapStreak = 2))
        assertEquals(600, PagerSettleMath.durationMs(1200, 0.95f, isTap = true, rapidTapStreak = 4))
        assertEquals(400, PagerSettleMath.durationMs(800, 0.5f, isTap = false, rapidTapStreak = 4))
    }

    @Test
    fun configuredSpringScalesItsResponseAndDoesNotFinishVisuallyAtLegacySpeed() {
        val quick = PagerSettleMath.createSpring(0f, 1f, 0f, durationMs = 200)
        val slow = PagerSettleMath.createSpring(0f, 1f, 0f, durationMs = 1000)
        assertEquals(0.2f, quick.totalSec, 1e-6f)
        assertEquals(1f, slow.totalSec, 1e-6f)
        assertEquals(quick.sample(0.1f), slow.sample(0.5f), 1e-5f)
        assertTrue("the slow turn must still be moving after the old 280ms limit", slow.sample(0.28f) < 0.6f)
        assertTrue("the final portion must remain visible", slow.sample(0.75f) < 0.96f)
        assertEquals(1f, slow.sample(1f), 1e-6f)
    }

    @Test
    fun configuredSpringsKeepVelocityAndLandMonotonicallyWithoutOvershoot() {
        for (duration in listOf(110, 260, 800, 1000)) {
            for ((start, target, velocity) in listOf(Triple(0f, 1f, 0f), Triple(2.3f, 3f, 4.5f), Triple(0.22f, 0f, -2.5f))) {
                val spring = PagerSettleMath.createSpring(start, target, velocity, durationMs = duration)
                assertEquals(velocity, spring.v0, 1e-6f)
                val h = 0.00001f
                assertEquals(velocity, (spring.sample(h) - spring.sample(0f)) / h, 0.06f)
                var previous = spring.sample(0f)
                val direction = if (target > start) 1f else -1f
                for (index in 1..100) {
                    val current = spring.sample(spring.totalSec * index / 100)
                    assertTrue("spring reversed at " + duration + "ms", (current - previous) * direction >= -1e-5f)
                    assertTrue("spring overshot at " + duration + "ms", (target - current) * direction >= -1e-5f)
                    previous = current
                }
                assertEquals(target, previous, 1e-6f)
            }
        }
    }

    @Test
    fun settleSpringReachesExactTargetMonotonicallyWithoutEndSnap() {
        val cases = listOf(
            Triple(0f, 1f, 0f),       // Slide forward tap
            Triple(1f, 0f, 0f),       // Slide backward tap
            Triple(2.3f, 3f, 4.5f),   // Slide forward fling
            Triple(2.7f, 2f, -6.0f),  // Slide backward fling
            Triple(0f, 1f, 0f),       // Cover forward tap
            Triple(0.38f, 1f, 3.2f),  // Cover forward release
            Triple(0.22f, 0f, -2.5f), // Cover cancel release
        )
        for ((start, target, vel) in cases) {
            val spring = PagerSettleMath.createSpring(start = start, target = target, initialVelocity = vel)
            assertEquals("start mismatch", start, spring.sample(0f), 1e-5f)
            assertEquals("end must land at exact target with zero snap", target, spring.sample(spring.totalSec), 1e-6f)
            val forward = target > start
            var prev = spring.sample(0f)
            val steps = 80
            for (i in 1..steps) {
                val t = spring.totalSec * i / steps
                val cur = spring.sample(t)
                if (forward) {
                    assertTrue("must move monotonically forward ($prev -> $cur)", cur >= prev - 1e-5f)
                    assertTrue("must not overshoot target ($cur > $target)", cur <= target + 1e-5f)
                } else {
                    assertTrue("must move monotonically backward ($prev -> $cur)", cur <= prev + 1e-5f)
                    assertTrue("must not overshoot target ($cur < $target)", cur >= target - 1e-5f)
                }
                prev = cur
            }
            // Penultimate sample (98% of duration) must already be very close to target (no sudden alignment snap).
            val nearEndGap = kotlin.math.abs(target - spring.sample(spring.totalSec * 0.98f))
            assertTrue("near-end gap too large: $nearEndGap", nearEndGap < 0.006f)
        }
    }
}
