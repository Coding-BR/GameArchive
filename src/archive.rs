use anyhow::{Context, Result, bail};
use chrono::Utc;
use futures::{StreamExt, stream};
use serde::Serialize;
use sha2::{Digest, Sha256};
use std::{
    fs,
    path::{Path, PathBuf},
    process::Stdio,
    sync::{
        Arc,
        atomic::{AtomicU64, Ordering},
    },
};
use tokio::process::Command;

use crate::{
    classifier::is_compatible_license,
    config::Config,
    database::Database,
    model::{ProviderMetadata, Repository},
    providers::Providers,
    urls::{canonicalize_repo, safe_repo_path_segment},
};

#[derive(Debug, Default)]
pub struct ArchiveSummary {
    pub archived: usize,
    pub skipped: usize,
    pub errors: Vec<String>,
}

struct DiskReservation {
    bytes: Arc<AtomicU64>,
    amount: u64,
}
impl DiskReservation {
    fn acquire(root: &Path, reserve: u64, amount: u64, bytes: Arc<AtomicU64>) -> Result<Self> {
        let reserved = bytes
            .fetch_add(amount, Ordering::SeqCst)
            .saturating_add(amount);
        let available = fs2::available_space(root)?;
        if available < reserve.saturating_add(reserved) {
            bytes.fetch_sub(amount, Ordering::SeqCst);
            bail!(
                "reserva de disco atingida: disponível {available} bytes, exigidos {} bytes",
                reserve.saturating_add(reserved)
            );
        }
        Ok(Self { bytes, amount })
    }
}
impl Drop for DiskReservation {
    fn drop(&mut self) {
        self.bytes.fetch_sub(self.amount, Ordering::SeqCst);
    }
}

#[derive(Debug, Clone, Serialize)]
struct RefManifest {
    name: String,
    object: String,
    retained_ref: Option<String>,
}

#[derive(Debug, Serialize)]
struct Manifest {
    repository_id: String,
    repository_url: String,
    captured_at: String,
    operation: String,
    refs: Vec<RefManifest>,
    git_fsck: String,
}

pub async fn archive_approved(
    config: &Config,
    db: &Database,
    providers: &Providers,
    jobs: usize,
) -> Result<ArchiveSummary> {
    db.initialize()?;
    db.reset_interrupted_downloads()?;
    let candidates = db.repositories_to_archive(config.discovery.maximum_candidates_per_cycle)?;
    archive_candidates(config, db, providers, candidates, jobs, false).await
}

pub async fn archive_all_public(
    config: &Config,
    db: &Database,
    providers: &Providers,
    jobs: usize,
) -> Result<ArchiveSummary> {
    db.initialize()?;
    db.reset_interrupted_downloads()?;
    let mut candidates = db.repositories(None, usize::MAX)?;
    candidates.retain(|repo| {
        !matches!(repo.state.as_str(), "quarantined" | "skipped_size")
            && (repo.state != "archived"
                || repo
                    .local_path
                    .as_deref()
                    .map(Path::new)
                    .is_none_or(|path| !path.exists()))
    });
    archive_candidates(config, db, providers, candidates, jobs, true).await
}

async fn archive_candidates(
    config: &Config,
    db: &Database,
    providers: &Providers,
    candidates: Vec<Repository>,
    jobs: usize,
    include_unlicensed: bool,
) -> Result<ArchiveSummary> {
    let concurrency = jobs.max(1).min(config.general.max_clone_jobs);
    let reservations = Arc::new(AtomicU64::new(0));
    let outcomes = stream::iter(candidates.into_iter().map(|repo| {
        let reservations = reservations.clone();
        async move {
            archive_one(
                config,
                db,
                providers,
                repo,
                reservations,
                include_unlicensed,
            )
            .await
        }
    }))
    .buffer_unordered(concurrency)
    .collect::<Vec<_>>()
    .await;
    let mut summary = ArchiveSummary::default();
    for result in outcomes {
        match result {
            Ok(true) => summary.archived += 1,
            Ok(false) => summary.skipped += 1,
            Err(e) => summary.errors.push(format!("{e:#}")),
        }
    }
    Ok(summary)
}

