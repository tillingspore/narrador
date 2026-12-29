# Narrador

Projeto pessoal criado para transformar livros em audiolivros locais e ouvir sem depender de internet ou serviços externos — no navegador, no celular Android ou em uma Android TV / Chromecast pela rede local.

**Stack:** Python 3.12 · FastAPI · SQLite · Playwright · Kotlin · Gradle (multi-módulo) · Jetpack Compose · Media3 / ExoPlayer · NanoHTTPD · JmDNS · ONNX Runtime (CPU e CUDA) · `sherpa-onnx` · Piper · Kokoro · Chatterbox pt-BR · OGG/Opus

## Arquitetura

```mermaid
flowchart LR
    L["Livros (EPUB, PDF, TXT, etc.)"] --> E["Extratores e Divisão em Frases"]
    E --> N["Núcleo e Regra de Janela (Python e Kotlin · 13 casos JSON)"]
    N --> T["Motores TTS Locais (Piper · Kokoro · Chatterbox ONNX)"]
    T --> C["Cache OGG/Opus (~20 MB/h)"]
    C --> W["Web Local (127.0.0.1)"]
    C --> S["Servidor HTTPS + mDNS (_narrador._tcp)"]
    S --> A["App Android (Compose + Media3)"]
    S --> TV["Android TV / Chromecast (ExoPlayer)"]
```

## Destaques técnicos

- **Contrato compartilhado entre linguagens:** regra pura de janela de armazenamento implementada em Python (`servidor/janela.py`) e Kotlin (`android/nucleo/src/main/kotlin/br/narrador/nucleo/Janela.kt`), validada pelos mesmos 13 casos JSON em `contrato/casos-janela/`.
- **Inferência local em CPU e GPU:** suporte a Piper, Kokoro (`sherpa-onnx` 1.13.8 embarcado no Android) e Chatterbox pt-BR convertido para ONNX quantizado (sem PyTorch em runtime), com KV-cache na GPU via `io_binding` no servidor PC (`android/pc/ajudante_voz.py`) e modulação de emoção/pausa a partir do texto (`servidor/emocao.py`).
- **Streaming local e segurança offline-first:** servidor HTTPS local com pareamento por código de 6 dígitos, fixação de certificado na primeira conexão (TOFU), chave Bearer armazenada apenas como SHA-256, descoberta via mDNS (`_narrador._tcp`), `Range` (`206`), `ETag` (`304`) e gzip; gravações atômicas (`tmp` + `fsync` + `rename`) e proteção contra path traversal, XXE (`defusedxml`) e zip-bomb (detecção de 29 extensões por magic bytes no app web).
- **Qualidade e testes automatizados:** 47 testes Kotlin/JVM (`:nucleo`, `:cliente`, `:pc` e simulador ponta a ponta `:tvteste`), 124 testes Python (`pytest` + Playwright) e verificador estático de bytecode Java contra o `minSdk 29` (`android/conferir_api.py`).

## Estrutura do repositório

| Caminho | Descrição |
| --- | --- |
| `servidor/`, `web/`, `expressivo/`, `./narrador` | App web local em Python (FastAPI) com HTML/CSS/JS sem build e serviço das vozes com emoção |
| `ferramentas/obter_modelos.py` | Verificação de tamanho e SHA-256 (e download quando houver URL confirmada) para `modelos/` |
| `testes/` | Suíte de testes Python (`pytest` + Playwright) |
| `android/nucleo` | Núcleo compartilhado em Kotlin puro (regra da janela, importação TXT/EPUB, fila de geração, pareamento e servidor HTTPS) |
| `android/cliente` | Cliente Kotlin do protocolo compartilhado entre o app de TV e o simulador |
| `android/app` | App Android (Jetpack Compose + Media3 + `sherpa-onnx`) |
| `android/tv` | App para Android TV / Chromecast (Compose + ExoPlayer + descoberta NSD) |
| `android/pc` | Servidor/gerador JVM para computador sobre o `:nucleo`, com suporte a Chatterbox (CPU/GPU) e Kokoro |
| `android/tvteste` | Cliente JVM de linha de comando que simula a TV nos testes de ponta a ponta |
| `CONTRATO.md`, `contrato/` | Contrato da API web, protocolo v1 entre gerador e TV e casos JSON compartilhados da regra de janela |
| `docs/` | Especificação arquitetural de referência (`PROJETO.md`) e notas técnicas da versão Kotlin (`ANDROID.md`) |

## Como executar e testar

### App web local (Python)

