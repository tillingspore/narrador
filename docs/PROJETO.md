# Narrador em dois aparelhos: projeto de implementação

Documento original de arquitetura (2026-12-23), mantido como referência das regras da janela, estados e protocolo. Para a implementação atual e instruções de uso, veja `README.md` e `docs/ANDROID.md`.

## 1. Objetivo

Ouvir livros num **Chromecast com Google TV**, com o áudio gerado por um único
**gerador** à escolha: um Galaxy S23 Ultra ou um computador. Dois aparelhos bastam.

O Chromecast funciona como um serviço de streaming: mostra o texto, toca e mantém só
uma reserva à frente. O gerador importa, gera, guarda e serve.

## 2. Requisitos

| ID | Requisito | Falha se |
|---|---|---|
| R1 | Livro com até 100 MB de áudio só fica pronto com 100% gerado | dá para tocar antes do fim |
| R2 | Livro maior gera até fechar o capítulo que atinge 100 MB e pausa | continua gerando sem a leitura avançar |
| R3 | Com a leitura avançando, mantém o capítulo atual e 2 anteriores, apaga os mais antigos e gera adiante | o disco cresce sem parar, ou apaga o que está tocando |
| R4 | O Chromecast toca por streaming, com reserva à frente, sem guardar o livro | uma queda curta de Wi-Fi interrompe a voz |
| R5 | No telefone, gera enquanto carrega | gasta bateria gerando sem permissão do usuário |
| R6 | Voz com emoção quando o aparelho der conta; senão, alternativa | a voz é trocada sem o usuário saber |
| R7 | Sem internet durante o uso; áudio em Opus nos testes | depende de serviço externo |

O computador e o telefone também devem tocar: o computador já toca hoje, e o telefone
ganha um tocador na fase 6. Fora da primeira versão: iPhone, loja de aplicativos,
destaque palavra por palavra no Chromecast e importar PDF ou imagem no telefone.

## 3. Visão geral

```
 GERADOR (computador ou S23)                      CHROMECAST
 ┌──────────────────────────────┐                ┌──────────────────────┐
 │ importar → roteiro           │                │ escolher livro       │
 │ gerar voz → Opus             │  Wi-Fi local   │ tocar e destacar     │
 │ janela de armazenamento      │ ◄── posição ── │ reserva de 15 min    │
 │ servidor de rede             │ ── áudio ────► │ controle remoto      │
 └──────────────────────────────┘                └──────────────────────┘
```

O gerador é o servidor e o Chromecast é o cliente. O gerador precisa estar ligado e
na mesma rede enquanto se ouve.

## 4. Padrões de arquitetura

**Portas e adaptadores.** As regras (janela, estados, roteiro) não sabem qual voz,
banco, rede ou aparelho está em uso.

| Porta | Computador | S23 | Chromecast |
|---|---|---|---|
| Importador | extratores atuais (Python) | EPUB e TXT (Kotlin) | não tem |
| Motor de voz | Piper, Kokoro, Chatterbox atuais | ONNX Runtime | não tem |
| Armazenamento | SQLite + arquivos | Room + arquivos | cache temporário |
| Transporte | servidor HTTPS | servidor HTTPS | cliente HTTPS |
| Tocador | web atual | Media3 (fase 6) | Media3 (ExoPlayer) |

**Contrato antes do código.** Os dois geradores são programas diferentes, em linguagens
diferentes. O que os mantém iguais é a pasta `contrato/`: o esquema do manifesto, a
descrição do protocolo e **casos de teste da janela em JSON**, que a versão Python e a
versão Kotlin precisam passar.

### Repositório

```
contrato/          manifesto.schema.json, protocolo.md, casos-janela/*.json
servidor/  web/    gerador no computador (como hoje)
android/
  nucleo/          Kotlin puro: modelos, janela, protocolo
  tocador-tv/      app do Chromecast
  gerador/         app do telefone
  voz/             motor de voz em ONNX
docs/              este projeto e as decisões
testes/
```

## 5. Dados

### Capítulo e bloco

A regra de armazenamento conta **capítulos**. O **bloco** é só uma unidade interna de
geração e envio: um capítulo longo é dividido, entre frases, em blocos de uns 15
minutos. Um livro sem capítulos usa as partes que o app já cria na importação.

