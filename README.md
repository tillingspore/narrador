# Narrador

Projeto pessoal criado para transformar livros em audiolivros locais e ouvir sem depender de internet ou serviços externos — no navegador, no celular Android ou em uma Android TV / Chromecast pela rede local.

## O que o projeto faz

- **Síntese de voz local em português (pt-BR):** suporte a Piper, Kokoro (`sherpa-onnx` 1.13.8) e vozes com emoção baseadas no Chatterbox pt-BR convertido para ONNX (`Contadora` e `Suspense`).
- **Texto acompanhando a fala:** interface web e apps Android com destaque frase a frase, navegação por capítulos, persistência de progresso e preferência de leitura.
- **Cache em OGG/Opus (~20 MB/h) com modo janela:** livros pequenos são gerados por inteiro; livros acima do limite (padrão 100 MiB) mantêm o capítulo atual, os 2 anteriores e o trecho à frente, apagando os mais antigos conforme a leitura avança.
- **Streaming na rede local:** o celular Android ou o servidor para PC expõem um servidor HTTPS pareado por código de 6 dígitos (descoberta via mDNS `_narrador._tcp`), enquanto o app de Android TV / Chromecast faz streaming com reserva local.

## Estrutura do repositório

| Caminho | Descrição |
| --- | --- |
| `servidor/`, `web/`, `expressivo/`, `./narrador` | App web local em Python (FastAPI) com HTML/CSS/JS sem build e serviço das vozes com emoção |
| `ferramentas/obter_modelos.py` | Verificação de tamanho e SHA-256 (e download quando houver URL confirmada) para `modelos/` |
| `testes/` | Suíte de testes Python (`pytest`) |
| `android/nucleo` | Núcleo compartilhado em Kotlin puro (regra da janela, importação TXT/EPUB, fila de geração, pareamento e servidor HTTPS) |
| `android/cliente` | Cliente Kotlin do protocolo compartilhado entre o app de TV e o simulador |
| `android/app` | App Android (Jetpack Compose + Media3 + `sherpa-onnx`) |
| `android/tv` | App para Android TV / Chromecast (Compose + ExoPlayer + descoberta NSD) |
| `android/pc` | Servidor/gerador JVM para computador sobre o `:nucleo`, com suporte a Chatterbox (CPU/GPU) e Kokoro |
| `android/tvteste` | Cliente JVM de linha de comando que simula a TV nos testes de ponta a ponta |
| `CONTRATO.md`, `contrato/` | Contrato da API web, protocolo v1 entre gerador e TV e casos JSON compartilhados da regra de janela |
| `docs/` | Especificação arquitetural de referência (`PROJETO.md`) e notas técnicas da versão Kotlin (`ANDROID.md`) |

## App web local (Python)

### Ambiente e modelos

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

### Como executar e testar

```bash
./narrador
```

Opções:
- `--porta N` — porta inicial (padrão: `8756`; se estiver ocupada, tenta a próxima livre)
- `--sem-navegador` — não abre o navegador automaticamente

O servidor escuta apenas em `127.0.0.1` e serve os arquivos de `web/` em `/`. Para rodar os testes:

```bash
.venv/bin/pytest
```

### Preparo em segundo plano e modo janela

No leitor, o botão **Preparar livro** gera o áudio em segundo plano para a voz escolhida e salva o cache em OGG/Opus (~20 MB/h). Dentro do painel você pode ouvir uma amostra curta da voz (`GET /api/vozes/amostra`), acompanhar o progresso, pausar/retomar e baixar um capítulo completo em **WAV** (PCM16 24 kHz).

Livros acima do limite configurado (padrão 100 MiB) entram no **modo janela**: o preparo pausa ao fechar a janela inicial e avança conforme a leitura. Se um trecho ainda não estiver pronto ou tiver sido apagado (HTTP 409), a tela avisa `Preparando este trecho…` e retoma na mesma frase assim que ficar disponível.

## Apps Android, Android TV e servidor PC (Kotlin)

Pré-requisitos: Java 21 (via `JAVA_HOME`; se não estiver definido e `mise` estiver instalado, `android/g.sh` tenta usá-lo) e Android SDK (via `ANDROID_HOME` ou `android/local.properties` com `sdk.dir=...`).

```bash
# Baixa a biblioteca sherpa-onnx 1.13.8 e o modelo Kokoro (fora do git)
android/baixar.sh

# Testes JVM (núcleo, cliente, servidor PC e simulador de TV)
android/g.sh :nucleo:test :cliente:test :pc:test :tvteste:test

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

## Vozes com emoção

`Contadora` e `Suspense` usam o Chatterbox pt-BR (Resemble AI, licença MIT) convertido para ONNX e comprimido. Na versão web (`expressivo/servico.py`), roda em processo separado no processador (~600 MB em `modelos/emocao`, sem PyTorch) e desliga após 10 minutos sem uso; no servidor PC (`android/pc/ajudante_voz.py`), também pode usar CUDA quando disponível.

A intensidade e as pausas seguem a pontuação e marcações do texto (`servidor/emocao.py`). Para criar outra voz, coloque um WAV de cerca de 10 segundos em `expressivo/vozes/`, siga as instruções em `expressivo/converter.py` e registre a voz em `servidor/vozes.py`.

## Créditos de vozes

As amostras de referência em `expressivo/vozes/` vêm de gravações do LibriVox em domínio público — veja os créditos em [expressivo/vozes/CREDITOS.md](expressivo/vozes/CREDITOS.md).

## Licença

Distribuído sob a licença MIT. Consulte [LICENSE](LICENSE).
