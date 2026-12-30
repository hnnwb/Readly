using System.Diagnostics;
using Microsoft.UI.Xaml;
using Windows.System.Display;
using Windows.UI;
using Yuyue.Core;
using Yuyue.Design;
using Yuyue.Reader;

namespace Yuyue.UI.Reader;

public sealed partial class ReaderPaneView
{
    private readonly AutoPage _autoPage = new();
    private LayoutMode? _autoLayout;
    private DispatcherTimer? _autoPageTimer;
    private DisplayRequest? _autoDisplay;
    private ReaderWebViewHost? _autoScrollHost;
    private AutoPageSample? _autoSample;
    private long _autoResetAt, _autoScreenAt, _autoEdgeAt;
    private bool _autoTickPending, _autoLastSection;

    private bool SupportsAutoPage => _detail.Summary.Format is
        BookFormat.Epub or BookFormat.Txt or BookFormat.Markdown or BookFormat.Mobi;

    private bool IsAutoChapterBoundary(uint? next) => _autoPage.Options?.Minutes == AutoPageOptions.ChapterEnd &&
        (next is null || next > AutoPage.ChapterEndSection(_detail.Toc.Select(t => t.Section), _detail.Sections.Length, _currentSection));

    private bool AutoPageBlocked => !IsLoaded || _hostWindowHidden || !_isTabActive || !IsPaneTabActiveAndVisible()
        || !_ownerWindow.IsForegroundWindow() || HasOpenOverlay() || _activeSelection is not null || _editingMark is not null
        || ShadowingOverlayHost.Visibility == Visibility.Visible || RestReminderBannerHost.Visibility == Visibility.Visible
        || YYChrome.HasBlockingModalOrFlyoutOpen(XamlRoot);

    private void BeginAutoPage(AutoPageOptions options)
    {
        if (_disposed || !SupportsAutoPage || IsVertical || _audio.IsPlaying || AutoPageBlocked) return;
        if (_ttsSessionActive) TtsStop_Click(this, new RoutedEventArgs());
        var original = EffectiveLayoutMode;
        _autoLayout = options.Scroll ? LayoutMode.Scrolled : LayoutMode.Paginated;
        _autoPage.OnStop = RestoreAutoPageLayout;
        _autoPage.Begin(options, Environment.TickCount64);
        if (original != EffectiveLayoutMode) PushSettingsToReader(save: false);
        UpdateHeaderAndStatus();
        ClearAutoScreen();
        if (_autoPageTimer is null)
        {
            _autoPageTimer = new DispatcherTimer();
            _autoPageTimer.Tick += AutoPageTick;
        }
        _autoPageTimer.Interval = System.TimeSpan.FromMilliseconds(options.Scroll ? 120 : IsPageTurnReducedMotion ? 250 : 50);
        _autoPageTimer.Start();
        try
        {
            _autoDisplay = new DisplayRequest();
            _autoDisplay.RequestActive();
        }
        catch { _autoDisplay = null; }
    }

    private void PauseAutoPage()
    {
        if (_autoPage.Mode != AutoPageMode.Running) return;
        _autoPage.Pause(Environment.TickCount64);
        StopAutoClock();
    }

    private void StopAutoClock()
    {
        _autoPageTimer?.Stop();
        try { _autoDisplay?.RequestRelease(); } catch { }
        _autoDisplay = null;
        ClearAutoScreen();
    }

    private void RestoreAutoPageLayout()
    {
        StopAutoClock();
        var previous = _autoLayout;
        _autoLayout = null;
        if (_disposed) return;
        // applySettings preserves the visible sentence across a mode change. Never save the override.
        if (previous != EffectiveLayoutMode) PushSettingsToReader(save: false);
        UpdateHeaderAndStatus();
    }

    private void ResetAutoPage()
    {
        if (_autoPage.Mode != AutoPageMode.Running) return;
        _autoPage.Reset();
        ClearAutoScreen();
    }

