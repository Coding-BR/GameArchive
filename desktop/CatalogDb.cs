using System.Reflection;
using System.Text.Json;
using Microsoft.Data.Sqlite;

namespace GameArchive.Desktop;

public sealed class CatalogDb
{
    private readonly string _connStr;
    private readonly object _lock = new();

    public string DbPath { get; }

    public CatalogDb(string rootFolder)
    {
        var dbDir = Path.Combine(rootFolder, ".gamearchive");
        Directory.CreateDirectory(dbDir);
        DbPath = Path.Combine(dbDir, "catalog.db");
        _connStr = new SqliteConnectionStringBuilder { DataSource = DbPath }.ToString();
        Init();
    }

    private void Init()
    {
        lock (_lock)
        {
            using var conn = new SqliteConnection(_connStr);
            conn.Open();
            using var cmd = conn.CreateCommand();
            cmd.CommandText = """
                CREATE TABLE IF NOT EXISTS repos (
                    id TEXT PRIMARY KEY,
                    url TEXT NOT NULL UNIQUE,
                    title TEXT NOT NULL,
                    description TEXT NOT NULL,
                    hint TEXT NOT NULL,
                    platform TEXT NOT NULL,
                    kind TEXT NOT NULL,
                    evidence TEXT NOT NULL,
                    source TEXT NOT NULL,
                    state TEXT NOT NULL,
                    local_path TEXT NOT NULL,
                    error TEXT NOT NULL,
                    route TEXT NOT NULL DEFAULT ''
                );
                CREATE TABLE IF NOT EXISTS settings (
                    key TEXT PRIMARY KEY,
                    value TEXT NOT NULL
                );
                """;
            cmd.ExecuteNonQuery();
        }
    }

    public int SeedFromEmbeddedCatalog()
    {
        lock (_lock)
        {
            using var conn = new SqliteConnection(_connStr);
            conn.Open();
            using (var chk = conn.CreateCommand())
            {
                chk.CommandText = "SELECT COUNT(*) FROM repos";
                var existing = Convert.ToInt64(chk.ExecuteScalar() ?? 0);
                if (existing > 0) return 0;
            }

            var asm = Assembly.GetExecutingAssembly();
            using var stream = asm.GetManifestResourceStream("catalog.json");
            if (stream == null) return 0;
            using var doc = JsonDocument.Parse(stream);

            var added = 0;
            using var tx = conn.BeginTransaction();
            using var ins = conn.CreateCommand();
            ins.Transaction = tx;
            ins.CommandText = """
                INSERT OR IGNORE INTO repos (id, url, title, description, hint, platform, kind, evidence, source, state, local_path, error, route)
                VALUES ($id, $url, $title, $desc, $hint, $plat, $kind, $ev, $src, 'catalog', '', '', $route)
                """;
            var pId = ins.Parameters.Add("$id", SqliteType.Text);
            var pUrl = ins.Parameters.Add("$url", SqliteType.Text);
            var pTitle = ins.Parameters.Add("$title", SqliteType.Text);
            var pDesc = ins.Parameters.Add("$desc", SqliteType.Text);
            var pHint = ins.Parameters.Add("$hint", SqliteType.Text);
            var pPlat = ins.Parameters.Add("$plat", SqliteType.Text);
            var pKind = ins.Parameters.Add("$kind", SqliteType.Text);
            var pEv = ins.Parameters.Add("$ev", SqliteType.Text);
            var pSrc = ins.Parameters.Add("$src", SqliteType.Text);
            var pRoute = ins.Parameters.Add("$route", SqliteType.Text);

            foreach (var item in doc.RootElement.EnumerateArray())
            {
                var rawUrl = item.TryGetProperty("url", out var u) ? u.GetString() : null;
                var url = RepoUrl.Normalize(rawUrl);
                if (url == null) continue;
                var title = item.TryGetProperty("title", out var t) ? (t.GetString() ?? "") : RepoUrl.Name(url);
                var desc = item.TryGetProperty("description", out var d) ? (d.GetString() ?? "") : "";
                var hint = item.TryGetProperty("hint", out var h) ? (h.GetString() ?? "") : "";
                var (plat, kind, route, ev) = Classifier.Classify(title, desc, hint);
                pId.Value = RepoUrl.Id(url);
                pUrl.Value = url;
                pTitle.Value = title;
                pDesc.Value = desc;
                pHint.Value = hint;
                pPlat.Value = plat.ToString();
                pKind.Value = kind.ToString();
                pEv.Value = ev;
                pSrc.Value = "GameArchive";
                pRoute.Value = route;
                added += ins.ExecuteNonQuery();
            }
            tx.Commit();
            return added;
        }
    }

