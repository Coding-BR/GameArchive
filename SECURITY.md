# Política de segurança

- Feeds e repositórios são entrada não confiável.
- Não executar scripts, builds, hooks, submódulos ou conteúdo coletado.
- Não aceitar URLs Git fora de HTTPS em GitHub, GitLab.com e Codeberg.org.
- Nunca clonar repositórios privados, acima do limite de tamanho, fora dos hosts suportados ou com URL de clone divergente. O modo padrão também exige licença compatível e score mínimo. O modo explícito `--all-public` ignora apenas licença e score para uma cópia local; não redistribua conteúdo sem direitos.
- Não armazenar tokens em banco, snapshot ou logs. GITHUB_TOKEN é lido do ambiente apenas para chamadas de API.
- Não tentar contornar limites, autenticação, remoções ou permissões dos provedores.
- Não coletar ROMs, ISOs, BIOS, chaves, APKs ou arquivos comerciais.

Reporte vulnerabilidades ao mantenedor por canal privado antes de divulgar detalhes exploráveis.
