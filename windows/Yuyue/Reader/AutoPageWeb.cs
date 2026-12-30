namespace Yuyue.Reader;

/// <summary>WebView2 returns the object itself as JSON, without an extra JSON.stringify layer.</summary>
internal static class AutoPageWeb
{
    public static string Measure(byte columns) => $"window.yy && window.yy.autoScreen({columns})";

    public const string CanTurn = "!document.hidden && !window.__yyWinPointerDown && " +
        "window.getSelection()?.isCollapsed !== false && document.documentElement.dataset.yyMode !== 'scrolled'";

    // Keep per-frame work in the page. Native supplies the same duration as paged mode and
    // renews a short lease so even a stalled UI thread cannot leave the book scrolling.
    public static string StartScroll(bool smart, bool stopAtChapter) => $$"""
        (() => {
            window.__yyAutoScroll?.stop();
            const smart = {{(smart ? "true" : "false")}};
            const stopAtChapter = {{(stopAtChapter ? "true" : "false")}};
            const blocked = () => document.hidden || !window.yy || !window.innerHeight ||
                document.documentElement.dataset.yyMode !== 'scrolled' || window.getSelection()?.isCollapsed === false;
            if (blocked()) return null;
            let sampledAt, chapterLimit, duration, expires, last, frame;
            let y = window.scrollY;
            let resumeAt = 0;
            function measure() {
                const sample = window.yy.autoScreen(1);
                sampledAt = window.scrollY;
                chapterLimit = stopAtChapter ? Math.max(0, sampledAt + (sample.bottom - 1) * window.innerHeight) : Infinity;
                return sample;
            }
            const limit = () => Math.min(chapterLimit, document.scrollingElement.scrollHeight - window.innerHeight);
            const controller = new AbortController();
            const input = { capture: true, passive: true, signal: controller.signal };
            const release = () => { resumeAt = performance.now() + 1000; };
            window.addEventListener('pointerdown', () => { resumeAt = Infinity; }, input);
            for (const name of ['pointerup', 'pointercancel', 'wheel', 'keydown']) window.addEventListener(name, release, input);
            function stop() {
                controller.abort();
                cancelAnimationFrame(frame);
                delete window.__yyAutoScroll;
            }
            function step(now) {
                frame = 0;
                if (now >= expires || blocked()) return;
                const elapsed = Math.max(0, Math.min(64, now - last));
                last = now;
                const actual = window.scrollY;
                if (Math.abs(actual - y) > 2) {
                    y = actual;
                    if (resumeAt !== Infinity) release();
                }
                if (now >= resumeAt && actual < limit() - 0.5) {
                    y = Math.min(limit(), y + window.innerHeight * elapsed / duration);
                    window.scrollTo(0, y);
                }
                frame = requestAnimationFrame(step);
            }
            function pulse(ms, lease) {
                if (blocked()) return null;
                const now = performance.now();
                duration = ms;
                expires = now + lease;
                if (!frame) { last = now; frame = requestAnimationFrame(step); }
                if (now < resumeAt) return false;
                if (window.scrollY >= limit() - 0.5) return true;
                if ((smart || stopAtChapter) && Math.abs(window.scrollY - sampledAt) >= window.innerHeight / 2)
                    return measure();
                return false;
            }
            window.__yyAutoScroll = { stop, pulse };
            return measure();
        })()
        """;

    // true = edge, false = in progress, object = fresh sample, null = no usable reader.
    public static string Pulse(double durationMs, long leaseMs) =>
        FormattableString.Invariant($"window.__yyAutoScroll?.pulse({durationMs}, {leaseMs})");

    public const string StopScroll = "window.__yyAutoScroll?.stop()";
}
