use crate::{classifier::classify, config::Config, database::Database, providers::Providers};
use anyhow::Result;

#[derive(Debug, Default)]
pub struct SearchSummary {
    pub pages: usize,
    pub repositories: usize,
    pub errors: Vec<String>,
}

pub async fn discover_queries(
    config: &Config,
    db: &Database,
    providers: &Providers,
) -> Result<SearchSummary> {
    let mut terms = config.discovery.search_terms.clone();
    for platform in &config.discovery.platform_terms {
        terms.push(format!("{platform} Android port"));
        terms.push(format!("{platform} emulator"));
    }
    terms.sort();
    terms.dedup();
    let mut summary = SearchSummary::default();
    for host in ["github.com", "gitlab.com", "codeberg.org"] {
        let enabled = match host {
            "github.com" => config.providers.github.enabled,
            "gitlab.com" => config.providers.gitlab.enabled,
            _ => config.providers.codeberg.enabled,
        };
        if !enabled {
            continue;
        }
        let mut scheduled = terms
            .iter()
            .map(|query| {
                let page = db.get_cursor(host, query).unwrap_or(1);
                let last = db.cursor_last_run(host, query).ok().flatten();
                (query.clone(), page, last)
            })
            .collect::<Vec<_>>();
        scheduled.sort_by(|a, b| a.2.cmp(&b.2).then_with(|| a.0.cmp(&b.0)));
        let budget = config.general.search_pages_per_query_per_cycle.max(1);
        for (query, page, _) in scheduled.into_iter().take(budget) {
            match providers.search_repositories(host, &query, page).await {
                Ok(result) => {
                    summary.pages += 1;
                    let next = if result.has_more { page + 1 } else { 1 };
                    db.set_cursor(host, &query, next, result.total_count)?;
                    for hit in result
                        .hits
                        .into_iter()
                        .take(config.discovery.maximum_candidates_per_cycle)
                    {
                        let license = hit.license_hint.as_deref();
                        let class = classify(
                            &hit.title,
                            &hit.description,
                            &hit.topics,
                            hit.language.as_deref(),
                            false,
                            license,
                            true,
                        );
                        db.upsert_search_hit(&hit, &class)?;
                        summary.repositories += 1;
                    }
                    tokio::time::sleep(std::time::Duration::from_millis(400)).await;
                }
                Err(e) => {
                    let message = format!("{host} query={query:?} page={page}: {e:#}");
                    tracing::warn!("{message}");
                    summary.errors.push(message);
                }
            }
        }
    }
    Ok(summary)
}
