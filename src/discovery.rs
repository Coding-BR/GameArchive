use anyhow::{Context, Result, bail};
use reqwest::{
    Client, Response,
    header::{ACCEPT, ETAG, IF_NONE_MATCH, USER_AGENT},
};
use serde_json::Value;
use sha2::{Digest, Sha256};
use std::{collections::HashMap, fs, path::Path, time::Duration};
use url::Url;

use crate::{
    classifier::classify,
    config::{CatalogConfig, Config},
    database::Database,
    model::Candidate,
    providers::Providers,
    search,
    urls::{canonicalize_repo, safe_repo_path_segment},
};

#[derive(Debug, Default)]
pub struct DiscoverySummary {
    pub sources_ok: usize,
    pub sources_skipped: usize,
    pub source_errors: usize,
    pub records_seen: usize,
    pub repositories_seen: usize,
    pub detail_requests: usize,
    pub detail_records: usize,
    pub forge_pages: usize,
    pub errors: Vec<String>,
}

pub async fn discover_all(
    config: &Config,
    config_path: &Path,
    db: &Database,
    providers: &Providers,
    include_search: bool,
) -> Result<DiscoverySummary> {
    db.initialize()?;
    let client = catalog_client(config)?;
    let mut summary = DiscoverySummary::default();
    for source in &config.catalogs {
        match discover_catalog(source, config, db, &client).await {
            Ok((records, skipped)) => {
                if skipped {
                    summary.sources_skipped += 1;
                } else {
                    summary.sources_ok += 1;
                }
                summary.records_seen += records;
            }
            Err(err) => {
                summary.source_errors += 1;
                let msg = format!("{}: {err:#}", source.id);
                tracing::warn!("{msg}");
                summary.errors.push(msg);
            }
        }
    }
    if config.catalogs.iter().any(|s| s.id == "unbaked-games") {
        match drain_unbaked_details(config, db, &client).await {
            Ok((requests, records)) => {
                summary.detail_requests = requests;
                summary.detail_records = records;
            }
            Err(e) => {
                let msg = format!("unbaked detail queue: {e:#}");
                tracing::warn!("{msg}");
                summary.errors.push(msg);
            }
        }
    }
    if include_search {
        match search::discover_queries(config, db, providers).await {
            Ok(s) => {
                summary.forge_pages = s.pages;
                summary.repositories_seen += s.repositories;
            }
            Err(e) => {
                let msg = format!("provider search: {e:#}");
                tracing::warn!("{msg}");
                summary.errors.push(msg);
            }
        }
    }
    let _ = config_path;
    Ok(summary)
}

fn catalog_client(config: &Config) -> Result<Client> {
    Client::builder()
        .timeout(Duration::from_secs(config.general.http_timeout_seconds))
        .user_agent(&config.general.user_agent)
        .redirect(reqwest::redirect::Policy::custom(|attempt| {
            if attempt.previous().len() >= 5 {
                return attempt.stop();
            }
            match attempt
                .url()
                .host_str()
                .map(str::to_ascii_lowercase)
                .as_deref()
            {
                Some(
                    "unbaked.games"
                    | "raw.githubusercontent.com"
                    | "openportsgames.com"
                    | "github.com"
                    | "api.github.com",
                ) => attempt.follow(),
                _ => attempt.stop(),
            }
        }))
        .build()
        .context("criando cliente HTTP para catálogos")
}

