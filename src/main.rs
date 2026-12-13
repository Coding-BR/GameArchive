use anyhow::{Context, Result, bail};
use clap::{Args, Parser, Subcommand, ValueEnum};
use std::{
    io::{BufWriter, Write},
    path::PathBuf,
};
use tracing_subscriber::EnvFilter;

use gamearchive::{
    archive,
    config::{self, Config},
    database::Database,
    discovery,
    providers::Providers,
    scheduler,
};

#[derive(Parser)]
#[command(
    name = "gamearchive",
    version,
    about = "Acervo local e preservação responsável de ports e emuladores"
)]
struct Cli {
    #[arg(
        long,
        global = true,
        default_value = "config.toml",
        help = "Caminho da configuração TOML"
    )]
    config: PathBuf,
    #[command(subcommand)]
    command: Command,
}

#[derive(Subcommand)]
enum Command {
    Init(InitArgs),
    Discover(DiscoverArgs),
    Plan(PlanArgs),
    Archive(ArchiveArgs),
    Sync(SyncArgs),
    Verify(VerifyArgs),
    Search(SearchArgs),
    Report(ReportArgs),
    Scheduler(SchedulerArgs),
    Daemon,
}

#[derive(Args)]
struct InitArgs {
    #[arg(long, default_value = "./GameArchive")]
    root: PathBuf,
}

#[derive(Args)]
struct DiscoverArgs {
    #[arg(long,action=clap::ArgAction::SetTrue,help="Importa todos os catálogos configurados")]
    all_sources: bool,
    #[arg(long, help = "Não consulta as APIs de busca de provedores")]
    no_search: bool,
}

#[derive(Args)]
struct PlanArgs {
    #[arg(long, help = "Exibe o plano sem alterar estado ou iniciar clones")]
    dry_run: bool,
    #[arg(long, default_value_t = 100)]
    limit: usize,
}

#[derive(Args)]
struct ArchiveArgs {
    #[arg(
        long,
        help = "Exige confirmação pública/licença compatível e score mínimo"
    )]
    approved_only: bool,
    #[arg(
        long,
        help = "Espelha todos os repositórios públicos do catálogo sem exigir licença ou score; aplica os limites de tamanho e espaço, e destina os mirrors somente ao acervo local"
    )]
    all_public: bool,
    #[arg(long, default_value_t = 1)]
    jobs: usize,
}

#[derive(Args)]
struct SyncArgs {
    #[arg(long, help = "Cria refs locais de retenção e atualiza sem prune")]
    incremental: bool,
}

#[derive(Args)]
struct VerifyArgs {
    #[arg(long,action=clap::ArgAction::SetTrue)]
    all: bool,
}

#[derive(Args)]
struct SearchArgs {
    #[arg(long)]
    query: Option<String>,
    #[arg(long)]
    platform: Option<String>,
    #[arg(long = "type")]
    project_type: Option<String>,
    #[arg(long, default_value_t = 100)]
    limit: usize,
    #[arg(long)]
    export: Option<PathBuf>,
}

#[derive(Clone, ValueEnum)]
enum OutputFormat {
    Json,
    Csv,
}

#[derive(Args)]
struct ReportArgs {
    #[arg(long,value_enum,default_value_t=OutputFormat::Json)]
    format: OutputFormat,
    #[arg(long)]
    output: Option<PathBuf>,
}

#[derive(Args)]
struct SchedulerArgs {
    #[command(subcommand)]
    action: SchedulerAction,
}

#[derive(Subcommand)]
enum SchedulerAction {
    Status,
    Pause,
    Resume,
}