    private void ClearAutoScreen()
    {
        _autoResetAt = Environment.TickCount64;
        _autoEdgeAt = 0;
        _autoSample = null;
        AutoPageOverlay.Visibility = Visibility.Collapsed;
        if (_autoScrollHost is { } host)
        {
            _autoScrollHost = null;
            _ = CancelAutoScrollAsync(host);
        }
    }

    private static async Task CancelAutoScrollAsync(ReaderWebViewHost host)
    {
        try { await host.CallAsync(AutoPageWeb.StopScroll); }
        catch { } // The slot may have navigated away or been disposed.
    }

    private bool CanRunAutoPage(long generation)
    {
        if (_disposed || !_autoPage.IsCurrent(generation)) return false;
        if (_audio.IsPlaying || IsVertical || !SupportsAutoPage ||
            (_autoPage.Options is { Minutes: > 0 } && _autoPage.RemainingMs(Environment.TickCount64) == 0))
            _autoPage.Stop();
        else if (AutoPageBlocked) PauseAutoPage();
        return _autoPage.IsCurrent(generation);
    }

    // Never overlap WebView2 calls. Check the session again after every await, including the
    // initial measurement, so a late reply cannot turn a new page, section or resized spread.
    private async void AutoPageTick(object? sender, object e)
    {
        long token = _autoPage.Generation;
        if (!CanRunAutoPage(token) || _autoTickPending || _autoPage.Options is not { } options) return;
        _autoTickPending = true;
        try
        {
            long now = Environment.TickCount64;
            if (_edgeScrubDragging || _tocScrubbingFraction is not null) { ResetAutoPage(); return; }
            if (now - _autoResetAt < 240) return;
            if (!_pager.CurrentIsReady || _pager.CurrentSection != _currentSection || _layout is null ||
                IsSettlingInitialTarget || _pageTurnOverlay.IsAnimating || BookStage.ActualWidth <= 0 || BookStage.ActualHeight <= 0)
            {
                if (now - _autoResetAt > 8000) PauseAutoPage();
                return;
            }
            var host = _pager.Current;
            var timeout = System.TimeSpan.FromSeconds(8);
            if (_autoSample is null)
            {
                uint? next = _library.NextSection(_bookId, _currentSection);
                bool chapterEnd = IsAutoChapterBoundary(next);
                _autoLastSection = next is null || chapterEnd;
                if (!options.Scroll)
                {
                    // A mode change can land on the same page the reader last reported before
                    // scrolling. In that case the bridge deliberately omits a duplicate page event.
                    int page = await host.CurrentPageAsync().WaitAsync(timeout);
                    if (!CanRunAutoPage(token) || host != _pager.Current) return;
                    if (page != _currentPage)
                    {
                        _currentPage = Math.Clamp(page, 0, _layout.PageCount - 1);
                        _currentSentence = _layout.FirstSentenceOn(_currentPage);
                        UpdateHeaderAndStatus();
                    }
                    if (_autoLastSection && _currentPage + 1 >= _layout.PageCount)
                    {
                        _autoPage.Stop();
                        return;
                    }
                }
                if (options.Scroll) _autoScrollHost = host;
                string script = options.Scroll ? AutoPageWeb.StartScroll(options.Smart, chapterEnd)
                    : AutoPageWeb.Measure(EffectiveColumnCount());
                string raw = await host.CallAsync(script).WaitAsync(timeout);
                if (!CanRunAutoPage(token) || host != _pager.Current) return;
                _autoSample = AutoPageSample.Parse(raw);
                if (_autoSample is null) { PauseAutoPage(); return; }
                _autoScreenAt = now = Environment.TickCount64;
                PrepareAutoOverlay(options);
            }
            double duration = options.DurationMs(_autoSample.Units, _autoSample.Images);
            if (options.Scroll)
            {
                long lease = options.Minutes > 0 ? Math.Min(400, _autoPage.RemainingMs(now)) : 400;
                string raw = await host.CallAsync(AutoPageWeb.Pulse(duration, lease)).WaitAsync(timeout);
                if (!CanRunAutoPage(token) || host != _pager.Current) return;
                if (raw == "true")
                {
                    if (_autoLastSection) { _autoPage.Stop(); return; }
                    // The reader normally sends continuousEdge with the carry. Fall back only
                    // when there is no preview or a short section does not emit a scroll event.
                    if (_autoEdgeAt == 0) _autoEdgeAt = now;
                    else if (now - _autoEdgeAt >= 350) MoveToNextSection();
                }
                else
                {
                    _autoEdgeAt = 0;
                    if (raw != "false")
                    {
                        _autoSample = AutoPageSample.Parse(raw);
                        if (_autoSample is null) PauseAutoPage();
                    }
                }
                return;
            }
            double elapsed = now - _autoScreenAt;
            if (elapsed < duration)
            {
                DrawAutoPage(options, _autoSample, elapsed / duration, duration - elapsed);
                return;
            }
            await TurnPageOrSectionAsync(forward: true, silent: true).WaitAsync(timeout);
            if (CanRunAutoPage(token)) PauseAutoPage(); // A successful turn invalidates this generation.
        }
        catch (Exception ex)
        {
            Debug.WriteLine($"[AutoPage] {ex.GetType().Name}");
            if (_autoPage.IsCurrent(token)) PauseAutoPage();
        }
        finally { _autoTickPending = false; }
    }

