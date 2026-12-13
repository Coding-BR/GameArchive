use anyhow::{Context, Result};
use chrono::Utc;
use rusqlite::{Connection, OptionalExtension, params};
use serde_json::json;
use std::{
    fs,
    path::{Path, PathBuf},
};

use crate::{
    model::{Candidate, Classification, Repository},
    urls::{canonicalize_repo, stable_id},
};

#[derive(Debug, Clone)]
pub struct Database {
    root: PathBuf,
    path: PathBuf,
}

#[derive(Debug, Clone, serde::Serialize)]
pub struct SearchRow {
    pub id: String,
    pub title: String,
    pub description: String,
    pub project_types: String,
    pub platforms_origin: String,
    pub platforms_target: String,
    pub abis: String,
    pub method: String,
    pub status: String,
    pub repository_url: Option<String>,
    pub license_spdx: Option<String>,
    pub archive_state: Option<String>,
    pub score: Option<u8>,
}

impl Database {
    pub fn new(root: &Path) -> Self {
        Self {
            root: root.to_path_buf(),
            path: root.join("database").join("catalog.sqlite"),
        }
    }

    pub fn root(&self) -> &Path {
        &self.root
    }
    pub fn path(&self) -> &Path {
        &self.path
    }

    pub fn initialize(&self) -> Result<()> {
        for name in [
            "database",
            "sources",
            "repositories",
            "manifests",
            "exports",
            "logs",
            "backups",
            "quarantine",
            "tmp",
        ] {
            fs::create_dir_all(self.root.join(name))
                .with_context(|| format!("criando pasta {}", self.root.join(name).display()))?;
        }
        let conn = self.connect()?;
        conn.execute_batch(
            "PRAGMA journal_mode=WAL;
             PRAGMA foreign_keys=ON;
             CREATE TABLE IF NOT EXISTS schema_migrations(version INTEGER PRIMARY KEY, applied_at TEXT NOT NULL);
             CREATE TABLE IF NOT EXISTS sources(
                 id TEXT PRIMARY KEY, url TEXT NOT NULL, etag TEXT, last_modified TEXT, last_hash TEXT,
                 last_run_at TEXT, last_status TEXT, last_error TEXT, record_count INTEGER NOT NULL DEFAULT 0
             );
             CREATE TABLE IF NOT EXISTS source_runs(
                 id INTEGER PRIMARY KEY AUTOINCREMENT, source_id TEXT NOT NULL, started_at TEXT NOT NULL,
                 completed_at TEXT, status TEXT NOT NULL, http_status INTEGER, raw_hash TEXT,
                 snapshot_path TEXT, record_count INTEGER NOT NULL DEFAULT 0, error TEXT
             );
             CREATE TABLE IF NOT EXISTS catalog_detail_jobs(
                 source_id TEXT NOT NULL, slug TEXT NOT NULL, state TEXT NOT NULL DEFAULT 'queued',
                 attempts INTEGER NOT NULL DEFAULT 0, next_attempt_at TEXT, raw_hash TEXT,
                 snapshot_path TEXT, last_error TEXT, updated_at TEXT NOT NULL,
                 PRIMARY KEY(source_id,slug)
             );
             CREATE TABLE IF NOT EXISTS projects(
                 id TEXT PRIMARY KEY, title TEXT NOT NULL, description TEXT NOT NULL DEFAULT '',
                 project_types_json TEXT NOT NULL DEFAULT '[]', platforms_origin_json TEXT NOT NULL DEFAULT '[]',
                 platforms_target_json TEXT NOT NULL DEFAULT '[]', abis_json TEXT NOT NULL DEFAULT '[]',
                 method TEXT NOT NULL DEFAULT '', status TEXT NOT NULL DEFAULT 'unknown', updated_at TEXT NOT NULL,
                 repository_url TEXT
             );
             CREATE TABLE IF NOT EXISTS repositories(
                 id TEXT PRIMARY KEY, canonical_url TEXT NOT NULL UNIQUE, host TEXT NOT NULL, owner TEXT NOT NULL,
                 name TEXT NOT NULL, title TEXT NOT NULL, description TEXT NOT NULL DEFAULT '',
                 license_spdx TEXT, default_branch TEXT, visibility TEXT NOT NULL DEFAULT 'unknown',
                 is_fork INTEGER NOT NULL DEFAULT 0, archived INTEGER NOT NULL DEFAULT 0, stars INTEGER NOT NULL DEFAULT 0,
                 pushed_at TEXT, score INTEGER NOT NULL DEFAULT 0, categories_json TEXT NOT NULL DEFAULT '[]',
                 evidence_json TEXT NOT NULL DEFAULT '[]', state TEXT NOT NULL DEFAULT 'candidate',
                 local_path TEXT, last_checked TEXT, last_error TEXT, updated_at TEXT NOT NULL
             );
             CREATE TABLE IF NOT EXISTS project_sources(
                 project_id TEXT NOT NULL REFERENCES projects(id) ON DELETE CASCADE,
                 source_id TEXT NOT NULL, source_record_id TEXT NOT NULL, raw_hash TEXT,
                 snapshot_path TEXT, evidence_json TEXT NOT NULL DEFAULT '[]', raw_json TEXT NOT NULL DEFAULT '{}',
                 first_seen_at TEXT NOT NULL, last_seen_at TEXT NOT NULL,
                 PRIMARY KEY(project_id, source_id, source_record_id)
             );
             CREATE TABLE IF NOT EXISTS repository_aliases(
                 repository_id TEXT NOT NULL REFERENCES repositories(id) ON DELETE CASCADE,
                 alias_url TEXT NOT NULL, source_id TEXT NOT NULL, evidence TEXT NOT NULL DEFAULT '',
                 PRIMARY KEY(repository_id, alias_url)
             );
             CREATE TABLE IF NOT EXISTS snapshots(
                 id INTEGER PRIMARY KEY AUTOINCREMENT, repository_id TEXT NOT NULL, created_at TEXT NOT NULL,
                 ref_name TEXT NOT NULL, commit_sha TEXT NOT NULL, manifest_hash TEXT, fsck_status TEXT NOT NULL,
                 local_ref TEXT
             );
             CREATE TABLE IF NOT EXISTS discovery_jobs(
                 id INTEGER PRIMARY KEY AUTOINCREMENT, job_type TEXT NOT NULL, host TEXT NOT NULL DEFAULT '',
                 query TEXT NOT NULL DEFAULT '', page INTEGER NOT NULL DEFAULT 1, priority INTEGER NOT NULL DEFAULT 0,
                 state TEXT NOT NULL DEFAULT 'queued', attempts INTEGER NOT NULL DEFAULT 0,
                 next_attempt_at TEXT, lease_until TEXT, checkpoint TEXT, last_error TEXT,
                 UNIQUE(job_type, host, query, page)
             );
             CREATE TABLE IF NOT EXISTS search_cursors(
                 host TEXT NOT NULL, query TEXT NOT NULL, next_page INTEGER NOT NULL DEFAULT 1,
                 last_total INTEGER NOT NULL DEFAULT 0, last_run_at TEXT, updated_at TEXT NOT NULL,
                 PRIMARY KEY(host, query)
             );
             CREATE TABLE IF NOT EXISTS scheduler_runs(
                 task TEXT PRIMARY KEY, last_started_at TEXT, last_finished_at TEXT,
                 next_run_at TEXT, state TEXT NOT NULL DEFAULT 'ready', last_error TEXT
             );
             CREATE VIRTUAL TABLE IF NOT EXISTS projects_fts USING fts5(
                 project_id UNINDEXED, title, description, platforms, method, tokenize='unicode61 remove_diacritics 2'
             );
             INSERT OR IGNORE INTO schema_migrations(version, applied_at) VALUES(1, datetime('now'));"
        ).context("criando esquema SQLite/FTS5")?;
        let has_repository_url = {
            let mut stmt = conn.prepare("PRAGMA table_info(projects)")?;
            let columns = stmt
                .query_map([], |row| row.get::<_, String>(1))?
                .collect::<rusqlite::Result<Vec<_>>>()?;
            columns.iter().any(|column| column == "repository_url")
        };
        if !has_repository_url {
            conn.execute("ALTER TABLE projects ADD COLUMN repository_url TEXT", [])?;
        }
        conn.execute(
            "INSERT OR IGNORE INTO schema_migrations(version,applied_at) VALUES(2,datetime('now'))",
            [],
        )?;
        Ok(())
    }

