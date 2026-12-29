package br.narrador.tvteste

import br.narrador.cliente.CertificadoDivergenteException
import br.narrador.cliente.ClienteProtocoloTv
import br.narrador.cliente.ConfigTocadorTv
import br.narrador.cliente.EstadoTv
import br.narrador.cliente.FraseTocada
import br.narrador.cliente.NaoAutorizadoException
import br.narrador.cliente.OuvinteTocadorTv
import br.narrador.cliente.PORTA_PROTOCOLO_PADRAO
import br.narrador.cliente.PosicaoConfirmada
import br.narrador.cliente.TocadorTv
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import kotlin.system.exitProcess

private fun uso(): String = """
Uso: tvteste <comando> [opções]

Comandos:
  parear --host <ip> [--porta 8757] [--nome "Sala"] [--codigo 123456] [--estado <arquivo>]
      Gera (ou usa) um código de 6 dígitos, espera aprovação no telefone e grava a chave
      e a impressão SHA-256 do certificado no arquivo de estado.

  listar [--host <ip>] [--porta <porta>] [--estado <arquivo>]
      Lista os livros disponíveis no telefone.

  tocar <livroId> [--host <ip>] [--porta <porta>] [--estado <arquivo>]
        [--cache <dir>] [--aceleracao 1.0] [--max-frases N]
      Baixa o áudio mantendo até 15 min à frente, simula a reprodução, envia a posição
      e apaga cada arquivo após tocar, atravessando capítulos.

  reconectar [--host <ip>] [--porta <porta>] [--estado <arquivo>] [--livro <livroId>]
      Reconecta usando a chave e a impressão do certificado salvas. Se informar --livro,
      aplica a regra de posição do protocolo (GET posicao vs última confirmada).
""".trimIndent()

private fun lerOpcoes(args: Array<String>): Pair<List<String>, Map<String, String>> {
    val posicionais = mutableListOf<String>()
    val opcoes = mutableMapOf<String, String>()
    var i = 0
    while (i < args.size) {
        val a = args[i]
        if (a.startsWith("--")) {
            val chave = a.removePrefix("--")
            val prox = args.getOrNull(i + 1)
            if (prox != null && !prox.startsWith("--")) {
                opcoes[chave] = prox
                i += 2
            } else {
                opcoes[chave] = "true"
                i += 1
            }
        } else {
            posicionais.add(a)
            i += 1
        }
    }
    return posicionais to opcoes
}

private fun gerarCodigo6Digitos(): String {
    val n = SecureRandom().nextInt(1_000_000)
    return "%06d".format(n)
}

