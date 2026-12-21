"""Export public metadata only from the desktop GameArchive database."""
import argparse
import json
import sqlite3
from pathlib import Path
from urllib.parse import urlsplit

p = argparse.ArgumentParser()
p.add_argument("database", type=Path)
p.add_argument("output", type=Path)
args = p.parse_args()
db = sqlite3.connect(args.database.resolve().as_uri() + "?mode=ro", uri=True)

def canonical(value):
    try:
        u = urlsplit(value.strip())
        if u.scheme != "https" or u.hostname not in {"github.com", "gitlab.com", "codeberg.org"}:
            return ""
        path = u.path.strip("/").removesuffix(".git")
        if u.username or u.password or u.port or u.query or u.fragment or len(path.split("/")) < 2:
            return ""
        return "https://" + u.hostname + "/" + path
    except (ValueError, AttributeError):
        return ""

hints = {}
for url, origins, kinds in db.execute(
    "SELECT repository_url,platforms_origin_json,project_types_json FROM projects WHERE repository_url IS NOT NULL"
):
    key = canonical(url).lower()
    if not key:
        continue
    def values(raw):
        try:
            v = json.loads(raw or "[]")
            return [str(x)[:80] for x in v if isinstance(x, str)] if isinstance(v, list) else []
        except (ValueError, TypeError):
            return []
    hints.setdefault(key, set()).update(values(origins) + values(kinds))

items = {}
for url, title, desc in db.execute(
    "SELECT canonical_url,title,description FROM repositories WHERE visibility='public'"
):
    url = canonical(url)
    if not url:
        continue
    items[url.lower()] = {
        "url": url, "title": (title or url.rsplit("/", 1)[-1])[:180],
        "description": (desc or "")[:700], "hint": " | ".join(sorted(hints.get(url.lower(), set())))[:250],
    }
args.output.parent.mkdir(parents=True, exist_ok=True)
args.output.write_text(json.dumps(list(items.values()), ensure_ascii=False, separators=(",", ":")), encoding="utf-8")
print(f"{len(items)} registros públicos exportados para {args.output}")