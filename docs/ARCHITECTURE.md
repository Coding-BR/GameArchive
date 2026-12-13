# Arquitetura

## Caminho dos dados

1. Adaptadores GET baixam feeds JSON por HTTPS, respeitam ETag e guardam o corpo bruto em armazenamento endereçado por SHA-256.
2. O parser extrai registros como dados não confiáveis, sem executar HTML, JavaScript ou código do repositório. Unbaked usa o índice geral para preencher uma fila persistente de detalhes por slug.
3. O normalizador aceita URLs Git somente nos hosts GitHub, GitLab.com e Codeberg.org; várias referências apontam para um único projeto/repositório e preservam a proveniência.
4. O classificador gera pontuação, categorias, evidências e versão da regra. Scores baixos e licenças desconhecidas ficam no catálogo.
5. O espelhador reconsulta o provedor. Só tenta clone HTTPS quando confirmou visibilidade pública, licença SPDX permitida, score suficiente, limite de tamanho e reserva de disco.
6. Git CLI é invocado com argumentos separados, sem shell. Hooks, prompts, configuração global/system, helpers de credencial e protocolo ext ficam desabilitados.
7. Cada mirror é clonado em staging, validado com git fsck, promovido para o armazenamento e registrado em manifestos. Antes de sync, cada ref atual recebe uma ref de retenção. Fetch não usa prune; não há GC automático.
8. SQLite/FTS5 indexa projetos e referências. Pesquisa, relatórios e exportação usam o banco local sem conexão externa.

## Estado e recuperação

Cada fonte mantém seu último ETag/hash e o histórico de execuções. Os detalhes do Unbaked têm fila SQLite e backoff; trabalhos repetidos são idempotentes. O daemon lê intervalos TOML, persiste execuções, pausa sem apagar tarefas e aceita Ctrl+C.

## Limites do MVP

Não baixa LFS, submódulos, assets/releases, ROMs, BIOS, chaves, APKs ou dados comerciais. A expansão de forks/links recursivos, consultas com janelas temporais, backup/restauração e algumas tarefas do daemon ainda estão no roadmap. O modo de busca respeita limites externos e não promete cobertura total.