async fn discover_catalog(
    source: &CatalogConfig,
    config: &Config,
    db: &Database,
    client: &Client,
) -> Result<(usize, bool)> {
    let url = Url::parse(&source.url).with_context(|| format!("URL inválida em {}", source.id))?;
    if url.scheme() != "https"
        || !matches!(
            url.host_str().unwrap_or(""),
            "unbaked.games"
                | "raw.githubusercontent.com"
                | "openportsgames.com"
                | "github.com"
                | "api.github.com"
        )
    {
        bail!("host/protocolo de catálogo não permitido: {}", source.url);
    }
    if source.kind != "json" {
        bail!("tipo de catálogo não suportado: {}", source.kind);
    }
    let run_id = db.start_source_run(&source.id, &source.url)?;
    let cached_etag = db.source_etag(&source.id)?;
    let response =
        match send_catalog_request(client, config, &source.url, cached_etag.as_deref()).await {
            Ok(r) => r,
            Err(e) => {
                let _ = db.finish_source_run(
                    run_id,
                    &source.id,
                    "error",
                    None,
                    None,
                    None,
                    None,
                    0,
                    Some(&e.to_string()),
                );
                return Err(e).with_context(|| format!("baixando {}", source.url));
            }
        };
    if response.status() == reqwest::StatusCode::NOT_MODIFIED {
        db.finish_source_run(
            run_id,
            &source.id,
            "not_modified",
            Some(304),
            None,
            None,
            None,
            0,
            None,
        )?;
        return Ok((0, true));
    }
    if !response.status().is_success() {
        let status = response.status();
        let msg = format!("HTTP {status}");
        db.finish_source_run(
            run_id,
            &source.id,
            "error",
            Some(status.as_u16()),
            None,
            None,
            None,
            0,
            Some(&msg),
        )?;
        bail!("{} retornou {status}", source.url);
    }
    let etag = response
        .headers()
        .get(ETAG)
        .and_then(|v| v.to_str().ok())
        .map(str::to_owned);
    let bytes = response.bytes().await?;
    let hash = format!("{:x}", Sha256::digest(&bytes));
    let root = db
        .root()
        .join("sources")
        .join(safe_repo_path_segment(&source.id));
    fs::create_dir_all(&root)?;
    let snapshot = root.join(format!("{hash}.json"));
    if !snapshot.exists() {
        fs::write(&snapshot, &bytes)?;
    }
    let value: Value = serde_json::from_slice(&bytes)
        .with_context(|| format!("JSON inválido em {}", source.id))?;
    if source.id == "unbaked-games" {
        let slugs = unbaked_slugs(&value);
        let added = db.enqueue_catalog_details(&source.id, &slugs)?;
        tracing::info!(
            slugs = slugs.len(),
            new_jobs = added,
            "detalhes de jogos enfileirados"
        );
    }
    let mut candidates = extract_candidates(source, &value);
    let candidate_count = candidates.len();
    let count = source_record_count(&value, candidate_count);
    let mut repo_count = 0;
    for candidate in candidates.drain(..) {
        let class = classify(
            &candidate.title,
            &candidate.description,
            &candidate.topics,
            candidate.language.as_deref(),
            source.trusted,
            candidate.license_hint.as_deref(),
            candidate.repository_url.is_some(),
        );
        if candidate.repository_url.is_some() {
            repo_count += 1;
        }
        db.upsert_candidate(
            &candidate,
            &class,
            Some(&hash),
            Some(&snapshot.to_string_lossy()),
        )?;
    }
    db.finish_source_run(
        run_id,
        &source.id,
        "success",
        Some(200),
        etag.as_deref(),
        Some(&hash),
        Some(&snapshot.to_string_lossy()),
        count,
        None,
    )?;
    tracing::info!(source=%source.id,records=count,repo_candidates=repo_count,hash=%hash,"catálogo importado");
    let _ = config;
    Ok((count, false))
}

