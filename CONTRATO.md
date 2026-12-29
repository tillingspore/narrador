# Narrador · contrato

App web local que transforma livros em audiolivros. A síntese roda na máquina do
usuário, o texto aparece na tela e acompanha a voz. Uso pessoal, um usuário.
Interface e mensagens de erro em português do Brasil.

## Critérios

| ID | Critério | Falha se |
|---|---|---|
| C1 | Cada formato listado importa e devolve o texto certo, na ordem, com acentos | uma frase-marcador some, troca de ordem ou perde acento |
| C2 | A síntese é local e fica em cache | precisa de rede, áudio inválido, ou a segunda chamada sintetiza de novo |
| C3 | A frase destacada é a que está tocando, e o áudio avança sozinho entre frases e capítulos | destaque e áudio divergem, ou a leitura para no fim da frase/capítulo |
| C4 | A interface é usável com mouse, toque e teclado, em 1440 px e 390 px | rolagem horizontal, controle inacessível, contraste abaixo de AA |
| C5 | Livro, capítulo, frase e preferências sobrevivem a recarregar e reiniciar | volta ao início |

## Estrutura

    servidor/        Python (FastAPI)
      app.py         rotas e arquivos estáticos
      extratores/    um módulo por família de formato
      texto.py       limpeza e divisão em frases
      audio.py       gravação/leitura OGG/Opus e montagem WAV PCM16
      vozes.py       Piper, Kokoro, vozes com emoção, estimativas e amostras
      janela.py      regra pura de armazenamento em janela (seção 6)
      geracao.py     geração em segundo plano guiada pela janela e exportação de capítulo
      expressivo.py  fila que adianta e agrupa as frases com emoção
      emocao.py      emoção e pausa a partir da escrita
      biblioteca.py  SQLite (livros, capítulos, gerações, blocos) e arquivos
    web/             HTML, CSS e ES modules, sem etapa de build
    testes/
    ferramentas/     script de verificação/download dos modelos
    modelos/         vozes e dados de OCR (já baixados, fora do git)
    dados/           livros importados, banco e cache de áudio (fora do git)
    narrador         script executável que sobe tudo e abre o navegador

Python em `.venv` (3.12), gerido com `uv`. Dependências em `pyproject.toml` e
versões travadas em `requirements.lock`.

## API (JSON, prefixo /api)

| Método e rota | Resposta |
|---|---|
| GET /formatos | `{extensoes:[".epub",...], indisponiveis:[{extensao, motivo}]}` |
| GET /vozes | `[{id:"piper:faber", nome, motor:"piper"|"kokoro"|"chatterbox", descricao, padrao:bool}]` |
| GET /vozes/amostra?voz=ID | `audio/ogg` (Opus), header `X-Cache: hit\|miss`; amostra curta da voz escolhida |
| POST /livros (multipart, campo `arquivo`) | 202 com Livro em `processando` |
| POST /livros/texto `{titulo, texto}` | 202 com Livro; 413 acima de 10 milhões de caracteres |
| GET /livros | `[Livro]`, aberto mais recentemente primeiro |
| GET /livros/{id} | Livro com `capitulos:[{indice, titulo, frases, caracteres}]` |
| GET /livros/{id}/capitulos/{n} | `{indice, titulo, blocos:[{tipo:"titulo"|"paragrafo", frases:[{i, texto}]}]}` |
| GET /livros/{id}/capa | imagem ou 404 |
| GET /livros/{id}/audio/{n}/{i}?voz=ID | `audio/ogg` (Opus), header `X-Cache: hit`; não sintetiza sob demanda. Devolve 409 se o livro não estiver pronto na voz ou se o trecho ainda não estiver pronto |
| GET /livros/{id}/reserva/{n}/{i}?voz=ID&velocidade=1.0 | reserva já existente em disco (sem sintetizar sob demanda); 409 se o livro/trecho não estiver pronto |
| GET /livros/{id}/audio/{cap}.wav?voz=ID | `audio/wav` (PCM16 24 kHz) do capítulo inteiro em streaming; 409 se incompleto |
| POST /livros/{id}/geracao `{voz}` | inicia ou retoma geração em segundo plano; retorna estado |
| POST /livros/{id}/geracao/pausar `{voz?}` | pausa geração em andamento; retorna estado |
| GET /livros/{id}/geracao?voz=ID | `{estado, voz, modo, pronto, porcentagem, prontas, total, bytes, segundos_restantes, mensagem, prontas_por_capitulo}` |
| DELETE /livros/{id}/geracao?voz=ID | 204, cancela geração e apaga áudio dessa voz |
| PUT /livros/{id}/progresso `{capitulo, frase}` | 204; também replaneja a janela (com confirmação de 5 min em saltos) |
| DELETE /livros/{id} | 204, apaga também o cache de áudio dele |