async fn archive_one(
    config: &Config,
    db: &Database,
    providers: &Providers,
    repo: Repository,
    reservations: Arc<AtomicU64>,
    include_unlicensed: bool,
) -> Result<bool> {
    if !include_unlicensed && repo.score.saturating_add(20) < config.discovery.minimum_archive_score
    {
        db.set_repository_state(
            &repo.id,
            "metadata_only",
            None,
            Some("classification score is below the automatic archive threshold"),
        )?;
        return Ok(false);
    }
    let metadata = match providers.repository_metadata(&repo.canonical_url).await {
        Ok(m) => m,
        Err(e) => {
            db.set_repository_state(&repo.id, "retry", None, Some(&e.to_string()))?;
            return Err(e).with_context(|| format!("validando {}", repo.canonical_url));
        }
    };
    db.update_repository_metadata(&repo.id, &metadata)?;
    if !metadata.is_public {
        db.set_repository_state(
            &repo.id,
            "metadata_only",
            None,
            Some("provedor não confirmou repositório público"),
        )?;
        return Ok(false);
    }
    if !include_unlicensed {
        let Some(license) = metadata.license_spdx.as_deref() else {
            db.set_repository_state(
                &repo.id,
                "metadata_only",
                None,
                Some("licença SPDX ausente no provedor"),
            )?;
            return Ok(false);
        };
        if !is_compatible_license(license) {
            db.set_repository_state(
                &repo.id,
                "skipped_license",
                None,
                Some("licença não está na lista permitida para espelhamento automático"),
            )?;
            return Ok(false);
        }
        let mut evidence = repo.evidence.clone();
        let score = if evidence.iter().any(|e| e.contains("licença")) {
            repo.score
        } else {
            evidence.push("licença SPDX compatível confirmada na API do provedor".to_owned());
            repo.score.saturating_add(20).min(100)
        };
        db.update_repository_classification(&repo.id, score, &evidence)?;
        if score < config.discovery.minimum_archive_score {
            db.set_repository_state(
                &repo.id,
                "metadata_only",
                None,
                Some("score após validação de licença continua abaixo do limite"),
            )?;
            return Ok(false);
        }
    }
    if metadata.size_kib == 0 {
        db.set_repository_state(
            &repo.id,
            "metadata_only",
            None,
            Some("provedor não informou tamanho; clone automático recusado por segurança de disco"),
        )?;
        return Ok(false);
    }
    if metadata.size_kib.saturating_mul(1024) > config.general.max_repository_bytes {
        db.set_repository_state(
            &repo.id,
            "skipped_size",
            None,
            Some("tamanho informado pelo provedor excede general.max_repository_bytes"),
        )?;
        return Ok(false);
    }
    let estimated = metadata.size_kib.saturating_mul(1024);
    let _reservation = match DiskReservation::acquire(
        db.root(),
        config.general.disk_reserve_bytes,
        estimated,
        reservations,
    ) {
        Ok(value) => value,
        Err(e) => {
            db.set_repository_state(&repo.id, "paused_disk", None, Some(&e.to_string()))?;
            return Err(e);
        }
    };
    let expected = canonicalize_repo(&repo.canonical_url)?;
    let clone = canonicalize_repo(&metadata.clone_url)?;
    if clone.host != expected.host || clone.canonical_url != expected.canonical_url {
        db.set_repository_state(
            &repo.id,
            "quarantined",
            None,
            Some("URL de clone retornada pelo provedor não corresponde à origem validada"),
        )?;
        bail!("URL de clone divergente para {}", repo.canonical_url);
    }
    let target = repository_path(config, db, &metadata);
    if target.exists() {
        db.set_repository_state(&repo.id, "archived", Some(&target.to_string_lossy()), None)?;
        return Ok(false);
    }
    fs::create_dir_all(target.parent().unwrap())?;
    let temp_dir = tempfile::Builder::new()
        .prefix("gamearchive-clone-")
        .tempdir_in(db.root().join("tmp"))?;
    let clone_path = temp_dir.path().join("mirror.git");
    let clone_url = format!("{}.git", metadata.canonical_url);
    db.set_repository_state(&repo.id, "downloading", None, None)?;
    eprintln!(
        "GAMEARCHIVE_PROGRESS {}",
        serde_json::json!({
            "event": "download_started",
            "title": metadata.name,
            "url": metadata.canonical_url
        })
    );
    let output = harden_git(
        Command::new("git")
            .arg("clone")
            .arg("--mirror")
            .arg("--")
            .arg(&clone_url)
            .arg(&clone_path),
    )
    .output()
    .await?;
    if !output.status.success() {
        let err = String::from_utf8_lossy(&output.stderr).trim().to_owned();
        db.set_repository_state(&repo.id, "retry", None, Some(&err))?;
        eprintln!(
            "GAMEARCHIVE_PROGRESS {}",
            serde_json::json!({"event": "download_failed", "url": metadata.canonical_url})
        );
        bail!("git clone falhou para {}: {err}", repo.canonical_url);
    }
    let fsck = git_output(&clone_path, &["fsck", "--full"])
        .await
        .context("executando git fsck após clone")?;
    if !fsck.status.success() {
        let err = String::from_utf8_lossy(&fsck.stderr).trim().to_owned();
        db.set_repository_state(&repo.id, "quarantined", None, Some(&err))?;
        bail!("git fsck falhou para {}: {err}", repo.canonical_url);
    }
    let refs = read_refs(&clone_path).await?;
    fs::rename(&clone_path, &target)
        .with_context(|| format!("promovendo mirror para {}", target.display()))?;
    drop(temp_dir);
    let manifest = write_manifest(
        db,
        &repo.id,
        &metadata.canonical_url,
        &target,
        "initial",
        &refs,
        "ok",
        None,
    )
    .await?;
    record_refs(db, &repo.id, &refs, "ok", None, &manifest.1)?;
    db.set_repository_state(&repo.id, "archived", Some(&target.to_string_lossy()), None)?;
    eprintln!(
        "GAMEARCHIVE_PROGRESS {}",
        serde_json::json!({"event": "download_complete", "url": metadata.canonical_url})
    );
    Ok(true)
}

