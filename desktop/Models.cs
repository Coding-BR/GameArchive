using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;

namespace GameArchive.Desktop;

public enum Platform
{
    X360, SWITCH2, SWITCH, SWITCH_BOTH, XBOX, PS5, PS4, PS3, PS2, PS1,
    PSP, VITA, WIIU, WII, GAMECUBE, N64, GBA, SNES, DREAMCAST, PC, MAC,
    XONE, XSERIES, NES, GB, GBC, DS, N3DS, GENESIS, SATURN, UNKNOWN
}

public enum Kind
{
    RECOMPILER, EMULATOR, PORT, REWRITER, RUNTIME, TOOL, OTHER, REVIEW
}

public enum Route
{
    GTA_MAC, MAC_ANDROID, SWITCH_ANDROID, APPLE_CANDIDATE
}

public static class Labels
{
    public static string PlatformLabel(Platform p) => p switch
    {
        Platform.X360 => "Xbox 360",
        Platform.SWITCH2 => "Nintendo Switch 2",
        Platform.SWITCH => "Nintendo Switch",
        Platform.SWITCH_BOTH => "Switch 1 e 2",
        Platform.XBOX => "Xbox original",
        Platform.PS5 => "PlayStation 5",
        Platform.PS4 => "PlayStation 4",
        Platform.PS3 => "PlayStation 3",
        Platform.PS2 => "PlayStation 2",
        Platform.PS1 => "PlayStation 1",
        Platform.PSP => "PSP",
        Platform.VITA => "PS Vita",
        Platform.WIIU => "Wii U",
        Platform.WII => "Wii",
        Platform.GAMECUBE => "GameCube",
        Platform.N64 => "Nintendo 64",
        Platform.GBA => "Game Boy Advance",
        Platform.SNES => "Super Nintendo",
        Platform.DREAMCAST => "Dreamcast",
        Platform.PC => "PC",
        Platform.MAC => "macOS",
        Platform.XONE => "Xbox One",
        Platform.XSERIES => "Xbox Series",
        Platform.NES => "NES",
        Platform.GB => "Game Boy",
        Platform.GBC => "Game Boy Color",
        Platform.DS => "Nintendo DS",
        Platform.N3DS => "Nintendo 3DS",
        Platform.GENESIS => "Mega Drive / Genesis",
        Platform.SATURN => "Sega Saturn",
        _ => "Revisar"
    };

    public static string KindLabel(Kind k) => k switch
    {
        Kind.RECOMPILER => "Recompilador",
        Kind.EMULATOR => "Emulador",
        Kind.PORT => "Port",
        Kind.REWRITER => "Reescrita de código",
        Kind.RUNTIME => "Camada de compatibilidade",
        Kind.TOOL => "Ferramenta",
        Kind.OTHER => "Outro",
        _ => "Revisar"
    };

    public static string? RouteLabel(string route) => route switch
    {
        nameof(Route.GTA_MAC) => "GTA VI → macOS",
        nameof(Route.MAC_ANDROID) => "macOS → Android",
        nameof(Route.SWITCH_ANDROID) => "Switch → Android",
        nameof(Route.APPLE_CANDIDATE) => "Apple Silicon · confirmar",
        _ => null
    };

    public static string RouteFolder(string route) => route switch
    {
        nameof(Route.GTA_MAC) => "GTA VI para macOS",
        nameof(Route.MAC_ANDROID) => "macOS para Android",
        nameof(Route.SWITCH_ANDROID) => "Switch para Android",
        nameof(Route.APPLE_CANDIDATE) => "Apple Silicon - a confirmar",
        _ => ""
    };

    public static string SanitizeSegment(string s)
    {
        var invalid = Path.GetInvalidFileNameChars();
        var cleaned = new string(s.Select(c => invalid.Contains(c) || c == '/' || c == '\\' ? '-' : c).ToArray());
        return string.IsNullOrWhiteSpace(cleaned) ? "Revisar" : cleaned.Trim();
    }
}

public sealed record Repo(
    string Id,
    string Url,
    string Title,
    string Description,
    string Hint = "",
    Platform Platform = Platform.UNKNOWN,
    Kind Kind = Kind.REVIEW,
    string Evidence = "",
    string Source = "GameArchive",
    string State = "catalog",
    string LocalPath = "",
    string Error = "",
    string Route = ""
)
{
    public string DestinationLabel()
    {
        var parts = new List<string> { Labels.KindLabel(Kind) };
        var rf = Labels.RouteFolder(Route);
        if (!string.IsNullOrWhiteSpace(rf)) parts.Add(rf);
        parts.Add(Labels.PlatformLabel(Platform));
        return string.Join(" / ", parts);
    }

    public string DestinationRelativePath()
    {
        var name = Regex.Replace(RepoUrl.Name(Url), @"[^A-Za-z0-9._-]", "_");
        if (name.Length > 70) name = name[..70];
        var parts = new List<string> { Labels.SanitizeSegment(Labels.KindLabel(Kind)) };
        var rf = Labels.RouteFolder(Route);
        if (!string.IsNullOrWhiteSpace(rf)) parts.Add(Labels.SanitizeSegment(rf));
        parts.Add(Labels.SanitizeSegment(Labels.PlatformLabel(Platform)));
        parts.Add($"{name}-{Id[..Math.Min(12, Id.Length)]}");
        return Path.Combine(parts.ToArray());
    }
}

