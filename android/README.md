# GameArchive para Android

Aplicativo Kotlin independente, sem root ou Docker. O catálogo inicial contém metadados públicos exportados do banco local do GameArchive. O código dos projetos não é executado.

## Usar a biblioteca

- Escolha o console e o tipo, ou pesquise por nome. Em **Filtros**, combine coleção, conteúdo e servidor. A coleção de descobertas mostra as entradas mais recentes primeiro.
- Em **Menu**, faça buscas públicas no GitHub, GitLab.com, Codeberg ou Eden. A busca manual do GitHub tem paginação. Os demais serviços mostram a primeira página.
- Use **Menu → Adicionar URL Git** para cadastrar um endereço HTTPS público. Em outros servidores, cole a URL exata de clone, incluindo o sufixo .git quando necessário. O app consulta as referências remotas via JGit. Servidores Git com subgrupos, caminhos aninhados e portas HTTPS próprias são aceitos quando compatíveis com o cliente. Não há autenticação de clone privado, SSH ou git://. Tokens do GitHub só são usados na API do GitHub.
- Toque em um item para ver os indícios, verificar o código, corrigir a classificação ou enfileirar o clone. Em **Menu → Enfileirar seleção**, confira a quantidade e use **Iniciar / pausar fila**. A seleção manual pode incluir itens ainda não inspecionados.

## Monitor em segundo plano

Em **Monitor**, escolha uma plataforma e inicie. O padrão é Xbox 360. O WorkManager agenda uma busca aproximadamente a cada hora, com internet e bateria suficiente. O Android pode adiar a execução. O botão **Pausar monitor** cancela os ciclos futuros e interrompe a triagem entre operações. Uma requisição em curso pode terminar. A pausa da fila de downloads é independente.

A busca automática alterna consultas e páginas em GitHub, GitLab.com e Codeberg. A busca cobre uma amostra dos resultados. O monitor avalia até dez candidatos por ciclo e reutiliza inspeções recentes durante sete dias. Um HTTP 429 na busca pausa o provedor por duas horas. Os demais continuam. O monitor evita URLs repetidas e compara identificadores de árvores Git quando disponíveis nos dois registros. Forks e projetos parecidos podem continuar sob URLs distintas.

A notificação de um novo candidato usa o canal **Novas recompilações**, sujeito à permissão de notificações, som configurado e modo Não Perturbe. O monitor adiciona metadados ao catálogo. Para poupar armazenamento e dados móveis, o usuário inicia os clones.

## Perfis técnicos e descoberta

Em **Monitor** escolha a plataforma principal e marque os perfis adicionais de GTA VI para macOS, macOS para Android e Switch para Android. As buscas complementares usam o GitHub. Com Switch ou Switch 2 como plataforma principal ou o perfil Switch para Android ativo, o monitor também consulta o Eden. Ele alterna páginas de projetos públicos recentes sem exigir palavras no nome, pesquisa termos gerais e separa até dois candidatos por rodada para inspeção. Projetos com suporte declarado às duas gerações aparecem nos dois filtros com um único registro. Em **Filtros → Perfil técnico** selecione uma dessas rotas ou os candidatos Apple Silicon que ainda não identificam o jogo. A seleção de console continua valendo em conjunto. Limpe os filtros para voltar a todos.

O aplicativo começa por referências públicas e alterna consultas no conteúdo dos READMEs. Examina links entre projetos, nomes de componentes e receitas de compilação. Também revisita por rodada um item sem plataforma identificada do catálogo. Pode reconhecer combinações de carregadores, APIs gráficas e componentes de tradução mesmo sem palavras relevantes na descrição. Avalia até dois links relacionados por rodada, com fila local limitada a 150 referências. Analisa no máximo oito candidatos por ciclo sem token ou dez com token. A pesquisa é amostral e o resultado depende da disponibilidade dos provedores.

A identificação de um alvo usa sinais próprios do projeto. Uma simples menção ou um link de terceiros não comprova compatibilidade. O app separa camadas de compatibilidade, reescrita de código e ports. Mesmo projetos sem licença identificada podem passar na triagem. A classificação técnica não atribui permissões de redistribuição.

O arquivo de metadados `app/src/main/assets/references.tsv` registra inspeções públicas das referências, sem incorporar código externo. O app só usa essas evidências para corrigir uma amostra inconclusiva da mesma URL e revisão Git, preservando decisões manuais. Para regenerar após compilar, execute `tools/VerifyReferences.java` com Java 21 em modo de arquivo fonte, no diretório android, incluindo `app/build/tmp/kotlin-classes/debug` e o JAR kotlin-stdlib 2.2.20 no classpath. A ferramenta usa a CLI gh autenticada e as regras Kotlin locais. Recompile para incorporar a atualização.

## Como interpretar o resultado