    pub fn connect(&self) -> Result<Connection> {
        let conn = Connection::open(&self.path)
            .with_context(|| format!("abrindo {}", self.path.display()))?;
        conn.busy_timeout(std::time::Duration::from_secs(10))?;
        conn.execute_batch("PRAGMA foreign_keys=ON; PRAGMA journal_mode=WAL;")?;
        Ok(conn)
    }

    pub fn source_etag(&self, id: &str) -> Result<Option<String>> {
        let conn = self.connect()?;
        Ok(conn
            .query_row("SELECT etag FROM sources WHERE id=?1", [id], |r| r.get(0))
            .optional()?
            .flatten())
    }

    pub fn start_source_run(&self, id: &str, url: &str) -> Result<i64> {
        let conn = self.connect()?;
        conn.execute("INSERT INTO sources(id,url) VALUES(?1,?2) ON CONFLICT(id) DO UPDATE SET url=excluded.url", params![id,url])?;
        conn.execute(
            "INSERT INTO source_runs(source_id,started_at,status) VALUES(?1,?2,'running')",
            params![id, Utc::now().to_rfc3339()],
        )?;
        Ok(conn.last_insert_rowid())
    }

    pub fn finish_source_run(
        &self,
        run_id: i64,
        id: &str,
        status: &str,
        http_status: Option<u16>,
        etag: Option<&str>,
        hash: Option<&str>,
        snapshot: Option<&str>,
        count: usize,
        error: Option<&str>,
    ) -> Result<()> {
        let conn = self.connect()?;
        let now = Utc::now().to_rfc3339();
        conn.execute(
            "UPDATE source_runs SET completed_at=?1,status=?2,http_status=?3,raw_hash=?4,snapshot_path=?5,record_count=?6,error=?7 WHERE id=?8",
            params![now,status,http_status,hash,snapshot,count as i64,error,run_id],
        )?;
        conn.execute(
            "UPDATE sources SET etag=COALESCE(?1,etag),last_hash=COALESCE(?2,last_hash),last_run_at=?3,last_status=?4,last_error=?5,record_count=?6 WHERE id=?7",
            params![etag,hash,now,status,error,count as i64,id],
        )?;
        Ok(())
    }

