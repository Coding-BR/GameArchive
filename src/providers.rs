use anyhow::{Context, Result, bail};
use reqwest::{
    Client,
    header::{ACCEPT, HeaderMap, HeaderValue, USER_AGENT},
};
use serde_json::Value;
use std::time::Duration;

use crate::{
    config::{Config, ProviderConfig},
    model::{ProviderMetadata, SearchHit},
    urls::canonicalize_repo,
};

#[derive(Clone)]
pub struct Providers {
    client: Client,
    config: Config,
}

#[derive(Debug)]
pub struct SearchPage {
    pub hits: Vec<SearchHit>,
    pub total_count: u64,
    pub has_more: bool,
}

impl Providers {
    pub fn new(config: Config) -> Result<Self> {
        let mut headers = HeaderMap::new();
        headers.insert(
            USER_AGENT,
            HeaderValue::from_str(&config.general.user_agent)?,
        );
        headers.insert(ACCEPT, HeaderValue::from_static("application/json"));
        let client = Client::builder()
            .default_headers(headers)
            .timeout(Duration::from_secs(config.general.http_timeout_seconds))
            .redirect(reqwest::redirect::Policy::limited(5))
            .build()?;
        Ok(Self { client, config })
    }

    fn provider(&self, host: &str) -> Result<&ProviderConfig> {
        match host {
            "github.com" => Ok(&self.config.providers.github),
            "gitlab.com" => Ok(&self.config.providers.gitlab),
            "codeberg.org" => Ok(&self.config.providers.codeberg),
            _ => bail!("provedor não permitido: {host}"),
        }
    }

    pub async fn repository_metadata(&self, url: &str) -> Result<ProviderMetadata> {
        let parsed = canonicalize_repo(url)?;
        let provider = self.provider(&parsed.host)?;
        if !provider.enabled {
            bail!("provedor {} desabilitado na configuração", parsed.host);
        }
        match parsed.host.as_str() {
            "github.com" => {
                self.github_metadata(&parsed.canonical_url, &parsed.owner, &parsed.name, provider)
                    .await
            }
            "gitlab.com" => {
                self.gitlab_metadata(&parsed.canonical_url, &parsed.owner, &parsed.name, provider)
                    .await
            }
            "codeberg.org" => {
                self.codeberg_metadata(&parsed.canonical_url, &parsed.owner, &parsed.name, provider)
                    .await
            }
            _ => unreachable!(),
        }
    }

    async fn github_metadata(
        &self,
        canonical: &str,
        owner: &str,
        name: &str,
        p: &ProviderConfig,
    ) -> Result<ProviderMetadata> {
        let url = format!(
            "{}/repos/{}/{}",
            p.api_base.trim_end_matches('/'),
            owner,
            name
        );
        let mut request = self.client.get(url);
        if let Some(env) = &p.token_env {
            if let Ok(token) = std::env::var(env) {
                if !token.trim().is_empty() {
                    request = request.bearer_auth(token);
                }
            }
        }
        let response = request
            .send()
            .await
            .context("consultando metadados do GitHub")?;
        if response.status() == reqwest::StatusCode::TOO_MANY_REQUESTS {
            bail!("GitHub retornou 429; respeite o limite e Retry-After");
        }
        if !response.status().is_success() {
            bail!("GitHub retornou HTTP {}", response.status());
        }
        let value: Value = response.json().await?;
        let visibility = value
            .get("visibility")
            .and_then(Value::as_str)
            .unwrap_or("public");
        let lic = value
            .get("license")
            .and_then(|v| v.get("spdx_id"))
            .and_then(Value::as_str)
            .filter(|s| *s != "NOASSERTION")
            .map(str::to_owned);
        Ok(ProviderMetadata {
            canonical_url: canonical.to_owned(),
            host: "github.com".to_owned(),
            owner: owner.to_owned(),
            name: name.to_owned(),
            clone_url: value
                .get("clone_url")
                .and_then(Value::as_str)
                .unwrap_or(&format!("{canonical}.git"))
                .to_owned(),
            license_spdx: lic,
            default_branch: value
                .get("default_branch")
                .and_then(Value::as_str)
                .map(str::to_owned),
            is_public: visibility == "public"
                && !value
                    .get("private")
                    .and_then(Value::as_bool)
                    .unwrap_or(false),
            is_fork: value.get("fork").and_then(Value::as_bool).unwrap_or(false),
            archived: value
                .get("archived")
                .and_then(Value::as_bool)
                .unwrap_or(false),
            size_kib: value.get("size").and_then(Value::as_u64).unwrap_or(0),
            stars: value
                .get("stargazers_count")
                .and_then(Value::as_u64)
                .unwrap_or(0),
            pushed_at: value
                .get("pushed_at")
                .and_then(Value::as_str)
                .map(str::to_owned),
        })
    }