    private static Color AutoGuideColor(AutoPageGuide guide) => guide switch
    {
        AutoPageGuide.Pink => Color.FromArgb(255, 224, 108, 136),
        AutoPageGuide.Purple => Color.FromArgb(255, 148, 120, 204),
        AutoPageGuide.Blue => Color.FromArgb(255, 74, 143, 224),
        AutoPageGuide.Green => Color.FromArgb(255, 54, 168, 121),
        AutoPageGuide.Orange => Color.FromArgb(255, 226, 146, 68),
        _ => Microsoft.UI.Colors.Transparent,
    };

    private void PrepareAutoOverlay(AutoPageOptions options)
    {
        AutoPageOverlay.Visibility = Visibility.Visible;
        AutoPageGuideLine.Visibility = AutoPageProgress.Visibility = AutoPageBadge.Visibility = Visibility.Collapsed;
        AutoPageGuideLine.Background = ThemeHelper.Brush(AutoGuideColor(options.Guide));
        if (options.Scroll && options.Guide != AutoPageGuide.None)
        {
            var g = BuildGeometry();
            double width = Math.Max(1, BookStage.ActualWidth);
            PositionAutoGuide((g.Margin + g.MarginShift) / width, 1 - (g.Margin - g.MarginShift) / width, 0.42);
        }
        if (CurrentPaperChrome is { } paper)
        {
            AutoPageBadge.Background = ThemeHelper.Brush(paper.PaperBg);
            AutoPageSeconds.Foreground = ThemeHelper.Brush(paper.Ink1);
            AutoPageProgress.Background = ThemeHelper.Brush(ThemeHelper.TintColors(_library.Prefs.Tint, paper.IsDark).Accent);
        }
    }

    private void PositionAutoGuide(double left, double right, double bottom)
    {
        AutoGuideTransform.ScaleX = Math.Max(0, right - left);
        AutoGuideTransform.TranslateX = left * BookStage.ActualWidth;
        AutoGuideTransform.TranslateY = Math.Clamp(bottom * BookStage.ActualHeight + 1, 0, Math.Max(0, BookStage.ActualHeight - 2));
        AutoPageGuideLine.Visibility = Visibility.Visible;
    }

    private void DrawAutoPage(AutoPageOptions options, AutoPageSample sample, double fraction, double remaining)
    {
        if (options.Guide != AutoPageGuide.None && sample.Lines.Length > 0)
        {
            var line = sample.Lines[sample.LineIndex(fraction)];
            PositionAutoGuide(line[0], line[1], line[2]);
        }
        if (options.Hint == AutoPageHint.Line)
        {
            AutoProgressTransform.ScaleX = fraction;
            AutoPageProgress.Visibility = Visibility.Visible;
        }
        if (options.Countdown(remaining) is int seconds)
        {
            AutoPageSeconds.Text = seconds.ToString();
            AutoPageBadge.Visibility = Visibility.Visible;
        }
    }
}
