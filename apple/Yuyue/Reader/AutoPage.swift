import SwiftUI
import YuyueCore

// MARK: - 自动翻页 (handsfree page turn)

/// 划线导读: a hairline over the line being read, or nothing.
enum AutoPageGuide: String, CaseIterable {
    case none, pink, purple, blue, green, orange

    var ink: Color {
        switch self {
        case .none: .clear
        case .pink: Color(hex: "#E06C88")
        case .purple: Color(hex: "#9478CC")
        case .blue: Color(hex: "#4A8FE0")
        case .green: Color(hex: "#36A879")
        case .orange: Color(hex: "#E29244")
        }
    }

    var title: String {
        switch self {
        case .none: String(localized: "无")
        case .pink: String(localized: "粉色")
        case .purple: String(localized: "紫色")
        case .blue: String(localized: "蓝色")
        case .green: String(localized: "绿色")
        case .orange: String(localized: "橙色")
        }
    }
}

/// What the page-turn indicator shows at the bottom of the page.
enum AutoPageHint: String, CaseIterable {
    case line, seconds, lastThree, none

    var title: String {
        switch self {
        case .line: String(localized: "进度线")
        case .seconds: String(localized: "秒数")
        case .lastThree: String(localized: "最后 3 秒")
        case .none: String(localized: "关闭")
        }
    }
}

/// One screen as the reader measures it. Only counts and fractions — never book text.
struct AutoPageLine: Equatable {
    var left: Double
    var right: Double
    var bottom: Double

    /// DOM fractions already include the page insets. SwiftUI supplies the same viewport in points.
    func underline(in viewport: CGSize) -> (start: CGPoint, end: CGPoint) {
        let y = bottom * viewport.height + 1
        return (CGPoint(x: left * viewport.width, y: y), CGPoint(x: right * viewport.width, y: y))
    }
}

struct AutoPageSample: Equatable {
    var units = 0
    var images = 0
    var chapterBottom: Double = 1_000_000
    var lines: [AutoPageLine] = []

    /// Advances through lines proportionally to each line's visual width so short headings and
    /// trailing lines move faster than full-width lines.
    func lineIndex(at fraction: Double) -> Int {
        guard !lines.isEmpty else { return 0 }
        let clamped = min(1, max(0, fraction))
        let total = lines.reduce(0.0) { $0 + max(0.18, $1.right - $1.left) }
        guard total > 0 else { return min(lines.count - 1, Int(clamped * Double(lines.count))) }
        let target = clamped * total
        var acc = 0.0
        for (i, line) in lines.enumerated() {
            acc += max(0.18, line.right - line.left)
            if target < acc { return i }
        }
        return lines.count - 1
    }
}

/// The settings of 自动翻页. Kept in UserDefaults so they survive reopening the book; the running
/// state and the deadlines never do.
struct AutoPageOptions: Equatable {
    /// Smart pacing reads the page: characters per minute, 100...1500.
    var smart = true
    var rate = 600
    /// Fixed pacing: tenths, 5...30 (0.5× ... 3.0×), 1× = 30 seconds a screen.
    var speed = 10
    /// 上下滚动 instead of 左右翻页.
    var scroll = false
    var guide: AutoPageGuide = .none
    var hint: AutoPageHint = .line
    /// 0 = no limit, -1 = end of chapter, 1...1440 = minutes.
    var minutes = 0

    static let chapterEnd = -1
    private static let prefix = "reader.autoPage."

    /// Seconds one screen is held, or how long a screenful takes to scroll by.
    func duration(units: Int, images: Int) -> Double {
        if !smart { return 300 / Double(min(30, max(5, speed))) }
        let ms = Double(units) * 60_000 / Double(min(1500, max(100, rate))) + Double(images) * 3_000
        return min(180, max(3, ms / 1000))
    }

    func duration(for sample: AutoPageSample) -> Double {
        duration(units: sample.units, images: sample.images)
    }

    static func load(scroll: Bool) -> AutoPageOptions {
        let d = UserDefaults.standard
        func pick<T: RawRepresentable>(_ key: String, _ fallback: T) -> T where T.RawValue == String {
            d.string(forKey: key).flatMap { T(rawValue: $0) } ?? fallback
        }
        return AutoPageOptions(
            smart: d.object(forKey: prefix + "smart") as? Bool ?? true,
            rate: min(1500, max(100, d.object(forKey: prefix + "rate") as? Int ?? 600)),
            speed: min(30, max(5, d.object(forKey: prefix + "tenths") as? Int ?? 10)),
            scroll: d.object(forKey: prefix + "scroll") as? Bool ?? scroll,
            guide: pick(prefix + "guide", .none),
            hint: pick(prefix + "hint", .line),
            minutes: min(1440, max(chapterEnd, d.object(forKey: prefix + "minutes") as? Int ?? 0))
        )
    }

    func save() {
        let d = UserDefaults.standard
        d.set(smart, forKey: Self.prefix + "smart")
        d.set(rate, forKey: Self.prefix + "rate")
        d.set(speed, forKey: Self.prefix + "tenths")
        d.set(scroll, forKey: Self.prefix + "scroll")
        d.set(guide.rawValue, forKey: Self.prefix + "guide")
        d.set(hint.rawValue, forKey: Self.prefix + "hint")
        d.set(minutes, forKey: Self.prefix + "minutes")
    }
}

/// Where one auto-page cycle ended up.
enum AutoPageStep: Equatable {
    case ready, waiting, end, blocked
}

