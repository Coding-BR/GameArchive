# Roadmap de implementação

Status inicial do repositório. Marcar uma etapa como concluída somente após código e verificação de aceite.

## Fase 1 - núcleo

- [x] Workspace Cargo, CLI e configuração TOML
- [x] Migrations SQLite/FTS5 e IDs determinísticos
- [x] Importação JSON com snapshots brutos, hashes e proveniência
- [x] Classificador determinístico com regra/evidência persistida
- [x] Busca offline e exportação JSON/CSV
- [x] Testes offline de URL, licença, deduplicação e classificação

## Fase 2 - fontes e descoberta

- [ ] Adaptadores dos cinco catálogos com paginação/contagem/ETag
- [ ] Busca de repositórios no GitHub, GitLab e Codeberg
- [ ] Cursores persistentes e cobertura por páginas/janelas
- [ ] Exploração limitada de forks, links e projetos relacionados
- [ ] Revisão de esquemas com fixtures versionadas

## Fase 3 - espelhos

- [ ] Revalidação pública e de licença via API antes do clone
- [ ] Clone mirror em temporário, git fsck e promoção atômica
- [ ] Refs de retenção antes de fetch; sem prune/GC automático
- [ ] Manifestos por snapshot e registro de erro recuperável
- [ ] Testes de interrupção, remoção de branch e force-push

## Fase 4 - daemon e recuperação

- [ ] Fila persistente, lease e retentativa com backoff/jitter
- [ ] Agendamento configurável e parada graciosa
- [ ] Limites de API, Retry-After, limite de disco e cotas
- [ ] Retomada após reinício e recuperação de tarefas expiradas
- [ ] Simulações de 404/429/500 e indisponibilidade de rede

## Fase 5 - catálogo

- [ ] Filtros completos por jogo, plataforma, método, ABI, licença, estado e data
- [ ] Relatórios de cobertura, erros e consumo de armazenamento
- [ ] Exportações JSON/CSV com evidências e proveniência
- [ ] Operação offline validada depois da importação

## Fase 6 - expansão opcional

- [ ] LFS, submódulos e assets de release com consentimento/configuração explícitos
- [ ] Backup SQLite e procedimento de restauração testado
- [ ] Interface local e MCP somente leitura
- [ ] Pacotes para instalação como serviço Windows/systemd