    pub fn enqueue_catalog_details(&self, source_id: &str, slugs: &[String]) -> Result<usize> {
        let conn = self.connect()?;
        let mut inserted = 0;
        for slug in slugs {
            inserted+=conn.execute("INSERT OR IGNORE INTO catalog_detail_jobs(source_id,slug,state,updated_at) VALUES(?1,?2,'queued',?3)",
                params![source_id,slug,Utc::now().to_rfc3339()])?;
        }
        Ok(inserted)
    }

    pub fn pending_catalog_details(&self, source_id: &str, limit: usize) -> Result<Vec<String>> {
        let conn = self.connect()?;
        let now = Utc::now().to_rfc3339();
        let mut stmt=conn.prepare("SELECT slug FROM catalog_detail_jobs WHERE source_id=?1 AND state IN ('queued','retry') AND (next_attempt_at IS NULL OR next_attempt_at<=?2) ORDER BY updated_at,slug LIMIT ?3")?;
        Ok(stmt
            .query_map(params![source_id, now, limit as i64], |r| r.get(0))?
            .collect::<rusqlite::Result<Vec<_>>>()?)
    }

    pub fn finish_catalog_detail(
        &self,
        source_id: &str,
        slug: &str,
        state: &str,
        hash: Option<&str>,
        snapshot: Option<&str>,
        error: Option<&str>,
    ) -> Result<()> {
        let conn = self.connect()?;
        let attempts: i64 = conn.query_row(
            "SELECT attempts FROM catalog_detail_jobs WHERE source_id=?1 AND slug=?2",
            params![source_id, slug],
            |r| r.get(0),
        )?;
        let next = if state == "retry" {
            let delay = 2_i64.pow(attempts.min(8) as u32);
            Some((Utc::now() + chrono::Duration::minutes(delay)).to_rfc3339())
        } else {
            None
        };
        conn.execute("UPDATE catalog_detail_jobs SET state=?1,attempts=attempts+CASE WHEN ?1='retry' THEN 1 ELSE 0 END,next_attempt_at=?2,raw_hash=?3,snapshot_path=?4,last_error=?5,updated_at=?6 WHERE source_id=?7 AND slug=?8",
            params![state,next,hash,snapshot,error,Utc::now().to_rfc3339(),source_id,slug])?;
        Ok(())
    }