Tamanho: cerca de 20 MB por hora com a voz com emoção e 10 MB com a Piper (medida
curta). Portanto 100 MB são de 5 a 10 horas.

### Manifesto (um por livro e voz)

```json
{
  "versao": 1,
  "livro": {"id": "…", "titulo": "…", "autor": "…"},
  "voz": {"id": "chatterbox:contadora", "motor_versao": "v1"},
  "modo": "janela",
  "blocos": [
    {"indice": 0, "capitulo": 0, "titulo": "…", "estado": "apagado"},
    {"indice": 3, "capitulo": 1, "titulo": "…", "estado": "pronto", "bytes": 2400000,
     "frases": [{"i": 0, "tipo": "paragrafo", "texto": "…",
                 "audio": "9f2c….opus", "ms": 4200, "pausa_ms": 0}]}
  ]
}
```

O nome do áudio é o mesmo hash que o cache atual usa. A pausa só vem dentro do áudio
na voz com emoção (`expressivo/servico.py` a acrescenta). Nas vozes Piper e Kokoro o
arquivo não tem pausa, e o manifesto a informa em `pausa_ms` para o tocador aplicar.
A posição de leitura fica no gerador, que a recebe de quem toca.

## 6. Regra de armazenamento

Vale por livro e voz. `p` é o bloco da posição de leitura (o primeiro, num livro não
lido) e `c` é o capítulo dele.

**Livro que nunca passou de 100 MB:** gera tudo, do início. Terminou: modo `inteiro`,
pronto, e nada é apagado.

**Ao passar de 100 MB:** modo `janela`. O espaço é preenchido nesta ordem:

1. o bloco `p`, sempre, mesmo que precise passar do limite por um momento;
2. pelo menos 1 hora de áudio a partir de `p`;
3. o que já foi lido: o capítulo `c`, depois `c-1`, depois `c-2`;
4. o que sobrar vai para a frente, até terminar o capítulo que atinge 100 MB.

Capítulos anteriores a `c-2` são apagados. Para abrir espaço, sai primeiro o que está
mais longe à frente e depois o mais antigo atrás.

**Exceções para capítulos enormes** (proposta):

- O capítulo é fechado bloco a bloco enquanto couber em 150 MB.
- Se o que foi lido não couber junto com 1 hora à frente, saem os blocos mais antigos,
  mesmo de `c-2`, `c-1` ou `c`, mantendo sempre os 2 últimos blocos ouvidos.

**Como o modo é decidido:** pela soma do livro inteiro, com o tamanho real do que já foi
gerado (guardado mesmo depois de apagar) e o estimado no resto. Coube em 100 MB,
`inteiro`; passou, `janela`. Um livro preparado antes desta regra fica marcado para
preservar e nada dele é apagado.

**Saltos:** ao mudar de capítulo por salto, a geração no ponto novo começa, mas nada é
apagado antes de 5 minutos ouvidos ali. Voltando ao capítulo confirmado antes disso, o
salto é cancelado e nada se perde. O uso pode passar do limite nesse intervalo.

- **Avanço contíguo:** avançar de 1 a 3 frases seguidas na ordem linear do livro (para
  comportar o agrupamento de frases curtas pelo atraso de 1 s nos envios da tela),
  inclusive ao atravessar do fim de um capítulo para o início do capítulo seguinte.
- **Salto:** mudar de capítulo fora do avanço contíguo — inclusive pular do começo de um
  capítulo (com mais de uma frase) diretamente para o capítulo seguinte, pular mais de um
  capítulo ou voltar para outro capítulo.
- **Tempo ouvido:** durante um salto não confirmado, apenas avanços contíguos somam tempo
  ao contador, cada passo limitado ao menor valor entre o tempo decorrido e a duração do
  áudio das frases percorridas (tempo de relógio parado não conta). Pular para outro
  capítulo destino zera o contador mantendo o capítulo confirmado original.
- **Persistência:** o salto não confirmado, o capítulo confirmado de origem e o tempo
  ouvido acumulado são gravados no banco na mesma transação da posição de leitura,
  sobrevivendo a reinícios.

**Voltar a um trecho apagado:** o app avisa que precisa gerar de novo e mostra o
progresso. No telefone fora da tomada, pede para conectá-lo ou autorizar na bateria.

Garantias:

