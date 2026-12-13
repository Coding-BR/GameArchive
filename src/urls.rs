use anyhow::{Result, bail};
use sha2::{Digest, Sha256};
use url::Url;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CanonicalRepo {
    pub canonical_url: String,
    pub host: String,
    pub owner: String,
    pub name: String,
}

pub fn canonicalize_repo(input: &str) -> Result<CanonicalRepo> {
    let mut url = Url::parse(input.trim())?;
    if url.scheme() != "https" || !url.username().is_empty() || url.password().is_some() {
        bail!("repositórios precisam usar HTTPS sem credenciais");
    }
    if url.port().is_some_and(|p| p != 443) {
        bail!("porta não padrão recusada");
    }
    let host = url.host_str().unwrap_or_default().to_ascii_lowercase();
    if !matches!(host.as_str(), "github.com" | "gitlab.com" | "codeberg.org") {
        bail!("host de repositório não permitido: {host}");
    }
    url.set_query(None);
    url.set_fragment(None);

    let segments: Vec<&str> = url.path().split('/').filter(|s| !s.is_empty()).collect();
    if segments.len() < 2
        || segments
            .iter()
            .any(|s| s == &"." || s == &".." || s.contains('%'))
    {
        bail!("caminho de repositório inválido");
    }
    let repo_segments = match host.as_str() {
        "github.com" | "codeberg.org" => {
            if segments.len() != 2
                && !(segments.len() > 3
                    && matches!(
                        segments[2],
                        "tree"
                            | "blob"
                            | "releases"
                            | "issues"
                            | "pulls"
                            | "commit"
                            | "commits"
                            | "tags"
                    ))
            {
                bail!("URL não aponta para a raiz de um repositório");
            }
            &segments[..2]
        }
        "gitlab.com" => {
            if let Some(index) = segments.iter().position(|s| {
                matches!(
                    *s,
                    "tree"
                        | "blob"
                        | "issues"
                        | "merge_requests"
                        | "releases"
                        | "commit"
                        | "commits"
                        | "tags"
                )
            }) {
                if index < 2 {
                    bail!("caminho GitLab inválido");
                }
                &segments[..index]
            } else {
                &segments[..]
            }
        }
        _ => unreachable!(),
    };
    if repo_segments.len() < 2 {
        bail!("repositório sem owner e nome");
    }
    let owner = repo_segments[..repo_segments.len() - 1].join("/");
    let mut name = repo_segments[repo_segments.len() - 1]
        .trim_end_matches(".git")
        .to_owned();
    if owner.is_empty() || name.is_empty() || name.contains(':') || name.contains(char::from(92)) {
        bail!("owner/nome inválidos");
    }
    let canonical_url = format!("https://{host}/{owner}/{name}");
    name = name.to_ascii_lowercase();
    Ok(CanonicalRepo {
        canonical_url,
        host,
        owner,
        name,
    })
}

pub fn stable_id(value: &str) -> String {
    let digest = Sha256::digest(value.as_bytes());
    digest[..16].iter().map(|b| format!("{b:02x}")).collect()
}

pub fn safe_repo_path_segment(value: &str) -> String {
    value
        .chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || matches!(c, '-' | '_' | '.') {
                c
            } else {
                '_'
            }
        })
        .collect()
}
