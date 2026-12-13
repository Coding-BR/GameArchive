use crate::model::Classification;

pub const RULE_VERSION: &str = "2026-12-12.1";

pub fn classify(
    title: &str,
    description: &str,
    topics: &[String],
    language: Option<&str>,
    trusted_source: bool,
    license: Option<&str>,
    has_repository: bool,
) -> Classification {
    let joined_topics = topics.join(" ").to_lowercase();
    let title_l = title.to_lowercase();
    let text = format!(
        "{} {} {}",
        title_l,
        description.to_lowercase(),
        joined_topics
    );
    let mut score: u16 = 0;
    let mut evidence = Vec::new();
    let mut categories = Vec::new();

    let relevant = [
        "port",
        "emulator",
        "emulation",
        "recomp",
        "decomp",
        "reverse engineer",
        "engine",
        "android",
        "emulador",
        "recompil",
        "descompil",
        "reimplement",
    ];
    if relevant
        .iter()
        .any(|term| title_l.contains(term) || joined_topics.contains(term))
    {
        score += 20;
        evidence.push("nome ou tópicos correspondem à taxonomia".to_owned());
    }
    if relevant
        .iter()
        .any(|term| description.to_lowercase().contains(term))
    {
        score += 15;
        evidence.push("descrição contém termos específicos do domínio".to_owned());
    }
    if trusted_source {
        score += 10;
        evidence.push("proveniência veio de catálogo configurado".to_owned());
    }
    if language.is_some() {
        score += 15;
        evidence.push("metadados do provedor identificam uma linguagem de código".to_owned());
    }
    if license.is_some_and(is_compatible_license) {
        score += 20;
        evidence.push("metadados informam identificador de licença reconhecido".to_owned());
    }
    if has_repository {
        score += 15;
        evidence.push("catálogo ou API fornece URL de referência do projeto".to_owned());
    }
    if ["emulator", "emulation", "emulador"]
        .iter()
        .any(|x| text.contains(x))
    {
        categories.push("emulator".to_owned());
    }
    if ["port", "source port", "android port"]
        .iter()
        .any(|x| text.contains(x))
    {
        categories.push("native-port".to_owned());
    }
    if ["recomp", "static recompilation"]
        .iter()
        .any(|x| text.contains(x))
    {
        categories.push("static-recompiler".to_owned());
    }
    if ["decomp", "reverse engineer", "engenharia reversa"]
        .iter()
        .any(|x| text.contains(x))
    {
        categories.push("decompilation-or-re".to_owned());
    }
    if ["engine", "reimplementation", "reimplementação"]
        .iter()
        .any(|x| text.contains(x))
    {
        categories.push("engine-reimplementation".to_owned());
    }
    categories.sort();
    categories.dedup();
    if categories.is_empty() {
        categories.push("unclassified".to_owned());
    }
    Classification {
        score: score.min(100) as u8,
        categories,
        evidence,
        rule_version: RULE_VERSION.to_owned(),
    }
}

pub fn is_compatible_license(value: &str) -> bool {
    let normalized = value.trim().to_ascii_lowercase().replace(' ', "");
    matches!(
        normalized.as_str(),
        "mit"
            | "mitlicense"
            | "apache-2.0"
            | "apache2.0"
            | "apachelicense2.0"
            | "bsd-2-clause"
            | "bsd-3-clause"
            | "bsd-2-clause-freebsd"
            | "bsd-3-clause-clear"
            | "isc"
            | "isclicense"
            | "zlib"
            | "mpl-2.0"
            | "gpl-2.0-only"
            | "gpl-2.0-or-later"
            | "gpl-3.0-only"
            | "gpl-3.0-or-later"
            | "lgpl-2.1-only"
            | "lgpl-2.1-or-later"
            | "lgpl-3.0-only"
            | "lgpl-3.0-or-later"
            | "agpl-3.0-only"
            | "agpl-3.0-or-later"
            | "unlicense"
            | "0bsd"
            | "cc0-1.0"
            | "epl-2.0"
            | "artistic-2.0"
    )
}