async fn send_catalog_request(
    client: &Client,
    config: &Config,
    source_url: &str,
    etag: Option<&str>,
) -> Result<Response> {
    let mut request = client
        .get(source_url)
        .header(USER_AGENT, &config.general.user_agent)
        .header(ACCEPT, "application/json");
    if let Some(etag) = etag {
        request = request.header(IF_NONE_MATCH, etag);
    }
    match request.send().await {
        Ok(response) => Ok(response),
        Err(raw_error) => {
            let Some(api_url) = github_contents_api_url(source_url) else {
                return Err(raw_error.into());
            };
            tracing::warn!(%source_url, "raw.githubusercontent.com indisponível; usando fallback da API do GitHub");
            let mut fallback = client
                .get(api_url)
                .header(USER_AGENT, &config.general.user_agent)
                .header(ACCEPT, "application/vnd.github.raw+json")
                .header("X-GitHub-Api-Version", "2022-11-28");
            if let Some(etag) = etag {
                fallback = fallback.header(IF_NONE_MATCH, etag);
            }
            if let Some(token_env) = &config.providers.github.token_env {
                if let Ok(token) = std::env::var(token_env) {
                    if !token.trim().is_empty() {
                        fallback = fallback.bearer_auth(token);
                    }
                }
            }
            fallback.send().await.map_err(|api_error| {
                anyhow::anyhow!(
                    "raw.githubusercontent.com falhou ({raw_error}); fallback da API do GitHub também falhou ({api_error})"
                )
            })
        }
    }
}

fn github_contents_api_url(raw_url: &str) -> Option<Url> {
    let raw = Url::parse(raw_url).ok()?;
    if raw.scheme() != "https" || raw.host_str()? != "raw.githubusercontent.com" {
        return None;
    }
    let parts = raw
        .path_segments()?
        .filter(|segment| !segment.is_empty())
        .collect::<Vec<_>>();
    if parts.len() < 4 {
        return None;
    }
    let mut api = Url::parse("https://api.github.com/").ok()?;
    {
        let mut path = api.path_segments_mut().ok()?;
        path.pop_if_empty();
        path.push("repos")
            .push(parts[0])
            .push(parts[1])
            .push("contents");
        for segment in &parts[3..] {
            path.push(segment);
        }
    }
    api.query_pairs_mut().append_pair("ref", parts[2]);
    Some(api)
}

fn source_record_count(value: &Value, fallback: usize) -> usize {
    if let Some(count) = value.get("count").and_then(Value::as_u64) {
        return count as usize;
    }
    for key in [
        "games", "entries", "ports", "projects", "data", "items", "weeks",
    ] {
        if let Some(array) = value.get(key).and_then(Value::as_array) {
            return array.len();
        }
    }
    value.as_array().map(Vec::len).unwrap_or(fallback)
}

fn unbaked_slugs(value: &Value) -> Vec<String> {
    let records = value
        .get("games")
        .and_then(Value::as_array)
        .or_else(|| value.as_array());
    let mut slugs = records
        .into_iter()
        .flatten()
        .filter_map(|v| v.get("slug").and_then(Value::as_str))
        .filter(|s| {
            !s.is_empty()
                && s.len() <= 160
                && s.chars()
                    .all(|c| c.is_ascii_alphanumeric() || matches!(c, '-' | '_'))
        })
        .map(str::to_owned)
        .collect::<Vec<_>>();
    slugs.sort();
    slugs.dedup();
    slugs
}

