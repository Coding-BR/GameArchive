using System.Diagnostics;
using Avalonia;
using Avalonia.Controls;
using Avalonia.Layout;
using Avalonia.Media;
using Avalonia.Platform.Storage;
using Avalonia.Threading;

namespace GameArchive.Desktop;

public partial class MainWindow : Window
{
    private CatalogDb _db;
    private readonly GitEngine _git = new();
    private string _rootFolder;
    private List<Repo> _all = new();
    private List<Repo> _visible = new();

    private int _group; // 0 Todos, 1 Baixando/Fila, 2 Nao baixados, 3 Baixados, 4 Com erros, 5 Para revisar
    private string? _routeFilter;
    private Kind? _kindFilter;
    private Platform? _platformFilter;

    private CancellationTokenSource? _cts;
    private bool _running;
    private bool _pausing;
    private int _sessionDone;
    private int _sessionTotal;
    private int _currentPct = -1;
    private string _progressText = "";
    private string _lastSaved = "";
    private string _lastError = "";

    private readonly DispatcherTimer _autoTimer = new() { Interval = TimeSpan.FromHours(1) };

    private static readonly string[] Groups =
    [
        "Todos", "Baixando / Fila", "Não baixados", "Baixados", "Com erros", "Para revisar"
    ];

    public MainWindow()
    {
        InitializeComponent();
        _rootFolder = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), "GameArchive");
        Directory.CreateDirectory(_rootFolder);
        _db = new CatalogDb(_rootFolder);

        var savedRoot = _db.GetSetting("root_folder");
        if (!string.IsNullOrWhiteSpace(savedRoot) && Directory.Exists(savedRoot))
        {
            _rootFolder = savedRoot;
            _db = new CatalogDb(_rootFolder);
        }

        _db.SeedFromEmbeddedCatalog();
        _db.Recover();

        var consoles = new List<string> { "Todos os consoles" };
        consoles.AddRange(Enum.GetValues<Platform>().Select(Labels.PlatformLabel));
        ConsoleCombo.ItemsSource = consoles;
        ConsoleCombo.SelectedIndex = 0;

        AutoUpdateCheck.IsChecked = _db.GetSetting("auto_update") != "false";
        AutoUpdateCheck.IsCheckedChanged += (_, _) =>
        {
            var on = AutoUpdateCheck.IsChecked == true;
            _db.SetSetting("auto_update", on ? "true" : "false");
            if (on) _autoTimer.Start(); else _autoTimer.Stop();
        };

        _autoTimer.Tick += async (_, _) =>
        {
            if (AutoUpdateCheck.IsChecked == true && !_running)
                await CheckUpdatesAsync(silent: true);
        };
        if (AutoUpdateCheck.IsChecked == true) _autoTimer.Start();

        FolderBtn.Click += async (_, _) => await PickFolderAsync();
        QueueBtn.Click += (_, _) => QueueVisible();
        ClearQueueBtn.Click += (_, _) => ClearQueue();
        CheckUpdatesBtn.Click += async (_, _) => await CheckUpdatesAsync(silent: false);
        StartBtn.Click += (_, _) => StartQueue();
        PauseBtn.Click += (_, _) => PauseQueue();
        RetryBtn.Click += (_, _) => RetryErrors();
        SearchBox.TextChanged += (_, _) => RenderList();
        ConsoleCombo.SelectionChanged += (_, _) =>
        {
            _platformFilter = ConsoleCombo.SelectedIndex > 0
                ? Enum.GetValues<Platform>()[ConsoleCombo.SelectedIndex - 1]
                : null;
            RenderList();
        };

        RefreshAll();
    }

    private static IBrush BrushFromHex(string hex) => new SolidColorBrush(Color.Parse(hex));

    private static (string Bg, string Fg) PlatformColors(Platform p) => p switch
    {
        Platform.SWITCH or Platform.SWITCH2 or Platform.SWITCH_BOTH => ("#FEE2E2", "#B91C1C"),
        Platform.X360 or Platform.XBOX or Platform.XONE or Platform.XSERIES => ("#DCFCE7", "#15803D"),
        Platform.PS5 or Platform.PS4 or Platform.PS3 or Platform.PS2 or Platform.PS1 or Platform.PSP or Platform.VITA => ("#DBEAFE", "#1D4ED8"),
        Platform.WIIU or Platform.WII or Platform.GAMECUBE => ("#EDE9FE", "#6D28D9"),
        Platform.N64 or Platform.SNES or Platform.NES or Platform.GBA or Platform.GBC or Platform.GB or Platform.DS or Platform.N3DS => ("#FEF3C7", "#B45309"),
        Platform.DREAMCAST or Platform.GENESIS or Platform.SATURN => ("#CFFAFE", "#0E7490"),
        Platform.MAC => ("#E2E8F0", "#1E293B"),
        _ => ("#F1F5F9", "#475569")
    };

    private static (string Bg, string Fg) KindColors(Kind k) => k switch
    {
        Kind.RECOMPILER => ("#CCFBF1", "#0F766E"),
        Kind.PORT => ("#F3E8FF", "#7E22CE"),
        Kind.EMULATOR => ("#E0F2FE", "#0369A1"),
        Kind.RUNTIME => ("#FFEDD5", "#C2410C"),
        Kind.REWRITER => ("#FCE7F3", "#BE185D"),
        Kind.TOOL => ("#E2E8F0", "#334155"),
        _ => ("#F1F5F9", "#64748B")
    };

    private static (string Bg, string Fg) RouteColors(string route) => route switch
    {
        nameof(Route.SWITCH_ANDROID) => ("#DC2626", "#FFFFFF"),
        nameof(Route.GTA_MAC) => ("#7C3AED", "#FFFFFF"),
        nameof(Route.MAC_ANDROID) => ("#0D9488", "#FFFFFF"),
        _ => ("#475569", "#FFFFFF")
    };

    private static (string Text, string Bg, string Fg) StateBadge(Repo r) => r.State switch
    {
        "cloning" => ("BAIXANDO", "#16A34A", "#FFFFFF"),
        "fetching" => ("ATUALIZANDO", "#16A34A", "#FFFFFF"),
        "queued_clone" => ("NA FILA", "#2563EB", "#FFFFFF"),
        "queued_fetch" => ("FILA ATUALIZ.", "#2563EB", "#FFFFFF"),
        "error" => ("ERRO", "#DC2626", "#FFFFFF"),
        "ready" => ("BAIXADO", "#15803D", "#FFFFFF"),
        _ => !string.IsNullOrWhiteSpace(r.LocalPath)
            ? ("BAIXADO", "#15803D", "#FFFFFF")
            : ("NÃO BAIXADO", "#E2E8F0", "#475569")
    };

    private void RefreshAll()
    {
        _all = _db.All();
        var readyCount = _all.Count(r => !string.IsNullOrWhiteSpace(r.LocalPath));
        var activeCount = _all.Count(r => r.State is "cloning" or "fetching");
        var queuedCount = _all.Count(r => r.State.StartsWith("queued"));
        var errorCount = _all.Count(r => r.State == "error" || !string.IsNullOrWhiteSpace(r.Error));
        var pendingCount = _all.Count(r => string.IsNullOrWhiteSpace(r.LocalPath) && !r.State.StartsWith("queued") && r.State is not ("cloning" or "fetching"));
        var reviewCount = _all.Count(r => r.Platform == Platform.UNKNOWN || r.Kind == Kind.REVIEW);

        var freeGb = 0.0;
        try
        {
            var root = Path.GetPathRoot(Path.GetFullPath(_rootFolder));
            if (root != null) freeGb = new DriveInfo(root).AvailableFreeSpace / (1024.0 * 1024 * 1024);
        }
        catch { }

        SummaryText.Text = $"✓ {readyCount}/{_all.Count} · Livre {freeGb:0.0} GiB";

        if (!_running && _pausing) _pausing = false;

        if (_running && _pausing)
        {
            StatusCard.Background = BrushFromHex("#FFF7ED");
            StatusCard.BorderBrush = BrushFromHex("#FB923C");
            StatusDot.Background = BrushFromHex("#EA580C");
            StatusTitle.Text = "PAUSANDO DOWNLOAD…";
            StatusTitle.Foreground = BrushFromHex("#9A3412");
            StatusMeta.Text = "Encerrando…";
            StatusDetail.Text = string.IsNullOrWhiteSpace(_progressText) ? "Interrompendo operação atual…" : _progressText;
            StatusBar.IsVisible = true;
            StatusBar.IsIndeterminate = true;
        }
        else if (_running)
        {
            StatusCard.Background = BrushFromHex("#ECFDF5");
            StatusCard.BorderBrush = BrushFromHex("#34D399");
            StatusDot.Background = BrushFromHex("#16A34A");
            StatusTitle.Text = "BAIXANDO AGORA";
            StatusTitle.Foreground = BrushFromHex("#15803D");
            StatusMeta.Text = $"Sessão {_sessionDone}/{_sessionTotal} · Fila {queuedCount}";
            StatusDetail.Text = string.IsNullOrWhiteSpace(_progressText) ? "Conectando ao servidor Git…" : _progressText;
            StatusBar.IsVisible = true;
            StatusBar.IsIndeterminate = _currentPct < 0;
            if (_currentPct >= 0) StatusBar.Value = _currentPct;
        }
        else if (queuedCount > 0)
        {
            StatusCard.Background = BrushFromHex("#EFF6FF");
            StatusCard.BorderBrush = BrushFromHex("#60A5FA");
            StatusDot.Background = BrushFromHex("#2563EB");
            StatusTitle.Text = $"PAUSADO · {queuedCount} NA FILA";
            StatusTitle.Foreground = BrushFromHex("#1E40AF");
            StatusMeta.Text = _rootFolder;
            StatusDetail.Text = string.IsNullOrWhiteSpace(_lastSaved) ? "Clique em ▶ Iniciar download para começar." : $"Último salvo: {_lastSaved}";
            StatusBar.IsVisible = false;
        }
        else if (errorCount > 0)
        {
            StatusCard.Background = BrushFromHex("#FEF2F2");
            StatusCard.BorderBrush = BrushFromHex("#F87171");
            StatusDot.Background = BrushFromHex("#DC2626");
            StatusTitle.Text = $"PARADO · {errorCount} COM ERRO";
            StatusTitle.Foreground = BrushFromHex("#991B1B");
            StatusMeta.Text = _rootFolder;
            StatusDetail.Text = !string.IsNullOrWhiteSpace(_lastError) ? _lastError : "Veja os detalhes na aba 'Com erros'.";
            StatusBar.IsVisible = false;
        }
        else
        {
            StatusCard.Background = Brushes.White;
            StatusCard.BorderBrush = BrushFromHex("#CBD5E1");
            StatusDot.Background = BrushFromHex("#64748B");
            StatusTitle.Text = "PARADO · SEM DOWNLOADS ATIVOS";
            StatusTitle.Foreground = BrushFromHex("#334155");
            StatusMeta.Text = _rootFolder;
            StatusDetail.Text = !string.IsNullOrWhiteSpace(_lastSaved)
                ? $"Último salvo: {_lastSaved}"
                : "Os downloads são salvos separados por Tipo / Rota / Console.";
            StatusBar.IsVisible = false;
        }

        var canStart = !_running;
        var canPause = _running && !_pausing;
        StartBtn.IsEnabled = canStart;
        StartBtn.Content = queuedCount > 0 ? $"▶ Iniciar ({queuedCount})" : "▶ Iniciar download";
        StartBtn.Background = BrushFromHex(canStart ? "#16A34A" : "#94A3B8");
        StartBtn.Foreground = Brushes.White;

        PauseBtn.IsEnabled = canPause;
        PauseBtn.Content = (_running && _pausing) ? "⏸ Pausando…" : "⏸ Pausar";
        PauseBtn.Background = BrushFromHex(canPause ? "#DC2626" : "#E2E8F0");
        PauseBtn.Foreground = BrushFromHex(canPause ? "#FFFFFF" : "#64748B");

        RetryBtn.IsVisible = errorCount > 0 && !_running;
        RetryBtn.Content = $"↻ Tentar erros ({errorCount})";

        BuildStatusTabs(_all.Count, activeCount + queuedCount, pendingCount, readyCount, errorCount, reviewCount);
        BuildTypeChips();
        RenderList();
    }

    private void BuildStatusTabs(int total, int activeQueued, int pending, int ready, int errors, int review)
    {
        var counts = new[] { total, activeQueued, pending, ready, errors, review };
        StatusTabsPanel.Children.Clear();
        for (var i = 0; i < Groups.Length; i++)
        {
            var idx = i;
            var sel = _group == i;
            var cnt = counts[i];
            var (bg, fg) = (sel, i) switch
            {
                (true, 1) => ("#1D4ED8", "#FFFFFF"),
                (true, 3) => ("#15803D", "#FFFFFF"),
                (true, 4) => ("#B91C1C", "#FFFFFF"),
                (true, _) => ("#0F172A", "#FFFFFF"),
                (false, 4) when cnt > 0 => ("#FEE2E2", "#991B1B"),
                (false, 1) when cnt > 0 => ("#DBEAFE", "#1D4ED8"),
                (false, 3) when cnt > 0 => ("#DCFCE7", "#15803D"),
                _ => ("#FFFFFF", "#334155")
            };
            var btn = new Button
            {
                Content = $"{Groups[i]} ({cnt})",
                Background = BrushFromHex(bg),
                Foreground = BrushFromHex(fg),
                BorderBrush = BrushFromHex(sel ? bg : "#CBD5E1"),
                BorderThickness = new Thickness(1),
                CornerRadius = new CornerRadius(16),
                Padding = new Thickness(12, 5),
                FontSize = 12,
                FontWeight = FontWeight.SemiBold
            };
            btn.Click += (_, _) => { _group = idx; RefreshAll(); };
            StatusTabsPanel.Children.Add(btn);
        }
    }

    private void BuildTypeChips()
    {
        TypeChipsPanel.Children.Clear();
        void AddChip(string text, bool sel, string bgSel, string bgUnsel, string fgUnsel, Action onClick)
        {
            var btn = new Button
            {
                Content = text,
                Background = BrushFromHex(sel ? bgSel : bgUnsel),
                Foreground = BrushFromHex(sel ? "#FFFFFF" : fgUnsel),
                BorderBrush = BrushFromHex(sel ? bgSel : "#CBD5E1"),
                BorderThickness = new Thickness(1),
                CornerRadius = new CornerRadius(14),
                Padding = new Thickness(10, 4),
                FontSize = 11.5,
                FontWeight = FontWeight.SemiBold
            };
            btn.Click += (_, _) => onClick();
            TypeChipsPanel.Children.Add(btn);
        }

        AddChip("Todos os tipos", _routeFilter == null && _kindFilter == null, "#334155", "#FFFFFF", "#334155",
            () => { _routeFilter = null; _kindFilter = null; RefreshAll(); });

        foreach (var rt in new[] { nameof(Route.SWITCH_ANDROID), nameof(Route.GTA_MAC), nameof(Route.MAC_ANDROID) })
        {
            var c = _all.Count(r => r.Route == rt);
            if (c == 0 && _routeFilter != rt) continue;
            var (solid, _) = RouteColors(rt);
            AddChip($"{Labels.RouteLabel(rt)} ({c})", _routeFilter == rt, solid, "#FFFFFF", solid,
                () => { _routeFilter = _routeFilter == rt ? null : rt; _kindFilter = null; RefreshAll(); });
        }

        foreach (var k in new[] { Kind.RECOMPILER, Kind.PORT, Kind.EMULATOR, Kind.RUNTIME, Kind.REWRITER, Kind.TOOL })
        {
            var c = _all.Count(r => r.Kind == k);
            if (c == 0 && _kindFilter != k) continue;
            var (soft, dark) = KindColors(k);
            AddChip($"{Labels.KindLabel(k)} ({c})", _kindFilter == k, dark, soft, dark,
                () => { _kindFilter = _kindFilter == k ? null : k; _routeFilter = null; RefreshAll(); });
        }
    }

    private void RenderList()
    {
        var q = (SearchBox.Text ?? "").Trim();
        _visible = _all.Where(r =>
        {
            var inGroup = _group switch
            {
                1 => r.State.StartsWith("queued") || r.State is "cloning" or "fetching",
                2 => string.IsNullOrWhiteSpace(r.LocalPath) && !r.State.StartsWith("queued") && r.State is not ("cloning" or "fetching"),
                3 => !string.IsNullOrWhiteSpace(r.LocalPath),
                4 => r.State == "error" || !string.IsNullOrWhiteSpace(r.Error),
                5 => r.Platform == Platform.UNKNOWN || r.Kind == Kind.REVIEW,
                _ => true
            };
            if (!inGroup) return false;
            if (_routeFilter != null && r.Route != _routeFilter) return false;
            if (_kindFilter != null && r.Kind != _kindFilter) return false;
            if (_platformFilter != null && r.Platform != _platformFilter) return false;
            if (!string.IsNullOrEmpty(q))
            {
                var hay = $"{r.Title} {r.Description} {r.Url} {Labels.PlatformLabel(r.Platform)} {Labels.KindLabel(r.Kind)}";
                if (!hay.Contains(q, StringComparison.OrdinalIgnoreCase)) return false;
            }
            return true;
        }).OrderBy(r => _group == 1 ? (r.State is "cloning" or "fetching" ? 0 : 1) : 2)
          .ThenBy(r => r.Title, StringComparer.OrdinalIgnoreCase)
          .ToList();

        ResultCountText.Text = $"{_visible.Count} resultado(s)";
        RepoList.ItemsSource = _visible.Select(BuildRepoCard).ToList();
    }

    private Control BuildRepoCard(Repo r)
    {
        var (_, kindDark) = KindColors(r.Kind);
        var accent = r.State switch
        {
            "cloning" or "fetching" => "#16A34A",
            "queued_clone" or "queued_fetch" => "#2563EB",
            "error" => "#DC2626",
            "ready" => "#15803D",
            _ => !string.IsNullOrWhiteSpace(r.LocalPath) ? "#15803D" : !string.IsNullOrWhiteSpace(r.Route) ? RouteColors(r.Route).Bg : kindDark
        };

        var outer = new Border
        {
            Background = Brushes.White,
            BorderBrush = BrushFromHex("#DAE2EE"),
            BorderThickness = new Thickness(1),
            CornerRadius = new CornerRadius(10),
            Margin = new Thickness(0, 0, 0, 6),
            Padding = new Thickness(0)
        };

        var grid = new Grid { ColumnDefinitions = ColumnDefinitions.Parse("5,*,Auto") };
        grid.Children.Add(new Border
        {
            Background = BrushFromHex(accent),
            CornerRadius = new CornerRadius(10, 0, 0, 10)
        });

        var info = new StackPanel { Margin = new Thickness(12, 9), Spacing = 4 };
        var topRow = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8 };
        topRow.Children.Add(new TextBlock { Text = r.Title, FontSize = 14.5, FontWeight = FontWeight.Bold, Foreground = BrushFromHex("#0F172A"), VerticalAlignment = VerticalAlignment.Center });
        var (bTxt, bBg, bFg) = StateBadge(r);
        topRow.Children.Add(new Border
        {
            Background = BrushFromHex(bBg),
            CornerRadius = new CornerRadius(6),
            Padding = new Thickness(7, 2),
            Child = new TextBlock { Text = bTxt, FontSize = 10, FontWeight = FontWeight.Bold, Foreground = BrushFromHex(bFg) }
        });
        info.Children.Add(topRow);

        var pills = new WrapPanel();
        var (pBg, pFg) = PlatformColors(r.Platform);
        pills.Children.Add(MakePill(Labels.PlatformLabel(r.Platform), pBg, pFg));
        var (kBg, kFg) = KindColors(r.Kind);
        pills.Children.Add(MakePill(Labels.KindLabel(r.Kind), kBg, kFg));
        var rLbl = Labels.RouteLabel(r.Route);
        if (rLbl != null)
        {
            var (rBg, rFg) = RouteColors(r.Route);
            pills.Children.Add(MakePill(rLbl, rBg, rFg));
        }
        info.Children.Add(pills);

        info.Children.Add(new TextBlock
        {
            Text = $"Pasta: {r.DestinationLabel()}",
            FontSize = 11,
            Foreground = BrushFromHex(!string.IsNullOrWhiteSpace(r.LocalPath) ? "#15803D" : "#64748B")
        });

        if (!string.IsNullOrWhiteSpace(r.Error))
        {
            info.Children.Add(new Border
            {
                Background = BrushFromHex("#FEF2F2"),
                BorderBrush = BrushFromHex("#FCA5A5"),
                BorderThickness = new Thickness(1),
                CornerRadius = new CornerRadius(6),
                Padding = new Thickness(8, 4),
                Child = new TextBlock { Text = $"⚠ {r.Error}", FontSize = 11.5, Foreground = BrushFromHex("#991B1B"), TextWrapping = TextWrapping.Wrap }
            });
        }

        Grid.SetColumn(info, 1);
        grid.Children.Add(info);

        var actions = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 6, VerticalAlignment = VerticalAlignment.Center, Margin = new Thickness(8, 0, 12, 0) };
        if (r.State.StartsWith("queued"))
        {
            var rmBtn = MakeActionBtn("Remover fila", "#F1F5F9", "#334155");
            rmBtn.Click += (_, _) =>
            {
                if (_running) return;
                _db.Save(r with { State = string.IsNullOrWhiteSpace(r.LocalPath) ? "catalog" : "ready", Error = "" });
                RefreshAll();
            };
            actions.Children.Add(rmBtn);
        }
        else
        {
            var qBtn = MakeActionBtn(string.IsNullOrWhiteSpace(r.LocalPath) ? "➕ Baixar" : "↻ Atualizar", "#DCFCE7", "#15803D");
            qBtn.Click += (_, _) =>
            {
                if (_running) return;
                _db.Save(r with { State = string.IsNullOrWhiteSpace(r.LocalPath) ? "queued_clone" : "queued_fetch", Error = "" });
                RefreshAll();
            };
            actions.Children.Add(qBtn);
        }

        if (!string.IsNullOrWhiteSpace(r.LocalPath) && Directory.Exists(r.LocalPath))
        {
            var openFolderBtn = MakeActionBtn("📁 Pasta", "#FFFBEB", "#92400E");
            openFolderBtn.Click += (_, _) => OpenPath(r.LocalPath);
            actions.Children.Add(openFolderBtn);
        }

        var webBtn = MakeActionBtn("🌐 Web", "#EFF6FF", "#1D4ED8");
        webBtn.Click += (_, _) => OpenPath(r.Url);
        actions.Children.Add(webBtn);

        Grid.SetColumn(actions, 2);
        grid.Children.Add(actions);
        outer.Child = grid;
        return outer;
    }

    private static Border MakePill(string text, string bg, string fg) => new()
    {
        Background = BrushFromHex(bg),
        CornerRadius = new CornerRadius(6),
        Padding = new Thickness(7, 2),
        Margin = new Thickness(0, 0, 5, 2),
        Child = new TextBlock { Text = text, FontSize = 10.5, FontWeight = FontWeight.SemiBold, Foreground = BrushFromHex(fg) }
    };

    private static Button MakeActionBtn(string text, string bg, string fg) => new()
    {
        Content = text,
        Background = BrushFromHex(bg),
        Foreground = BrushFromHex(fg),
        BorderBrush = BrushFromHex("#CBD5E1"),
        BorderThickness = new Thickness(1),
        CornerRadius = new CornerRadius(7),
        Padding = new Thickness(9, 5),
        FontSize = 11.5,
        FontWeight = FontWeight.SemiBold
    };

    private static void OpenPath(string target)
    {
        try { Process.Start(new ProcessStartInfo(target) { UseShellExecute = true }); } catch { }
    }

    private async Task PickFolderAsync()
    {
        var folders = await StorageProvider.OpenFolderPickerAsync(new FolderPickerOpenOptions
        {
            Title = "Escolha a pasta do GameArchive",
            AllowMultiple = false
        });
        if (folders.Count == 0) return;
        var chosen = folders[0].TryGetLocalPath();
        if (string.IsNullOrWhiteSpace(chosen)) return;
        _rootFolder = chosen;
        _db = new CatalogDb(_rootFolder);
        _db.SetSetting("root_folder", _rootFolder);
        _db.SeedFromEmbeddedCatalog();
        _db.Recover();
        RefreshAll();
    }

    private void QueueVisible()
    {
        if (_running) return;
        var candidates = _visible.Where(r => string.IsNullOrWhiteSpace(r.LocalPath) && r.State is "catalog" or "error").ToList();
        if (candidates.Count == 0) return;
        _db.SaveManyState(candidates.Select(r => r with { State = "queued_clone", Error = "" }));
        _group = 1;
        RefreshAll();
    }

    private void ClearQueue()
    {
        if (_running) return;
        var queued = _all.Where(r => r.State.StartsWith("queued")).ToList();
        if (queued.Count == 0) return;
        _db.SaveManyState(queued.Select(r => r with { State = string.IsNullOrWhiteSpace(r.LocalPath) ? "catalog" : "ready", Error = "" }));
        RefreshAll();
    }

    private void RetryErrors()
    {
        if (_running) return;
        var failed = _all.Where(r => r.State == "error" || (string.IsNullOrWhiteSpace(r.LocalPath) && !string.IsNullOrWhiteSpace(r.Error))).ToList();
        if (failed.Count == 0) return;
        _db.SaveManyState(failed.Select(r => r with { State = string.IsNullOrWhiteSpace(r.LocalPath) ? "queued_clone" : "queued_fetch", Error = "" }));
        _group = 1;
        RefreshAll();
        StartQueue();
    }

    private void StartQueue()
    {
        if (_running) return;
        var queued = _db.All().Where(r => r.State is "queued_clone" or "queued_fetch").ToList();
        if (queued.Count == 0) return;

        _running = true;
        _pausing = false;
        _sessionDone = 0;
        _sessionTotal = queued.Count;
        _currentPct = -1;
        _lastError = "";
        _cts = new CancellationTokenSource();
        var ct = _cts.Token;
        RefreshAll();

        Task.Run(() =>
        {
            try
            {
                while (!ct.IsCancellationRequested)
                {
                    var next = _db.All().FirstOrDefault(r => r.State is "queued_clone" or "queued_fetch");
                    if (next == null) break;

                    var isFetch = next.State == "queued_fetch";
                    _db.Save(next with { State = isFetch ? "fetching" : "cloning", Error = "" });
                    Dispatcher.UIThread.Post(() =>
                    {
                        _progressText = isFetch ? $"Atualizando {next.Title}…" : $"Iniciando clone de {next.Title}…";
                        _currentPct = -1;
                        RefreshAll();
                    });

                    (bool Ok, string? Error) result;
                    var destDir = string.IsNullOrWhiteSpace(next.LocalPath)
                        ? Path.Combine(_rootFolder, next.DestinationRelativePath())
                        : next.LocalPath;

                    Action<int, string> onProgress = (pct, line) =>
                    {
                        Dispatcher.UIThread.Post(() =>
                        {
                            _currentPct = pct;
                            _progressText = $"{next.Title} · {line}";
                            StatusDetail.Text = _progressText;
                            StatusBar.IsVisible = true;
                            StatusBar.IsIndeterminate = pct < 0;
                            if (pct >= 0) StatusBar.Value = pct;
                        });
                    };

                    if (isFetch && Directory.Exists(Path.Combine(destDir, ".git")))
                        result = _git.FetchAndUpdate(destDir, onProgress, ct);
                    else
                        result = _git.Clone(next.Url, destDir, onProgress, ct);

                    if (ct.IsCancellationRequested)
                    {
                        _db.Save(next with { State = isFetch ? "queued_fetch" : "queued_clone", Error = "Pausado pelo usuário" });
                        break;
                    }

                    if (result.Ok)
                    {
                        _db.Save(next with { State = "ready", LocalPath = destDir, Error = "" });
                        _sessionDone++;
                        _lastSaved = $"{next.Title} → {next.DestinationLabel()}";
                    }
                    else
                    {
                        _db.Save(next with { State = "error", Error = result.Error ?? "Falha no Git" });
                        _lastError = $"{next.Title}: {result.Error}";
                    }
                    Dispatcher.UIThread.Post(RefreshAll);
                }
            }
            finally
            {
                Dispatcher.UIThread.Post(() =>
                {
                    _running = false;
                    _pausing = false;
                    _currentPct = -1;
                    _progressText = "";
                    RefreshAll();
                });
            }
        }, ct);
    }

    private void PauseQueue()
    {
        if (!_running) return;
        _pausing = true;
        _cts?.Cancel();
        _git.CancelCurrent();
        RefreshAll();
    }

    private async Task CheckUpdatesAsync(bool silent)
    {
        if (_running) return;
        var locals = _db.All().Where(r => !string.IsNullOrWhiteSpace(r.LocalPath) && r.State == "ready").ToList();
        if (locals.Count == 0)
        {
            if (!silent)
            {
                _lastSaved = "Nenhum repositório baixado para verificar.";
                RefreshAll();
            }
            return;
        }

        StatusDetail.Text = $"Verificando commits novos em {locals.Count} repositório(s)…";
        var queuedCount = await Task.Run(() =>
        {
            var found = 0;
            foreach (var r in locals)
            {
                var localHead = _git.GetLocalHead(r.LocalPath);
                if (string.IsNullOrWhiteSpace(localHead)) continue;
                var remoteHead = _git.GetRemoteHead(r.Url, CancellationToken.None);
                if (!string.IsNullOrWhiteSpace(remoteHead) && !string.Equals(localHead, remoteHead, StringComparison.OrdinalIgnoreCase))
                {
                    _db.Save(r with { State = "queued_fetch", Error = "" });
                    found++;
                }
            }
            return found;
        });

        RefreshAll();
        if (queuedCount > 0)
        {
            _group = 1;
            StartQueue();
        }
        else if (!silent)
        {
            StatusDetail.Text = $"Todos os {locals.Count} repositório(s) locais estão atualizados.";
        }
    }
}