    async fn gitlab_metadata(
        &self,
        canonical: &str,
        owner: &str,
        name: &str,
        p: &ProviderConfig,
    ) -> Result<ProviderMetadata> {
        let full_path = format!("{owner}/{name}");
        let encoded =
            url::form_urlencoded::byte_serialize(full_path.as_bytes()).collect::<String>();
        let url = format!("{}/projects/{encoded}", p.api_base.trim_end_matches('/'));
        let response = self
            .client
            .get(url)
            .send()
            .await
            .context("consultando metadados do GitLab")?;
        if response.status() == reqwest::StatusCode::TOO_MANY_REQUESTS {
            bail!("GitLab retornou 429; respeite o limite e Retry-After");
        }
        if !response.status().is_success() {
            bail!("GitLab retornou HTTP {}", response.status());
        }
        let value: Value = response.json().await?;
        let lic = value
            .get("license")
            .and_then(|v| v.get("key").or_else(|| v.get("name")))
            .and_then(Value::as_str)
            .map(normalize_license_string);
        Ok(ProviderMetadata {
            canonical_url: canonical.to_owned(),
            host: "gitlab.com".to_owned(),
            owner: owner.to_owned(),
            name: name.to_owned(),
            clone_url: value
                .get("http_url_to_repo")
                .and_then(Value::as_str)
                .unwrap_or(&format!("{canonical}.git"))
                .to_owned(),
            license_spdx: lic,
            default_branch: value
                .get("default_branch")
                .and_then(Value::as_str)
                .map(str::to_owned),
            is_public: value.get("visibility").and_then(Value::as_str) == Some("public"),
            is_fork: value.get("forked_from_project").is_some(),
            archived: value
                .get("archived")
                .and_then(Value::as_bool)
                .unwrap_or(false),
            size_kib: value
                .pointer("/statistics/repository_size")
                .and_then(Value::as_u64)
                .unwrap_or(0)
                / 1024,
            stars: value.get("star_count").and_then(Value::as_u64).unwrap_or(0),
            pushed_at: value
                .get("last_activity_at")
                .and_then(Value::as_str)
                .map(str::to_owned),
        })
    }

    async fn codeberg_metadata(
        &self,
        canonical: &str,
        owner: &str,
        name: &str,
        p: &ProviderConfig,
    ) -> Result<ProviderMetadata> {
        let url = format!("{}/repos/{owner}/{name}", p.api_base.trim_end_matches('/'));
        let response = self
            .client
            .get(url)
            .send()
            .await
            .context("consultando metadados do Codeberg")?;
        if response.status() == reqwest::StatusCode::TOO_MANY_REQUESTS {
            bail!("Codeberg retornou 429; respeite o limite e Retry-After");
        }
        if !response.status().is_success() {
            bail!("Codeberg retornou HTTP {}", response.status());
        }
        let value: Value = response.json().await?;
        let lic = value
            .get("license")
            .and_then(Value::as_str)
            .map(normalize_license_string);
        Ok(ProviderMetadata {
            canonical_url: canonical.to_owned(),
            host: "codeberg.org".to_owned(),
            owner: owner.to_owned(),
            name: name.to_owned(),
            clone_url: value
                .get("clone_url")
                .and_then(Value::as_str)
                .unwrap_or(&format!("{canonical}.git"))
                .to_owned(),
            license_spdx: lic,
            default_branch: value
                .get("default_branch")
                .and_then(Value::as_str)
                .map(str::to_owned),
            is_public: !value
                .get("private")
                .and_then(Value::as_bool)
                .unwrap_or(false),
            is_fork: value.get("fork").and_then(Value::as_bool).unwrap_or(false),
            archived: value
                .get("archived")
                .and_then(Value::as_bool)
                .unwrap_or(false),
            size_kib: value.get("size").and_then(Value::as_u64).unwrap_or(0),
            stars: value
                .get("stars_count")
                .and_then(Value::as_u64)
                .unwrap_or(0),
            pushed_at: value
                .get("updated_at")
                .and_then(Value::as_str)
                .map(str::to_owned),
        })
    }

