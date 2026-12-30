import XCTest
#if os(macOS)
import AppKit
#endif
@testable import Yuyue

/// 自动翻页: pacing arithmetic and the session state machine (mirrors Android's AutoPageTest and
/// AutoReadingTest).
@MainActor
final class AutoPageTests: XCTestCase {
    func testSmartPacingReadsTheScreen() {
        let o = AutoPageOptions()
        XCTAssertEqual(o.rate, 600)
        XCTAssertEqual(o.duration(units: 0, images: 0), 3, accuracy: 0.001)
        XCTAssertEqual(o.duration(units: 50, images: 0), 5, accuracy: 0.001)
        XCTAssertEqual(o.duration(units: 200, images: 0), 20, accuracy: 0.001)
        XCTAssertEqual(o.duration(units: 400, images: 0), 40, accuracy: 0.001)
        XCTAssertEqual(o.duration(units: 3000, images: 0), 180, accuracy: 0.001)
        // Two pictures add three seconds each.
        XCTAssertEqual(o.duration(units: 200, images: 2), 26, accuracy: 0.001)
        XCTAssertEqual(o.with(rate: 1500).duration(units: 200, images: 0), 8, accuracy: 0.001)
        XCTAssertEqual(o.with(rate: 100).duration(units: 200, images: 0), 120, accuracy: 0.001)
    }

    func testFixedPacingUsesTenths() {
        let fixed = AutoPageOptions(smart: false, rate: 600, speed: 10)
        XCTAssertEqual(fixed.duration(units: 999, images: 9), 30, accuracy: 0.001)
        XCTAssertEqual(fixed.with(speed: 5).duration(units: 0, images: 0), 60, accuracy: 0.001)
        XCTAssertEqual(fixed.with(speed: 20).duration(units: 0, images: 0), 15, accuracy: 0.001)
        XCTAssertEqual(fixed.with(speed: 30).duration(units: 0, images: 0), 10, accuracy: 0.001)
        XCTAssertEqual(fixed.with(speed: 99).duration(units: 0, images: 0), 10, accuracy: 0.001)
        // Fixed pacing ignores what the screen holds.
        XCTAssertEqual(fixed.duration(units: 5000, images: 8), 30, accuracy: 0.001)
    }

    func testTouchPauseStopAndRestartInvalidateTheCycle() {
        let auto = AutoPage()
        var restored = 0
        auto.onStop = { restored += 1 }
        let options = AutoPageOptions(scroll: true, minutes: 15)
        auto.begin(options)
        XCTAssertEqual(auto.mode, .running)
        XCTAssertEqual(auto.remaining, 900, accuracy: 0.001)
        let token = auto.generation

        auto.touch(true)
        XCTAssertTrue(auto.touching)
        XCTAssertNotEqual(auto.generation, token, "holding a finger restarts the countdown")
        auto.touch(false)
        XCTAssertFalse(auto.touching)
        XCTAssertTrue(auto.released, "scrolling resumes after a short grace")
        auto.reset()
        XCTAssertNil(auto.startedAt)

        auto.show()
        XCTAssertEqual(auto.mode, .paused)
        XCTAssertTrue(auto.panel)
        auto.start()
        XCTAssertEqual(auto.mode, .running)
        XCTAssertFalse(auto.panel)

        // Starting again with the same timer keeps what is left; another time restarts it.
        auto.remaining = 42
        auto.begin(options)
        XCTAssertEqual(auto.remaining, 42, accuracy: 0.001)
        auto.begin(options.with(minutes: 30))
        XCTAssertEqual(auto.remaining, 1800, accuracy: 0.001)

        auto.stop()
        XCTAssertEqual(auto.mode, .off)
        XCTAssertNil(auto.options)
        XCTAssertEqual(restored, 1, "the reader's own layout is restored once")
        auto.stop()
        XCTAssertEqual(restored, 1, "a session that was already off restores nothing")
    }

    func testResetOnlyRestartsARunningSession() {
        let auto = AutoPage()
        auto.begin(AutoPageOptions())
        let runningToken = auto.generation
        auto.reset()
        XCTAssertEqual(auto.mode, .running)
        XCTAssertNotEqual(auto.generation, runningToken)
        auto.pause()
        let pausedToken = auto.generation
        auto.reset()
        XCTAssertEqual(auto.mode, .paused)
        XCTAssertEqual(auto.generation, pausedToken)
    }

    func testGuideColoursAreDistinctAndNoneIsClear() {
        let inks = AutoPageGuide.allCases.map(\.ink)
        XCTAssertEqual(inks[0], .clear)
        XCTAssertEqual(Set(AutoPageGuide.allCases).count, 6)
        for g in AutoPageGuide.allCases.dropFirst() {
            XCTAssertFalse(g.title.isEmpty)
        }
    }