    pub fn upsert_candidate(
        &self,
        candidate: &Candidate,
        class: &Classification,
        raw_hash: Option<&str>,
        snapshot_path: Option<&str>,
    ) -> Result<()> {
        let conn = self.connect()?;
        let now = Utc::now().to_rfc3339();
        let project_key = candidate
            .repository_url
            .as_deref()
            .unwrap_or(&format!(
                "{}:{}",
                candidate.source_id, candidate.source_record_id
            ))
            .to_owned();
        let project_id = stable_id(&project_key);
        let platforms_o = serde_json::to_string(&candidate.platforms_origin)?;
        let platforms_t = serde_json::to_string(&candidate.platforms_target)?;
        let types = serde_json::to_string(&candidate.project_types)?;
        let abis = serde_json::to_string(&candidate.abis)?;
        let method = candidate.method.clone().unwrap_or_default();
        let repository_url = candidate.repository_url.as_deref();
        let status = candidate
            .status
            .clone()
            .unwrap_or_else(|| "unknown".to_owned());

        conn.execute(
            "INSERT INTO projects(id,title,description,project_types_json,platforms_origin_json,platforms_target_json,abis_json,method,status,updated_at,repository_url)
             VALUES(?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11)
             ON CONFLICT(id) DO UPDATE SET
             title=CASE WHEN excluded.title='' THEN projects.title ELSE excluded.title END,
             description=CASE WHEN excluded.description='' THEN projects.description ELSE excluded.description END,
             project_types_json=CASE WHEN excluded.project_types_json='[]' THEN projects.project_types_json ELSE excluded.project_types_json END,
             platforms_origin_json=CASE WHEN excluded.platforms_origin_json='[]' THEN projects.platforms_origin_json ELSE excluded.platforms_origin_json END,
             platforms_target_json=CASE WHEN excluded.platforms_target_json='[]' THEN projects.platforms_target_json ELSE excluded.platforms_target_json END,
             abis_json=CASE WHEN excluded.abis_json='[]' THEN projects.abis_json ELSE excluded.abis_json END,
             method=CASE WHEN excluded.method='' THEN projects.method ELSE excluded.method END,
             status=CASE WHEN excluded.status='unknown' THEN projects.status ELSE excluded.status END,
             repository_url=COALESCE(excluded.repository_url,projects.repository_url),updated_at=excluded.updated_at",
            params![project_id,candidate.title,candidate.description,types,platforms_o,platforms_t,abis,method,status,now,repository_url],
        )?;
        let platforms_index = format!(
            "{} {}",
            candidate.platforms_origin.join(" "),
            candidate.platforms_target.join(" ")
        );
        conn.execute(
            "DELETE FROM projects_fts WHERE project_id=?1",
            [&project_id],
        )?;
        conn.execute("INSERT INTO projects_fts(project_id,title,description,platforms,method) VALUES(?1,?2,?3,?4,?5)",
            params![project_id,candidate.title,candidate.description,platforms_index,method])?;

        let raw = serde_json::to_string(&candidate.raw)?;
        let evidence = serde_json::to_string(&class.evidence)?;
        conn.execute(
            "INSERT INTO project_sources(project_id,source_id,source_record_id,raw_hash,snapshot_path,evidence_json,raw_json,first_seen_at,last_seen_at)
             VALUES(?1,?2,?3,?4,?5,?6,?7,?8,?8)
             ON CONFLICT(project_id,source_id,source_record_id) DO UPDATE SET raw_hash=excluded.raw_hash,snapshot_path=excluded.snapshot_path,evidence_json=excluded.evidence_json,raw_json=excluded.raw_json,last_seen_at=excluded.last_seen_at",
            params![project_id,candidate.source_id,candidate.source_record_id,raw_hash,snapshot_path,evidence,raw,now],
        )?;

        if let Some(repo_url) = &candidate.repository_url {
            if let Ok(parsed) = canonicalize_repo(repo_url) {
                let repo_id = stable_id(&parsed.canonical_url);
                let license = candidate.license_hint.as_deref();
                let cats = serde_json::to_string(&class.categories)?;
                conn.execute(
                    "INSERT INTO repositories(id,canonical_url,host,owner,name,title,description,license_spdx,score,categories_json,evidence_json,state,updated_at)
                     VALUES(?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,'candidate',?12)
                     ON CONFLICT(canonical_url) DO UPDATE SET
                     title=CASE WHEN excluded.title='' THEN repositories.title ELSE excluded.title END,
                     description=CASE WHEN excluded.description='' THEN repositories.description ELSE excluded.description END,
                     license_spdx=COALESCE(repositories.license_spdx,excluded.license_spdx),
                     score=MAX(repositories.score,excluded.score),categories_json=excluded.categories_json,
                     evidence_json=excluded.evidence_json,updated_at=excluded.updated_at",
                    params![repo_id,parsed.canonical_url,parsed.host,parsed.owner,parsed.name,candidate.title,candidate.description,license,class.score,cats,evidence,now],
                )?;
                conn.execute("INSERT OR IGNORE INTO repository_aliases(repository_id,alias_url,source_id,evidence) VALUES(?1,?2,?3,'catalog reference')",
                    params![repo_id,repo_url,candidate.source_id])?;
            }
        }
        Ok(())
    }

