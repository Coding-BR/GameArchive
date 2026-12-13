use anyhow::Result;
use std::path::Path;

use crate::{archive, config::Config, database::Database, discovery, providers::Providers};

pub async fn run_daemon(
    config: &Config,
    config_path: &Path,
    db: &Database,
    providers: &Providers,
) -> Result<()> {
    tracing::info!("daemon GameArchive iniciado; Ctrl+C encerra com segurança");
    loop {
        if !db.is_paused()? {
            for task in db.due_tasks(&config.scheduler.intervals_minutes)? {
                tracing::info!(%task,"executando tarefa agendada");
                let result = match task.as_str() {
                    "discover" => {
                        async {
                            let s =
                                discovery::discover_all(config, config_path, db, providers, true)
                                    .await?;
                            let a = archive::archive_approved(
                                config,
                                db,
                                providers,
                                config.general.max_clone_jobs,
                            )
                            .await?;
                            tracing::info!(
                                sources = s.sources_ok,
                                records = s.records_seen,
                                pages = s.forge_pages,
                                archive_count = a.archived,
                                errors = s.errors.len() + a.errors.len(),
                                "descoberta e preservação concluídas"
                            );
                            Ok::<(), anyhow::Error>(())
                        }
                        .await
                    }
                    "catalog_reconcile" => {
                        async {
                            let s =
                                discovery::discover_all(config, config_path, db, providers, false)
                                    .await?;
                            let a = archive::archive_approved(
                                config,
                                db,
                                providers,
                                config.general.max_clone_jobs,
                            )
                            .await?;
                            tracing::info!(
                                sources = s.sources_ok,
                                records = s.records_seen,
                                archive_count = a.archived,
                                errors = s.errors.len() + a.errors.len(),
                                "reconciliação de catálogos concluída"
                            );
                            Ok::<(), anyhow::Error>(())
                        }
                        .await
                    }
                    "repository_check" => archive::sync_incremental(config, db).await.map(|s| {
                        tracing::info!(
                            mirrors_updated = s.archived,
                            errors = s.errors.len(),
                            "sincronização de espelhos concluída"
                        );
                    }),
                    "integrity_verify" => archive::verify_all(db).await.map(|s| {
                        tracing::info!(
                            mirrors_verified = s.archived,
                            errors = s.errors.len(),
                            "verificação de integridade concluída"
                        );
                    }),
                    _ => Err(anyhow::anyhow!(
                        "tarefa ainda não implementada nesta versão: {task}"
                    )),
                };
                let err = result.err().map(|e| format!("{e:#}"));
                if let Some(e) = &err {
                    tracing::warn!(task=%task,error=%e,"tarefa agendada terminou com erro/adiamento");
                }
                db.mark_task_finished(&task, err.as_deref())?;
            }
        }
        tokio::select! {
            _=tokio::time::sleep(std::time::Duration::from_secs(20))=>{},
            signal=tokio::signal::ctrl_c()=>{
                signal?;
                tracing::info!("daemon encerrado");
                break;
            }
        }
    }
    Ok(())
}

pub fn status(config: &Config, db: &Database) -> Result<serde_json::Value> {
    let due = db.due_tasks(&config.scheduler.intervals_minutes)?;
    let mut task_states = serde_json::Map::new();
    for (task, interval) in &config.scheduler.intervals_minutes {
        let last = db.task_last_run(task)?;
        task_states.insert(task.clone(),serde_json::json!({"interval_minutes":interval,"due":due.contains(task),"last_run":last}));
    }
    Ok(serde_json::json!({"paused":db.is_paused()?,"tasks":task_states}))
}