    func testUnderlineUsesViewportPointsWithoutAddingInsetsOrBackingScale() {
        let viewport = CGSize(width: 1200, height: 800)
        let left = AutoPageLine(left: 0.1, right: 0.4, bottom: 0.75).underline(in: viewport)
        XCTAssertEqual(left.start, CGPoint(x: 120, y: 601))
        XCTAssertEqual(left.end, CGPoint(x: 480, y: 601))
        let right = AutoPageLine(left: 0.6, right: 0.9, bottom: 0.125).underline(in: viewport)
        XCTAssertEqual(right.start, CGPoint(x: 720, y: 101))
        XCTAssertEqual(right.end, CGPoint(x: 1080, y: 101))
    }

    func testScrollChapterEndOnlyStopsOnChaptersLastSection() {
        XCTAssertFalse(AutoPage.shouldStopScrollAtSectionEnd(minutes: AutoPageOptions.chapterEnd, section: 2, chapterEndSection: 4))
        XCTAssertTrue(AutoPage.shouldStopScrollAtSectionEnd(minutes: AutoPageOptions.chapterEnd, section: 4, chapterEndSection: 4))
        XCTAssertFalse(AutoPage.shouldStopScrollAtSectionEnd(minutes: 0, section: 4, chapterEndSection: 4))
        XCTAssertFalse(AutoPage.shouldStopScrollAtSectionEnd(minutes: 15, section: 4, chapterEndSection: 4))
        XCTAssertFalse(AutoPage.shouldStopScrollAtSectionEnd(minutes: AutoPageOptions.chapterEnd, section: nil, chapterEndSection: 4))
    }

    func testGuidePacingWeightsByLineWidthAndSpeedNudgeUpdatesOptions() {
        let sample = AutoPageSample(units: 120, lines: [
            AutoPageLine(left: 0.1, right: 0.3, bottom: 0.2),
            AutoPageLine(left: 0.1, right: 0.9, bottom: 0.5),
        ])
        XCTAssertEqual(sample.lineIndex(at: 0.1), 0)
        XCTAssertEqual(sample.lineIndex(at: 0.25), 1)
        XCTAssertEqual(sample.lineIndex(at: 0.95), 1)

        let auto = AutoPage()
        auto.begin(AutoPageOptions(smart: true, rate: 600))
        auto.nudgeSpeed(delta: 1)
        XCTAssertEqual(auto.options?.rate, 650)
        auto.nudgeSpeed(delta: -2)
        XCTAssertEqual(auto.options?.rate, 550)
        auto.show()
        XCTAssertTrue(auto.panel)
        XCTAssertFalse(auto.expandedPanel)
        auto.showFullPanel()
        XCTAssertTrue(auto.panel)
        XCTAssertTrue(auto.expandedPanel)
    }

    #if os(macOS) && DEBUG
    private let autoPageFlag = "document.documentElement.hasAttribute('data-yy-auto-page')"
    private let paragraph = "The morning light reached the harbour and the water reflected the sky."

    private func withReader(autoScroll: Bool = false, _ test: (ReaderModel, SectionPage) async throws -> Void) async throws {
        let dir = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString, directoryHint: .isDirectory)
        let defaults = UserDefaults.standard
        let original = defaults.volatileDomain(forName: UserDefaults.argumentDomain)
        var args = original
        args["debugLibrary"] = dir.path(percentEncoded: false)
        args["debugNoKeychain"] = true
        args[TranslatePrefs.aiModeKey] = TranslatePrefs.AiMode.off.rawValue
        args[ForeignPrefs.speakKey] = false
        defaults.setVolatileDomain(args, forName: UserDefaults.argumentDomain)
        defer {
            defaults.setVolatileDomain(original, forName: UserDefaults.argumentDomain)
            try? FileManager.default.removeItem(at: dir)
        }
        let library = try Library()
        let file = dir.appending(path: "Scroll.md")
        try Array(repeating: paragraph, count: 100).joined(separator: "\n\n")
            .write(to: file, atomically: true, encoding: .utf8)
        let book = try library.core.importBook(path: file.path(percentEncoded: false))
        let model = ReaderModel(library: library, bookID: book.id)
        let pager = model.pager
        let window = NSWindow(contentRect: CGRect(x: 0, y: 0, width: 960, height: 560),
                              styleMask: [.titled], backing: .buffered, defer: false)
        window.contentView = pager
        window.orderFront(nil)
        defer {
            model.close()
            window.orderOut(nil)
            window.contentView = nil
        }
        let ready = await pager.autoWaitReady(scroll: false, timeout: .seconds(8))
        XCTAssertTrue(ready)
        let page = try XCTUnwrap(pager.current)
        let mode = "document.documentElement.dataset.yyMode"
        let before = await page.ask(mode) as? String
        XCTAssertEqual(before, "paginated")
        guard autoScroll else { return try await test(model, page) }

