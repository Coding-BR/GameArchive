# Changelog

## 0.1.0 - início

- Estrutura Rust, SQLite/FTS5, configuração e CLI inicial.
- Adaptadores JSON com snapshots SHA-256 e proveniência.
- Fila paginada de detalhes Unbaked e buscas de repositórios em GitHub, GitLab e Codeberg.
- Classificação determinística com pontuação e evidências.
- Portão de licença/visibilidade/tamanho/espaço antes de clone.
- Espelhos Git mirror, validação fsck, refs de retenção e sincronização sem prune.
- Pesquisa offline, relatório JSON/CSV e modo daemon configurável.
# Alterações recentes

- Fallback da coleta de catálogos de `raw.githubusercontent.com` para a API de conteúdo do GitHub, com uso opcional de `GITHUB_TOKEN`.
- Links externos de projetos são mantidos como metadados pesquisáveis sem virarem alvos de clone.
- Catálogos OpenPorts e fichas detalhadas Unbaked reconhecem referências em estruturas `sources[]` e `projects[].url`.
- Painel WinForms lista projetos/links, estados, uso de disco, destino configurável e controles de pausa/retomada.
- Operações da interface executam em Runspace PowerShell dedicado; o export JSON usa buffer para reduzir gravações pequenas em volume Docker do Windows.
- Opção explícita `archive --all-public` espelha todos os repositórios públicos do catálogo sem exigir licença/score, preservando os limites de tamanho e disco e o uso local.