/// The running session of 自动翻页: mode, the deadline of the current screen, the sampled screen
/// and the measured reading position. One per reader model; never persisted.
@Observable
final class AutoPage {
    enum Mode { case off, running, paused }

    private(set) var mode: Mode = .off {
        didSet { if mode != oldValue { onModeChange?() } }
    }
    @ObservationIgnored var onModeChange: (() -> Void)?
    var panel = false
    /// True when the full settings panel should be shown; false shows the lightweight pause bar.
    var expandedPanel = false
    var touching = false
    var options: AutoPageOptions?
    /// Transient speed readout shown briefly after keyboard speed adjustments.
    var speedBadge: String?
    @ObservationIgnored private var badgeTask: Task<Void, Never>?
    /// What is left of the 定时停止 countdown, in seconds.
    var remaining: Double = 0
    var startedAt: Date?
    var sample: AutoPageSample?
    /// Bumped whenever the current screen's countdown must start over.
    private(set) var generation = 0
    private var timerChoice: Int?
    /// The reader lifted a finger after holding: scrolling resumes after a short grace.
    var released = false
    /// Called once when a running or paused session ends (restores the reader's own layout).
    @ObservationIgnored var onStop: (() -> Void)?

    func begin(_ options: AutoPageOptions) {
        if timerChoice != options.minutes {
            timerChoice = options.minutes
            remaining = Double(options.minutes) * 60
        }
        self.options = options
        released = false
        start()
    }

    func start() {
        startedAt = nil
        panel = false
        expandedPanel = false
        mode = .running
        generation += 1
    }

    func pause() {
        if mode == .running { mode = .paused }
    }

    func stop() {
        let wasActive = options != nil
        mode = .off
        panel = false
        expandedPanel = false
        speedBadge = nil
        badgeTask?.cancel()
        badgeTask = nil
        options = nil
        timerChoice = nil
        startedAt = nil
        sample = nil
        if wasActive { onStop?() }
    }

    /// Tapping the middle of the page: pause and open the lightweight pause bar.
    func show() {
        pause()
        expandedPanel = false
        panel = true
    }

    /// Opening from 更多 or the pause bar's 设置 button: show the full settings panel.
    func showFullPanel() {
        pause()
        expandedPanel = true
        panel = true
    }

    /// Nudges reading speed by one step (±50 chars/min in smart mode, ±0.1× in fixed mode).
    @MainActor
    func nudgeSpeed(delta: Int, fallbackScroll: Bool = false) {
        var next = options ?? AutoPageOptions.load(scroll: fallbackScroll)
        if next.smart {
            next.rate = min(1500, max(100, next.rate + delta * 50))
        } else {
            next.speed = min(30, max(5, next.speed + delta))
        }
        next.save()
        if options != nil {
            options = next
            if mode == .running { reset() }
        }
        speedBadge = next.smart
            ? String(localized: "\(next.rate) 字/分钟")
            : String(format: "%.1f×", Double(next.speed) / 10)
        badgeTask?.cancel()
        badgeTask = Task { [weak self] in
            try? await Task.sleep(for: .milliseconds(1200))
            guard !Task.isCancelled else { return }
            self?.speedBadge = nil
        }
    }

    func touch(_ down: Bool) {
        if touching && !down { released = true }
        touching = down
        reset()
    }

    /// Restart the current screen's countdown (page turned, resized, re-entered).
    func reset() {
        if mode == .running {
            startedAt = nil
            generation += 1
        }
    }
}

// MARK: - Running one cycle

extension AutoPage {
    static let scrollResumeDelayMS = 1_000

    /// Runs inside `.task(id:)`: one pass = measure the screen, wait for its time, then turn or
    /// scroll. A page turn, a resize or a pause invalidates the pass through `generation`.
    @MainActor
    static func run(_ model: ReaderModel) async {
        let auto = model.autoPage
        guard let options = auto.options, auto.mode == .running, !auto.panel, !auto.touching,
              !model.isPlaying, !model.isVertical, model.supportsAutoPage, !model.autoPageBusy
        else { return }
        let token = auto.generation
        func active() -> Bool {
            !Task.isCancelled && auto.mode == .running && !auto.touching && auto.generation == token && !auto.panel &&
                !model.autoPageBusy && !model.isPlaying && model.effectiveMode == (options.scroll ? .scrolled : .paginated)
        }
        let keepAwake = AutoPageAwake()
        defer { keepAwake.end() }
        // Let the new viewport and the current WebView come up, including a chapter reload.
        try? await Task.sleep(for: .milliseconds(options.scroll && auto.released ? scrollResumeDelayMS : 240))
        guard active() else { return }
        auto.released = false
        let pager = model.pager
        guard await pager.autoWaitReady(scroll: options.scroll, timeout: .seconds(8)), active(),
              let sample = await pager.autoScreen(columns: model.activeColumns), active()
        else {
            if active() { auto.pause() }
            return
        }
        auto.sample = sample
        auto.startedAt = Date()
        if options.scroll {
            let stopAtChapterEnd = Self.shouldStopScrollAtSectionEnd(
                minutes: options.minutes,
                section: pager.current?.section ?? model.section,
                chapterEndSection: model.chapterEndSection
            )
            await runScroll(pager, options: options, first: sample, stopAtChapterEnd: stopAtChapterEnd, active: active)
        } else {
            await runPaged(model: model, options: options, sample: sample, active: active, token: token)
        }
    }

