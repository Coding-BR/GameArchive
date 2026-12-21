# GameArchive

Acervo local pesquisável de ports, emuladores, recompilações e ferramentas de engenharia reversa. O projeto usa Rust, SQLite/FTS5 e Git CLI; depois da importação, busca e consulta funcionam sem internet.

## Princípios de segurança e escopo

- O GameArchive mantém espelhos somente locais de repositórios públicos. `archive --approved-only` exige licença compatível e score mínimo; `archive --all-public` ignora esses dois critérios quando o usuário solicita uma cópia local completa. Não redistribua espelhos sem os direitos correspondentes.
- Não baixa ROMs, ISOs, BIOS, chaves, assets comerciais, APKs nem releases binárias. LFS, submódulos e assets de release ficam fora do MVP.
- Conteúdo catalogado é dado não confiável. O programa não executa código, hooks, scripts, README ou arquivos coletados.
- Só aceita HTTPS em GitHub, GitLab.com e Codeberg.org para operações de repositório. Não contorna autenticação, limites de API ou restrições de acesso.
- Licença desconhecida mantém somente metadados e nunca entra na fila automática de espelhamento.
- Para catálogos em `raw.githubusercontent.com`, a ingestão tenta a API de conteúdo do GitHub se a conexão direta com o host raw falhar. Configure `GITHUB_TOKEN` para evitar o limite anônimo baixo da API.

## Android

O módulo [GameArchive para Android](android/README.md) inclui descoberta periódica de recompilações, triagem de código, filtros e exportação de clones para uma pasta compartilhada. Aceita URLs Git HTTPS públicas compatíveis com JGit e oferece revisão opcional pelo OpenRouter gratuito. As restrições de provedores do cliente Rust se aplicam à versão de desktop. Consulte o guia do módulo para compilar e configurar as chaves.

## Requisitos

- Rust stable (edition 2024), Cargo e Git no PATH.
- Windows ou Linux. O banco SQLite é incluído via rusqlite bundled.
- No Windows, o target MSVC também exige o linker do Visual Studio Build Tools com o componente de C++.
- Opcional: GITHUB_TOKEN com leitura de repositórios públicos para limites mais adequados da API.

## Compilar e iniciar

    cargo build --release
    ./target/release/gamearchive.exe init --root "./GameArchive"

No Linux, o binário fica em target/release/gamearchive.

O init cria config.toml no diretório atual, prepara o banco e as pastas de armazenamento. Ajuste config.toml antes de iniciar a coleta; config.example.toml contém os valores padrão e os intervalos sugeridos.

### Interface local do Windows

Execute `Abrir-GameArchive.cmd` para abrir o painel local. Ele mostra a lista de projetos e links de repositório, estado/licença, total no catálogo, total espelhado, quantos ainda não foram espelhados e o espaço ocupado. `Atualizar links` recarrega o índice; clicar num link abre o repositório no navegador. `Baixar todos públicos` inicia espelhamento local de todos os repositórios públicos do catálogo, mesmo sem licença informada ou score mínimo. Durante o clone, o painel identifica o projeto atual e permite pausar ou retomar o container Docker.

Use `Selecionar pasta…` para escolher a raiz onde serão mantidos banco, snapshots, manifests e espelhos. A escolha fica salva no perfil do Windows e é reutilizada ao abrir a interface. O token GitHub fica mascarado e pode ser salvo com DPAPI pelo botão `Salvar token`; ele nunca entra no TOML ou no log. O Docker Desktop precisa estar aberto.

## Fluxo recomendado

    gamearchive discover --all-sources
    gamearchive plan --dry-run
    gamearchive archive --approved-only --jobs 1
    gamearchive archive --all-public --jobs 1
    gamearchive sync --incremental
    gamearchive verify --all
    gamearchive search --platform android --type emulator
    gamearchive report --format json
    gamearchive daemon

discover importa os catálogos e percorre buscas públicas paginadas nos provedores. plan mostra os metadados e os motivos da classificação sem clonar nada. Ambos os modos de archive consultam o provedor para confirmar visibilidade pública, tamanho e URL. `--all-public` mantém os limites de tamanho e disco configurados e não concede permissão de redistribuição aos espelhos.

Use gamearchive --help e gamearchive comando --help para ver os argumentos e opções. Para usar outra configuração, passe --config caminho/config.toml antes do comando.

## Estrutura do acervo

    GameArchive/
      config.toml
      database/catalog.sqlite
      sources/<source>/<snapshot>.json
      repositories/<host>/<owner>/<repo>.git/
      manifests/<repo-id>/<snapshot>.json
      exports/  logs/  backups/  quarantine/

## Fontes importadas

Unbaked, Droid Recomp, OpenPortsGames, Awesome Reverse Engineered e PortHub Catalog. Os adaptadores leem JSON; não executam JavaScript ou páginas do catálogo. Endpoints e esquemas são configuração versionada, pois podem mudar.

## Estado do MVP

Veja ROADMAP.md para as etapas e aceite. A primeira coleta deve ser tratada como piloto: confira report, limite de disco e política de licenças antes de deixar o daemon em execução contínua.
