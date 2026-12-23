using System.Diagnostics;
using System.Text.RegularExpressions;

namespace GameArchive.Desktop;

public sealed class GitEngine
{
    private Process? _active;
    private readonly object _procLock = new();
    private static readonly Regex PctRegex = new(@"(\d{1,3})%", RegexOptions.Compiled);

    public void CancelCurrent()
    {
        lock (_procLock)
        {
            try
            {
                if (_active != null && !_active.HasExited)
                    _active.Kill(entireProcessTree: true);
            }
            catch { }
        }
    }

    private (int ExitCode, string StdOut, string StdErr) RunGit(
        string args,
        string? workingDir,
        Action<int, string>? onProgress,
        CancellationToken ct)
    {
        var psi = new ProcessStartInfo("git", args)
        {
            WorkingDirectory = workingDir ?? "",
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            UseShellExecute = false,
            CreateNoWindow = true
        };
        psi.Environment["GIT_TERMINAL_PROMPT"] = "0";

        var stdout = new List<string>();
        var stderr = new List<string>();
        using var proc = new Process { StartInfo = psi };

        proc.OutputDataReceived += (_, e) =>
        {
            if (e.Data != null) lock (stdout) stdout.Add(e.Data);
        };
        proc.ErrorDataReceived += (_, e) =>
        {
            if (e.Data == null) return;
            lock (stderr) stderr.Add(e.Data);
            var m = PctRegex.Match(e.Data);
            if (m.Success && int.TryParse(m.Groups[1].Value, out var pct))
                onProgress?.Invoke(Math.Clamp(pct, 0, 100), e.Data.Trim());
        };

        lock (_procLock)
        {
            _active = proc;
            proc.Start();
        }
        proc.BeginOutputReadLine();
        proc.BeginErrorReadLine();

        while (!proc.WaitForExit(150))
        {
            if (ct.IsCancellationRequested)
            {
                try { proc.Kill(entireProcessTree: true); } catch { }
                break;
            }
        }
        proc.WaitForExit();
        lock (_procLock) { if (_active == proc) _active = null; }

        return (proc.ExitCode, string.Join("\n", stdout), string.Join("\n", stderr));
    }

    public (bool Ok, string? Error) Clone(string url, string destDir, Action<int, string> onProgress, CancellationToken ct)
    {
        var endpoint = RepoUrl.GitEndpoint(url);
        Directory.CreateDirectory(Path.GetDirectoryName(destDir)!);
        if (Directory.Exists(destDir)) Directory.Delete(destDir, recursive: true);

        // Fast shallow clone first
        var (code, _, err) = RunGit($"clone --progress --depth 1 --single-branch \"{endpoint}\" \"{destDir}\"", null, onProgress, ct);
        if (ct.IsCancellationRequested) return (false, "Pausado pelo usuário");
        if (code == 0) return (true, null);

        // Fallback full single-branch clone
        if (Directory.Exists(destDir)) try { Directory.Delete(destDir, recursive: true); } catch { }
        onProgress(-1, "Tentando clone completo…");
        var (code2, _, err2) = RunGit($"clone --progress --single-branch \"{endpoint}\" \"{destDir}\"", null, onProgress, ct);
        if (ct.IsCancellationRequested) return (false, "Pausado pelo usuário");
        if (code2 == 0) return (true, null);

        var msg = string.IsNullOrWhiteSpace(err2) ? err : err2;
        return (false, msg.Length > 260 ? msg[^260..] : msg);
    }

    public string? GetLocalHead(string dir)
    {
        if (!Directory.Exists(Path.Combine(dir, ".git"))) return null;
        var (code, outStr, _) = RunGit("rev-parse HEAD", dir, null, CancellationToken.None);
        return code == 0 ? outStr.Trim() : null;
    }

    public string? GetRemoteHead(string url, CancellationToken ct)
    {
        var endpoint = RepoUrl.GitEndpoint(url);
        var (code, outStr, _) = RunGit($"ls-remote \"{endpoint}\" HEAD", null, null, ct);
        if (code != 0 || string.IsNullOrWhiteSpace(outStr)) return null;
        return outStr.Split('\t', StringSplitOptions.RemoveEmptyEntries).FirstOrDefault()?.Trim();
    }

    public (bool Ok, string? Error) FetchAndUpdate(string dir, Action<int, string> onProgress, CancellationToken ct)
    {
        var (code, _, err) = RunGit("fetch --progress origin", dir, onProgress, ct);
        if (ct.IsCancellationRequested) return (false, "Pausado pelo usuário");
        if (code != 0) return (false, err.Length > 260 ? err[^260..] : err);

        var (code2, _, err2) = RunGit("reset --hard FETCH_HEAD", dir, onProgress, ct);
        if (ct.IsCancellationRequested) return (false, "Pausado pelo usuário");
        if (code2 != 0) return (false, err2.Length > 260 ? err2[^260..] : err2);
        return (true, null);
    }
}