- **Indícios de fonte e build** exige ao menos três arquivos de implementação relevantes fora de pastas de terceiros e um arquivo de compilação reconhecido. A presença de licença é uma informação independente e não determina se o projeto funciona. No monitor, os arquivos devem ser de linguagens usadas na implementação nativa. No GitHub, Eden e Codeberg o app também lê amostras de código e de arquivos de compilação. Em servidores Forgejo, a leitura usa uma revisão fixa e confere a contagem de caminhos distintos em até 16 páginas. Listagens incompletas vão para revisão. No GitLab a análise usa a listagem, com tamanhos quando disponíveis.
- **Em desenvolvimento** sinaliza indicações explícitas na descrição. Esses itens ficam separados para revisão.
- **Só binários ou APK** indica pacotes encontrados sem arquivos de implementação reconhecidos. Uma listagem truncada fica pendente de revisão.
- Outros servidores HTTPS recebem análise local após a clonagem. **Verificar código-fonte** reavalia o checkout quando houver um clone. Não se executa código dos repositórios.

Uma inspeção estática não comprova a completude, a licença efetiva, a disponibilidade de dependências ou o sucesso da compilação. A ausência de uma receita reconhecida pode deixar um projeto válido fora da busca automática. Buscas manuais continuam disponíveis para esses casos.

## OpenRouter

Em **Menu → Configurar chaves e IA**, salve uma chave criada em [OpenRouter](https://openrouter.ai/keys) e marque a revisão automática se quiser usá-la nas descobertas. A chave fica cifrada por uma chave do Android Keystore. O token opcional do GitHub aumenta a capacidade de busca pública.

A revisão envia nomes, descrições e pistas públicas do catálogo, incluindo nomes de arquivos encontrados pelo monitor. Não envia o clone ou o conteúdo dos arquivos. A API é chamada em lotes de até 12, com o modelo `openrouter/free` e respostas estruturadas. A classificação da IA passa por validação local. O monitor mantém as regras locais se o serviço estiver indisponível. A opção **Revisar até 12 com IA** funciona sob demanda. Consulte os [limites do OpenRouter](https://openrouter.ai/collections/free-models).

## Pasta compartilhada e cópias

Crie **GameArchive** na raiz do armazenamento interno e selecione a pasta em **Pasta → Escolher pasta**. O seletor Android concede acesso somente ao destino escolhido. Use **Copiar locais** para exportar clones anteriores. Novos clones e atualizações geram arquivos em `GameArchive/<console>/<tipo>/<projeto>-<id>-<revisão>.zip`. Cada revisão ocupa espaço extra. Uma cópia existente com o mesmo nome é mantida. O arquivo inclui o checkout e o diretório .git, sem links simbólicos. Submódulos e objetos LFS não são obtidos automaticamente.

Os clones de trabalho permanecem na área do aplicativo. O fetch atualiza referências e preserva os arquivos do checkout. O identificador do ZIP usa a revisão da branch remota rastreada quando disponível. A fila clona um projeto por vez, reserva 512 MiB durante o progresso e reinicia clones incompletos. Antes de desinstalar, confira as cópias na pasta compartilhada. O seletor também permite exportar um ZIP individual.

A interface Kotlin `ArchiveTarget` separa a gravação do mecanismo Git. Uma futura implementação para Cloudflare R2 ou outro serviço poderá receber o fluxo ZIP com credenciais temporárias, validação e política de retenção. Esta versão só implementa o destino escolhido pelo seletor Android e não configura uma conta de nuvem.

## Compilar

Requisitos JDK 17 ou superior, Android SDK 36 e acesso aos repositórios Maven na primeira compilação.

No Windows, dentro de `android`:

    .\gradlew.bat :app:testDebugUnitTest :app:assembleDebug

O APK fica em `app/build/outputs/apk/debug/app-debug.apk`. Para instalar em um aparelho autorizado no ADB

    adb install -r app/build/outputs/apk/debug/app-debug.apk

O APK de debug serve para testes. Para distribuição, configure uma assinatura de release própria.

## Atualizar o catálogo inicial

O arquivo `app/src/main/assets/catalog.json` contém apenas metadados públicos do banco. Para gerar uma nova versão a partir do banco do desktop

    python tools/export_catalog.py ../GameArchive/database/catalog.sqlite app/src/main/assets/catalog.json

A importação inicial ocorre uma vez por instalação. Atualizar o APK preserva o catálogo e as decisões existentes. Novas buscas no GitHub e adições por URL atualizam o catálogo no próprio aparelho.

## Validação

Os testes unitários cobrem distinção de consoles, tipos e validação de URLs. A aplicação também foi instalada no NX809J e validada com importação do catálogo, busca pública e clone Git real. A integração OpenRouter requer uma chave válida para teste de ponta a ponta.
