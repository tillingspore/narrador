# App Android (primeira versão)

Implementação em Kotlin do Narrador: app completo para telefone Android (importa, gera, toca
enquanto gera) com servidor HTTPS local para sincronização com o app de Android TV / Chromecast,
além do servidor para PC. O app Python serve como protótipo de referência de comportamento.

Regras de referência: `docs/PROJETO.md` (seções 6 e 7), `contrato/casos-janela/*.json`,
`contrato/PROTOCOLO.md`, `servidor/janela.py` e `web/` (aparência e textos).

## Módulos em `android/`

- `nucleo` (Kotlin puro, sem Android, testável na JVM): regra da janela, importação de TXT e EPUB,
  divisão em frases e blocos, armazenamento dos livros, fila de geração, posição e saltos, servidor do
  protocolo (NanoHTTPD), pareamento.
- `cliente` (Kotlin puro, testável na JVM): cliente do protocolo HTTP/HTTPS compartilhado entre a TV e o simulador.
- `app` (Android, Compose): motor de voz (sherpa-onnx 1.13.8), codificação Opus, serviços, tocador, telas.
- `tv` (Android TV / Chromecast, Compose): descoberta NSD, pareamento, biblioteca e reprodução com ExoPlayer.
- `pc` (JVM): servidor e gerador para computador sobre o `:nucleo`, com vozes Chatterbox (CPU/GPU) e Kokoro.
- `tvteste` (JVM, linha de comando): cliente que age como a TV para testes de ponta a ponta.

## Decisões fixas

- Voz: Kokoro multi-lang v1.0, `lang="pt-br"`, `lexicon=""`, `dataDir` = cópia de `espeak-ng-data`.
  Falantes: pf_dora=42, pm_alex=43, pm_santa=44. Nunca usar sherpa-onnx 2.x: pula palavras em português.
- Modelo em `assets/kokoro/` dentro do APK, lido direto dos assets; só `espeak-ng-data` é copiado para
  `filesDir`. O motor fica atrás de uma interface, para trocar por Piper depois.
- Armazenamento em arquivos: JSON gravado de forma atômica (arquivo temporário, fsync, rename).
  Áudio: um `.ogg` Opus por frase, nome = SHA-256 de `voz + "\n" + texto`.
- Sem acesso à internet em uso. A única rede é o servidor local, desligado por padrão.

## Regras que não podem falhar (erros já achados no protótipo)

- Bloco marcado pronto é conferido no disco (arquivo existe e não está vazio) ao abrir e ao retomar.
- Marcar o bloco como apagado antes de remover os arquivos.
- "Apagar áudio" e "preparar" do mesmo livro não se atravessam.
- Salto não apaga nada antes de 5 minutos **ouvidos** no novo ponto (tempo de relógio parado não conta),
  e isso sobrevive a reinício. Avanço de 1 a 3 frases é contíguo; ir do começo de um capítulo ao seguinte é salto.
- Frase que falha duas vezes é informada; o gerador não morre e a janela continua.
- A posição gravada muda o plano de geração na mesma operação; "pronto" é decidido sobre a posição atual.
- Nada apaga um arquivo que está sendo tocado ou enviado à TV.
- Nome de arquivo vindo da rede ou de um EPUB nunca forma caminho sem validação. EPUB é dado não
  confiável: limite de tamanho descompactado, sem entidades externas no XML.

## Android

- minSdk 29, targetSdk 36, compileSdk 37.1. Geração e servidor em serviço em primeiro plano com
  notificação e wake lock parcial; escolha o tipo de serviço sem o limite diário do `dataSync`.
- Tocador com Media3 e sessão de mídia: continua com a tela apagada.
- Gerar enquanto toca: começa a tocar quando o que há à frente cobre o que o gerador ainda não
  alcança, pela velocidade medida; senão mostra quanto falta, em vez de engasgar.
- Se estiver carregando ou não, o usuário decide; há a opção "só preparar carregando".
- Tela de medição: segundos de geração por segundo de áudio, temperatura, bateria, número de threads.
- NSD para anunciar o servidor; mostrar também o endereço IP e a porta.

## Telas

Biblioteca (importar, progresso, excluir), Leitor (texto com a frase destacada, tocar, frases e
capítulos, voz com amostra, preparar/pausar), TV (ligar servidor, endereço, digitar código, TVs
pareadas, revogar), Medição. Textos em português, tema claro e escuro, cores do protótipo web.