    private static func runPaged(
        model: ReaderModel, options: AutoPageOptions, sample: AutoPageSample,
        active: () -> Bool, token: Int
    ) async {
        let auto = model.autoPage
        let pager = model.pager
        let duration = options.duration(for: sample)
        guard active() else { return }
        // 本章结束: one chapter may span several spine sections.
        if options.minutes == AutoPageOptions.chapterEnd, model.atChapterEnd { return auto.stop() }
        let deadline = Date().addingTimeInterval(duration)
        while Date() < deadline {
            try? await Task.sleep(for: .milliseconds(120))
            if !active() { return }
            if options.minutes == AutoPageOptions.chapterEnd, model.atChapterEnd { return auto.stop() }
        }
        for attempt in 0...32 {
            if !active() { return }
            switch await pager.autoStep(section: model.section, page: model.page) {
            case .end: return auto.stop()
            case .blocked: return auto.pause()
            case .waiting:
                if attempt < 32 { try? await Task.sleep(for: .milliseconds(250)) }
            case .ready:
                if options.minutes == AutoPageOptions.chapterEnd, model.atChapterEnd { return auto.stop() }
                await pager.autoTurnForward()
                // The landing resets `generation`, so the loop ends here.
                await sleepUnlessInvalidated(auto, token: token, seconds: 3)
                return
            }
        }
        if active() { auto.pause() }
    }

    private static func sleepUnlessInvalidated(_ auto: AutoPage, token: Int, seconds: Double) async {
        let until = Date().addingTimeInterval(seconds)
        while Date() < until {
            if Task.isCancelled || auto.mode != .running || auto.generation != token || auto.touching || auto.panel { return }
            try? await Task.sleep(for: .milliseconds(100))
        }
    }

    /// 本章结束 in scroll mode only stops on the chapter's last spine section, not earlier sections.
    static func shouldStopScrollAtSectionEnd(minutes: Int, section: UInt32?, chapterEndSection: UInt32) -> Bool {
        guard minutes == AutoPageOptions.chapterEnd, let section else { return false }
        return section >= chapterEndSection
    }

    /// Smooth scrolling: integrate fractional pixels against display time; never catch up after a
    /// stall. Mirrors Android's `runScroll`.
    private static func runScroll(
        _ pager: ReaderPager, options: AutoPageOptions, first: AutoPageSample,
        stopAtChapterEnd: Bool, active: () -> Bool
    ) async {
        guard let startPage = pager.current else { return }
        let generation = startPage.generation
        func still() -> Bool { active() && pager.current === startPage && startPage.generation == generation }
        let stopWatching = startPage.watchAutoScrollInput()
        defer { stopWatching() }
        var sample = first
        guard let initial = await pager.autoScrollGeometry() else {
            if still() { pauseFromDriver(pager) }
            return
        }
        var y = initial.y
        var sampledAt = y
        var last = Date()
        var waitingSince: Date?
        while still() {
            try? await Task.sleep(for: .milliseconds(16))
            guard still() else { return }
            let now = Date()
            let dt = min(0.064, max(0, now.timeIntervalSince(last)))
            last = now
            guard let pos = await pager.autoScrollGeometry() else {
                if still() { pauseFromDriver(pager) }
                return
            }
            guard still() else { return }
            if pos.interacting {
                // Let WebKit finish the gesture and resume from wherever the reader left it.
                y = pos.y
                waitingSince = nil
                continue
            }
            if abs(y - pos.y) > 2 { y = pos.y }
            if abs(pos.y - sampledAt) >= pos.height / 2 && (options.smart || stopAtChapterEnd) {
                if let measured = await pager.autoScreen(columns: 1) {
                    sample = measured
                    sampledAt = pos.y
                }
                guard still() else { return }
            }
            let chapterLimit = sampledAt + (sample.chapterBottom - 1) * pos.height
            let limit = stopAtChapterEnd
                ? min(pos.maxY, max(0, chapterLimit))
                : pos.maxY
            if pos.y >= limit - 0.5 {
                if stopAtChapterEnd { return active() ? AutoPage.stopFromDriver(pager) : () }
                if waitingSince == nil { waitingSince = now }
                // Give the built-in continuous chapter handoff the first chance to swap pages.
                if now.timeIntervalSince(waitingSince!) < 0.35 { continue }
                if now.timeIntervalSince(waitingSince!) > 8 {
                    return active() ? AutoPage.pauseFromDriver(pager) : ()
                }
                switch await pager.autoScrollEnd() {
                case .end: return active() ? AutoPage.stopFromDriver(pager) : ()
                case .blocked: return active() ? AutoPage.pauseFromDriver(pager) : ()
                default: try? await Task.sleep(for: .milliseconds(120))
                }
            } else {
                waitingSince = nil
                y = min(limit, y + pos.height * dt / options.duration(for: sample))
                pager.autoScrollTo(y: y)
            }
        }
    }

    private static func stopFromDriver(_ pager: ReaderPager) { pager.autoOwner?.autoPage.stop() }
    private static func pauseFromDriver(_ pager: ReaderPager) { pager.autoOwner?.autoPage.pause() }
}

/// Keeps the display awake while 自动翻页 runs.
@MainActor
final class AutoPageAwake {
    #if os(iOS)
    private let previous = UIApplication.shared.isIdleTimerDisabled
    #endif
    #if os(macOS)
    private var activity: NSObjectProtocol?
    #endif

    init() {
        #if os(iOS)
        UIApplication.shared.isIdleTimerDisabled = true
        #else
        activity = ProcessInfo.processInfo.beginActivity(options: .idleDisplaySleepDisabled, reason: "自动翻页")
        #endif
    }