    pub async fn search_repositories(
        &self,
        host: &str,
        query: &str,
        page: usize,
    ) -> Result<SearchPage> {
        let p = self.provider(host)?;
        if !p.enabled {
            return Ok(SearchPage {
                hits: vec![],
                total_count: 0,
                has_more: false,
            });
        }
        match host {
            "github.com" => self.search_github(query, page, p).await,
            "gitlab.com" => self.search_gitlab(query, page, p).await,
            "codeberg.org" => self.search_codeberg(query, page, p).await,
            _ => unreachable!(),
        }
    }

    async fn search_github(
        &self,
        query: &str,
        page: usize,
        p: &ProviderConfig,
    ) -> Result<SearchPage> {
        let mut req = self
            .client
            .get(format!(
                "{}/search/repositories",
                p.api_base.trim_end_matches('/')
            ))
            .query(&[("q", query), ("per_page", "100")])
            .query(&[("page", page.to_string())]);
        if let Some(env) = &p.token_env {
            if let Ok(token) = std::env::var(env) {
                if !token.trim().is_empty() {
                    req = req.bearer_auth(token);
                }
            }
        }
        let response = req.send().await.context("pesquisando GitHub")?;
        if response.status() == reqwest::StatusCode::TOO_MANY_REQUESTS {
            bail!("GitHub Search retornou 429; aguarde antes de repetir");
        }
        if !response.status().is_success() {
            bail!("GitHub Search retornou HTTP {}", response.status());
        }
        let value: Value = response.json().await?;
        let total = value
            .get("total_count")
            .and_then(Value::as_u64)
            .unwrap_or(0);
        let items = value
            .get("items")
            .and_then(Value::as_array)
            .cloned()
            .unwrap_or_default();
        let hits = items
            .into_iter()
            .filter_map(|v| search_hit_from_value("github.com", v))
            .collect::<Vec<_>>();
        Ok(SearchPage {
            has_more: (page as u64) * 100 < total.min(1000),
            hits,
            total_count: total,
        })
    }

    async fn search_gitlab(
        &self,
        query: &str,
        page: usize,
        p: &ProviderConfig,
    ) -> Result<SearchPage> {
        let response = self
            .client
            .get(format!("{}/projects", p.api_base.trim_end_matches('/')))
            .query(&[("search", query), ("simple", "true"), ("per_page", "100")])
            .query(&[
                ("page", page.to_string()),
                ("order_by", "last_activity_at".to_owned()),
                ("sort", "desc".to_owned()),
            ])
            .send()
            .await
            .context("pesquisando GitLab")?;
        if response.status() == reqwest::StatusCode::TOO_MANY_REQUESTS {
            bail!("GitLab Search retornou 429; aguarde antes de repetir");
        }
        if !response.status().is_success() {
            bail!("GitLab Search retornou HTTP {}", response.status());
        }
        let total = response
            .headers()
            .get("x-total")
            .and_then(|v| v.to_str().ok())
            .and_then(|v| v.parse::<u64>().ok())
            .unwrap_or(0);
        let values: Vec<Value> = response.json().await?;
        let hits = values
            .into_iter()
            .filter_map(|v| search_hit_from_value("gitlab.com", v))
            .collect::<Vec<_>>();
        let more = hits.len() == 100 && (total == 0 || (page as u64) * 100 < total);
        Ok(SearchPage {
            hits,
            total_count: total,
            has_more: more,
        })
    }