    pub fn upsert_search_hit(
        &self,
        hit: &crate::model::SearchHit,
        class: &Classification,
    ) -> Result<()> {
        let candidate = Candidate {
            source_id: format!("search-{}", hit.host),
            source_record_id: hit.canonical_url.clone(),
            title: if hit.title.is_empty() {
                hit.name.clone()
            } else {
                hit.title.clone()
            },
            repository_url: Some(hit.canonical_url.clone()),
            description: hit.description.clone(),
            license_hint: hit.license_hint.clone(),
            project_types: class.categories.clone(),
            platforms_origin: vec![],
            platforms_target: vec![],
            abis: vec![],
            method: None,
            status: None,
            topics: hit.topics.clone(),
            language: hit.language.clone(),
            trusted_source: false,
            raw: hit.raw.clone(),
        };
        self.upsert_candidate(&candidate, class, None, None)
    }

    pub fn repositories(&self, state: Option<&str>, limit: usize) -> Result<Vec<Repository>> {
        let conn = self.connect()?;
        let mut stmt = conn.prepare(
            "SELECT id,canonical_url,host,owner,name,title,description,license_spdx,default_branch,visibility,is_fork,archived,stars,pushed_at,score,categories_json,evidence_json,state,local_path,last_checked,last_error
             FROM repositories WHERE (?1 IS NULL OR state=?1) ORDER BY score DESC,stars DESC LIMIT ?2"
        )?;
        let rows = stmt.query_map(params![state, limit as i64], |r| {
            let cats: String = r.get(15)?;
            let evidence: String = r.get(16)?;
            Ok(Repository {
                id: r.get(0)?,
                canonical_url: r.get(1)?,
                host: r.get(2)?,
                owner: r.get(3)?,
                name: r.get(4)?,
                title: r.get(5)?,
                description: r.get(6)?,
                license_spdx: r.get(7)?,
                default_branch: r.get(8)?,
                visibility: r.get(9)?,
                is_fork: r.get::<_, i64>(10)? != 0,
                archived: r.get::<_, i64>(11)? != 0,
                stars: r.get::<_, i64>(12)? as u64,
                pushed_at: r.get(13)?,
                score: r.get::<_, i64>(14)? as u8,
                categories: serde_json::from_str(&cats).unwrap_or_default(),
                evidence: serde_json::from_str(&evidence).unwrap_or_default(),
                state: r.get(17)?,
                local_path: r.get(18)?,
                last_checked: r.get(19)?,
                last_error: r.get(20)?,
            })
        })?;
        Ok(rows.collect::<rusqlite::Result<Vec<_>>>()?)
    }