## Referências de medição e estado atual

Compilar e instalar (Java 21 via `JAVA_HOME` ou `mise`, Android SDK via `ANDROID_HOME` ou `android/local.properties` com `sdk.dir`):

```
android/baixar.sh                      # biblioteca de voz e modelo (não ficam no git)
android/g.sh :app:assembleDebug        # APK em android/app/build/outputs/apk/debug/
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
android/g.sh :nucleo:test :tvteste:test
```

Depois de mexer no núcleo, rodar `android/conferir_api.py` (instruções no próprio arquivo): os testes
rodam na JVM, que tem métodos Java ausentes no Android. Foi assim que os livros sumiam ao reabrir.

Provado no emulador (Android 16, x86_64): importar TXT, EPUB 2 e 3; gerar enquanto toca com a tela
apagada; retomar depois de o app ser morto; janela de armazenamento (com limites reduzidos só para o
teste); o livro ouvido passar na frente da fila; girar e trocar o tema; excluir e trocar de voz durante o uso; parear e transmitir
para o `tvteste` por `adb forward`; servidor escutando no IP da rede.

Medido em Galaxy S23 Ultra (Android 17), amostras curtas: segundos de geração por segundo de áudio
de 1,07 com 4 threads e 0,87 com 8; um livro de teste transmitido pelo Wi-Fi ficou em cerca de 0,85.
Pareamento e transmissão completa das 42 frases para o `tvteste` no PC por Wi-Fi funcionaram.

A TV é um Chromecast com Google TV 4K (`sabrina`), Android 14, **32 bits (armeabi-v7a)**, cerca de 2 GB de
memória e 0,9 GB livres. Ela alcança a porta 8757 do telefone. O app dela precisa incluir `armeabi-v7a`.

Ainda **não provado**: calor, bateria e velocidade em geração longa; tela apagada por muito tempo (economia
de energia da Samsung); descoberta mDNS a partir de outro aparelho (o S23 anuncia, o PC não recebeu resposta);
HTTPS a partir da própria TV; áudio ouvido por uma pessoa.

App da TV (`android/tv`), provado no Chromecast real: descoberta do telefone, pareamento, biblioteca, leitura
com som, pausa, salto de capítulo e reprodução com o telefone de tela apagada. Atraso entre frases além da
pausa de 300 ms: mediana 0,36 s (era 0,77 s). Tráfego com gzip (texto cerca de 73% menor, áudio cerca de 14%).

Limitações e pontos em aberto: pré-carregar o próximo áudio no tocador da TV para reduzir o atraso que
resta; o app do telefone não lembra, após reinstalar, que o servidor estava ligado; o foco some nos botões
quando o livro termina; o sotaque das vozes em português do Kokoro mistura Brasil e Portugal (a regra
`pt-br` está sendo aplicada; é limite das vozes).

## Narrador no PC (`android/pc`)

Gerador e servidor no computador, sobre o mesmo `:nucleo` do telefone, com as vozes com emoção (Contadora e
Suspense, Chatterbox) e as vozes Kokoro. A síntese roda em `ajudante_voz.py` (um processo por motor).

```bash
cd android
pc/preparar.sh          # cria os ambientes Python dentro de android/pc
./g.sh :pc:installDist
pc/build/install/pc/bin/pc   # abre em http://127.0.0.1:8760
```

Dados em `~/.local/share/narrador-pc`. Para a TV: liberar no firewall TCP 8757 e UDP 5353 só para a rede local.
A TV guarda o telefone e o PC; o botão **Trocar** alterna.

Medido na GTX 1650: 0,48 s por segundo de áudio na voz Contadora. Provado com o `tvteste` e no navegador.
Provado no Chromecast real: descoberta, pareamento, reprodução, reconexão e voltar ao PC pelo
**Trocar** sem novo código. Não provado: voltar ao telefone pelo **Trocar**. O app do telefone não recebe áudio do PC,
e as bibliotecas são separadas.

Limites conhecidos: "tentar de novo"
após falha vale para o livro ou bloco, não para uma frase; o servidor, o pareamento e o leitor de EPUB
não tiveram revisão independente; o APK tem cerca de 450 MB por causa do modelo de voz.