fun main(args: Array<String>) {
    val (posicionais, opcoes) = lerOpcoes(args)
    val comando = posicionais.firstOrNull()
    if (comando == null || comando == "--help" || comando == "-h" || comando == "ajuda") {
        println(uso())
        exitProcess(if (comando == null) 2 else 0)
    }

    val arquivoEstado = opcoes["estado"]?.let { Path.of(it) } ?: EstadoTv.caminhoPadrao()

    try {
        when (comando) {
            "parear" -> {
                val host = opcoes["host"] ?: run {
                    System.err.println("Informe --host <endereco>.")
                    exitProcess(2)
                }
                val porta = opcoes["porta"]?.toIntOrNull() ?: PORTA_PROTOCOLO_PADRAO
                val nome = opcoes["nome"] ?: "TV Teste"
                val codigo = opcoes["codigo"] ?: gerarCodigo6Digitos()

                ClienteProtocoloTv(host = host, porta = porta).use { cliente ->
                    val estado = cliente.parear(
                        nome = nome,
                        codigo = codigo,
                        aoMostrarCodigo = { cod ->
                            println("Código de pareamento: $cod")
                            println("Digite este código no telefone e aguarde a aprovação...")
                        },
                    )
                    estado.salvar(arquivoEstado)
                    println("Pareado com sucesso!")
                    println("Certificado SHA-256: ${estado.impressaoCertSha256}")
                    println("Estado salvo em: $arquivoEstado")
                }
            }

            "listar" -> {
                val estado = EstadoTv.carregar(arquivoEstado) ?: run {
                    System.err.println("Estado não encontrado em $arquivoEstado. Execute 'parear' primeiro.")
                    exitProcess(1)
                }
                val host = opcoes["host"] ?: estado.host
                val porta = opcoes["porta"]?.toIntOrNull() ?: estado.porta

                ClienteProtocoloTv(
                    host = host,
                    porta = porta,
                    chave = estado.chave,
                    impressaoCertEsperada = estado.impressaoCertSha256,
                ).use { cliente ->
                    val livros = cliente.listarLivros()
                    if (livros.isEmpty()) {
                        println("Nenhum livro encontrado.")
                    } else {
                        for (l in livros) {
                            val espera = l.esperaSeg?.let { " | espera: ${it}s" } ?: ""
                            println("${l.id} | ${l.titulo} (${l.autor}) | ${l.estado} ${l.porcentagem}% | pronto=${l.pronto}$espera")
                        }
                    }
                }
            }

            "tocar" -> {
                val livroId = posicionais.getOrNull(1) ?: run {
                    System.err.println("Informe o id do livro: tvteste tocar <livroId>")
                    exitProcess(2)
                }
                val estadoInicial = EstadoTv.carregar(arquivoEstado) ?: run {
                    System.err.println("Estado não encontrado em $arquivoEstado. Execute 'parear' primeiro.")
                    exitProcess(1)
                }
                val host = opcoes["host"] ?: estadoInicial.host
                val porta = opcoes["porta"]?.toIntOrNull() ?: estadoInicial.porta
                val aceleracao = opcoes["aceleracao"]?.toDoubleOrNull() ?: 1.0
                val maxFrases = opcoes["max-frases"]?.toIntOrNull()
                val cacheDir = opcoes["cache"]?.let { Path.of(it) }
                    ?: Files.createTempDirectory("narrador-tv-cache-")

                var estadoAtual = estadoInicial
                val ouvinte = object : OuvinteTocadorTv {
                    override fun aoIniciarFrase(frase: FraseTocada) {
                        println("[tocando] cap=${frase.capitulo} frase=${frase.frase} (${frase.ms}ms + ${frase.pausaMs}ms) ${frase.arquivo}")
                    }
                    override fun aoApagarCache(capitulo: Int, frase: Int, arquivo: String) {
                        println("[cache] apagado $arquivo (cap=$capitulo frase=$frase)")
                    }
                    override fun aoPreparando(capitulo: Int, frase: Int) {
                        println("[preparando] aguardando áudio de cap=$capitulo frase=$frase...")
                    }
                    override fun aoAudio404(capitulo: Int, frase: Int, arquivo: String) {
                        println("[404] áudio $arquivo removido, buscando manifesto novamente...")
                    }
                    override fun aoPerderConexao(erro: Throwable, tentativaEmMs: Long) {
                        println("[conexao] perdida (${erro.message}); nova tentativa em ${tentativaEmMs}ms")
                    }
                    override fun aoReconectar(adotouPosicaoTelefone: Boolean, capitulo: Int, frase: Int) {
                        val acao = if (adotouPosicaoTelefone) "adotou posição do telefone" else "manteve posição da TV"
                        println("[conexao] reconectado: $acao (cap=$capitulo frase=$frase)")
                    }
                    override fun aoPosicaoConfirmada(capitulo: Int, frase: Int) {
                        println("[posicao] confirmada cap=$capitulo frase=$frase")
                    }
                }

                val tocador = TocadorTv(
                    clienteProvider = {
                        ClienteProtocoloTv(
                            host = host,
                            porta = porta,
                            chave = estadoAtual.chave,
                            impressaoCertEsperada = estadoAtual.impressaoCertSha256,
                        )
                    },
                    livroId = livroId,
                    pastaCache = cacheDir,
                    config = ConfigTocadorTv(aceleracao = aceleracao),
                    ultimaPosicaoConfirmadaInicial = estadoAtual.ultimaPosicaoConfirmada,
                    ouvinte = ouvinte,
                    aoAtualizarConfirmada = { conf ->
                        estadoAtual = estadoAtual.copy(ultimaPosicaoConfirmada = conf)
                        estadoAtual.salvar(arquivoEstado)
                    },
                )
                try {
                    val res = tocador.tocar(maxFrases = maxFrases)
                    println("Reprodução concluída: ${res.frasesTocadas.size} frase(s) tocada(s), ${res.arquivosApagados.size} arquivo(s) apagado(s).")
                } finally {
                    tocador.fechar()
                }
            }

            "reconectar" -> {
                val estadoInicial = EstadoTv.carregar(arquivoEstado) ?: run {
                    System.err.println("Estado não encontrado em $arquivoEstado. Execute 'parear' primeiro.")
                    exitProcess(1)
                }
                val host = opcoes["host"] ?: estadoInicial.host
                val porta = opcoes["porta"]?.toIntOrNull() ?: estadoInicial.porta
                val livroId = opcoes["livro"]

                ClienteProtocoloTv(
                    host = host,
                    porta = porta,
                    chave = estadoInicial.chave,
                    impressaoCertEsperada = estadoInicial.impressaoCertSha256,
                ).use { cliente ->
                    val livros = cliente.listarLivros()
                    println("Reconectado a $host:$porta (${livros.size} livro(s)).")
                    if (livroId != null) {
                        val pos = cliente.obterPosicao(livroId)
                        val conf = estadoInicial.ultimaPosicaoConfirmada
                        val igual = conf != null &&
                            conf.livroId == livroId &&
                            conf.capitulo == pos.capitulo &&
                            conf.frase == pos.frase
                        if (igual) {
                            println("Posição no telefone igual à última confirmada (cap=${pos.capitulo} frase=${pos.frase}).")
                        } else {
                            println("Posição no telefone diferente (cap=${pos.capitulo} frase=${pos.frase}); adotando.")
                            val novoEstado = estadoInicial.copy(
                                host = host,
                                porta = porta,
                                ultimaPosicaoConfirmada = PosicaoConfirmada(livroId, pos.capitulo, pos.frase),
                            )
                            novoEstado.salvar(arquivoEstado)
                        }
                    } else if (host != estadoInicial.host || porta != estadoInicial.porta) {
                        estadoInicial.copy(host = host, porta = porta).salvar(arquivoEstado)
                    }
                }
            }

            else -> {
                System.err.println("Comando desconhecido: $comando")
                System.err.println(uso())
                exitProcess(2)
            }
        }
    } catch (e: CertificadoDivergenteException) {
        System.err.println("ERRO DE SEGURANÇA: ${e.message}")
        exitProcess(1)
    } catch (e: NaoAutorizadoException) {
        System.err.println("Não autorizado (401): ${e.message}")
        exitProcess(1)
    } catch (e: Exception) {
        System.err.println("Erro: ${e.message}")
        exitProcess(1)
    }
}