fn repository_path(config: &Config, db: &Database, metadata: &ProviderMetadata) -> PathBuf {
    let mut path = db.root().join("repositories").join(&metadata.host);
    for segment in metadata.owner.split('/') {
        path.push(safe_repo_path_segment(segment));
    }
    path.push(format!("{}.git", safe_repo_path_segment(&metadata.name)));
    let _ = config;
    path
}

pub async fn sync_incremental(config: &Config, db: &Database) -> Result<ArchiveSummary> {
    let repos = db.repositories(
        Some("archived"),
        config.discovery.maximum_candidates_per_cycle,
    )?;
    let concurrency = config.general.max_clone_jobs.max(1);
    let reservations = Arc::new(AtomicU64::new(0));
    let outcomes = stream::iter(repos.into_iter().map(|repo| {
        let reservations = reservations.clone();
        async move { sync_one(config, db, repo, reservations).await }
    }))
    .buffer_unordered(concurrency)
    .collect::<Vec<_>>()
    .await;
    let mut summary = ArchiveSummary::default();
    for result in outcomes {
        match result {
            Ok(true) => summary.archived += 1,
            Ok(false) => summary.skipped += 1,
            Err(e) => summary.errors.push(format!("{e:#}")),
        }
    }
    let _ = config;
    Ok(summary)
}