    func end() {
        #if os(iOS)
        UIApplication.shared.isIdleTimerDisabled = previous
        #else
        if let activity { ProcessInfo.processInfo.endActivity(activity) }
        activity = nil
        #endif
    }
}

// MARK: - Overlay: guide line, page-turn indicator, countdown

struct AutoPageOverlay: View {
    let model: ReaderModel

    // The book-progress hairline sits on the edge. The chapter footer starts 10pt above
    // it on Mac and 8pt above the safe area on iPhone. Immersive mode has a lower readout.
    private var lineBottom: CGFloat {
        #if os(iOS)
        model.pager.safeAreaInsets.bottom + (model.immersive && !ImmersivePrefs.hidesProgress ? 17 : 3)
        #else
        5
        #endif
    }

    private func progressLine(page: PageGeometry, paper: YYPaper, fraction: Double) -> some View {
        Capsule()
            .fill(model.einkOn ? paper.line : paper.ink.opacity(paper.isDark ? 0.20 : 0.15))
            .overlay(alignment: .leading) {
                GeometryReader { geo in
                    Capsule()
                        .fill(paper.paperAccent)
                        .frame(width: geo.size.width * fraction)
                }
            }
            .frame(height: 3)
            .padding(.horizontal, page.margin)
            .offset(x: page.marginShift)
            .padding(.bottom, lineBottom)
            .environment(\.layoutDirection, .leftToRight)
            .accessibilityHidden(true)
    }

    var body: some View {
        let auto = model.autoPage
        if let options = auto.options, auto.mode == .running, !auto.touching, !auto.panel,
           let sample = auto.sample, let started = auto.startedAt {
            if options.scroll {
                // Only the document moves. The fixed guide needs no periodic redraws.
                if options.guide != .none {
                    GeometryReader { geo in
                        let page = model.pager.geometry()
                        let y = geo.size.height * 0.42
                        Path { p in
                            p.move(to: CGPoint(x: page.margin + page.marginShift, y: y))
                            p.addLine(to: CGPoint(x: geo.size.width - page.margin + page.marginShift, y: y))
                        }
                        .stroke(options.guide.ink, lineWidth: 1.5)
                    }
                }
            } else if options.hint != .none || options.guide != .none {
                let page = model.pager.geometry()
                let paper = model.paperTokens
                let reduced = YYMotion.reduce
                TimelineView(.periodic(from: .now, by: reduced ? 0.25 : 0.05)) { context in
                    let duration = max(0.1, options.duration(for: sample))
                    let elapsed = context.date.timeIntervalSince(started)
                    let fraction = min(1, max(0, elapsed / duration))
                    let remainingMs = max(0, duration - elapsed)
                    ZStack(alignment: .bottom) {
                        if options.guide != .none, !sample.lines.isEmpty {
                            let line = sample.lines[sample.lineIndex(at: fraction)]
                            GeometryReader { geo in
                                let segment = line.underline(in: geo.size)
                                Path { p in
                                    p.move(to: segment.start)
                                    p.addLine(to: segment.end)
                                }
                                .stroke(options.guide.ink, lineWidth: 1.5)
                            }
                        }
                        if options.hint == .line {
                            progressLine(page: page, paper: paper, fraction: fraction)
                        }
                        if remainingMs > 0, options.hint == .seconds || (options.hint == .lastThree && remainingMs <= 3) {
                            Text("\(Int(ceil(remainingMs)))")
                                .font(.yy(size: 14, weight: .medium))
                                .monospacedDigit()
                                .foregroundStyle(paper.ink.opacity(reduced || options.hint == .seconds ? 1 : min(1, (3 - remainingMs + 0.05) / 0.55)))
                                .padding(.horizontal, 9).padding(.vertical, 3)
                                .background(paper.bg.opacity(0.92), in: .rect(cornerRadius: 10))
                                .padding(.trailing, 18).padding(.bottom, 34)
                                .frame(maxWidth: .infinity, alignment: .trailing)
                        }
                    }
                }
            }
        }
    }
}

// MARK: - Panel

/// 自动翻页 panel: clean SettingsCard-aligned layout (neutral cards, fine dividers, subtle tint on
/// slider and primary action). Works both standalone (sheet) and embedded inside Mac's 更多 popover.
struct AutoPagePanel: View {
    @Bindable var model: ReaderModel
    var backTitle: String? = nil
    var onBack: (() -> Void)? = nil
    var onDone: (() -> Void)? = nil

    @State private var options: AutoPageOptions
    @State private var sample: AutoPageSample?
    @State private var timerExpanded: Bool
    @AppStorage("appearance.tint") private var tintID = YYTint.byDefault.id
    @Environment(\.dismiss) private var dismiss

    init(
        model: ReaderModel,
        backTitle: String? = nil,
        onBack: (() -> Void)? = nil,
        onDone: (() -> Void)? = nil
    ) {
        self.model = model
        self.backTitle = backTitle
        self.onBack = onBack
        self.onDone = onDone
        let initial = model.autoPage.options ?? AutoPageOptions.load(scroll: model.settings.mode == .scrolled)
        _options = State(initialValue: initial)
        _timerExpanded = State(initialValue: initial.minutes > 0)
    }

    private var auto: AutoPage { model.autoPage }
    private var tint: YYTint { YYTint.resolve(tintID) }
    private var embedded: Bool { onBack != nil }