Recrie o ambiente Python 3.12 com as versões travadas em `requirements.lock`:

```bash
uv venv -p 3.12 .venv
uv pip install -r requirements.lock
```

Para conferir os arquivos em `modelos/` (tamanho e SHA-256):

```bash
python3 ferramentas/obter_modelos.py --verificar
```

Os pesos dos modelos não vão no repositório. Sem `--verificar`, o script explica como obter cada arquivo (incluindo os modelos gerados por `expressivo/converter.py`).

```bash
./narrador
```

Opções:
- `--porta N` — porta inicial (padrão: `8756`; se estiver ocupada, tenta a próxima livre)
- `--sem-navegador` — não abre o navegador automaticamente

O servidor escuta apenas em `127.0.0.1` e serve os arquivos de `web/` em `/`. Para rodar os testes Python (os testes que sintetizam áudio exigem os pesos em `modelos/`):

```bash
.venv/bin/pytest
```

### Apps Android, Android TV e servidor PC (Kotlin)

Pré-requisitos: Java 21 (via `JAVA_HOME`; se não estiver definido e `mise` estiver instalado, `android/g.sh` tenta usá-lo) e Android SDK (via `ANDROID_HOME` ou `android/local.properties` com `sdk.dir=...`).

```bash
# Testes JVM (núcleo, cliente, servidor PC e simulador de TV — rodam sem baixar os pesos)
android/g.sh :nucleo:test :cliente:test :pc:test :tvteste:test

# Baixa a biblioteca sherpa-onnx 1.13.8 e o modelo Kokoro (fora do git)
android/baixar.sh

# APKs debug
android/g.sh :app:assembleDebug
android/g.sh :tv:assembleDebug
```

Após alterar `android/nucleo`, vale rodar `android/conferir_api.py` (instruções no topo do arquivo) para detectar chamadas Java inexistentes no `minSdk 29`.

### Servidor no PC (`android/pc`)

Usa o mesmo `:nucleo` do telefone para gerar áudio com vozes com emoção (Chatterbox em GPU ou CPU) e Kokoro, servindo tanto no navegador quanto para o app da TV:

```bash
cd android
pc/preparar.sh                # cria os ambientes Python locais dentro de android/pc
./g.sh :pc:installDist
pc/build/install/pc/bin/pc    # abre em http://127.0.0.1:8760
```

Por padrão os dados ficam em `~/.local/share/narrador-pc` (configurável por `NARRADOR_DADOS`), o modelo de emoção é procurado em `modelos/emocao` na raiz do repositório (`NARRADOR_MODELO_EMOCAO`) e o Kokoro em `android/app/src/main/assets/kokoro` (`NARRADOR_MODELO_KOKORO`).

## Preparo em segundo plano, modo janela e vozes com emoção

No leitor web, o botão **Preparar livro** gera o áudio em segundo plano para a voz escolhida e salva o cache em OGG/Opus (~20 MB/h). Dentro do painel você pode ouvir uma amostra curta da voz (`GET /api/vozes/amostra`), acompanhar o progresso, pausar/retomar e baixar um capítulo completo em **WAV** (PCM16 24 kHz).

Livros acima do limite configurado (padrão 100 MiB) entram no **modo janela**: apenas o capítulo atual, os 2 anteriores e o trecho à frente ficam em disco, apagando os mais antigos conforme a leitura avança (com espera de 5 minutos ouvidos antes de descartar dados após um salto de capítulo). Se um trecho ainda não estiver pronto ou tiver sido apagado (HTTP 409), a tela avisa `Preparando este trecho…` e retoma na mesma frase assim que ficar disponível.

`Contadora` e `Suspense` usam o Chatterbox pt-BR (Resemble AI, licença MIT) convertido para ONNX e comprimido. Na versão web (`expressivo/servico.py`), roda em processo separado no processador (~600 MB em `modelos/emocao`, sem PyTorch) e desliga após 10 minutos sem uso; no servidor PC (`android/pc/ajudante_voz.py`), também pode usar CUDA quando disponível. Para criar outra voz, coloque um WAV de cerca de 10 segundos em `expressivo/vozes/`, siga as instruções em `expressivo/converter.py` e registre a voz em `servidor/vozes.py`.

## Créditos de vozes

As amostras de referência em `expressivo/vozes/` vêm de gravações do LibriVox em domínio público — veja os créditos em [expressivo/vozes/CREDITOS.md](expressivo/vozes/CREDITOS.md).

## Licença

Distribuído sob a licença MIT. Consulte [LICENSE](LICENSE).