async fn sync_one(
    config: &Config,
    db: &Database,
    repo: Repository,
    reservations: Arc<AtomicU64>,
) -> Result<bool> {
    let Some(local) = repo.local_path.as_deref() else {
        return Ok(false);
    };
    let mirror = Path::new(local);
    if !mirror.exists() {
        db.set_repository_state(
            &repo.id,
            "missing",
            None,
            Some("diretório local do mirror não existe"),
        )?;
        return Ok(false);
    }
    let _reservation = match DiskReservation::acquire(
        db.root(),
        config.general.disk_reserve_bytes,
        config.general.max_repository_bytes,
        reservations,
    ) {
        Ok(value) => value,
        Err(e) => {
            db.set_repository_state(&repo.id, "paused_disk", None, Some(&e.to_string()))?;
            return Err(e);
        }
    };
    let remote = git_dir_output(mirror, &["remote", "get-url", "origin"]).await?;
    if !remote.status.success() {
        bail!("não foi possível ler origin de {}", repo.canonical_url);
    }
    let remote_url = String::from_utf8_lossy(&remote.stdout).trim().to_owned();
    if canonicalize_repo(&remote_url)?.canonical_url != repo.canonical_url {
        bail!(
            "origin local não corresponde à URL catalogada: {}",
            repo.canonical_url
        );
    }
    let before = read_archive_refs(mirror).await?;
    let retention = Utc::now().format("%Y%m%dT%H%M%S%.fZ").to_string();
    let mut kept = Vec::new();
    for r in &before {
        let ref_id = format!("{}-{}", r.object, &short_hash(&r.name));
        let local_ref = format!("refs/gamearchive/retained/{retention}/{ref_id}");
        let update = git_dir_output(mirror, &["update-ref", &local_ref, &r.object]).await?;
        if !update.status.success() {
            bail!(
                "não foi possível reter {} em {}",
                r.name,
                repo.canonical_url
            );
        }
        kept.push(RefManifest {
            name: r.name.clone(),
            object: r.object.clone(),
            retained_ref: Some(local_ref),
        });
    }
    let fetch = git_dir_output(
        mirror,
        &[
            "fetch",
            "--no-prune",
            "origin",
            "+refs/heads/*:refs/heads/*",
            "+refs/tags/*:refs/tags/*",
        ],
    )
    .await?;
    if !fetch.status.success() {
        let err = String::from_utf8_lossy(&fetch.stderr).trim().to_owned();
        db.set_repository_state(&repo.id, "retry", None, Some(&err))?;
        bail!("git fetch falhou para {}: {err}", repo.canonical_url);
    }
    let fsck = git_dir_output(mirror, &["fsck", "--full"]).await?;
    if !fsck.status.success() {
        bail!("git fsck falhou após sync para {}", repo.canonical_url);
    }
    let after = read_archive_refs(mirror).await?;
    let mut refs = after;
    refs.extend(kept);
    let manifest = write_manifest(
        db,
        &repo.id,
        &repo.canonical_url,
        mirror,
        "sync",
        &refs,
        "ok",
        None,
    )
    .await?;
    record_refs(db, &repo.id, &refs, "ok", None, &manifest.1)?;
    db.set_repository_state(&repo.id, "archived", None, None)?;
    Ok(true)
}

pub async fn verify_all(db: &Database) -> Result<ArchiveSummary> {
    let repos = db.repositories(Some("archived"), usize::MAX)?;
    let mut summary = ArchiveSummary::default();
    for repo in repos {
        let Some(local) = repo.local_path.as_deref() else {
            summary.skipped += 1;
            continue;
        };
        let path = Path::new(local);
        if !path.exists() {
            db.set_repository_state(&repo.id, "missing", None, Some("mirror local ausente"))?;
            summary
                .errors
                .push(format!("ausente: {}", repo.canonical_url));
            continue;
        }
        let output = git_output(path, &["fsck", "--full"]).await?;
        if output.status.success() {
            summary.archived += 1;
        } else {
            let error = String::from_utf8_lossy(&output.stderr).trim().to_owned();
            db.set_repository_state(&repo.id, "quarantined", None, Some(&error))?;
            summary
                .errors
                .push(format!("{}: {error}", repo.canonical_url));
        }
    }
    Ok(summary)
}

