package org.gamearchive.mobile

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray

class Catalog private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "catalog.db", null, 5) {
    companion object {
        @Volatile private var instance: Catalog? = null
        fun get(context: Context): Catalog = instance ?: synchronized(this) {
            instance ?: Catalog(context).also { instance = it }
        }
    }
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE repos (
            id TEXT PRIMARY KEY, url TEXT NOT NULL UNIQUE, title TEXT NOT NULL,
            description TEXT NOT NULL, hint TEXT NOT NULL, platform TEXT NOT NULL,
            kind TEXT NOT NULL, evidence TEXT NOT NULL, source TEXT NOT NULL,
            state TEXT NOT NULL, path TEXT NOT NULL, error TEXT NOT NULL,
            reviewed INTEGER NOT NULL DEFAULT 0, route TEXT NOT NULL DEFAULT '',
            head TEXT NOT NULL DEFAULT '')""")
        createChecks(db)
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 5) {
            db.execSQL("ALTER TABLE repos ADD COLUMN head TEXT NOT NULL DEFAULT ''")
        }
        if (oldVersion < 4) {
            db.execSQL("ALTER TABLE repos ADD COLUMN route TEXT NOT NULL DEFAULT ''")
            if (oldVersion >= 2) db.execSQL("UPDATE checks SET checked=0 WHERE grade='UNCERTAIN' AND detail LIKE '%licença não localizada%'")
        }
        if (oldVersion < 2) createChecks(db)
        else if (oldVersion < 3) db.execSQL("ALTER TABLE checks ADD COLUMN tree TEXT NOT NULL DEFAULT ''")
    }
    private fun createChecks(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE checks(id TEXT PRIMARY KEY, grade TEXT NOT NULL,
            detail TEXT NOT NULL, checked INTEGER NOT NULL, tree TEXT NOT NULL DEFAULT '')""")
    }
    fun recordCheck(id: String, check: Check) {
        writableDatabase.execSQL("INSERT OR REPLACE INTO checks VALUES(?,?,?,?,?)",
            arrayOf(id, check.grade.name, check.detail, System.currentTimeMillis(), check.tree))
    }
    fun checks() = readableDatabase.rawQuery("SELECT * FROM checks", null).use { c ->
        buildMap {
            while (c.moveToNext()) put(c.getString(0), Check(Grade.valueOf(c.getString(1)), c.getString(2), c.getLong(3), c.getString(4)))
        }
    }
    fun tagExisting(r: Repo) {
        val tags = ContentValues().apply {
            put("route",r.route)
            put("platform",r.platform.name)
            put("kind",r.kind.name)
            put("evidence",r.evidence)
        }
        writableDatabase.update("repos",tags,"id=? AND reviewed=0 AND path='' AND state='catalog'",arrayOf(r.id))
        writableDatabase.execSQL("UPDATE repos SET route=? WHERE id=?",arrayOf(r.route,r.id))
    }
    fun knownTrees() = readableDatabase.rawQuery(
        "SELECT DISTINCT tree FROM checks INNER JOIN repos USING(id) WHERE tree<>''",null
    ).use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }

    fun recentDiscoveries() = readableDatabase.rawQuery(
        "SELECT id FROM repos WHERE source IN ('Monitor','Em desenvolvimento') ORDER BY rowid DESC", null
    ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }


    private fun values(r: Repo) = ContentValues().apply {
        put("id", r.id); put("url", r.url); put("title", r.title)
        put("description", r.description); put("hint", r.hint)
        put("platform", r.platform.name); put("kind", r.kind.name)
        put("evidence", r.evidence); put("source", r.source)
        put("state", r.state); put("path", r.path); put("error", r.error)
        put("reviewed", if (r.reviewed) 1 else 0)
        put("route", r.route)
        put("head", r.head)
    }
    private fun row(c: Cursor): Repo {
        fun s(key: String) = c.getString(c.getColumnIndexOrThrow(key)).orEmpty()
        return Repo(s("id"), s("url"), s("title"), s("description"), s("hint"),
            runCatching { Platform.valueOf(s("platform")) }.getOrDefault(Platform.UNKNOWN),
            runCatching { Kind.valueOf(s("kind")) }.getOrDefault(Kind.REVIEW),
            s("evidence"), s("source"), s("state"), s("path"), s("error"), s("reviewed") == "1", s("route"), s("head"))
    }
    fun insert(r: Repo): Boolean = writableDatabase.insertWithOnConflict(
        "repos", null, values(r), SQLiteDatabase.CONFLICT_IGNORE) != -1L
    fun all(): List<Repo> = readableDatabase.rawQuery(
        "SELECT * FROM repos ORDER BY platform, title COLLATE NOCASE", null
    ).use { c -> buildList { while (c.moveToNext()) add(row(c)) } }
    fun get(id: String): Repo? = readableDatabase.rawQuery(
        "SELECT * FROM repos WHERE id=?", arrayOf(id)
    ).use { if (it.moveToFirst()) row(it) else null }
    fun save(r: Repo) {
        writableDatabase.update("repos", values(r), "id=?", arrayOf(r.id))
    }
    fun recover() {
        writableDatabase.execSQL("UPDATE repos SET state='queued_clone' WHERE state='cloning'")
        writableDatabase.execSQL("UPDATE repos SET state='queued_fetch' WHERE state='fetching'")
    }
    /** Only refine a previously inconclusive scan of exactly the same public Git revision. */
    fun refreshReferences(context: Context) {
        val known = checks()
        context.assets.open("references.tsv").bufferedReader().useLines { lines ->
            for (line in lines) {
                val f = line.split('\t')
                require(f.size==8 && f[1].matches(Regex("[0-9a-f]{40,64}")))
                val id = RepoUrl.id(f[0])
                val check = known[id] ?: continue
                if (check.grade != Grade.UNCERTAIN || check.tree != f[1] || !check.detail.startsWith("Amostra inconclusiva")) continue
                val r = get(id) ?: continue
                if (r.url != f[0] || r.reviewed || r.path.isNotEmpty()) continue
                tagExisting(r.copy(route=Route.valueOf(f[2]).name,platform=Platform.valueOf(f[3]),
                    kind=Kind.valueOf(f[4]),evidence=f[6]))
                recordCheck(id,check.copy(grade=Grade.valueOf(f[5]),detail=f[7]+" · revisão "+f[1].take(12)))
            }
        }
    }

    fun seed(context: Context) {
        val prefs = context.getSharedPreferences("app", Context.MODE_PRIVATE)
        if (prefs.getBoolean("seeded_v1", false)) return
        val json = context.assets.open("catalog.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        val arr = JSONArray(json)
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val url = RepoUrl.normalize(o.optString("url")) ?: continue
                val title = o.optString("title").take(180)
                val description = o.optString("description").take(700)
                val hint = o.optString("hint").take(250)
                val v = Classifier.classify(title, description, hint)
                insert(Repo(RepoUrl.id(url), url, title, description, hint, v.platform, v.kind,
                    v.evidence, "GameArchive"))
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        prefs.edit().putBoolean("seeded_v1", true).apply()
    }
}