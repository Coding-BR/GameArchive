use serde::{Deserialize, Serialize};
use serde_json::Value;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Classification {
    pub score: u8,
    pub categories: Vec<String>,
    pub evidence: Vec<String>,
    pub rule_version: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Candidate {
    pub source_id: String,
    pub source_record_id: String,
    pub title: String,
    pub repository_url: Option<String>,
    pub description: String,
    pub license_hint: Option<String>,
    pub project_types: Vec<String>,
    pub platforms_origin: Vec<String>,
    pub platforms_target: Vec<String>,
    pub abis: Vec<String>,
    pub method: Option<String>,
    pub status: Option<String>,
    pub topics: Vec<String>,
    pub language: Option<String>,
    pub trusted_source: bool,
    pub raw: Value,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Repository {
    pub id: String,
    pub canonical_url: String,
    pub host: String,
    pub owner: String,
    pub name: String,
    pub title: String,
    pub description: String,
    pub license_spdx: Option<String>,
    pub default_branch: Option<String>,
    pub visibility: String,
    pub is_fork: bool,
    pub archived: bool,
    pub stars: u64,
    pub pushed_at: Option<String>,
    pub score: u8,
    pub categories: Vec<String>,
    pub evidence: Vec<String>,
    pub state: String,
    pub local_path: Option<String>,
    pub last_checked: Option<String>,
    pub last_error: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ProviderMetadata {
    pub canonical_url: String,
    pub host: String,
    pub owner: String,
    pub name: String,
    pub clone_url: String,
    pub license_spdx: Option<String>,
    pub default_branch: Option<String>,
    pub is_public: bool,
    pub is_fork: bool,
    pub archived: bool,
    pub size_kib: u64,
    pub stars: u64,
    pub pushed_at: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SearchHit {
    pub canonical_url: String,
    pub host: String,
    pub owner: String,
    pub name: String,
    pub title: String,
    pub description: String,
    pub license_hint: Option<String>,
    pub default_branch: Option<String>,
    pub is_fork: bool,
    pub archived: bool,
    pub stars: u64,
    pub pushed_at: Option<String>,
    pub topics: Vec<String>,
    pub language: Option<String>,
    pub raw: Value,
}