async fn read_refs(mirror: &Path) -> Result<Vec<RefManifest>> {
    read_refs_inner(mirror, false).await
}
async fn read_refs_dir(mirror: &Path) -> Result<Vec<RefManifest>> {
    read_refs_inner(mirror, true).await
}
async fn read_archive_refs(mirror: &Path) -> Result<Vec<RefManifest>> {
    Ok(read_refs_dir(mirror)
        .await?
        .into_iter()
        .filter(|r| r.name.starts_with("refs/heads/") || r.name.starts_with("refs/tags/"))
        .collect())
}
async fn read_refs_inner(mirror: &Path, git_dir: bool) -> Result<Vec<RefManifest>> {
    let args = ["for-each-ref", "--format=%(refname)%09%(objectname)"];
    let output = if git_dir {
        git_dir_output(mirror, &args).await?
    } else {
        git_output(mirror, &args).await?
    };
    if !output.status.success() {
        bail!(
            "git for-each-ref falhou: {}",
            String::from_utf8_lossy(&output.stderr)
        );
    }
    let text = String::from_utf8_lossy(&output.stdout);
    Ok(text
        .lines()
        .filter_map(|line| {
            let (name, object) = line.split_once('\t')?;
            Some(RefManifest {
                name: name.to_owned(),
                object: object.to_owned(),
                retained_ref: None,
            })
        })
        .collect())
}

async fn write_manifest(
    db: &Database,
    id: &str,
    url: &str,
    _mirror: &Path,
    operation: &str,
    refs: &[RefManifest],
    fsck: &str,
    _reserved: Option<&str>,
) -> Result<(PathBuf, String)> {
    let manifest = Manifest {
        repository_id: id.to_owned(),
        repository_url: url.to_owned(),
        captured_at: Utc::now().to_rfc3339(),
        operation: operation.to_owned(),
        refs: refs.to_vec(),
        git_fsck: fsck.to_owned(),
    };
    let bytes = serde_json::to_vec_pretty(&manifest)?;
    let hash = format!("{:x}", Sha256::digest(&bytes));
    let dir = db.root().join("manifests").join(id);
    fs::create_dir_all(&dir)?;
    let path = dir.join(format!(
        "{}-{operation}.json",
        Utc::now().format("%Y%m%dT%H%M%SZ")
    ));
    fs::write(&path, bytes)?;
    Ok((path, hash))
}

fn record_refs(
    db: &Database,
    id: &str,
    refs: &[RefManifest],
    status: &str,
    _retained: Option<&str>,
    manifest_hash: &str,
) -> Result<()> {
    for r in refs {
        db.record_snapshot(
            id,
            &r.name,
            &r.object,
            manifest_hash,
            status,
            r.retained_ref.as_deref(),
        )?;
    }
    Ok(())
}

fn short_hash(value: &str) -> String {
    Sha256::digest(value.as_bytes())[..8]
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect()
}

async fn git_output(mirror: &Path, args: &[&str]) -> Result<std::process::Output> {
    harden_git(Command::new("git").arg("--git-dir").arg(mirror).args(args))
        .output()
        .await
        .context("executando Git")
}

async fn git_dir_output(mirror: &Path, args: &[&str]) -> Result<std::process::Output> {
    harden_git(Command::new("git").arg("--git-dir").arg(mirror).args(args))
        .output()
        .await
        .context("executando Git")
}

fn harden_git(command: &mut Command) -> &mut Command {
    command
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .env("GIT_CONFIG_NOSYSTEM", "1")
        .env("GIT_TERMINAL_PROMPT", "0")
        .env("GIT_OPTIONAL_LOCKS", "0")
        .env(
            "GIT_CONFIG_GLOBAL",
            if cfg!(windows) { "NUL" } else { "/dev/null" },
        )
        .env("GIT_CONFIG_COUNT", "3")
        .env("GIT_CONFIG_KEY_0", "protocol.ext.allow")
        .env("GIT_CONFIG_VALUE_0", "never")
        .env("GIT_CONFIG_KEY_1", "core.hooksPath")
        .env(
            "GIT_CONFIG_VALUE_1",
            if cfg!(windows) { "NUL" } else { "/dev/null" },
        )
        .env("GIT_CONFIG_KEY_2", "credential.helper")
        .env("GIT_CONFIG_VALUE_2", "")
}
