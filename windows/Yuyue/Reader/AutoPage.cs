using System.Text.Json;

namespace Yuyue.Reader;

public enum AutoPageGuide { None, Pink, Purple, Blue, Green, Orange }
public enum AutoPageHint { Line, Seconds, LastThree, None }

// Only these choices belong in DevicePrefs. Never reopen a book with a live deadline.
public sealed record AutoPageOptions(
    bool Smart = true, int Rate = 600, int Speed = 10, bool Scroll = false,
    AutoPageGuide Guide = AutoPageGuide.None, AutoPageHint Hint = AutoPageHint.Line, int Minutes = 0)
{
    public const int ChapterEnd = -1;

    public AutoPageOptions Normalized() => this with
    {
        Rate = Math.Clamp(Rate, 100, 1500),
        Speed = Math.Clamp(Speed, 5, 30),
        Minutes = Math.Clamp(Minutes, ChapterEnd, 1440),
        Guide = Enum.IsDefined(Guide) ? Guide : AutoPageGuide.None,
        Hint = Enum.IsDefined(Hint) ? Hint : AutoPageHint.Line,
    };

    // Speed is in tenths. 1× holds the screen for 30 seconds.
    public double DurationMs(int units, int images) => Smart
        ? Math.Clamp(units * 60_000.0 / Math.Clamp(Rate, 100, 1500) + images * 3_000.0, 3_000, 180_000)
        : 300_000.0 / Math.Clamp(Speed, 5, 30);

    internal int? Countdown(double remainingMs) =>
        !Scroll && remainingMs > 0 && (Hint == AutoPageHint.Seconds || Hint == AutoPageHint.LastThree && remainingMs <= 3000)
            ? (int)Math.Ceiling(remainingMs / 1000) : null;
}

// window.yy.autoScreen returns a JSON object directly. Keep the reader's column/line order.
internal sealed class AutoPageSample
{
    public required int Units { get; init; }
    public required int Images { get; init; }
    public required double Bottom { get; init; }
    public required double[][] Lines { get; init; }

    public int LineIndex(double fraction)
    {
        if (Lines.Length == 0) return 0;
        double clamped = Math.Clamp(fraction, 0, 1);
        double total = 0;
        foreach (var line in Lines) total += Math.Max(0.18, line[1] - line[0]);
        if (total <= 0) return Math.Min((int)(clamped * Lines.Length), Lines.Length - 1);
        double target = clamped * total;
        double acc = 0;
        for (int i = 0; i < Lines.Length; i++)
        {
            acc += Math.Max(0.18, Lines[i][1] - Lines[i][0]);
            if (target < acc) return i;
        }
        return Lines.Length - 1;
    }

    public static AutoPageSample? Parse(string json)
    {
        try
        {
            var sample = JsonSerializer.Deserialize<AutoPageSample>(json, ReaderMessage.JsonOptions);
            if (sample is not { Units: >= 0, Images: >= 0, Lines: not null } || !double.IsFinite(sample.Bottom)) return null;
            if (sample.Lines.Any(line => line is not [>= 0 and <= 1, >= 0 and <= 1, >= 0 and <= 1] || line[0] > line[1])) return null;
            return sample;
        }
        catch (JsonException) { return null; }
    }
}

internal enum AutoPageMode { Off, Running, Paused }

/// <summary>One per pane. All times are monotonic milliseconds. Only running time uses the stop budget.</summary>
internal sealed class AutoPage
{
    public AutoPageMode Mode { get; private set; }
    public AutoPageOptions? Options { get; private set; }
    public long Generation { get; private set; }
    public Action? OnStop { get; set; }
    private long _remaining;
    private long _resumedAt;

    public long RemainingMs(long now) => Mode == AutoPageMode.Running
        ? Math.Max(0, _remaining - (now - _resumedAt)) : _remaining;

    public void Begin(AutoPageOptions options, long now)
    {
        options = options.Normalized();
        _remaining = Options?.Minutes == options.Minutes ? RemainingMs(now) : Math.Max(0, options.Minutes) * 60_000L;
        Options = options;
        _resumedAt = now;
        Mode = AutoPageMode.Running;
        Generation++;
    }

    public bool IsCurrent(long generation) => Mode == AutoPageMode.Running && Generation == generation;

    // A word in the centre is still a pause target. Links, marks and pictures keep their own actions.
    public bool ShouldPauseForTap(ReaderMessage tap) =>
        Mode == AutoPageMode.Running && tap.Link is null && tap.Mark is null && tap.Image is null
        && tap.X is double x && tap.Y is double y && tap.Width is double width && tap.Height is double height
        && width > 0 && height > 0 && x >= width * 0.3 && x <= width * 0.7 && y >= height * 0.3 && y <= height * 0.7;

    public void Reset()
    {
        if (Mode == AutoPageMode.Running) Generation++;
    }

    public void Pause(long now)
    {
        if (Mode != AutoPageMode.Running) return;
        _remaining = RemainingMs(now);
        Mode = AutoPageMode.Paused;
        Generation++;
    }

    public void Stop()
    {
        if (Mode == AutoPageMode.Off) return;
        Mode = AutoPageMode.Off;
        Options = null;
        _remaining = 0;
        Generation++;
        OnStop?.Invoke();
    }

    // A TOC chapter may span multiple spine sections, including untitled sections.
    public static uint ChapterEndSection(IEnumerable<uint> toc, int count, uint section)
    {
        if (count <= 0) return section;
        uint end = (uint)count - 1;
        foreach (uint start in toc)
            if (start > section) end = Math.Min(end, start - 1);
        return end;
    }
}
