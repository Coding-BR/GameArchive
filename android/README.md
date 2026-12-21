# GameArchive para Android

Aplicativo Kotlin independente, sem root ou Docker. O catálogo inicial contém metadados públicos exportados do banco local do GameArchive. O código dos projetos não é executado.

## Uso

1. Abra GameArchive e aguarde a importação inicial.
2. Use os filtros de console e tipo ou pesquise pelo nome.
3. Toque em um projeto para conferir a classificação, alterá-la, enfileirar o clone ou abrir a página original.
4. Para vários projetos, filtre primeiro e toque em **Enfileirar filtro**. Confirme a quantidade e use **Iniciar / pausar**.
5. Para descobrir novos projetos, use **Buscar GitHub**. A busca aceita consultas personalizadas e permite avançar páginas. **Adicionar URL** valida repositórios públicos de GitHub, GitLab e Codeberg.
6. Para copiar um clone para fora do armazenamento do aplicativo, toque no projeto e escolha **Exportar clone em ZIP**. O seletor do Android permite escolher o destino.

## Classificação

As regras locais usam título, descrição, tópicos e pistas do catálogo sobre o console de origem. Diferenciam Switch e Switch 2, Xbox 360 e outras famílias. O tipo distingue ferramentas de recompilação, emuladores e ports quando há indícios. Casos ambíguos podem ficar em **Revisar**. As classificações são estimativas e podem ser corrigidas manualmente.

A opção de revisão automática em **Configurações** envia os novos projetos encontrados ou adicionados após a ativação. A opção vem desativada e requer uma chave. Se a API falhar, as regras locais continuam valendo.

**IA · 12** revisa até 12 itens não revisados do filtro atual por chamada. Antes de enviar, o aplicativo mostra uma confirmação. A requisição envia somente nome, descrição e pistas públicas do catálogo ao OpenRouter. A resposta precisa usar as categorias previstas e apresentar evidência textual para aplicar uma classificação. O modelo é `openrouter/free` e a chamada exige suporte a saída estruturada. Se não houver provedor disponível, a classificação local permanece intacta.

Em **Configurações**, informe uma chave OpenRouter. Opcionalmente informe um token GitHub para aumentar os limites de busca de dados públicos. As chaves são cifradas com uma chave do Android Keystore e não são incluídas no código ou no backup do aplicativo. Crie a chave em https://openrouter.ai/keys . A modalidade gratuita tem limites de uso e disponibilidade variável. Consulte https://openrouter.ai/collections/free-models e https://openrouter.ai/docs/guides/features/structured-outputs .

## Armazenamento e downloads

Os clones Git ficam no diretório específico do aplicativo em armazenamento externo, organizados em `GameArchive/<CONSOLE>/<TIPO>/<nome-id>/`. Se o armazenamento externo não estiver disponível, usa o diretório interno. O Android pode impedir acesso direto pelo gerenciador de arquivos. Exporte para conservar uma cópia antes de desinstalar o aplicativo.

A fila clona um projeto por vez, em serviço de primeiro plano. A notificação permite pausar. O clone contém o checkout e o histórico Git obtido pelo JGit. Submódulos e objetos Git LFS não são baixados automaticamente. Após uma pausa ou interrupção, um clone incompleto é reiniciado. A atualização de um clone existente busca referências remotas e preserva os arquivos do checkout. A reserva de 512 MiB é verificada antes e durante operações quando o progresso está disponível. Repositórios grandes ainda podem exigir bastante espaço.

O ZIP inclui arquivos regulares do clone, inclusive `.git`, e ignora links simbólicos. Se a exportação falhar, o arquivo de destino pode ficar incompleto.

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