        let layout = page.layoutGeneration
        model.beginAutoReading(AutoPageOptions(smart: false, speed: 30, scroll: true))
        let during = await page.ask(mode) as? String
        XCTAssertEqual(during, "scrolled")
        XCTAssertEqual(model.settings.mode, .paginated)
        // Wait for the layout change that resets the SwiftUI driver before running it here.
        let settled = ContinuousClock.now + .seconds(4)
        while (page.layoutGeneration == layout || page.settling), ContinuousClock.now < settled {
            try await Task.sleep(for: .milliseconds(30))
        }
        XCTAssertGreaterThan(page.layoutGeneration, layout)
        XCTAssertFalse(page.settling)
        let start = await pager.autoScrollGeometry()
        let initial = try XCTUnwrap(start)
        XCTAssertGreaterThan(initial.maxY, initial.height)

        let driver = Task { await AutoPage.run(model) }
        defer { driver.cancel() }
        let deadline = ContinuousClock.now + .seconds(4)
        var y = initial.y
        while y < initial.y + 10, ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(50))
            y = await pager.autoScrollGeometry()?.y ?? 0
        }
        XCTAssertNotNil(model.autoPage.startedAt)
        XCTAssertGreaterThan(y, initial.y)
        XCTAssertTrue(pager.current === page)
        let sample = await pager.autoScreen(columns: 1)
        XCTAssertGreaterThan(try XCTUnwrap(sample).units, 0)
        try await test(model, page)
        driver.cancel()
        await driver.value
    }

    func testTemporaryScrollMovesVisibleTextAndRestoresPagination() async throws {
        try await withReader(autoScroll: true) { model, _ in
            let pager = model.pager
            let mode = "document.documentElement.dataset.yyMode"
            // A new document is served with the stored mode while the temporary session is active.
            pager.reload()
            let reloaded = await pager.autoWaitReady(scroll: true, timeout: .seconds(8))
            XCTAssertTrue(reloaded)
            let afterReload = await pager.current?.ask(mode) as? String
            XCTAssertEqual(afterReload, "scrolled")
            let running = await pager.current?.ask(autoPageFlag) as? Bool
            XCTAssertEqual(running, true)
            model.autoPage.pause()
            let paused = await pager.current?.ask(autoPageFlag) as? Bool
            XCTAssertEqual(paused, false)
            model.autoPage.start()
            let resumed = await pager.current?.ask(autoPageFlag) as? Bool
            XCTAssertEqual(resumed, true)
            model.autoPage.stop()
            let stopped = await pager.current?.ask(autoPageFlag) as? Bool
            XCTAssertEqual(stopped, false)
            let restored = await pager.current?.ask(mode) as? String
            XCTAssertEqual(restored, "paginated")
            XCTAssertEqual(pager.mode, .paginated)
        }
    }

    /// Hit an actual sentence, never the gap between columns (which already posts immediately).
    private func centreText(in page: SectionPage) async throws -> CGPoint {
        let hit = await page.ask("""
            (() => {
                for (const el of document.querySelectorAll('.s[data-s]')) {
                    for (const r of el.getClientRects()) {
                        const y = r.top + r.height / 2;
                        if (y < innerHeight * 0.4 || y > innerHeight * 0.6) continue;
                        for (let x = innerWidth * 0.35; x < innerWidth * 0.65; x += 8) {
                            if (x > r.left && x < r.right && yy.wordAt(x, y)) return [x, y];
                        }
                    }
                }
            })()
            """) as? [Double]
        let xy = try XCTUnwrap(hit)
        return page.webView.convert(CGPoint(x: xy[0], y: xy[1]), to: nil)
    }

    private func mouse(_ type: NSEvent.EventType, on page: SectionPage, at point: CGPoint, count: Int = 1) throws {
        let web = page.webView
        let event = try XCTUnwrap(NSEvent.mouseEvent(
            with: type, location: point, modifierFlags: [], timestamp: ProcessInfo.processInfo.systemUptime,
            windowNumber: try XCTUnwrap(web.window).windowNumber, context: nil, eventNumber: 1, clickCount: count,
            pressure: type == .leftMouseDown ? 1 : 0
        ))
        if type == .leftMouseDown { web.mouseDown(with: event) } else { web.mouseUp(with: event) }
    }

    private func assertCentrePause(_ model: ReaderModel, _ page: SectionPage) async throws {
        let point = try await centreText(in: page)
        try mouse(.leftMouseDown, on: page, at: point)
        // At 3× the driver would otherwise move more than the reader's 4px tap tolerance.
        let down = await page.ask("scrollY") as? Int
        try await Task.sleep(for: .milliseconds(180))
        XCTAssertEqual(model.autoPage.mode, .running)
        let released = ContinuousClock.now
        try mouse(.leftMouseUp, on: page, at: point)
        while !model.autoPage.panel, ContinuousClock.now < released + .seconds(1) {
            try await Task.sleep(for: .milliseconds(5))
        }
        let latency = released.duration(to: .now)
        print("AutoPage \(model.pager.mode) mouseUp to panel: \(latency)")
        XCTAssertLessThan(latency, .milliseconds(150))
        XCTAssertEqual(model.autoPage.mode, .paused)
        XCTAssertTrue(model.autoPage.panel)
        XCTAssertNil(model.lookup)
        let running = await page.ask(autoPageFlag) as? Bool
        XCTAssertEqual(running, false)
        let up = await page.ask("scrollY") as? Int
        XCTAssertNotNil(down)
        XCTAssertEqual(up, down)
    }

    func testCentreClickPausesMovingWebViewAndOpensPanel() async throws {
        try await withReader(autoScroll: true) { model, page in
            try await assertCentrePause(model, page)
            XCTAssertEqual(model.pager.mode, .scrolled)
        }
    }

    func testCentreClickPausesPaginatedTextAndOpensPanel() async throws {
        try await withReader { model, page in
            model.beginAutoReading(AutoPageOptions())
            try await assertCentrePause(model, page)
            XCTAssertEqual(model.pager.mode, .paginated)
        }
    }

    func testStoppedReaderStillTranslatesOneSentenceOnDoubleClick() async throws {
        try await withReader { model, page in
            // Exercise the real translation request without calling a translation service.
            for var provider in try model.core.translateProviders() where provider.enabled {
                provider.enabled = false
                _ = try model.core.saveTranslateProvider(provider: provider)
            }
            model.beginAutoReading(AutoPageOptions())
            model.autoPage.stop()
            let point = try await centreText(in: page)
            for count in 1...2 {
                try mouse(.leftMouseDown, on: page, at: point, count: count)
                try mouse(.leftMouseUp, on: page, at: point, count: count)
            }
            let deadline = ContinuousClock.now + .seconds(1)
            while model.sentenceTranslation == nil, ContinuousClock.now < deadline {
                try await Task.sleep(for: .milliseconds(10))
            }
            XCTAssertEqual(model.sentenceTranslation?.text, paragraph)
            XCTAssertNil(model.lookup)
            XCTAssertFalse(model.autoPage.panel)
        }
    }

    func testManualScrollInCentreIsNotATapAndAutoScrollResumes() async throws {
        try await withReader(autoScroll: true) { model, page in
            // Keep the pointer still but move the document, as a scroll view can do. The
            // reader's normal scroll rejection must still win over the centre-tap action.
            let positions = await page.ask("""
                (() => {
                    const clientX = innerWidth / 2, clientY = innerHeight / 2;
                    const target = document.elementFromPoint(clientX, clientY);
                    const send = type => target.dispatchEvent(new PointerEvent(type, {
                        clientX, clientY, pointerType: 'touch', pointerId: 1, isPrimary: true, bubbles: true
                    }));
                    const before = scrollY;
                    send('pointerdown');
                    window.scrollBy(0, 48);
                    send('pointerup');
                    return [before, scrollY];
                })()
                """) as? [Double]
            let movement = try XCTUnwrap(positions)
            XCTAssertEqual(movement[1] - movement[0], 48)
            try await Task.sleep(for: .milliseconds(200))
            let held = await model.pager.autoScrollGeometry()?.y
            XCTAssertEqual(held, movement[1])
            let deadline = ContinuousClock.now + .seconds(3)
            while (await model.pager.autoScrollGeometry()?.y ?? 0) <= movement[1], ContinuousClock.now < deadline {
                try await Task.sleep(for: .milliseconds(50))
            }
            let resumed = await model.pager.autoScrollGeometry()?.y
            XCTAssertGreaterThan(try XCTUnwrap(resumed), movement[1])
            XCTAssertEqual(model.autoPage.mode, .running)
            XCTAssertFalse(model.autoPage.panel)
        }
    }
    #endif
}

@MainActor
private extension AutoPageOptions {
    func with(smart: Bool? = nil, rate: Int? = nil, speed: Int? = nil, minutes: Int? = nil) -> AutoPageOptions {
        var o = self
        if let smart { o.smart = smart }
        if let rate { o.rate = rate }
        if let speed { o.speed = speed }
        if let minutes { o.minutes = minutes }
        return o
    }
}