Livro: `{id, titulo, autor, formato, status:"processando"|"pronto"|"erro",
etapa, fracao, erro, tem_capa, cor, capitulo, frase, progresso_pct,
total_caracteres, criado_em, aberto_em}`. `cor` é um inteiro de 0 a 7, derivado do id e estável.
`progresso_pct` é um número de 0 a 100 com duas casas: a posição de leitura somando as
frases dos capítulos anteriores, sobre o total de frases do livro. Vale 0 no início e
para livro sem capítulos. Calculado no servidor a cada resposta, sem reler os blocos.
`i` é o índice da frase no capítulo, contínuo entre blocos, a partir de 0.
Erros: `{detail: "mensagem que diz o que houve e o que fazer"}`.

A velocidade é do navegador (`playbackRate`), nunca da síntese.

## Janela de armazenamento (fase 1)

- Cada capítulo é dividido entre frases em blocos de cerca de 15 minutos, com divisão
  estável após gravada e estimativa inicial de segundos/bytes por caracteres e motor de voz.
- Livros cuja soma cabe no limite (padrão 100 MiB) rodam em modo `inteiro` e só ficam
  `pronto: true` com 100% dos blocos concluídos (R1).
- Livros acima do limite rodam em modo `janela`: geram até fechar o capítulo que atinge o
  limite (respeitando o teto padrão de 150 MiB) e pausam (R2). Conforme a leitura avança,
  mantêm o capítulo atual e os 2 anteriores, apagam os mais antigos e geram adiante (R3).
- `GET /audio/{n}/{i}` e `GET /reserva/{n}/{i}` não sintetizam sob demanda: só entregam
  áudio existente quando `pronto` é verdadeiro na voz; caso contrário respondem 409.
- Saltos para outro capítulo fora do avanço normal mantêm a posição não confirmada por
  5 minutos de leitura no novo ponto (sem apagar capítulos anteriores nesse intervalo).
- Ao apagar um bloco, o tamanho e a duração reais são mantidos no banco; arquivos
  compartilhados por frases iguais em outros blocos mantidos nunca são apagados.
- Gerações existentes antes desta versão são migradas com `preservar=True` (modo `inteiro`),
  sem apagar áudio já salvo.
- Limites configuráveis via parâmetros de `criar_app` ou variáveis de ambiente
  (`NARRADOR_JANELA_LIMITE_BYTES`, `NARRADOR_JANELA_TETO_BYTES`, `NARRADOR_JANELA_MINIMO_SEG`,
  `NARRADOR_JANELA_CAPITULOS_ATRAS`, `NARRADOR_JANELA_BLOCOS_OUVIDOS_MINIMOS`,
  `NARRADOR_BLOCO_ALVO_SEG`, `NARRADOR_SALTO_CONFIRMACAO_SEG`).

## Segurança

- Escuta só em 127.0.0.1. Rejeita `Host` que não seja localhost/127.0.0.1 e, em
  POST, PUT e DELETE, `Origin` presente que não seja localhost/127.0.0.1 com a
  mesma porta do `Host`. Sem `Origin` continua aceito.
- Livro é dado não confiável. A API devolve texto puro, a tela usa `textContent`.
- Nome do arquivo enviado nunca vira caminho. Limite de 500 MB por arquivo,
  10 milhões de caracteres para texto colado e 2 GB descompactados (inclusive MOBI).
  XML sem entidades externas. Subprocessos com lista de argumentos, prazo e
  diretório temporário próprio.
- Nada de rede durante o uso.