- O bloco `p` nunca é apagado.
- Frases iguais compartilham um arquivo. Só se apaga um arquivo que nenhum bloco
  mantido usa.
- O arquivo é gravado como temporário e renomeado. Um bloco só é "pronto" com todas as
  frases presentes, legíveis e com duração maior que zero.
- O texto nunca é apagado.

A regra é uma função pura: recebe os blocos, os tamanhos, o que existe e a posição
confirmada, e devolve o que gerar e o que apagar, em ordem.

## 7. Estados

```
Livro:  importando → na fila → preparando 37% ⇄ pausado → PRONTO
                                     └→ falhou → tentar de novo
Bloco:  pendente → gerando → pronto → apagado → pendente
```

- **Inteiro:** pronto com todos os blocos.
- **Janela:** pronto quando a primeira janela enche. Continua pronto enquanto o bloco
  `p` existir. Se a leitura alcançar um bloco sem áudio, a tela mostra "preparando".
- Uma frase que falha duas vezes impede o bloco de ficar pronto. O usuário vê qual é e
  escolhe tentar de novo ou usar a voz Piper só nela.

Antes de gerar, o app toca uma **amostra** de poucos segundos da voz escolhida.

## 8. Rede

Descoberta por mDNS (`_narrador._tcp`), com opção de digitar o endereço.

**Pareamento:** o Chromecast mostra um código de 6 dígitos, o usuário o digita no
gerador, e o gerador entrega uma chave. A conexão usa TLS, com o certificado fixado
nesse momento. Protege contra outros aparelhos da rede, mas não contra um ataque ativo
durante o pareamento.

| Método e rota | Uso |
|---|---|
| `POST /v1/pareamento` | pede e confirma o pareamento |
| `GET /v1/livros` | livros e estados |
| `GET /v1/livros/{id}/manifesto?voz=` | blocos e frases; `ETag` para saber se mudou |
| `GET /v1/livros/{id}/audio/{arquivo}` | um Opus; aceita retomada |
| `PUT /v1/livros/{id}/posicao` | bloco e frase, a cada frase |

Sem chave, só o pareamento responde. O servidor de rede é separado da interface web
atual, que continua só em `127.0.0.1`.

## 9. Chromecast

Kotlin, Compose para TV e Media3. Três telas: parear, biblioteca e leitor.

- Cada frase é um item da lista do tocador; o item atual define o destaque.
- Baixa sempre os próximos 15 minutos para um cache temporário e apaga o que já tocou.
- Controle remoto: centro toca e pausa; esquerda e direita mudam de frase; o índice
  de capítulos abre por um botão na tela, para evitar saltos sem querer.
- Sem o gerador, toca a reserva e avisa que perdeu a conexão.
- APK para 32 e 64 bits, instalado pelo computador com ADB.

## 10. S23 Ultra

- Geração com WorkManager, só **carregando** (R5). Opção desligada de fábrica: gerar na
  bateria quando a reserva cair abaixo de 1 hora.
- Em segundo plano, o Android limita a tarefa de processamento de mídia a 6 horas por
  dia. Se o limite valer para esta geração, o máximo diário é 6 dividido pelo tempo
  gasto por hora de áudio: a 2 h, são 3 h de áudio por dia; a 4 h, 1h30. A primeira
  janela de 5 horas levaria de 2 a 4 dias. A fase 5 precisa confirmar isso.
- Os modelos (cerca de 600 MB com emoção) são copiados uma vez do computador, pela
  rede, com conferência de hash. Não vão dentro do APK.
- Pausa se o aparelho esquentar.
- Enquanto se ouve, um serviço em primeiro plano, com notificação, mantém o servidor.
- Opus gravado com os codificadores do próprio Android.

### Voz no telefone: o maior risco

O motor atual são quatro modelos ONNX (604 MB) e cerca de 340 linhas de Python com
numpy: tokenização, sorteio, correção de falhas e montagem da onda. Há dois caminhos:

1. reescrever essa parte em Kotlin;
2. embutir Python no app, se `onnxruntime` funcionar nele (a verificar).

Antes de escolher, medir no S23 o gerador atual rodando no Termux, sem criar app:

| Tempo para 1 hora de áudio | Decisão |
|---|---|
| até 2 h | emoção no telefone |
| 2 a 4 h | emoção à noite no telefone; computador para adiantar |
| mais de 4 h | emoção só no computador; no telefone, Supertonic ou Piper |

