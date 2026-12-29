# Protocolo entre o gerador (telefone) e a tela (TV), versão 1

O telefone é o dono dos livros, do áudio e da posição de leitura. A TV só exibe e toca.

## Transporte

- HTTPS na rede local, porta 8757 (se ocupada, a próxima livre), com certificado próprio do telefone.
- O servidor só existe enquanto o usuário o liga no app, e escuta só na interface Wi-Fi/Ethernet local.
- Toda resposta leva o cabeçalho `X-Narrador-Protocolo: 1`.
- Descoberta por mDNS, tipo `_narrador._tcp`, TXT `v=1`. A TV também aceita endereço e porta digitados.
- JSON em UTF-8. Erros: `{"erro": "codigo", "mensagem": "texto em português"}`.
- Corpo de pedido limitado a 64 KiB.

## Pareamento

1. A TV gera um código de 6 dígitos, mostra na tela e envia `POST /v1/pareamento` com
   `{"nome": "Sala", "codigo": "123456"}`. Resposta `202` `{"pedido": "<id aleatório>"}`.
2. O usuário digita no telefone o código que vê na TV. O telefone aprova o pedido com aquele código.
3. A TV consulta `GET /v1/pareamento/{pedido}` a cada 2 s: `202` enquanto espera; `200` `{"chave": "..."}`
   uma única vez; `410` se expirou, foi recusado ou já foi entregue.

Pedido vale 2 minutos. No máximo 3 pedidos pendentes (`429`). Cinco códigos errados digitados
no telefone cancelam todos os pendentes. A chave tem 32 bytes aleatórios em base64url; o telefone
guarda só o SHA-256 dela. Na primeira conexão a TV grava a impressão SHA-256 do certificado e
recusa qualquer outra depois. Isso protege contra outros aparelhos da rede, não contra um ataque
ativo durante o pareamento.

Todas as demais rotas exigem `Authorization: Bearer <chave>`; sem chave válida, `401`.
O telefone pode revogar uma TV pareada.

## Rotas

| Rota | Resposta |
|---|---|
| `GET /v1/livros` | `{"livros":[{"id","titulo","autor","voz","estado","porcentagem","pronto"}]}` |
| `GET /v1/livros/{id}/manifesto?capitulo=N` | manifesto de um capítulo (sem `capitulo`: o da posição atual); com `ETag`, responde `304` a `If-None-Match` igual |
| `GET /v1/livros/{id}/audio/{arquivo}` | um `.ogg` (Opus); aceita `Range` de um intervalo (`206`); `404` se não existe ou foi apagado |
| `GET /v1/livros/{id}/posicao` | `{"capitulo","frase","atualizado_ms"}` |
| `PUT /v1/livros/{id}/posicao` | corpo `{"capitulo","frase","tocando"}`, `204`; `400` se não existir |

`estado`: `importando`, `na_fila`, `preparando`, `pausado`, `pronto`, `falhou`.
`pronto` quer dizer que já se pode começar a tocar da posição atual, mesmo com a geração em andamento
(campo `espera_seg` em cada livro: estimativa do que falta esperar, `0` se pronto, `null` se ainda sem medida).

### Manifesto

```json
{"versao":1,"livro":{"id":"..","titulo":"..","autor":"..","capitulos":12},
 "voz":"kokoro:pf_dora","modo":"inteiro","capitulo":0,"titulo_capitulo":"..",
 "indice_capitulos":[{"i":0,"titulo":".."}],
 "frases":[{"i":0,"texto":"..","audio":"9f2c.ogg","ms":4200,"pausa_ms":300}]}
```

`audio` e `ms` são `null` enquanto a frase não foi gerada ou depois de apagada. O nome do arquivo
é o SHA-256 (hex) de `voz + "\n" + texto`, mais `.ogg`. A pausa não está no áudio: o tocador a aplica.

## Comportamento da TV

- Mantém baixados os próximos 15 minutos de áudio num cache temporário e apaga o que já tocou.
- Envia a posição a cada frase que começa a tocar (no máximo uma vez por segundo).
- `404` no áudio (apagado entre o manifesto e o pedido): busca o manifesto de novo.
- Nunca repete um pedido sem intervalo.
- Se a próxima frase não tem áudio, mostra "preparando" e consulta o manifesto a cada 2 s.
- Se perder a conexão, toca o que tem em cache, avisa e tenta de novo com espera crescente (1 a 30 s).
  Ao voltar, consulta `GET posicao`: se for igual à do último `PUT` que o telefone confirmou, envia a
  posição atual da TV; se for diferente, adota a do telefone.

## Quem manda na posição

A posição é do telefone. Quando a TV informa `tocando: true`, o telefone pausa a própria reprodução
do mesmo livro. A posição vinda da TV segue as mesmas regras de salto e de janela da posição local.