    async fn search_codeberg(
        &self,
        query: &str,
        page: usize,
        p: &ProviderConfig,
    ) -> Result<SearchPage> {
        let response = self
            .client
            .get(format!("{}/repos/search", p.api_base.trim_end_matches('/')))
            .query(&[("q", query), ("limit", "50")])
            .query(&[("page", page.to_string())])
            .send()
            .await
            .context("pesquisando Codeberg")?;
        if response.status() == reqwest::StatusCode::TOO_MANY_REQUESTS {
            bail!("Codeberg Search retornou 429; aguarde antes de repetir");
        }
        if !response.status().is_success() {
            bail!("Codeberg Search retornou HTTP {}", response.status());
        }
        let value: Value = response.json().await?;
        let total = value
            .get("total_count")
            .and_then(Value::as_u64)
            .unwrap_or(0);
        let items = value
            .get("data")
            .and_then(Value::as_array)
            .or_else(|| value.as_array())
            .cloned()
            .unwrap_or_default();
        let hits = items
            .into_iter()
            .filter_map(|v| search_hit_from_value("codeberg.org", v))
            .collect::<Vec<_>>();
        let more = (page as u64) * 50 < total;
        Ok(SearchPage {
            hits,
            total_count: total,
            has_more: more,
        })
    }
}

fn search_hit_from_value(host: &str, value: Value) -> Option<SearchHit> {
    let raw_url = value
        .get("html_url")
        .or_else(|| value.get("web_url"))
        .or_else(|| value.get("htmlUrl"))
        .and_then(Value::as_str)?;
    let repo = canonicalize_repo(raw_url).ok()?;
    let title = value
        .get("name")
        .and_then(Value::as_str)
        .unwrap_or(&repo.name)
        .to_owned();
    let description = value
        .get("description")
        .or_else(|| value.get("summary"))
        .and_then(Value::as_str)
        .unwrap_or("")
        .to_owned();
    let lic = value
        .get("license")
        .and_then(|v| {
            v.get("spdx_id")
                .or_else(|| v.get("key"))
                .or_else(|| v.get("name"))
                .or_else(|| v.as_str().map(|_| v))
        })
        .and_then(Value::as_str)
        .filter(|v| *v != "NOASSERTION")
        .map(normalize_license_string);
    let topics = value
        .get("topics")
        .or_else(|| value.get("tag_list"))
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .filter_map(Value::as_str)
                .map(str::to_owned)
                .collect()
        })
        .unwrap_or_default();
    let default_branch = value
        .get("default_branch")
        .and_then(Value::as_str)
        .map(str::to_owned);
    Some(SearchHit {
        canonical_url: repo.canonical_url,
        host: host.to_owned(),
        owner: repo.owner,
        name: repo.name,
        title,
        description,
        license_hint: lic,
        default_branch,
        is_fork: value.get("fork").and_then(Value::as_bool).unwrap_or(false),
        archived: value
            .get("archived")
            .and_then(Value::as_bool)
            .unwrap_or(false),
        stars: value
            .get("stargazers_count")
            .or_else(|| value.get("star_count"))
            .or_else(|| value.get("stars_count"))
            .and_then(Value::as_u64)
            .unwrap_or(0),
        pushed_at: value
            .get("pushed_at")
            .or_else(|| value.get("last_activity_at"))
            .or_else(|| value.get("updated_at"))
            .and_then(Value::as_str)
            .map(str::to_owned),
        topics,
        language: value
            .get("language")
            .and_then(Value::as_str)
            .map(str::to_owned),
        raw: value,
    })
}

fn normalize_license_string(value: &str) -> String {
    match value.trim().to_ascii_lowercase().as_str() {
        "mit license" => "MIT".to_owned(),
        "apache license 2.0" | "apache-2.0" => "Apache-2.0".to_owned(),
        "gnu general public license v3.0" | "gpl-3.0" => "GPL-3.0-only".to_owned(),
        "gnu general public license v2.0" | "gpl-2.0" => "GPL-2.0-only".to_owned(),
        "bsd 3-clause license" | "bsd-3-clause" => "BSD-3-Clause".to_owned(),
        "bsd 2-clause license" | "bsd-2-clause" => "BSD-2-Clause".to_owned(),
        other => other.to_owned(),
    }
}