async fn drain_unbaked_details(
    config: &Config,
    db: &Database,
    client: &Client,
) -> Result<(usize, usize)> {
    let source = CatalogConfig {
        id: "unbaked-games".into(),
        url: "https://unbaked.games/api/games.json".into(),
        kind: "json".into(),
        trusted: true,
    };
    let pending =
        db.pending_catalog_details(&source.id, config.general.catalog_detail_budget_per_cycle)?;
    let total = pending.len();
    let mut records = 0;
    for slug in pending {
        let mut url = Url::parse("https://unbaked.games/api/games/")?;
        url.path_segments_mut()
            .map_err(|_| anyhow::anyhow!("URL base inválida"))?
            .push(&format!("{slug}.json"));
        let result = client
            .get(url)
            .header("Accept", "application/json")
            .send()
            .await;
        let response = match result {
            Ok(r) => r,
            Err(e) => {
                db.finish_catalog_detail(
                    &source.id,
                    &slug,
                    "retry",
                    None,
                    None,
                    Some(&e.to_string()),
                )?;
                continue;
            }
        };
        if response.status() == reqwest::StatusCode::NOT_FOUND {
            db.finish_catalog_detail(&source.id, &slug, "missing", None, None, Some("HTTP 404"))?;
            continue;
        }
        if !response.status().is_success() {
            let error = format!("HTTP {}", response.status());
            db.finish_catalog_detail(&source.id, &slug, "retry", None, None, Some(&error))?;
            continue;
        }
        let bytes = response.bytes().await?;
        let hash = format!("{:x}", Sha256::digest(&bytes));
        let dir = db
            .root()
            .join("sources")
            .join("unbaked-games")
            .join("details");
        fs::create_dir_all(&dir)?;
        let snapshot = dir.join(format!("{hash}.json"));
        if !snapshot.exists() {
            fs::write(&snapshot, &bytes)?;
        }
        let value: Value = match serde_json::from_slice(&bytes) {
            Ok(v) => v,
            Err(e) => {
                db.finish_catalog_detail(
                    &source.id,
                    &slug,
                    "retry",
                    Some(&hash),
                    Some(&snapshot.to_string_lossy()),
                    Some(&e.to_string()),
                )?;
                continue;
            }
        };
        let mut candidates = extract_candidates(&source, &value);
        for candidate in &mut candidates {
            candidate.source_record_id = format!(
                "detail/{slug}{}",
                candidate.source_record_id.trim_start_matches('$')
            );
            let class = classify(
                &candidate.title,
                &candidate.description,
                &candidate.topics,
                candidate.language.as_deref(),
                true,
                candidate.license_hint.as_deref(),
                candidate.repository_url.is_some(),
            );
            db.upsert_candidate(
                candidate,
                &class,
                Some(&hash),
                Some(&snapshot.to_string_lossy()),
            )?;
        }
        records += candidates.len();
        db.finish_catalog_detail(
            &source.id,
            &slug,
            "complete",
            Some(&hash),
            Some(&snapshot.to_string_lossy()),
            None,
        )?;
        tokio::time::sleep(Duration::from_millis(250)).await;
    }
    Ok((total, records))
}

fn extract_candidates(source: &CatalogConfig, value: &Value) -> Vec<Candidate> {
    let mut out = HashMap::<String, Candidate>::new();
    walk_json(value, source, "$", None, &mut out, 0);
    out.into_values().collect()
}

fn walk_json(
    value: &Value,
    source: &CatalogConfig,
    path: &str,
    inherited_title: Option<&str>,
    out: &mut HashMap<String, Candidate>,
    depth: usize,
) {
    if depth > 40 {
        return;
    }
    match value {
        Value::Object(map) => {
            let local_title = find_string(
                map,
                &[
                    "title",
                    "originalTitle",
                    "game",
                    "project",
                    "name",
                    "slug",
                    "id",
                ],
            )
            .filter(|s| !s.trim().is_empty())
            .or(inherited_title.map(str::to_owned));
            if let Some(repo_url) = find_repository_url(map, path) {
                let parsed = canonicalize_repo(&repo_url).ok();
                let repo_key = parsed
                    .as_ref()
                    .map(|r| r.canonical_url.clone())
                    .unwrap_or_else(|| repo_url.clone());
                let fallback_name = parsed
                    .as_ref()
                    .map(|r| r.name.clone())
                    .or_else(|| {
                        repo_url
                            .rsplit('/')
                            .next()
                            .map(|s| s.trim_end_matches(".git").to_owned())
                    })
                    .unwrap_or_else(|| "project".to_owned());
                let title = local_title.clone().unwrap_or_else(|| fallback_name.clone());
                let description = find_string(
                    map,
                    &["description", "summary", "about", "notes", "synopsis"],
                )
                .unwrap_or_default();
                let license_hint = find_license(map);
                let topics = find_string_array(map, &["tags", "topics", "categories", "platforms"]);
                let platform_values = find_string_array(
                    map,
                    &[
                        "platforms",
                        "platform",
                        "sourcePlatform",
                        "originalPlatform",
                        "originPlatform",
                    ],
                );
                let target_values = find_string_array(
                    map,
                    &[
                        "targetPlatforms",
                        "targetPlatform",
                        "android",
                        "destination",
                    ],
                );
                let abis = find_string_array(map, &["abis", "abi"]);
                let project_types =
                    find_string_array(map, &["type", "category", "portType", "kind", "method"]);
                let method = find_string(map, &["method", "methods", "portType", "implementation"]);
                let status = find_string(map, &["status", "progress"]);
                let candidate = Candidate {
                    source_id: source.id.clone(),
                    source_record_id: path.to_owned(),
                    title,
                    repository_url: Some(repo_key.clone()),
                    description,
                    license_hint,
                    project_types,
                    platforms_origin: platform_values,
                    platforms_target: target_values,
                    abis,
                    method,
                    status,
                    topics,
                    language: None,
                    trusted_source: source.trusted,
                    raw: value.clone(),
                };
                match out.get_mut(&repo_key) {
                    Some(existing) => {
                        if existing.description.is_empty() {
                            existing.description = candidate.description;
                        }
                        if existing.title == fallback_name && candidate.title != fallback_name {
                            existing.title = candidate.title;
                        }
                        existing.trusted_source |= candidate.trusted_source;
                    }
                    None => {
                        out.insert(repo_key, candidate);
                    }
                }
            }
            for (key, child) in map {
                walk_json(
                    child,
                    source,
                    &format!("{path}/{key}"),
                    local_title.as_deref(),
                    out,
                    depth + 1,
                );
            }
        }
        Value::Array(items) => {
            for (index, child) in items.iter().enumerate() {
                walk_json(
                    child,
                    source,
                    &format!("{path}/{index}"),
                    inherited_title,
                    out,
                    depth + 1,
                );
            }
        }
        _ => {}
    }
}