    var body: some View {
        Group {
            if embedded {
                panelBody
            } else {
                VStack(alignment: .leading, spacing: 10) {
                    sheetHeader
                    ScrollView {
                        cardsStack
                    }
                    footerControls
                }
                .padding(.horizontal, 16)
                .padding(.top, 14)
                .padding(.bottom, 12)
                .background(YYColor.bg)
            }
        }
        .task(id: sampleKey) { await measure() }
    }

    private var panelBody: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 6) {
                if let backTitle, let onBack {
                    Button(action: onBack) {
                        HStack(spacing: 3) {
                            Image(systemName: "chevron.left")
                                .font(.yy(size: 10, weight: .semibold))
                            Text(backTitle)
                                .font(.yy(size: 12, weight: .medium))
                        }
                        .foregroundStyle(YYColor.t2)
                        .contentShape(.rect)
                    }
                    .buttonStyle(.plain)
                    Text("·").font(.yy(size: 12)).foregroundStyle(YYColor.t3)
                }
                Text("自动翻页").font(.yy(size: 13.5, weight: .semibold)).foregroundStyle(YYColor.t1)
                if auto.mode == .paused {
                    Text("已暂停")
                        .font(.yy(size: 11))
                        .foregroundStyle(YYColor.t2)
                        .padding(.horizontal, 6).padding(.vertical, 2)
                        .background(YYColor.inset, in: .rect(cornerRadius: 5))
                }
                Spacer()
            }
            cardsStack
            footerControls
        }
    }

    private var sheetHeader: some View {
        HStack(spacing: 8) {
            Text("自动翻页").font(.yy(size: 15, weight: .semibold)).foregroundStyle(YYColor.t1)
            if auto.mode == .paused {
                Text("已暂停")
                    .font(.yy(size: 11.5))
                    .foregroundStyle(YYColor.t2)
                    .padding(.horizontal, 7).padding(.vertical, 2)
                    .background(YYColor.inset, in: .capsule)
            }
            Spacer()
            Button { close() } label: {
                Image(systemName: "xmark")
                    .font(.system(size: 11, weight: .semibold))
                    .foregroundStyle(YYColor.t2)
                    .frame(width: 26, height: 26)
                    .background(YYColor.card, in: .circle)
                    .overlay(Circle().strokeBorder(YYColor.line, lineWidth: 0.5))
            }
            .buttonStyle(.plain)
            .accessibilityLabel(Text("关闭"))
        }
    }

    private var cardsStack: some View {
        VStack(alignment: .leading, spacing: 10) {
            // Card 1: Pacing & speed
            VStack(alignment: .leading, spacing: 10) {
                Segments(
                    items: [(true, String(localized: "智能调速")), (false, String(localized: "固定时间"))],
                    selection: Binding(get: { options.smart }, set: { set(options.smart == $0 ? options : options.with(smart: $0)) }),
                    small: true
                ) { _, title in Text(title).lineLimit(1).minimumScaleFactor(0.75) }
                Rectangle().fill(YYColor.line).frame(height: 0.5)
                AutoPageSpeedScale(options: options, sample: sample, tint: tint, change: set)
            }
            .padding(12)
            .background(YYColor.card, in: .rect(cornerRadius: 12))
            .overlay(RoundedRectangle(cornerRadius: 12).strokeBorder(YYColor.line, lineWidth: 0.5))

            // Card 2: Layout, guide, hint, timer (SettingsRow rhythm)
            VStack(alignment: .leading, spacing: 0) {
                HStack(spacing: 10) {
                    Text("翻页方式").font(.yy(size: 12.5)).foregroundStyle(YYColor.t1)
                    Spacer(minLength: 8)
                    Segments(
                        items: [(false, String(localized: "左右翻页")), (true, String(localized: "上下滚动"))],
                        selection: Binding(get: { options.scroll }, set: { set(options.scroll == $0 ? options : options.with(scroll: $0)) }),
                        small: true
                    ) { _, title in Text(title).lineLimit(1).minimumScaleFactor(0.75) }
                    .frame(width: 156)
                }
                .padding(.vertical, 9)

                Rectangle().fill(YYColor.line).frame(height: 0.5)
                guideChoices.padding(.vertical, 6)

                if !options.scroll {
                    Rectangle().fill(YYColor.line).frame(height: 0.5)
                    VStack(alignment: .leading, spacing: 7) {
                        Text("翻页提示").font(.yy(size: 12.5)).foregroundStyle(YYColor.t1)
                        Segments(
                            items: AutoPageHint.allCases.map { ($0, $0.title) },
                            selection: Binding(get: { options.hint }, set: { set(options.hint == $0 ? options : options.with(hint: $0)) }),
                            small: true
                        ) { _, title in Text(title).lineLimit(1).minimumScaleFactor(0.75) }
                    }
                    .padding(.vertical, 9)
                }

                Rectangle().fill(YYColor.line).frame(height: 0.5)
                timerOptions.padding(.vertical, 9)
            }
            .padding(.horizontal, 12)
            .background(YYColor.card, in: .rect(cornerRadius: 12))
            .overlay(RoundedRectangle(cornerRadius: 12).strokeBorder(YYColor.line, lineWidth: 0.5))
        }
    }

    private var footerControls: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(hint)
                .font(.yy(size: 11.5))
                .foregroundStyle(YYColor.t3)
            HStack(spacing: 8) {
                if auto.mode != .off {
                    Button { close { auto.stop() } } label: {
                        Text("关闭")
                    }
                    .buttonStyle(YYButtonStyle(kind: .raised, size: embedded ? .regular : .large, wide: true))
                    .accessibilityIdentifier("yy.reader.autoPage.stop")
                }
                Button { start() } label: {
                    Text(auto.mode == .paused ? String(localized: "继续") : String(localized: "开始"))
                }
                .buttonStyle(YYButtonStyle(kind: .main, size: embedded ? .regular : .large, wide: true))
                .disabled(model.isPlaying || model.isVertical || autoBusy)
                .accessibilityIdentifier("yy.reader.autoPage.start")
            }
        }
    }

    private var sampleKey: String { "\(model.section ?? 0)-\(model.page)-\(model.activeColumns)-\(Int(model.activePageWidth))-\(Int(model.activePageHeight))" }

    private var autoBusy: Bool { model.chromeShown || model.autoPageBusy }

    private var hint: String {
        if model.isVertical { return String(localized: "请先切换至横排。") }
        if model.isPlaying { return String(localized: "请先暂停朗读。") }
        return String(localized: "轻点屏幕中间暂停自动翻页。")
    }

    private func set(_ next: AutoPageOptions) {
        options = next
        next.save()
    }

    private func close(_ before: () -> Void = {}) {
        before()
        auto.panel = false
        auto.expandedPanel = false
        if let onDone { onDone() } else { dismiss() }
    }

    private func start() {
        options.save()
        model.beginAutoReading(options)
        if let onDone { onDone() } else { dismiss() }
    }

    private func measure() async {
        sample = nil
        for _ in 0..<20 {
            if let s = await model.pager.autoScreen(columns: model.activeColumns) {
                sample = s
                return
            }
            try? await Task.sleep(for: .milliseconds(100))
        }
    }

    private var guideChoices: some View {
        HStack(spacing: 4) {
            Text("划线导读").font(.yy(size: 12.5)).foregroundStyle(YYColor.t1)
            Spacer(minLength: 4)
            ForEach(AutoPageGuide.allCases, id: \.self) { g in
                let selected = options.guide == g
                Button { set(selected ? options : options.with(guide: g)) } label: {
                    ZStack {
                        Circle()
                            .fill(g == .none ? YYColor.inset : g.ink)
                            .frame(width: 21, height: 21)
                            .overlay(
                                Circle().strokeBorder(
                                    selected ? YYColor.t1 : (g == .none ? YYColor.line : Color.clear),
                                    lineWidth: selected ? 1.5 : 0.5
                                )
                            )
                        if g == .none {
                            Text("∅").font(.yy(size: 12)).foregroundStyle(YYColor.t2)
                        } else if selected {
                            Image(systemName: "checkmark").font(.system(size: 10, weight: .bold)).foregroundStyle(.white)
                        }
                    }
                    .frame(width: 30, height: 32)
                    .contentShape(.rect)
                }
                .buttonStyle(.plain)
                .accessibilityLabel(Text(g.title))
                .accessibilityIdentifier("yy.reader.guide.\(g.rawValue)")
            }
        }
    }

    private var timerOptions: some View {
        let presets = [15, 30, 45, 60]
        let isTimed = options.minutes > 0
        let custom = isTimed && !presets.contains(options.minutes)
        let modeSelection = isTimed || timerExpanded ? 1 : options.minutes
        let timedTitle = isTimed ? String(localized: "\(options.minutes) 分钟") : String(localized: "定时")
        return VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 8) {
                Text("定时停止").font(.yy(size: 12.5)).foregroundStyle(YYColor.t1)
                Spacer(minLength: 6)
                Segments(
                    items: [
                        (0, String(localized: "不限时")),
                        (AutoPageOptions.chapterEnd, String(localized: "本章结束")),
                        (1, timedTitle),
                    ],
                    selection: Binding(
                        get: { modeSelection },
                        set: { next in
                            withAnimation(YYMotion.quick) {
                                if next == 1 {
                                    timerExpanded = true
                                    if options.minutes <= 0 { set(options.with(minutes: 30)) }
                                } else {
                                    timerExpanded = false
                                    set(options.with(minutes: next))
                                }
                            }
                        }
                    ),
                    small: true
                ) { _, title in Text(title).lineLimit(1).minimumScaleFactor(0.75) }
                .frame(maxWidth: 196)
            }

            if timerExpanded || isTimed {
                HStack(spacing: 5) {
                    ForEach(presets, id: \.self) { m in
                        timerChip(String(localized: "\(m) 分钟"), on: !custom && options.minutes == m) {
                            set(options.with(minutes: m))
                        }
                    }
                    timerChip(String(localized: "自定义"), on: custom) {
                        set(options.with(minutes: custom ? options.minutes : 20))
                    }
                }
                if custom {
                    HStack(spacing: 8) {
                        Button { set(options.with(minutes: max(1, options.minutes - 1))) } label: {
                            Image(systemName: "minus").font(.system(size: 11, weight: .semibold))
                        }
                        .buttonStyle(YYButtonStyle(kind: .raised, size: .small))
                        .disabled(options.minutes <= 1)
                        Slider(
                            value: Binding(get: { Double(options.minutes) }, set: { set(options.with(minutes: min(1440, max(1, Int($0.rounded()))))) }),
                            in: 1...1440
                        )
                        #if os(macOS)
                        .controlSize(.small)
                        #endif
                        .tint(tint.fill)
                        Button { set(options.with(minutes: min(1440, options.minutes + 1))) } label: {
                            Image(systemName: "plus").font(.system(size: 11, weight: .semibold))
                        }
                        .buttonStyle(YYButtonStyle(kind: .raised, size: .small))
                        .disabled(options.minutes >= 1440)
                    }
                    .accessibilityElement(children: .combine)
                    .accessibilityLabel(Text("定时停止"))
                    .accessibilityValue(Text(timerLabel))
                }
            }
        }
    }

    private var timerLabel: String {
        switch options.minutes {
        case AutoPageOptions.chapterEnd: String(localized: "本章结束")
        case 0: String(localized: "不限时")
        default: String(localized: "\(options.minutes) 分钟")
        }
    }

    private func timerChip(_ title: String, on: Bool, _ action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(title)
                .font(.yy(size: 11, weight: on ? .semibold : .regular))
                .lineLimit(1)
                .minimumScaleFactor(0.72)
                .foregroundStyle(on ? YYColor.t1 : YYColor.t2)
                .frame(maxWidth: .infinity, minHeight: 28)
                .background(on ? YYColor.card : YYColor.inset.opacity(0.7), in: .rect(cornerRadius: 7))
                .overlay(
                    RoundedRectangle(cornerRadius: 7).strokeBorder(
                        on ? tint.edge : Color.clear,
                        lineWidth: on ? 1 : 0
                    )
                )
        }
        .buttonStyle(.plain)
    }
}