    pub fn repositories_to_archive(&self, limit: usize) -> Result<Vec<Repository>> {
        let each = (limit / 3).max(1);
        let mut rows = self.repositories(Some("candidate"), each)?;
        rows.extend(self.repositories(Some("metadata_only"), each)?);
        rows.extend(self.repositories(Some("retry"), each)?);
        rows.sort_by(|a, b| b.score.cmp(&a.score).then_with(|| b.stars.cmp(&a.stars)));
        rows.truncate(limit);
        Ok(rows)
    }

    pub fn reset_interrupted_downloads(&self) -> Result<usize> {
        let conn = self.connect()?;
        Ok(conn.execute(
            "UPDATE repositories SET state='retry',last_error='download interrupted by a previous process',updated_at=?1 WHERE state='downloading'",
            params![Utc::now().to_rfc3339()],
        )?)
    }

    pub fn repository_by_id(&self, id: &str) -> Result<Option<Repository>> {
        Ok(self
            .repositories(None, usize::MAX)?
            .into_iter()
            .find(|r| r.id == id))
    }

    pub fn update_repository_metadata(
        &self,
        id: &str,
        metadata: &crate::model::ProviderMetadata,
    ) -> Result<()> {
        let conn = self.connect()?;
        conn.execute(
            "UPDATE repositories SET canonical_url=?1,host=?2,owner=?3,name=?4,license_spdx=?5,default_branch=?6,visibility=?7,is_fork=?8,archived=?9,stars=?10,pushed_at=?11,last_checked=?12,last_error=NULL,updated_at=?12 WHERE id=?13",
            params![metadata.canonical_url,metadata.host,metadata.owner,metadata.name,metadata.license_spdx,metadata.default_branch,
                if metadata.is_public {"public"} else {"private"},metadata.is_fork as i64,metadata.archived as i64,metadata.stars as i64,
                metadata.pushed_at, Utc::now().to_rfc3339(),id],
        )?;
        Ok(())
    }

    pub fn update_repository_classification(
        &self,
        id: &str,
        score: u8,
        evidence: &[String],
    ) -> Result<()> {
        let conn = self.connect()?;
        conn.execute(
            "UPDATE repositories SET score=?1,evidence_json=?2,updated_at=?3 WHERE id=?4",
            params![
                score,
                serde_json::to_string(evidence)?,
                Utc::now().to_rfc3339(),
                id
            ],
        )?;
        Ok(())
    }

    pub fn set_repository_state(
        &self,
        id: &str,
        state: &str,
        local_path: Option<&str>,
        error: Option<&str>,
    ) -> Result<()> {
        let conn = self.connect()?;
        conn.execute("UPDATE repositories SET state=?1,local_path=COALESCE(?2,local_path),last_error=?3,last_checked=?4,updated_at=?4 WHERE id=?5",
            params![state,local_path,error,Utc::now().to_rfc3339(),id])?;
        Ok(())
    }

    pub fn record_snapshot(
        &self,
        repository_id: &str,
        ref_name: &str,
        sha: &str,
        manifest_hash: &str,
        fsck_status: &str,
        local_ref: Option<&str>,
    ) -> Result<()> {
        let conn = self.connect()?;
        conn.execute("INSERT INTO snapshots(repository_id,created_at,ref_name,commit_sha,manifest_hash,fsck_status,local_ref) VALUES(?1,?2,?3,?4,?5,?6,?7)",
            params![repository_id,Utc::now().to_rfc3339(),ref_name,sha,manifest_hash,fsck_status,local_ref])?;
        Ok(())
    }