public static class RepoUrl
{
    private static readonly HashSet<string> KnownHosts = new(StringComparer.OrdinalIgnoreCase)
    {
        "github.com", "gitlab.com", "git.eden-emu.dev", "codeberg.org"
    };

    public static string? Normalize(string? input)
    {
        if (string.IsNullOrWhiteSpace(input)) return null;
        if (!Uri.TryCreate(input.Trim(), UriKind.Absolute, out var u)) return null;
        if (!string.Equals(u.Scheme, "https", StringComparison.OrdinalIgnoreCase)) return null;
        if (!string.IsNullOrEmpty(u.UserInfo)) return null;
        var host = u.Host.ToLowerInvariant();
        var path = u.AbsolutePath.Trim('/');
        if (string.IsNullOrWhiteSpace(path)) return null;
        if (KnownHosts.Contains(host) && path.EndsWith(".git", StringComparison.OrdinalIgnoreCase))
            path = path[..^4];
        var port = u.IsDefaultPort ? "" : $":{u.Port}";
        return $"https://{host}{port}/{path}";
    }

    public static string GitEndpoint(string url)
    {
        if (Uri.TryCreate(url, UriKind.Absolute, out var u) && KnownHosts.Contains(u.Host))
            return url.EndsWith(".git", StringComparison.OrdinalIgnoreCase) ? url : $"{url}.git";
        return url;
    }

    public static string Id(string url)
    {
        var key = Uri.TryCreate(url, UriKind.Absolute, out var u) && KnownHosts.Contains(u.Host)
            ? url.ToLowerInvariant() : url;
        var hash = SHA256.HashData(Encoding.UTF8.GetBytes(key));
        return Convert.ToHexString(hash)[..24].ToLowerInvariant();
    }

    public static string Name(string url)
    {
        var idx = url.LastIndexOf('/');
        var n = idx >= 0 ? url[(idx + 1)..] : url;
        return n.Length > 80 ? n[..80] : n;
    }
}

