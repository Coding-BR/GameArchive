use anyhow::{Context, Result, bail};
use serde::{Deserialize, Serialize};
use std::{
    collections::BTreeMap,
    fs,
    path::{Path, PathBuf},
};

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Config {
    pub general: GeneralConfig,
    pub discovery: DiscoveryConfig,
    #[serde(default)]
    pub catalogs: Vec<CatalogConfig>,
    pub providers: ProviderConfigs,
    pub scheduler: SchedulerConfig,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct GeneralConfig {
    pub data_root: PathBuf,
    pub user_agent: String,
    pub http_timeout_seconds: u64,
    pub http_requests_per_host: usize,
    pub search_pages_per_query_per_cycle: usize,
    pub disk_reserve_bytes: u64,
    pub max_repository_bytes: u64,
    pub max_clone_jobs: usize,
    pub catalog_detail_budget_per_cycle: usize,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DiscoveryConfig {
    pub minimum_archive_score: u8,
    pub maximum_recursive_depth: usize,
    pub maximum_candidates_per_cycle: usize,
    pub search_terms: Vec<String>,
    pub platform_terms: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CatalogConfig {
    pub id: String,
    pub url: String,
    #[serde(default = "default_catalog_kind")]
    pub kind: String,
    #[serde(default)]
    pub trusted: bool,
}

fn default_catalog_kind() -> String {
    "json".to_owned()
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ProviderConfigs {
    pub github: ProviderConfig,
    pub gitlab: ProviderConfig,
    pub codeberg: ProviderConfig,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ProviderConfig {
    pub enabled: bool,
    pub api_base: String,
    #[serde(default)]
    pub token_env: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SchedulerConfig {
    pub intervals_minutes: BTreeMap<String, u64>,
}

impl Config {
    pub fn load(path: &Path) -> Result<Self> {
        let text = fs::read_to_string(path)
            .with_context(|| format!("não foi possível ler a configuração {}", path.display()))?;
        let config: Self = toml::from_str(&text).context("config.toml inválido")?;
        if config.general.http_timeout_seconds == 0 {
            bail!("general.http_timeout_seconds deve ser maior que zero");
        }
        if config.general.max_clone_jobs == 0 {
            bail!("general.max_clone_jobs deve ser maior que zero");
        }
        if config.discovery.minimum_archive_score == 0
            || config.discovery.minimum_archive_score > 100
        {
            bail!("discovery.minimum_archive_score precisa estar entre 1 e 100");
        }
        for catalog in &config.catalogs {
            if catalog.id.trim().is_empty() || catalog.url.trim().is_empty() {
                bail!("cada catálogo precisa de id e url");
            }
        }
        Ok(config)
    }

    pub fn data_root(&self, config_path: &Path) -> PathBuf {
        if self.general.data_root.is_absolute() {
            self.general.data_root.clone()
        } else {
            config_path
                .parent()
                .unwrap_or_else(|| Path::new("."))
                .join(&self.general.data_root)
        }
    }
}

pub fn initialize(config_path: &Path, data_root: &Path) -> Result<()> {
    if config_path.exists() {
        bail!("a configuração já existe: {}", config_path.display());
    }
    let parent = config_path.parent().unwrap_or_else(|| Path::new("."));
    fs::create_dir_all(parent).with_context(|| format!("criando {}", parent.display()))?;
    let root = data_root.canonicalize().unwrap_or_else(|_| {
        if data_root.is_absolute() {
            data_root.to_path_buf()
        } else {
            std::env::current_dir().unwrap_or_default().join(data_root)
        }
    });
    let mut document: toml::Value = toml::from_str(include_str!("../config.example.toml"))?;
    document["general"]["data_root"] = toml::Value::String(root.to_string_lossy().into_owned());
    let text = toml::to_string_pretty(&document)?;
    fs::write(config_path, text).with_context(|| format!("gravando {}", config_path.display()))?;
    Ok(())
}