    pub fn search_projects(
        &self,
        query: Option<&str>,
        platform: Option<&str>,
        project_type: Option<&str>,
        limit: usize,
    ) -> Result<Vec<SearchRow>> {
        let conn = self.connect()?;
        let fts_query = query
            .map(|q| {
                q.split_whitespace()
                    .map(|word| {
                        word.chars()
                            .filter(|c| c.is_alphanumeric())
                            .collect::<String>()
                    })
                    .filter(|word| !word.is_empty())
                    .map(|word| format!("{word}*"))
                    .collect::<Vec<_>>()
                    .join(" ")
            })
            .filter(|query| !query.is_empty());
        let mut stmt = conn.prepare(
            "SELECT p.id,p.title,p.description,p.project_types_json,p.platforms_origin_json,p.platforms_target_json,p.abis_json,p.method,p.status,COALESCE(r.canonical_url,p.repository_url),r.license_spdx,r.state,r.score
             FROM projects p
             LEFT JOIN repositories r ON r.id=p.id
             WHERE (?1 IS NULL OR p.id IN (SELECT project_id FROM projects_fts WHERE projects_fts MATCH ?1))
               AND (?2 IS NULL OR lower(p.platforms_origin_json || p.platforms_target_json) LIKE '%' || lower(?2) || '%')
               AND (?3 IS NULL OR lower(p.project_types_json) LIKE '%' || lower(?3) || '%')
             ORDER BY COALESCE(r.score,0) DESC,p.title COLLATE NOCASE LIMIT ?4"
        )?;
        let rows = stmt.query_map(
            params![fts_query, platform, project_type, limit as i64],
            |r| {
                Ok(SearchRow {
                    id: r.get(0)?,
                    title: r.get(1)?,
                    description: r.get(2)?,
                    project_types: r.get(3)?,
                    platforms_origin: r.get(4)?,
                    platforms_target: r.get(5)?,
                    abis: r.get(6)?,
                    method: r.get(7)?,
                    status: r.get(8)?,
                    repository_url: r.get(9)?,
                    license_spdx: r.get(10)?,
                    archive_state: r.get(11)?,
                    score: r.get::<_, Option<i64>>(12)?.map(|n| n as u8),
                })
            },
        )?;
        Ok(rows.collect::<rusqlite::Result<Vec<_>>>()?)
    }

    pub fn report_json(&self) -> Result<serde_json::Value> {
        let conn = self.connect()?;
        let projects: i64 = conn.query_row("SELECT COUNT(*) FROM projects", [], |r| r.get(0))?;
        let repositories: i64 =
            conn.query_row("SELECT COUNT(*) FROM repositories", [], |r| r.get(0))?;
        let sources: i64 = conn.query_row("SELECT COUNT(*) FROM sources", [], |r| r.get(0))?;
        let source_runs: i64 =
            conn.query_row("SELECT COUNT(*) FROM source_runs", [], |r| r.get(0))?;
        let mut stmt =
            conn.prepare("SELECT state,COUNT(*) FROM repositories GROUP BY state ORDER BY state")?;
        let states = stmt
            .query_map([], |r| Ok((r.get::<_, String>(0)?, r.get::<_, i64>(1)?)))?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        let mut failed=conn.prepare("SELECT id,last_run_at,last_error FROM sources WHERE last_status='error' ORDER BY last_run_at DESC LIMIT 25")?;
        let failures=failed.query_map([],|r|Ok(json!({"source":r.get::<_,String>(0)?,"at":r.get::<_,Option<String>>(1)?,"error":r.get::<_,Option<String>>(2)?})))?.collect::<rusqlite::Result<Vec<_>>>()?;
        Ok(
            json!({"generated_at":Utc::now().to_rfc3339(),"database":self.path,"projects":projects,"repositories":repositories,"sources":sources,"source_runs":source_runs,"repositories_by_state":states,"recent_source_failures":failures}),
        )
    }