public static class Classifier
{
    private static readonly (Platform P, Regex R)[] Patterns =
    [
        (Platform.SWITCH_BOTH, new Regex(@"\bswitch\s*(?:1\s*)?(?:and|e|&|/|\+)\s*(?:switch\s*)?2\b", RegexOptions.IgnoreCase)),
        (Platform.XSERIES, new Regex(@"\bxbox[\s_-]*series(?:[\s_-]*[xs])?\b", RegexOptions.IgnoreCase)),
        (Platform.XONE, new Regex(@"\bxbox[\s_-]*one\b", RegexOptions.IgnoreCase)),
        (Platform.N3DS, new Regex(@"\b(?:nintendo[\s_-]*)?3ds\b", RegexOptions.IgnoreCase)),
        (Platform.GBC, new Regex(@"\b(?:gbc|game[\s_-]*boy[\s_-]*color)\b", RegexOptions.IgnoreCase)),
        (Platform.SWITCH2, new Regex(@"\b(?:nintendo\s+)?switch[\s_-]*2\b", RegexOptions.IgnoreCase)),
        (Platform.X360, new Regex(@"\b(?:xbox[\s_-]*360|x[\s_-]*360|xenon(?:recomp)?|rexglue)\b", RegexOptions.IgnoreCase)),
        (Platform.PS5, new Regex(@"\b(?:ps[\s_-]*5|playstation[\s_-]*5)\b", RegexOptions.IgnoreCase)),
        (Platform.PS4, new Regex(@"\b(?:ps[\s_-]*4|playstation[\s_-]*4)\b", RegexOptions.IgnoreCase)),
        (Platform.PS3, new Regex(@"\b(?:ps[\s_-]*3|playstation[\s_-]*3)\b", RegexOptions.IgnoreCase)),
        (Platform.PS2, new Regex(@"\b(?:ps[\s_-]*2|playstation[\s_-]*2)\b", RegexOptions.IgnoreCase)),
        (Platform.PS1, new Regex(@"\b(?:ps[\s_-]*1|psx|playstation[\s_-]*1)\b", RegexOptions.IgnoreCase)),
        (Platform.VITA, new Regex(@"\b(?:ps[\s_-]*vita|playstation[\s_-]*vita)\b", RegexOptions.IgnoreCase)),
        (Platform.PSP, new Regex(@"\b(?:psp|playstation portable)\b", RegexOptions.IgnoreCase)),
        (Platform.WIIU, new Regex(@"\bwii[\s_-]*u\b", RegexOptions.IgnoreCase)),
        (Platform.GAMECUBE, new Regex(@"\b(?:gamecube|game[\s_-]*cube|ngc)\b", RegexOptions.IgnoreCase)),
        (Platform.N64, new Regex(@"\b(?:n64|nintendo[\s_-]*64)\b", RegexOptions.IgnoreCase)),
        (Platform.GBA, new Regex(@"\b(?:gba|game[\s_-]*boy[\s_-]*advance)\b", RegexOptions.IgnoreCase)),
        (Platform.SNES, new Regex(@"\b(?:snes|super[\s_-]*nintendo)\b", RegexOptions.IgnoreCase)),
        (Platform.DREAMCAST, new Regex(@"\b(?:dreamcast|sega dc)\b", RegexOptions.IgnoreCase)),
        (Platform.SWITCH, new Regex(@"\bnintendo[\s_-]*switch\b|\bswitch[\s_-]*1\b", RegexOptions.IgnoreCase)),
        (Platform.XBOX, new Regex(@"\b(?:original[\s_-]*xbox|xbox[\s_-]*original|og[\s_-]*xbox)\b", RegexOptions.IgnoreCase)),
        (Platform.WII, new Regex(@"\bnintendo[\s_-]*wii\b|\bwii\b", RegexOptions.IgnoreCase)),
        (Platform.GENESIS, new Regex(@"\b(?:mega[\s_-]*drive|(?:sega[\s_-]*)?genesis)\b", RegexOptions.IgnoreCase)),
        (Platform.SATURN, new Regex(@"\b(?:sega[\s_-]*saturn|saturn)\b", RegexOptions.IgnoreCase)),
        (Platform.NES, new Regex(@"\b(?:nes|nintendo entertainment system)\b", RegexOptions.IgnoreCase)),
        (Platform.DS, new Regex(@"\b(?:nintendo[\s_-]*ds|nds)\b", RegexOptions.IgnoreCase)),
        (Platform.GB, new Regex(@"\b(?:game[\s_-]*boy|gb)\b", RegexOptions.IgnoreCase))
    ];

    public static (Platform Platform, Kind Kind, string Route, string Evidence) Classify(string title, string desc, string hint)
    {
        var text = $"{title} {desc}".Replace('_', ' ');
        static (Platform P, string M)? Detect(string raw)
        {
            foreach (var (p, r) in Patterns)
            {
                var m = r.Match(raw);
                if (m.Success) return (p, m.Value);
            }
            return null;
        }

        var origin = Detect(hint) ?? Detect(title) ?? Detect(text);
        var t = $"{text} {hint}".ToLowerInvariant().Replace('_', ' ');

        var kind =
            Regex.IsMatch(t, @"\b(?:pc port|game port|native port|port of|recompiled|recompilation of)\b") ? Kind.PORT :
            Regex.IsMatch(t, @"\b(?:[a-z0-9]*recomp|recompiler|recompilador)\b") ? Kind.RECOMPILER :
            Regex.IsMatch(t, @"\b(?:emulator|emulation|emulador|emulating)\b") ? Kind.EMULATOR :
            Regex.IsMatch(t, @"\b(?:decompiler|decompilation|disassembler|toolchain|tools?|sdk|framework)\b") ? Kind.TOOL :
            Regex.IsMatch(t, @"\b(?:rewrit|rewrot)\b") ? Kind.REWRITER :
            Regex.IsMatch(t, @"\b(?:compatibility layer|runtime)\b") ? Kind.RUNTIME :
            Kind.REVIEW;

        var route = "";
        if (Regex.IsMatch(t, @"\b(?:gta|grand theft auto)[\s_-]*(?:vi|6)\b") && (t.Contains("macos") || t.Contains("apple silicon")))
            route = nameof(Route.GTA_MAC);
        else if (t.Contains("mach-o") && t.Contains("android"))
            route = nameof(Route.MAC_ANDROID);
        else if ((t.Contains("switch") || t.Contains("nx2")) && t.Contains("android") && (t.Contains("native") || t.Contains("rewrit") || t.Contains("compatibility")))
            route = nameof(Route.SWITCH_ANDROID);

        var platform = origin?.P ?? Platform.UNKNOWN;
        var ev = origin != null ? $"Indício: {origin.Value.M}" : "Sem indício único";
        return (platform, kind, route, ev);
    }
}