#[tokio::main]
async fn main() -> Result<()> {
    tracing_subscriber::fmt()
        .with_env_filter(
            EnvFilter::try_from_default_env().unwrap_or_else(|_| EnvFilter::new("info")),
        )
        .init();
    let cli = Cli::parse();
    if let Command::Init(args) = &cli.command {
        config::initialize(&cli.config, &args.root)?;
        let config = Config::load(&cli.config)?;
        let db = Database::new(&config.data_root(&cli.config));
        db.initialize()?;
        println!("Configuração criada: {}", cli.config.display());
        println!("Acervo inicializado: {}", db.root().display());
        return Ok(());
    }

    let config = Config::load(&cli.config)?;
    let db = Database::new(&config.data_root(&cli.config));
    db.initialize()
        .context("inicializando armazenamento local")?;

    match cli.command {
        Command::Init(_) => unreachable!(),
        Command::Discover(args) => {
            let _ = args.all_sources;
            let providers = Providers::new(config.clone())?;
            let summary =
                discovery::discover_all(&config, &cli.config, &db, &providers, !args.no_search)
                    .await?;
            println!(
                "Catálogos: {} ok, {} sem alteração, {} com erro. Candidatos importados: {}. Repositórios da busca: {}. Páginas: {}. Detalhes Unbaked: {} consultas / {} registros.",
                summary.sources_ok,
                summary.sources_skipped,
                summary.source_errors,
                summary.records_seen,
                summary.repositories_seen,
                summary.forge_pages,
                summary.detail_requests,
                summary.detail_records
            );
            for error in summary.errors {
                eprintln!("ERRO: {error}");
            }
        }
        Command::Plan(args) => {
            let rows = db.repositories_to_archive(args.limit)?;
            println!(
                "PLANO (dry-run={}): {} candidatos; limite de score {}.",
                args.dry_run,
                rows.len(),
                config.discovery.minimum_archive_score
            );
            for r in rows {
                let decision = if r.score < config.discovery.minimum_archive_score {
                    "REVISAR: score baixo"
                } else {
                    "VALIDAR API/licença antes de espelhar"
                };
                println!(
                    "{} | score={} | license={} | {} | {}",
                    decision,
                    r.score,
                    r.license_spdx.as_deref().unwrap_or("desconhecida"),
                    r.title,
                    r.canonical_url
                );
                if !r.evidence.is_empty() {
                    println!("  evidência: {}", r.evidence.join("; "));
                }
            }
        }
        Command::Archive(args) => {
            if !args.approved_only && !args.all_public {
                bail!(
                    "escolha --approved-only ou --all-public; ambos validam que o repositório é público e respeitam os limites de tamanho e espaço"
                );
            }
            let providers = Providers::new(config.clone())?;
            let result = if args.all_public {
                archive::archive_all_public(&config, &db, &providers, args.jobs).await?
            } else {
                archive::archive_approved(&config, &db, &providers, args.jobs).await?
            };
            println!(
                "Espelhados: {}. Ignorados/revisão: {}. Erros: {}.",
                result.archived,
                result.skipped,
                result.errors.len()
            );
            for e in result.errors {
                eprintln!("ERRO: {e}");
            }
        }
        Command::Sync(args) => {
            if !args.incremental {
                bail!(
                    "a sincronização requer --incremental para preservar refs e desabilitar prune"
                );
            }
            let result = archive::sync_incremental(&config, &db).await?;
            println!(
                "Espelhos atualizados: {}. Sem ação: {}. Erros: {}.",
                result.archived,
                result.skipped,
                result.errors.len()
            );
            for e in result.errors {
                eprintln!("ERRO: {e}");
            }
        }
        Command::Verify(args) => {
            let _ = args.all;
            let result = archive::verify_all(&db).await?;
            println!(
                "Integridade aprovada: {}. Repositórios ausentes/erros: {}.",
                result.archived,
                result.errors.len()
            );
            for e in result.errors {
                eprintln!("ERRO: {e}");
            }
        }
        Command::Search(args) => {
            let rows = db.search_projects(
                args.query.as_deref(),
                args.platform.as_deref(),
                args.project_type.as_deref(),
                args.limit,
            )?;
            if let Some(path) = args.export {
                let file = std::fs::File::create(&path)
                    .with_context(|| format!("criando {}", path.display()))?;
                let mut writer = BufWriter::new(file);
                serde_json::to_writer_pretty(&mut writer, &rows)?;
                writer
                    .flush()
                    .with_context(|| format!("gravando {}", path.display()))?;
                println!(
                    "{} registros exportados para {}",
                    rows.len(),
                    path.display()
                );
            } else {
                for row in &rows {
                    println!(
                        "{} | {} | {} | {} | {}",
                        row.title,
                        row.project_types,
                        row.platforms_origin,
                        row.repository_url.as_deref().unwrap_or("(sem repo)"),
                        row.archive_state.as_deref().unwrap_or("metadados")
                    );
                }
                println!("Total: {}", rows.len());
            }
        }
        Command::Report(args) => {
            let output = match args.format {
                OutputFormat::Json => serde_json::to_string_pretty(&db.report_json()?)?,
                OutputFormat::Csv => {
                    let rows = db.search_projects(None, None, None, usize::MAX)?;
                    let mut writer = csv::Writer::from_writer(vec![]);
                    for row in &rows {
                        writer.serialize(row)?;
                    }
                    String::from_utf8(writer.into_inner()?).context("CSV inválido")?
                }
            };
            if let Some(path) = args.output {
                std::fs::write(&path, output.as_bytes())
                    .with_context(|| format!("gravando {}", path.display()))?;
                println!("Relatório gravado: {}", path.display());
            } else {
                print!("{output}");
            }
        }
        Command::Scheduler(args) => match args.action {
            SchedulerAction::Status => println!(
                "{}",
                serde_json::to_string_pretty(&scheduler::status(&config, &db)?)?
            ),
            SchedulerAction::Pause => {
                db.set_paused(true)?;
                println!("Daemon pausado; nenhum ciclo novo será iniciado.");
            }
            SchedulerAction::Resume => {
                db.set_paused(false)?;
                println!("Daemon retomado.");
            }
        },
        Command::Daemon => {
            let providers = Providers::new(config.clone())?;
            scheduler::run_daemon(&config, &cli.config, &db, &providers).await?;
        }
    }
    Ok(())
}