fn find_string(map: &serde_json::Map<String, Value>, keys: &[&str]) -> Option<String> {
    for key in keys {
        if let Some(v) = map.get(*key) {
            if let Some(s) = v.as_str() {
                return Some(s.trim().to_owned());
            }
            if let Some(arr) = v.as_array() {
                let strings = arr.iter().filter_map(Value::as_str).collect::<Vec<_>>();
                if !strings.is_empty() {
                    return Some(strings.join(", "));
                }
            }
        }
    }
    None
}

fn find_string_array(map: &serde_json::Map<String, Value>, keys: &[&str]) -> Vec<String> {
    let mut out = Vec::new();
    for key in keys {
        if let Some(v) = map.get(*key) {
            match v {
                Value::String(s) => out.push(s.clone()),
                Value::Array(a) => {
                    out.extend(a.iter().filter_map(|x| x.as_str().map(str::to_owned)))
                }
                Value::Object(o) => {
                    for k in ["supported", "abis", "platforms", "minAndroid"] {
                        if let Some(x) = o.get(k) {
                            if let Some(s) = x.as_str() {
                                out.push(s.to_owned());
                            } else if let Some(a) = x.as_array() {
                                out.extend(a.iter().filter_map(|y| y.as_str().map(str::to_owned)));
                            }
                        }
                    }
                }
                _ => {}
            }
        }
    }
    out.sort();
    out.dedup();
    out
}

fn find_license(map: &serde_json::Map<String, Value>) -> Option<String> {
    for key in ["license_spdx", "licenseSPDX", "license"] {
        let Some(v) = map.get(key) else {
            continue;
        };
        if let Some(s) = v.as_str() {
            return Some(s.to_owned());
        }
        if let Some(obj) = v.as_object() {
            for field in ["spdx_id", "spdx", "key", "name", "id"] {
                if let Some(s) = obj.get(field).and_then(Value::as_str) {
                    return Some(s.to_owned());
                }
            }
        }
    }
    None
}

