using System.Text.Json;
using Xunit;
using Yuyue.Reader;

namespace Yuyue.Tests;

public sealed class AutoPageTests
{
    [Fact]
    public void SmartPacingUsesVisibleUnitsAndImages()
    {
        var options = new AutoPageOptions();
        Assert.Equal(3_000, options.DurationMs(0, 0));
        Assert.Equal(36_000, options.DurationMs(300, 2));
        Assert.Equal(180_000, options.DurationMs(int.MaxValue, 0));
        Assert.Equal(60_000, (options with { Rate = 0 }).DurationMs(100, 0));
        Assert.Equal(4_000, (options with { Rate = 3000 }).DurationMs(100, 0));
    }

    [Theory]
    [InlineData(0, 60_000)]
    [InlineData(10, 30_000)]
    [InlineData(25, 12_000)]
    [InlineData(100, 10_000)]
    public void FixedPacingUsesTenths(int speed, double milliseconds) =>
        Assert.Equal(milliseconds, new AutoPageOptions(Smart: false, Speed: speed).DurationMs(999, 5));

    [Fact]
    public void ScreenSampleKeepsBothColumnsAndRejectsMissingOrInvalidGeometry()
    {
        const string json = """{"units":240,"images":1,"bottom":1.2,"lines":[[0.1,0.4,0.9],[0.6,0.8,0.2]]}""";
        var sample = Assert.IsType<AutoPageSample>(AutoPageSample.Parse(json));
        Assert.Equal(240, sample.Units);
        Assert.Equal(1, sample.Images);
        Assert.Equal(1.2, sample.Bottom);
        Assert.Equal(0.6, sample.Lines[1][0]);
        Assert.Null(AutoPageSample.Parse("null"));
        Assert.Null(AutoPageSample.Parse("{}"));
        Assert.Null(AutoPageSample.Parse(json.Replace("0.8", "1.8")));
        Assert.Null(AutoPageSample.Parse(json.Replace("0.8,", "")));
    }

    [Fact]
    public void ChapterEndUsesNextDistinctTocSectionAndClampsToBook()
    {
        uint[] toc = [0, 2, 2, 9, 6];
        Assert.Equal(5u, AutoPage.ChapterEndSection(toc, 8, 2));
        Assert.Equal(5u, AutoPage.ChapterEndSection(toc, 8, 4));
        Assert.Equal(7u, AutoPage.ChapterEndSection(toc, 8, 6));
        Assert.Equal(7u, AutoPage.ChapterEndSection([], 8, 1));
        Assert.Equal(0u, AutoPage.ChapterEndSection([], 0, 0));
    }

    [Fact]
    public void CentreTapPausesOverWordsButPreservesInteractiveTargets()
    {
        var session = new AutoPage();
        var tap = new ReaderMessage { Type = "tap", X = 300, Y = 350, Width = 1000, Height = 500, Word = new ReaderWord() };
        Assert.False(session.ShouldPauseForTap(tap));
        session.Begin(new AutoPageOptions(), 0);
        Assert.True(session.ShouldPauseForTap(tap));
        tap.X = 299;
        Assert.False(session.ShouldPauseForTap(tap));
        tap.X = 500;
        tap.Link = new ReaderLink();
        Assert.False(session.ShouldPauseForTap(tap));
        tap.Link = null;
        tap.Image = new ReaderImage();
        Assert.False(session.ShouldPauseForTap(tap));
        tap.Image = null;
        tap.Mark = "mark-id";
        Assert.False(session.ShouldPauseForTap(tap));
        tap.Mark = null;
        session.Pause(1);
        Assert.False(session.ShouldPauseForTap(tap));
    }

    [Fact]
    public void LandingAndPauseInvalidatePendingTurnsWithoutRestartingTheTimer()
    {
        var session = new AutoPage();
        var options = new AutoPageOptions(Minutes: 1);
        session.Begin(options, 100);
        long measured = session.Generation;
        session.Reset();
        Assert.False(session.IsCurrent(measured));
        long landed = session.Generation;
        Assert.True(session.IsCurrent(landed));
        session.Pause(10_100);
        Assert.False(session.IsCurrent(landed));
        long paused = session.Generation;
        session.Reset();
        Assert.Equal(paused, session.Generation);
        session.Begin(options with { Scroll = true }, 80_000);
        Assert.Equal(50_000, session.RemainingMs(80_000));
        Assert.Equal(0, session.RemainingMs(130_000));
        session.Begin(options with { Minutes = 45 }, 130_000);
        Assert.Equal(45 * 60_000, session.RemainingMs(130_000));
    }

    [Fact]
    public void StopRestoresOnceAndClearsThePreviousDeadline()
    {
        int restored = 0;
        var session = new AutoPage();
        session.OnStop = () => { restored++; session.Stop(); };
        var options = new AutoPageOptions(Minutes: 15);
        session.Begin(options, 0);
        session.Pause(1234);
        session.Stop();
        session.Stop();
        Assert.Equal(1, restored);
        Assert.Equal(AutoPageMode.Off, session.Mode);
        Assert.Null(session.Options);
        session.Begin(options, 30_000);
        Assert.Equal(900_000, session.RemainingMs(30_000));
    }

    [Fact]
    public void HintsArePagedOnlyAndRoundUp()
    {
        var options = new AutoPageOptions(Hint: AutoPageHint.LastThree);
        Assert.Null(options.Countdown(3001));
        Assert.Equal(3, options.Countdown(3000));
        Assert.Equal(1, options.Countdown(1));
        Assert.Null(options.Countdown(0));
        Assert.Null((options with { Scroll = true }).Countdown(1500));
        Assert.Equal(31, (options with { Hint = AutoPageHint.Seconds }).Countdown(30_001));
    }

    [Fact]
    public void PreferencesSurviveSerializationAndClampInvalidValues()
    {
        var options = new AutoPageOptions(Guide: AutoPageGuide.Orange, Scroll: true, Minutes: 1440);
        Assert.Equal(options, JsonSerializer.Deserialize<AutoPageOptions>(JsonSerializer.Serialize(options)));
        Assert.Equal(1440, (options with { Minutes = int.MaxValue }).Normalized().Minutes);
        Assert.Equal(AutoPageHint.Line, (options with { Hint = (AutoPageHint)99 }).Normalized().Hint);
    }

    [Fact]
    public void GuidePacingWeightsByLineWidth()
    {
        var sample = Assert.IsType<AutoPageSample>(AutoPageSample.Parse(
            """{"units":120,"images":0,"bottom":1.0,"lines":[[0.1,0.3,0.2],[0.1,0.9,0.5]]}"""));
        Assert.Equal(0, sample.LineIndex(0.1));
        Assert.Equal(1, sample.LineIndex(0.25));
        Assert.Equal(1, sample.LineIndex(0.95));
    }
}