// MARK: - Floating Pause Bar & Paused Corner Pill

/// Non-blocking bottom controls shown when 自动翻页 is paused (quick speed nudge, resume, settings,
/// close) plus a quiet corner pill if the bar is tucked away while still paused.
struct AutoPageFloatingControls: View {
    @Bindable var model: ReaderModel

    private var auto: AutoPage { model.autoPage }

    private var speedSummary: String {
        let o = auto.options ?? AutoPageOptions.load(scroll: model.settings.mode == .scrolled)
        return o.smart ? String(localized: "\(o.rate) 字/分钟") : String(format: "%.1f×", Double(o.speed) / 10)
    }

    var body: some View {
        ZStack(alignment: .bottom) {
            if auto.mode == .paused, auto.panel, !auto.expandedPanel {
                pauseBar
                    .transition(YYMotion.slideTransition(edge: .bottom))
            } else if auto.mode == .paused, !auto.panel {
                HStack {
                    Spacer()
                    pausedPill
                }
                .padding(.horizontal, 16)
                .transition(YYMotion.slideTransition(edge: .bottom))
            }
        }
        .animation(YYMotion.quick, value: auto.mode == .paused)
        .animation(YYMotion.quick, value: auto.panel)
        .animation(YYMotion.quick, value: auto.expandedPanel)
    }