    pub fn get_cursor(&self, host: &str, query: &str) -> Result<usize> {
        let conn = self.connect()?;
        Ok(conn
            .query_row(
                "SELECT next_page FROM search_cursors WHERE host=?1 AND query=?2",
                params![host, query],
                |r| r.get::<_, i64>(0),
            )
            .optional()?
            .unwrap_or(1) as usize)
    }

    pub fn cursor_last_run(&self, host: &str, query: &str) -> Result<Option<String>> {
        let conn = self.connect()?;
        Ok(conn
            .query_row(
                "SELECT last_run_at FROM search_cursors WHERE host=?1 AND query=?2",
                params![host, query],
                |r| r.get(0),
            )
            .optional()?
            .flatten())
    }

    pub fn task_last_run(&self, task: &str) -> Result<Option<String>> {
        let conn = self.connect()?;
        Ok(conn
            .query_row(
                "SELECT last_finished_at FROM scheduler_runs WHERE task=?1",
                [task],
                |r| r.get(0),
            )
            .optional()?
            .flatten())
    }

    pub fn set_cursor(&self, host: &str, query: &str, next_page: usize, total: u64) -> Result<()> {
        let conn = self.connect()?;
        conn.execute("INSERT INTO search_cursors(host,query,next_page,last_total,last_run_at,updated_at) VALUES(?1,?2,?3,?4,?5,?5) ON CONFLICT(host,query) DO UPDATE SET next_page=excluded.next_page,last_total=excluded.last_total,last_run_at=excluded.last_run_at,updated_at=excluded.updated_at",
            params![host,query,next_page as i64,total as i64,Utc::now().to_rfc3339()])?;
        Ok(())
    }

    pub fn is_paused(&self) -> Result<bool> {
        let conn = self.connect()?;
        Ok(conn
            .query_row(
                "SELECT state FROM scheduler_runs WHERE task='daemon' LIMIT 1",
                [],
                |r| r.get::<_, String>(0),
            )
            .optional()?
            .as_deref()
            == Some("paused"))
    }

    pub fn set_paused(&self, paused: bool) -> Result<()> {
        let conn = self.connect()?;
        let state = if paused { "paused" } else { "ready" };
        conn.execute("INSERT INTO scheduler_runs(task,state,last_finished_at) VALUES('daemon',?1,?2) ON CONFLICT(task) DO UPDATE SET state=excluded.state,last_finished_at=excluded.last_finished_at",
            params![state,Utc::now().to_rfc3339()])?;
        Ok(())
    }

    pub fn due_tasks(
        &self,
        intervals: &std::collections::BTreeMap<String, u64>,
    ) -> Result<Vec<String>> {
        let conn = self.connect()?;
        let mut due = Vec::new();
        for (task, minutes) in intervals {
            let last: Option<String> = conn
                .query_row(
                    "SELECT last_finished_at FROM scheduler_runs WHERE task=?1",
                    [task],
                    |r| r.get(0),
                )
                .optional()?
                .flatten();
            let should_run = match last {
                None => true,
                Some(s) => chrono::DateTime::parse_from_rfc3339(&s)
                    .map(|d| Utc::now().signed_duration_since(d).num_minutes() >= *minutes as i64)
                    .unwrap_or(true),
            };
            if should_run {
                due.push(task.clone());
            }
        }
        Ok(due)
    }

    pub fn mark_task_finished(&self, task: &str, error: Option<&str>) -> Result<()> {
        let conn = self.connect()?;
        conn.execute("INSERT INTO scheduler_runs(task,state,last_started_at,last_finished_at,last_error) VALUES(?1,'ready',?2,?2,?3) ON CONFLICT(task) DO UPDATE SET state='ready',last_started_at=excluded.last_started_at,last_finished_at=excluded.last_finished_at,last_error=excluded.last_error",
            params![task,Utc::now().to_rfc3339(),error])?;
        Ok(())
    }
}