fn find_repository_url(map: &serde_json::Map<String, Value>, path: &str) -> Option<String> {
    for key in [
        "repo",
        "repository",
        "repo_url",
        "repository_url",
        "git",
        "source",
        "sources",
    ] {
        let Some(value) = map.get(key) else {
            continue;
        };
        if let Some(url) = value.as_str() {
            if is_repository_reference(url) {
                return Some(url.to_owned());
            }
        }
        if let Some(values) = value.as_array() {
            for url in values.iter().filter_map(Value::as_str) {
                if is_repository_reference(url) {
                    return Some(url.to_owned());
                }
            }
        }
        if let Some(object) = value.as_object() {
            for nested in ["url", "html_url", "repository", "repo"] {
                if let Some(url) = object.get(nested).and_then(Value::as_str) {
                    if is_repository_reference(url) {
                        return Some(url.to_owned());
                    }
                }
            }
        }
    }
    if let Some(links) = map.get("links").and_then(Value::as_object) {
        for key in [
            "repo",
            "repository",
            "source",
            "github",
            "gitlab",
            "codeberg",
        ] {
            if let Some(url) = links.get(key).and_then(Value::as_str) {
                if is_repository_reference(url) {
                    return Some(url.to_owned());
                }
            }
        }
    }
    let project_record = path.split('/').any(|part| part == "projects")
        || (map.contains_key("toolchain")
            && (map.contains_key("methods") || map.contains_key("method")));
    if project_record {
        if let Some(url) = map.get("url").and_then(Value::as_str) {
            if is_repository_reference(url) {
                return Some(url.to_owned());
            }
        }
    }
    None
}

fn is_repository_reference(value: &str) -> bool {
    if canonicalize_repo(value).is_ok() {
        return true;
    }
    let Ok(url) = url::Url::parse(value.trim()) else {
        return false;
    };
    url.scheme() == "https"
        && url.username().is_empty()
        && url.password().is_none()
        && url.host_str().is_some()
        && url
            .path_segments()
            .map(|parts| parts.filter(|p| !p.is_empty()).count() >= 2)
            .unwrap_or(false)
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn extracts_nested_catalog_repository_and_keeps_context() {
        let source = CatalogConfig {
            id: "fixture".into(),
            url: "https://example.invalid/data.json".into(),
            kind: "json".into(),
            trusted: true,
        };
        let value = json!({"games":[{"title":"Example Game","platforms":["PS2"],"projects":[{"name":"Example Port","repository":"https://github.com/example/game-port","description":"Android source port"}]}]});
        let found = extract_candidates(&source, &value);
        assert_eq!(found.len(), 1);
        assert!(found[0].title.contains("Example"));
        assert_eq!(
            found[0].repository_url.as_deref(),
            Some("https://github.com/example/game-port")
        );
    }

    #[test]
    fn preserves_external_repository_links_as_metadata_only_references() {
        let source = CatalogConfig {
            id: "unbaked-games".into(),
            url: "https://unbaked.games/api/games/example.json".into(),
            kind: "json".into(),
            trusted: true,
        };
        let value = json!({
            "title":"Example",
            "projects":[{
                "name":"Example upstream",
                "url":"https://gitea.example.org/team/example",
                "methods":["Source release"],
                "toolchain":"C++"
            }]
        });
        let found = extract_candidates(&source, &value);
        assert_eq!(found.len(), 1);
        assert_eq!(
            found[0].repository_url.as_deref(),
            Some("https://gitea.example.org/team/example")
        );
        assert!(
            crate::urls::canonicalize_repo(found[0].repository_url.as_deref().unwrap()).is_err()
        );
    }

    #[test]
    fn converts_raw_github_urls_to_contents_api_urls() {
        let api = github_contents_api_url(
            "https://raw.githubusercontent.com/MooPuu/droid-recomp/main/droid_recomp_app/assets/catalog.json",
        )
        .unwrap();
        assert_eq!(api.host_str(), Some("api.github.com"));
        assert_eq!(
            api.path(),
            "/repos/MooPuu/droid-recomp/contents/droid_recomp_app/assets/catalog.json"
        );
        assert_eq!(
            api.query_pairs().find(|(key, _)| key == "ref").unwrap().1,
            "main"
        );
        assert!(github_contents_api_url("https://example.com/a/b/main/file.json").is_none());
    }
}
