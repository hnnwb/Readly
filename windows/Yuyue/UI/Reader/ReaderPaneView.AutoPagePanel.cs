using Microsoft.UI;
using Microsoft.UI.Text;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Yuyue.Core;
using Yuyue.Design;
using Yuyue.Reader;

namespace Yuyue.UI.Reader;

public sealed partial class ReaderPaneView
{
    private ScrollViewer BuildAutoPagePanel(Action onBack, Action<AutoPageOptions> onStart)
    {
        var prefs = _library.Prefs;
        var options = (_autoPage.Options ?? prefs.ReaderAutoPage ?? new AutoPageOptions(Scroll: _settings.Mode == LayoutMode.Scrolled)).Normalized();
        bool paused = _autoPage.Mode == AutoPageMode.Paused;
        bool dark = CurrentPaperChrome?.IsDark ?? ThemeHelper.IsDark(prefs.ToElementTheme());
        var p = ThemeHelper.Palette(dark);
        var accent = ThemeHelper.Brush(ThemeHelper.TintColors(prefs.Tint, dark).Accent);
        var root = new StackPanel
        {
            Width = Math.Clamp(RootGrid.ActualWidth - 32, 280, 344), Padding = new Thickness(14), Spacing = 10,
            Background = ThemeHelper.Brush(p.Card), RequestedTheme = dark ? ElementTheme.Dark : ElementTheme.Light,
        };
        ThemeHelper.ApplyControlThemeResources(root.Resources, dark, prefs.Tint);
        TextBlock Label(string text) => new()
        {
            Text = L10n.T(text), FontSize = 12, Foreground = ThemeHelper.Brush(p.T2),
            VerticalAlignment = VerticalAlignment.Center, TextWrapping = TextWrapping.Wrap,
        };
        static Grid Pair(FrameworkElement left, FrameworkElement right, bool equal = false)
        {
            var row = new Grid { ColumnSpacing = 8 };
            var star = new GridLength(1, GridUnitType.Star);
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = star });
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = equal ? star : GridLength.Auto });
            Grid.SetColumn(right, 1);
            row.Children.Add(left);
            row.Children.Add(right);
            return row;
        }
        static void Identify(FrameworkElement control, string id, string label)
        {
            AutomationProperties.SetAutomationId(control, "yy.reader.autoPage." + id);
            AutomationProperties.SetName(control, L10n.T(label));
        }

        var back = new Button
        {
            Content = YYIcons.Make("chevron-left", 13, accent), BorderThickness = new Thickness(0),
            Background = ThemeHelper.Brush(Colors.Transparent), Padding = new Thickness(5), MinWidth = 28,
        };
        Identify(back, "back", "更多");
        back.Click += (_, _) => onBack();
        var heading = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 6 };
        heading.Children.Add(back);
        heading.Children.Add(new TextBlock { Text = L10n.T("自动翻页"), FontWeight = FontWeights.SemiBold, VerticalAlignment = VerticalAlignment.Center });
        root.Children.Add(Pair(heading, Label(paused ? "已暂停" : "")));

        var rate = L10n.Skip(Label(""));
        rate.Foreground = accent;
        rate.FontWeight = FontWeights.SemiBold;
        rate.FontSize = 15;
        var estimate = L10n.Skip(Label("…"));
        AutoPageSample? sample = null;
        void RefreshEstimate()
        {
            rate.Text = !options.Smart ? $"{options.Speed / 10.0:0.0}×"
                : L10n.IsEnglish ? $"{options.Rate} chars/min"
                : L10n.IsTraditional ? $"{options.Rate} 字/分鐘" : $"{options.Rate} 字/分钟";
            if (sample is null) return;
            int seconds = (int)Math.Round(options.DurationMs(sample.Units, sample.Images) / 1000, MidpointRounding.AwayFromZero);
            estimate.Text = L10n.IsEnglish ? $"≈ {sample.Units} chars · {seconds} s"
                : L10n.IsTraditional ? $"本螢幕約 {sample.Units} 字 · {seconds} 秒" : $"本屏约 {sample.Units} 字 · {seconds} 秒";
        }
        root.Loaded += async (_, _) =>
        {
            if (!_pager.CurrentIsReady || _pager.CurrentSection != _currentSection) return;
            var host = _pager.Current;
            long navigation = _sectionNavigation;
            try
            {
                string raw = await host.CallAsync(AutoPageWeb.Measure(EffectiveColumnCount()));
                if (_disposed || !root.IsLoaded || host != _pager.Current || navigation != _sectionNavigation) return;
                sample = AutoPageSample.Parse(raw);
                RefreshEstimate();
            }
            catch { estimate.Text = "—"; }
        };
        var speed = new Slider { Maximum = 30, StepFrequency = 1, SmallChange = 1, IsThumbToolTipEnabled = false };
        Identify(speed, "speed", "翻页速度");
        void SetSpeedMode(bool smart)
        {
            var next = options with { Smart = smart };
            speed.Minimum = smart ? 2 : 5;
            speed.Value = smart ? next.Rate / 50.0 : next.Speed;
            options = next;
            RefreshEstimate();
        }
        SetSpeedMode(options.Smart);
        speed.ValueChanged += (_, e) =>
        {
            int value = (int)Math.Round(e.NewValue);
            options = options.Smart ? options with { Rate = value * 50 } : options with { Speed = value };
            RefreshEstimate();
        };
        var mode = YYChrome.MakeSegmentedBar([("smart", "智能调速"), ("fixed", "固定时间")],
            options.Smart ? "smart" : "fixed", id => SetSpeedMode(id == "smart"), dark, height: 32, stretch: true);
        Identify(mode, "mode", "翻页速度");
        root.Children.Add(mode);
        root.Children.Add(Pair(rate, estimate));
        root.Children.Add(speed);

        var hintRow = new StackPanel { Spacing = 5, Visibility = options.Scroll ? Visibility.Collapsed : Visibility.Visible };
        var layout = YYChrome.MakeSegmentedBar([("page", "左右翻页"), ("scroll", "上下滚动")],
            options.Scroll ? "scroll" : "page", id =>
            {
                options = options with { Scroll = id == "scroll" };
                hintRow.Visibility = options.Scroll ? Visibility.Collapsed : Visibility.Visible;
            }, dark, height: 32, stretch: true);
        Identify(layout, "layout", "翻页方式");
        root.Children.Add(layout);
        root.Children.Add(Pair(Label("划线导读"), BuildAutoGuideChoices(options.Guide, accent, dark,
            guide => options = options with { Guide = guide })));
        var hints = YYChrome.MakeSegmentedBar([("Line", "进度线"), ("Seconds", "秒数"), ("LastThree", "最后 3 秒"), ("None", "关闭")],
            options.Hint.ToString(), id => options = options with { Hint = Enum.Parse<AutoPageHint>(id) }, dark, fontSize: 11, height: 30, stretch: true);
        Identify(hints, "hint", "翻页提示");
        hintRow.Children.Add(Label("翻页提示"));
        hintRow.Children.Add(hints);
        root.Children.Add(hintRow);

        int[] choices = [0, AutoPageOptions.ChapterEnd, 15, 30, 45, 60];
        var timer = new ComboBox { MinWidth = 156 };
        Identify(timer, "timer", "定时停止");
        foreach (int minutes in choices)
            timer.Items.Add(L10n.T(minutes switch { 0 => "不限时", AutoPageOptions.ChapterEnd => "本章结束", _ => $"{minutes} 分钟" }));
        timer.Items.Add(L10n.T("自定义"));
        int current = Array.IndexOf(choices, options.Minutes);
        timer.SelectedIndex = current < 0 ? choices.Length : current;
        var custom = new NumberBox
        {
            Minimum = 1, Maximum = 1440, SmallChange = 1, LargeChange = 15, Width = 156,
            Value = options.Minutes > 0 ? options.Minutes : 10, SpinButtonPlacementMode = NumberBoxSpinButtonPlacementMode.Inline,
        };
        Identify(custom, "minutes", "分钟");
        var customRow = Pair(Label("1–1440 " + L10n.T("分钟")), custom);
        customRow.Visibility = current < 0 ? Visibility.Visible : Visibility.Collapsed;
        timer.SelectionChanged += (_, _) =>
        {
            if (timer.SelectedIndex < 0) return;
            bool input = timer.SelectedIndex == choices.Length;
            customRow.Visibility = input ? Visibility.Visible : Visibility.Collapsed;
            options = options with { Minutes = input ? (int)custom.Value : choices[timer.SelectedIndex] };
        };
        custom.ValueChanged += (_, e) =>
        {
            int minutes = double.IsFinite(e.NewValue) ? Math.Clamp((int)Math.Round(e.NewValue), 1, 1440) : 10;
            if (e.NewValue != minutes) custom.Value = minutes;
            if (timer.SelectedIndex == choices.Length) options = options with { Minutes = minutes };
        };
        root.Children.Add(Pair(Label("定时停止"), timer));
        root.Children.Add(customRow);
        root.Children.Add(Label(IsVertical ? "请先切换至横排。" : _audio.IsPlaying ? "请先暂停朗读。"
            : _ttsSessionActive ? "开始自动翻页将结束朗读。" : "轻点屏幕中间暂停自动翻页。"));
        string startLabel = paused ? "继续" : "开始";
        var start = YYChrome.MakeDialogButton(L10n.T(startLabel), () =>
        {
            if (IsVertical || _audio.IsPlaying) return;
            prefs.ReaderAutoPage = options.Normalized();
            _library.SavePrefs();
            onStart(prefs.ReaderAutoPage);
        }, dark, prefs.Tint, "primary", stretch: true);
        Identify(start, "start", startLabel);
        start.IsEnabled = !IsVertical && !_audio.IsPlaying && !HasOpenOverlay() && _activeSelection is null;
        if (paused)
        {
            var stop = YYChrome.MakeDialogButton(L10n.T("关闭"), () => { _autoPage.Stop(); _moreFlyout?.Hide(); }, dark, prefs.Tint, stretch: true);
            Identify(stop, "stop", "关闭自动翻页");
            root.Children.Add(Pair(stop, start, equal: true));
        }
        else root.Children.Add(start);
        return new ScrollViewer { MaxHeight = Math.Clamp(RootGrid.ActualHeight - 64, 220, 580), Content = root };
    }

    private static StackPanel BuildAutoGuideChoices(AutoPageGuide selected, SolidColorBrush accent, bool dark, Action<AutoPageGuide> choose)
    {
        var row = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 2 };
        var clear = ThemeHelper.Brush(Colors.Transparent);
        var palette = ThemeHelper.Palette(dark);
        string[] names = ["无", "粉色", "紫色", "蓝色", "绿色", "橙色"];
        var buttons = new List<Button>();
        void Select(AutoPageGuide active)
        {
            foreach (var button in buttons)
                button.BorderBrush = (AutoPageGuide)button.Tag == active ? accent : clear;
        }
        foreach (var guide in Enum.GetValues<AutoPageGuide>())
        {
            var button = new Button
            {
                Tag = guide, Width = 30, MinWidth = 0, Height = 30, MinHeight = 0, CornerRadius = new CornerRadius(15),
                BorderThickness = new Thickness(2), Padding = new Thickness(2), Background = clear,
                Content = new Border
                {
                    Width = 21, Height = 21, CornerRadius = new CornerRadius(11),
                    Background = ThemeHelper.Brush(guide == AutoPageGuide.None ? palette.Inset : AutoGuideColor(guide)),
                    Child = guide == AutoPageGuide.None ? new TextBlock { Text = "∅", HorizontalAlignment = HorizontalAlignment.Center } : null,
                },
            };
            string name = L10n.T(names[(int)guide]);
            AutomationProperties.SetName(button, name);
            AutomationProperties.SetAutomationId(button, "yy.reader.guide." + guide);
            ToolTipService.SetToolTip(button, name);
            button.Click += (_, _) => { Select(guide); choose(guide); };
            buttons.Add(button);
            row.Children.Add(button);
        }
        Select(selected);
        return row;
    }
}