    public List<Repo> All()
    {
        lock (_lock)
        {
            var list = new List<Repo>();
            using var conn = new SqliteConnection(_connStr);
            conn.Open();
            using var cmd = conn.CreateCommand();
            cmd.CommandText = "SELECT id,url,title,description,hint,platform,kind,evidence,source,state,local_path,error,route FROM repos ORDER BY title COLLATE NOCASE";
            using var r = cmd.ExecuteReader();
            while (r.Read())
            {
                Enum.TryParse<Platform>(r.GetString(5), out var plat);
                Enum.TryParse<Kind>(r.GetString(6), out var kind);
                list.Add(new Repo(
                    r.GetString(0), r.GetString(1), r.GetString(2), r.GetString(3), r.GetString(4),
                    plat, kind, r.GetString(7), r.GetString(8), r.GetString(9),
                    r.GetString(10), r.GetString(11), r.GetString(12)
                ));
            }
            return list;
        }
    }

    public void Save(Repo repo)
    {
        lock (_lock)
        {
            using var conn = new SqliteConnection(_connStr);
            conn.Open();
            using var cmd = conn.CreateCommand();
            cmd.CommandText = """
                UPDATE repos SET state=$state, local_path=$path, error=$err, platform=$plat, kind=$kind, route=$route
                WHERE id=$id
                """;
            cmd.Parameters.AddWithValue("$id", repo.Id);
            cmd.Parameters.AddWithValue("$state", repo.State);
            cmd.Parameters.AddWithValue("$path", repo.LocalPath);
            cmd.Parameters.AddWithValue("$err", repo.Error);
            cmd.Parameters.AddWithValue("$plat", repo.Platform.ToString());
            cmd.Parameters.AddWithValue("$kind", repo.Kind.ToString());
            cmd.Parameters.AddWithValue("$route", repo.Route);
            cmd.ExecuteNonQuery();
        }
    }

    public void SaveManyState(IEnumerable<Repo> repos)
    {
        lock (_lock)
        {
            using var conn = new SqliteConnection(_connStr);
            conn.Open();
            using var tx = conn.BeginTransaction();
            using var cmd = conn.CreateCommand();
            cmd.Transaction = tx;
            cmd.CommandText = "UPDATE repos SET state=$state, error=$err WHERE id=$id";
            var pId = cmd.Parameters.Add("$id", SqliteType.Text);
            var pState = cmd.Parameters.Add("$state", SqliteType.Text);
            var pErr = cmd.Parameters.Add("$err", SqliteType.Text);
            foreach (var r in repos)
            {
                pId.Value = r.Id;
                pState.Value = r.State;
                pErr.Value = r.Error;
                cmd.ExecuteNonQuery();
            }
            tx.Commit();
        }
    }

    public void Recover()
    {
        lock (_lock)
        {
            using var conn = new SqliteConnection(_connStr);
            conn.Open();
            using var cmd = conn.CreateCommand();
            cmd.CommandText = """
                UPDATE repos SET state='queued_clone' WHERE state='cloning';
                UPDATE repos SET state='queued_fetch' WHERE state='fetching';
                """;
            cmd.ExecuteNonQuery();
        }
    }

    public string? GetSetting(string key)
    {
        lock (_lock)
        {
            using var conn = new SqliteConnection(_connStr);
            conn.Open();
            using var cmd = conn.CreateCommand();
            cmd.CommandText = "SELECT value FROM settings WHERE key=$k";
            cmd.Parameters.AddWithValue("$k", key);
            return cmd.ExecuteScalar() as string;
        }
    }

    public void SetSetting(string key, string value)
    {
        lock (_lock)
        {
            using var conn = new SqliteConnection(_connStr);
            conn.Open();
            using var cmd = conn.CreateCommand();
            cmd.CommandText = "INSERT OR REPLACE INTO settings (key, value) VALUES ($k, $v)";
            cmd.Parameters.AddWithValue("$k", key);
            cmd.Parameters.AddWithValue("$v", value);
            cmd.ExecuteNonQuery();
        }
    }
}