No computador (i5-10300H) são cerca de 1h40 por hora de áudio. No S23 não há medição.
Com o gerador mais lento que a leitura, a reserva de 100 MB encolhe durante sessões
longas e se recompõe depois, com o telefone na tomada.

## 11. Como o código atual muda (fases 1 e 2)

| Onde | Hoje | Passa a |
|---|---|---|
| `servidor/janela.py` (novo) | não existe | a função pura da seção 6 |
| `geracao.py`, `_executar_trabalho` | começa na posição de leitura, dá a volta no livro e segue após falhas | segue a lista devolvida pela janela; bloco com falha não fica pronto |
| `geracao.py`, `obter_status` e `iniciar_ou_retomar` | "pronto" exige todos os arquivos | "pronto" segue a seção 7; bloco apagado não conta como pendente |
| `biblioteca.py`, tabela `geracoes` | estado e mensagem | também o modo, mais uma tabela com o estado de cada bloco; com migração |
| `biblioteca.py`, progresso | grava capítulo e frase | também dispara a janela, com a espera de 5 minutos nos saltos |
| `app.py`, `GET .../audio/{n}/{i}` e `reserva` | sintetizam na hora | só entregam o que existe; 409 se não estiver pronto |
| `web/` | toca enquanto gera, com "Ouvir assim mesmo" | play só quando pronto; o botão sai; amostra de voz entra |
| `CONTRATO.md` | só `127.0.0.1`, sem rede | descreve a janela (fase 1) e a rede local pareada (fase 2) |

**Áudio que já existe:** livros já preparados acima de 100 MB ficam como estão, em modo
`inteiro`. A atualização não apaga nada sem o usuário confirmar.

## 12. Fases

Cada fase é um branch, entra com testes e só depois segue a próxima.

| Fase | Entrega | Aceite |
|---|---|---|
| 0. Base | dependências travadas, script que obtém os modelos, limite de texto e de MOBI, `Origin` com porta | uma cópia nova roda seguindo o README |
| 1. Janela | a regra da seção 6 no app atual | R1, R2 e R3 com limite reduzido nos testes; os testes antigos passam ou são ajustados à nova regra |
| 2. Rede | manifesto, protocolo, pareamento, `CONTRATO.md` | cliente de teste pareia, baixa e informa posição; sem chave é recusado |
| 3. Chromecast | app tocador | 30 minutos de leitura sem falha audível entre frases; 2 minutos sem Wi-Fi não param a voz |
| 4. Medição | Termux no S23 | tempo, bateria e calor anotados; caminho escolhido |
| 5. Telefone gera | app gerador, EPUB e TXT | passa os mesmos casos da janela; o Chromecast não nota a diferença |
| 6. Telefone toca | o tocador da fase 3 adaptado ao toque | ouve um livro do computador e do próprio telefone |

A fase 4 não depende das outras. Vale fazê-la cedo, porque define o tamanho da fase 5.

## 13. Testes

- **Janela:** função pura, com casos em JSON: livro pequeno, livro grande, avanço,
  volta, salto, frases repetidas, limite dentro de um bloco.
- **Gerador:** voz falsa e rápida, limite de poucos KB, queda no meio de um bloco.
- **Protocolo:** os mesmos testes contra o computador e contra o telefone.
- **Aparelhos:** roteiro manual de controle remoto, Wi-Fi e bateria.

## 14. Riscos e decisões em aberto

| Item | Situação |
|---|---|
| Chromecast é 4K (2 GB) ou HD (1,5 GB)? | falta saber |
| Voz com emoção no S23 | depende da fase 4 |
| Supertonic com sotaque brasileiro | ouvir antes de adotar |
| Licenças das vozes, se o app for distribuído | verificar |
| Livro terminado: apagar o áudio quando? | proposta: só quando o usuário pedir |
| Tipos de serviço em primeiro plano e permissão de rede local nas versões novas do Android | verificar na fase 3 e na 5 |

## 15. Decisões tomadas

1. Dois aparelhos: Chromecast toca; computador ou telefone gera.
2. O áudio é gerado antes de tocar; o Chromecast não gera.
3. Janela de 100 MB no gerador, mantendo de 2 a 3 capítulos atrás da leitura.
4. No telefone, geração durante o carregamento.
5. Opus nos testes.