    private var pauseBar: some View {
        HStack(spacing: 8) {
            HStack(spacing: 4) {
                Button { auto.nudgeSpeed(delta: -1, fallbackScroll: model.settings.mode == .scrolled) } label: {
                    Image(systemName: "minus").font(.system(size: 11, weight: .semibold))
                }
                .buttonStyle(YYButtonStyle(kind: .raised, size: .small))
                .accessibilityLabel(Text("翻页速度"))

                Text(speedSummary)
                    .font(.yy(size: 12, weight: .semibold))
                    .monospacedDigit()
                    .foregroundStyle(YYColor.t1)
                    .frame(minWidth: 74)

                Button { auto.nudgeSpeed(delta: 1, fallbackScroll: model.settings.mode == .scrolled) } label: {
                    Image(systemName: "plus").font(.system(size: 11, weight: .semibold))
                }
                .buttonStyle(YYButtonStyle(kind: .raised, size: .small))
                .accessibilityLabel(Text("翻页速度"))
            }

            Rectangle().fill(YYColor.line).frame(width: 0.5, height: 18)

            Button { auto.showFullPanel() } label: {
                Image(systemName: "slider.horizontal.3").font(.system(size: 12, weight: .medium))
            }
            .buttonStyle(YYButtonStyle(kind: .raised, size: .small))
            .accessibilityLabel(Text("设置"))

            Button { auto.start() } label: {
                Text("继续")
            }
            .buttonStyle(YYButtonStyle(kind: .main, size: .small))
            .accessibilityIdentifier("yy.reader.autoPage.start")

            Button { auto.stop() } label: {
                Text("关闭")
            }
            .buttonStyle(YYButtonStyle(kind: .raised, size: .small))
            .accessibilityIdentifier("yy.reader.autoPage.stop")

            Button { auto.panel = false } label: {
                Image(systemName: "xmark")
                    .font(.system(size: 10, weight: .semibold))
                    .foregroundStyle(YYColor.t3)
                    .frame(width: 22, height: 22)
                    .contentShape(.rect)
            }
            .buttonStyle(.plain)
            .accessibilityLabel(Text("关闭"))
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 8)
        .background(YYColor.glass, in: .rect(cornerRadius: 12))
        .overlay(RoundedRectangle(cornerRadius: 12).strokeBorder(YYColor.line, lineWidth: 0.5))
        .shadow(color: .black.opacity(0.08), radius: 10, y: 4)
        .padding(.horizontal, 14)
    }

    private var pausedPill: some View {
        HStack(spacing: 6) {
            Circle().fill(YYColor.t3).frame(width: 6, height: 6)
            Text("已暂停")
                .font(.yy(size: 11.5))
                .foregroundStyle(YYColor.t2)
            Button { auto.start() } label: {
                Text("继续")
            }
            .buttonStyle(YYButtonStyle(kind: .main, size: .small))
            Button { auto.stop() } label: {
                Text("关闭")
            }
            .buttonStyle(YYButtonStyle(kind: .ghost, size: .small))
        }
        .padding(.leading, 10)
        .padding(.trailing, 6)
        .padding(.vertical, 5)
        .background(YYColor.glass, in: .capsule)
        .overlay(Capsule().strokeBorder(YYColor.line, lineWidth: 0.5))
        .shadow(color: .black.opacity(0.07), radius: 8, y: 3)
    }
}

