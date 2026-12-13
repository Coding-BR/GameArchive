use gamearchive::{
    classifier::{classify, is_compatible_license},
    database::Database,
    model::Candidate,
    urls::canonicalize_repo,
};
use serde_json::json;

#[test]
fn accepts_only_approved_https_repository_hosts() {
    let github = canonicalize_repo("https://github.com/example/port/tree/main/src").unwrap();
    assert_eq!(github.canonical_url, "https://github.com/example/port");
    let gitlab = canonicalize_repo("https://gitlab.com/group/subgroup/port.git").unwrap();
    assert_eq!(
        gitlab.canonical_url,
        "https://gitlab.com/group/subgroup/port"
    );
    assert!(canonicalize_repo("http://github.com/example/port").is_err());
    assert!(canonicalize_repo("https://user:secret@github.com/example/port").is_err());
    assert!(canonicalize_repo("https://example.com/example/port").is_err());
}

#[test]
fn license_gate_is_exact_and_conservative() {
    assert!(is_compatible_license("MIT"));
    assert!(is_compatible_license("Apache-2.0"));
    assert!(!is_compatible_license("NOASSERTION"));
    assert!(!is_compatible_license("Proprietary"));
    assert!(!is_compatible_license("MIT OR Proprietary"));
}

#[test]
fn classification_keeps_reproducible_evidence() {
    let class = classify(
        "Android static recompilation",
        "Native source port for Android",
        &["N64".into(), "recomp".into()],
        Some("C++"),
        false,
        Some("MIT"),
        true,
    );
    assert!(class.score >= 70);
    assert!(class.evidence.iter().any(|e| e.contains("licença")));
    assert!(
        class
            .evidence
            .iter()
            .any(|e| e.contains("referência do projeto"))
    );
    assert_eq!(class.rule_version, "2026-12-12.1");
}

#[test]
fn duplicate_source_records_share_one_project_and_repository() {
    let temp = tempfile::tempdir().unwrap();
    let db = Database::new(temp.path());
    db.initialize().unwrap();
    let class = classify(
        "Zelda Android port",
        "Native source port for Android",
        &["android".into()],
        Some("C++"),
        true,
        Some("MIT"),
        true,
    );
    for source in ["catalog-a", "catalog-b"] {
        let candidate = Candidate {
            source_id: source.into(),
            source_record_id: "zelda".into(),
            title: "Zelda Android port".into(),
            repository_url: Some("https://github.com/example/zelda-port".into()),
            description: "Native source port for Android".into(),
            license_hint: Some("MIT".into()),
            project_types: vec!["native-port".into()],
            platforms_origin: vec!["N64".into()],
            platforms_target: vec!["Android".into()],
            abis: vec!["arm64-v8a".into()],
            method: Some("source port".into()),
            status: Some("active".into()),
            topics: vec!["android".into()],
            language: Some("C++".into()),
            trusted_source: true,
            raw: json!({"id":"zelda"}),
        };
        db.upsert_candidate(&candidate, &class, None, None).unwrap();
    }
    let report = db.report_json().unwrap();
    assert_eq!(report["projects"], 1);
    assert_eq!(report["repositories"], 1);
    let found = db
        .search_projects(Some("Zelda"), Some("android"), Some("native-port"), 10)
        .unwrap();
    assert_eq!(found.len(), 1);
    assert_eq!(
        found[0].repository_url.as_deref(),
        Some("https://github.com/example/zelda-port")
    );
}

#[test]
fn unsupported_forge_links_remain_searchable_without_becoming_clone_targets() {
    let temp = tempfile::tempdir().unwrap();
    let db = Database::new(temp.path());
    db.initialize().unwrap();
    let candidate = Candidate {
        source_id: "unbaked-games".into(),
        source_record_id: "detail/example".into(),
        title: "Example upstream".into(),
        repository_url: Some("https://gitea.example.org/team/example".into()),
        description: "Public source project".into(),
        license_hint: None,
        project_types: vec!["source-port".into()],
        platforms_origin: vec!["PC".into()],
        platforms_target: vec!["Android".into()],
        abis: vec![],
        method: Some("source release".into()),
        status: Some("active".into()),
        topics: vec![],
        language: Some("C++".into()),
        trusted_source: true,
        raw: json!({"name":"Example upstream"}),
    };
    let class = classify(
        "Example upstream",
        "Public source project",
        &[],
        Some("C++"),
        true,
        None,
        true,
    );
    db.upsert_candidate(&candidate, &class, None, None).unwrap();
    let found = db.search_projects(Some("Example"), None, None, 10).unwrap();
    assert_eq!(found.len(), 1);
    assert_eq!(
        found[0].repository_url.as_deref(),
        Some("https://gitea.example.org/team/example")
    );
    assert_eq!(found[0].archive_state, None);
    assert_eq!(db.report_json().unwrap()["repositories"], 0);
}
