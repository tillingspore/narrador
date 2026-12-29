package br.narrador.pc

import br.narrador.nucleo.Biblioteca
import br.narrador.nucleo.GerenciadorPareamento
import br.narrador.nucleo.Gerador
import br.narrador.nucleo.ResultadoAprovacao
import br.narrador.nucleo.nomeArquivoAudio
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.file.Files
import java.security.SecureRandom
import java.util.concurrent.Executors

private const val LIMITE_LIVRO = 60 * 1024 * 1024

/**
 * Tela do PC: uma página servida só em 127.0.0.1. O cabeçalho `Host` é conferido (contra sites
 * que apontam um nome para o computador) e toda alteração exige a ficha embutida na página.
 */
class Pagina(
    private val biblioteca: Biblioteca,
    private val gerador: Gerador,
    private val pareamento: GerenciadorPareamento,
    private val enderecoTv: () -> String,
    portaDesejada: Int,
) : AutoCloseable {
    private val ficha = ByteArray(24).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    private val servidor = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), portaDesejada), 0)
    val porta: Int get() = servidor.address.port

    init {
        servidor.executor = Executors.newFixedThreadPool(4) { Thread(it, "narrador-pagina").apply { isDaemon = true } }
        servidor.createContext("/") { troca ->
            try {
                atender(troca)
            } catch (e: NoSuchElementException) {
                texto(troca, 404, e.message ?: "Não encontrado.")
            } catch (e: IllegalArgumentException) {
                texto(troca, 400, e.message ?: "Pedido inválido.")
            } catch (e: Exception) {
                System.err.println("Erro na página: $e")
                texto(troca, 500, e.message ?: "Erro interno.")
            } finally {
                troca.close()
            }
        }
        servidor.start()
    }

    private fun atender(troca: HttpExchange) {
        val host = troca.requestHeaders.getFirst("Host")
        if (host != "127.0.0.1:$porta" && host != "localhost:$porta") return texto(troca, 403, "Acesso só local.")
        val rota = troca.requestURI.path
        val q = (troca.requestURI.rawQuery ?: "").split("&").filter { "=" in it }.associate {
            it.substringBefore("=") to URLDecoder.decode(it.substringAfter("="), Charsets.UTF_8)
        }
        fun p(nome: String) = requireNotNull(q[nome]) { "Falta o parâmetro $nome." }

        if (troca.requestMethod == "GET") {
            when (rota) {
                "/" -> {
                    val html = javaClass.getResource("/pagina.html")!!.readText().replace("__FICHA__", ficha)
                    responder(troca, 200, "text/html; charset=utf-8", html.toByteArray())
                }
                "/api/estado" -> json(troca, estado())
                "/api/capitulo" -> json(troca, capitulo(p("livro"), p("n").toInt()))
                "/audio" -> {
                    val meta = biblioteca.obterLivro(p("livro")) ?: throw NoSuchElementException("Livro não encontrado.")
                    val arquivo = biblioteca.caminhoAudio(meta.id, meta.vozAtiva, p("nome"))
                    if (!Files.isRegularFile(arquivo)) throw NoSuchElementException("Áudio ainda não gerado.")
                    responder(troca, 200, "audio/ogg", Files.readAllBytes(arquivo))
                }
                else -> texto(troca, 404, "Não encontrado.")
            }
            return
        }
        if (troca.requestMethod != "POST" || troca.requestHeaders.getFirst("X-Narrador") != ficha) {
            return texto(troca, 403, "Recarregue a página.")
        }
        when (rota) {
            "/api/importar" -> importar(troca, p("nome"), p("voz"))
            "/api/preparar" -> gerador.preparar(p("livro"))
            "/api/pausar" -> gerador.pausar(p("livro"))
            "/api/voz" -> {
                val voz = p("voz")
                require(VOZES_PC.any { it.id == voz }) { "Voz desconhecida." }
                gerador.pausar(p("livro"))
                biblioteca.alterarVozAtiva(p("livro"), voz)
                gerador.preparar(p("livro"), voz)
            }
            "/api/posicao" -> gerador.registrarPosicao(p("livro"), p("cap").toInt(), p("frase").toInt(), p("tocando") == "true")
            "/api/parear" -> {
                val r = pareamento.aprovarCodigo(p("codigo"))
                if (r !is ResultadoAprovacao.Aprovado) return texto(troca, 400, "Código não confere. Veja o número na TV.")
            }
            "/api/revogar" -> pareamento.revogarDispositivo(p("id"))
            else -> return texto(troca, 404, "Não encontrado.")
        }
        texto(troca, 200, "ok")
    }

    private fun importar(troca: HttpExchange, nome: String, voz: String) {
        require(VOZES_PC.any { it.id == voz }) { "Voz desconhecida." }
        val extensao = nome.substringAfterLast('.', "").lowercase()
        require(extensao == "epub" || extensao == "txt") { "Envie um arquivo .epub ou .txt." }
        val temporario = Files.createTempFile("narrador-", ".$extensao")
        try {
            val bytes = troca.requestBody.readNBytes(LIMITE_LIVRO + 1)
            require(bytes.size <= LIMITE_LIVRO) { "Arquivo grande demais." }
            Files.write(temporario, bytes)
            val titulo = nome.substringBeforeLast('.').take(120)
            val meta = if (extensao == "epub") {
                biblioteca.importarEpub(temporario, titulo, voz)
            } else {
                biblioteca.importarTxt(temporario, titulo, voz)
            }
            gerador.preparar(meta.id)
        } finally {
            Files.deleteIfExists(temporario)
        }
    }

    private fun estado() = buildJsonObject {
        put("endereco", enderecoTv())
        putJsonArray("vozes") { VOZES_PC.forEach { v -> addJsonObject { put("id", v.id); put("nome", v.nome) } } }
        putJsonArray("livros") {
            biblioteca.listarLivros().forEach { meta ->
                val st = gerador.obterStatus(meta.id)
                val pos = biblioteca.obterPosicao(meta.id)
                addJsonObject {
                    put("id", meta.id); put("titulo", meta.titulo); put("autor", meta.autor); put("voz", meta.vozAtiva)
                    put("estado", st.estado.name); put("porcentagem", st.porcentagem); put("mensagem", st.mensagem)
                    put("capitulo", pos?.capitulo ?: 0); put("frase", pos?.frase ?: 0)
                }
            }
        }
        putJsonArray("pendentes") { pareamento.listarPendentes().forEach { p -> addJsonObject { put("nome", p.nome) } } }
        putJsonArray("tvs") { pareamento.listarDispositivos().forEach { d -> addJsonObject { put("id", d.id); put("nome", d.nome) } } }
    }

    private fun capitulo(livroId: String, n: Int) = buildJsonObject {
        val meta = biblioteca.obterLivro(livroId) ?: throw NoSuchElementException("Livro não encontrado.")
        val capitulos = biblioteca.obterCapitulos(livroId) ?: throw NoSuchElementException("Livro sem capítulos.")
        val cap = capitulos.getOrNull(n) ?: throw NoSuchElementException("Capítulo não encontrado.")
        put("titulo", cap.titulo)
        put("total", capitulos.size)
        putJsonArray("frases") {
            cap.frases.forEach { f ->
                val nome = nomeArquivoAudio(meta.vozAtiva, f.texto)
                addJsonObject {
                    put("i", f.indice); put("texto", f.texto); put("pausa", f.pausaMs)
                    if (Files.isRegularFile(biblioteca.caminhoAudio(livroId, meta.vozAtiva, nome))) put("audio", nome)
                }
            }
        }
    }

    private fun json(troca: HttpExchange, corpo: Any) =
        responder(troca, 200, "application/json; charset=utf-8", corpo.toString().toByteArray())

    private fun texto(troca: HttpExchange, codigo: Int, mensagem: String) =
        responder(troca, codigo, "text/plain; charset=utf-8", mensagem.toByteArray())

    private fun responder(troca: HttpExchange, codigo: Int, tipo: String, bytes: ByteArray) {
        troca.responseHeaders.set("Content-Type", tipo)
        troca.responseHeaders.set("Cache-Control", "no-store")
        troca.sendResponseHeaders(codigo, bytes.size.toLong())
        troca.responseBody.write(bytes)
    }

    override fun close() = servidor.stop(0)
}