private extension AutoPageOptions {
    func with(smart: Bool? = nil, rate: Int? = nil, speed: Int? = nil, scroll: Bool? = nil,
              guide: AutoPageGuide? = nil, hint: AutoPageHint? = nil, minutes: Int? = nil) -> AutoPageOptions {
        var o = self
        if let smart { o.smart = smart }
        if let rate { o.rate = rate }
        if let speed { o.speed = speed }
        if let scroll { o.scroll = scroll }
        if let guide { o.guide = guide }
        if let hint { o.hint = hint }
        if let minutes { o.minutes = minutes }
        return o
    }
}

/// The speed control: live readout (`600 chars/min` + `≈ 179 chars · 18 s`) and a slider whose
/// ticks run slow → fast, 100...1500 chars/min or 0.5× ... 3.0×.
private struct AutoPageSpeedScale: View {
    let options: AutoPageOptions
    let sample: AutoPageSample?
    let tint: YYTint
    let change: (AutoPageOptions) -> Void

    var body: some View {
        let smart = options.smart
        let lo = smart ? 2 : 5
        let value = smart ? options.rate / 50 : options.speed
        let title = smart ? String(localized: "\(options.rate) 字/分钟") : String(format: "%.1f×", Double(options.speed) / 10)
        let info: String = {
            guard let sample else { return "…" }
            let seconds = Int(options.duration(for: sample).rounded())
            return String(localized: "本屏约 \(sample.units) 字 · \(seconds) 秒")
        }()
        VStack(alignment: .leading, spacing: 6) {
            HStack(alignment: .firstTextBaseline) {
                Text(title).font(.yy(size: 16, weight: .semibold)).monospacedDigit().foregroundStyle(YYColor.t1)
                Spacer()
                Text(info).font(.yy(size: 11.5)).monospacedDigit().foregroundStyle(YYColor.t2)
            }
            Slider(
                value: Binding<Double>(
                    get: { Double(value) },
                    set: { (v: Double) in
                        let n = min(30, max(lo, Int(v.rounded())))
                        change(smart ? options.with(smart: true, rate: n * 50) : options.with(smart: false, speed: n))
                    }
                ),
                in: Double(lo)...Double(30)
            )
            #if os(macOS)
            .controlSize(.small)
            #endif
            .tint(tint.fill)
            .accessibilityLabel(Text("翻页速度"))
            .accessibilityValue(Text("\(title) · \(info)"))
            HStack {
                ForEach(ticks(smart: smart), id: \.self) { v in
                    Text(label(v, lo: lo, smart: smart))
                        .font(.yy(size: 11, weight: v == value ? .semibold : .regular))
                        .monospacedDigit()
                        .foregroundStyle(v == value ? YYColor.t1 : YYColor.t3)
                        .frame(maxWidth: .infinity, alignment: v == lo ? .leading : (v == 30 ? .trailing : .center))
                        .onTapGesture {
                            change(smart ? options.with(smart: true, rate: v * 50) : options.with(smart: false, speed: v))
                        }
                }
            }
        }
    }

    private func ticks(smart: Bool) -> [Int] {
        smart ? [2, 6, 12, 18, 24, 30] : [5, 10, 15, 20, 25, 30]
    }

    private func label(_ v: Int, lo: Int, smart: Bool) -> String {
        if v == lo { return String(localized: "慢") }
        if v == 30 { return String(localized: "快") }
        return smart ? "\(v * 50)" : String(format: "%.1f", Double(v) / 10)
    }
}

/// The 更多 menu row that opens 自动翻页.
struct AutoPageRow: View {
    let auto: AutoPage
    var ink: Color = YYColor.t1
    var ink2: Color = YYColor.t2
    let open: () -> Void

    var body: some View {
        Button(action: open) {
            HStack(spacing: 8) {
                Text("自动翻页").font(.yy(size: 13, weight: .medium)).foregroundStyle(ink)
                Spacer()
                if auto.mode == .paused {
                    Text("已暂停").font(.yy(size: 12)).foregroundStyle(ink2)
                }
                Image(systemName: "chevron.right").font(.system(size: 11, weight: .semibold)).foregroundStyle(ink2)
            }
            .padding(.horizontal, 12)
            .frame(maxWidth: .infinity, minHeight: 42)
            .contentShape(.rect)
        }
        .buttonStyle(.plain)
        .accessibilityIdentifier("yy.reader.autoPage")
    }
}

/// Everything that must restart the running pass. Derived from observable state so SwiftUI
/// re-creates the task exactly when the screen, the page, the settings or the session change.
struct AutoPageTaskKey: Equatable {
    let mode: AutoPage.Mode
    let panel: Bool
    let touching: Bool
    let generation: Int
    let section: UInt32?
    let page: Int
    let pageCount: Int
    let columns: Int
    let width: Double
    let height: Double
    let playing: Bool
    let busy: Bool
    let options: AutoPageOptions?
    let layout: LayoutMode
}

/// The 定时停止 countdown only restarts when the session, the chosen minutes or a pause reason
/// changes — never when a page turns.
struct AutoPageTimerKey: Equatable {
    let mode: AutoPage.Mode
    let minutes: Int
    let panel: Bool
    let busy: Bool
    let playing: Bool
    let active: Bool
}
