package br.narrador.nucleo

import fi.iki.elonen.NanoHTTPD
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.BindException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocketFactory

/** Porta padrão do protocolo Narrador v1 (`contrato/PROTOCOLO.md`). */
const val PORTA_PROTOCOLO_PADRAO: Int = 8757

/** Cabeçalho obrigatório de versão presente em todas as respostas do protocolo. */
const val CABECALHO_PROTOCOLO: String = "X-Narrador-Protocolo"

/** Versão atual do protocolo. */
const val VERSAO_PROTOCOLO: String = "1"

/** Limite máximo de corpo de requisição HTTP (64 KiB). */
const val LIMITE_CORPO_REQUISICAO_BYTES: Int = 64 * 1024

@OptIn(ExperimentalSerializationApi::class)
private val JSON_PROTOCOLO: Json = Json {
    encodeDefaults = true
    explicitNulls = true
    ignoreUnknownKeys = true
}

private enum class StatusHttp(
    private val codigo: Int,
    private val descricao: String,
) : NanoHTTPD.Response.IStatus {
    OK(200, "OK"),
    ACCEPTED(202, "Accepted"),
    NO_CONTENT(204, "No Content"),
    PARTIAL_CONTENT(206, "Partial Content"),
    NOT_MODIFIED(304, "Not Modified"),
    BAD_REQUEST(400, "Bad Request"),
    UNAUTHORIZED(401, "Unauthorized"),
    NOT_FOUND(404, "Not Found"),
    METHOD_NOT_ALLOWED(405, "Method Not Allowed"),
    GONE(410, "Gone"),
    PAYLOAD_TOO_LARGE(413, "Payload Too Large"),
    RANGE_NOT_SATISFIABLE(416, "Range Not Satisfiable"),
    TOO_MANY_REQUESTS(429, "Too Many Requests"),
    INTERNAL_ERROR(500, "Internal Server Error"),
    ;

    override fun getDescription(): String = "$codigo $descricao"
    override fun getRequestStatus(): Int = codigo
}

// --- DTOs do protocolo v1 ---

@Serializable
private data class ErroProtocoloDto(
    val erro: String,
    val mensagem: String,
)

@Serializable
private data class PedidoPareamentoReqDto(
    val nome: String,
    val codigo: String,
)

@Serializable
private data class PedidoPareamentoRespDto(
    val pedido: String,
)

@Serializable
private data class ChavePareamentoRespDto(
    val chave: String,
)

@Serializable
private data class EstadoAguardandoDto(
    val estado: String = "aguardando",
)

@Serializable
private data class ListaLivrosRespDto(
    val livros: List<ResumoLivro>,
)

@Serializable
private data class ManifestoLivroDto(
    val id: String,
    val titulo: String,
    val autor: String,
    val capitulos: Int,
)

@Serializable
private data class ManifestoFraseDto(
    val i: Int,
    val texto: String,
    val audio: String?,
    val ms: Long?,
    @SerialName("pausa_ms")
    val pausaMs: Int,
)

@Serializable
private data class IndiceCapituloDto(
    val i: Int,
    val titulo: String,
)

@Serializable
private data class ManifestoCapituloDto(
    val versao: Int = 1,
    val livro: ManifestoLivroDto,
    val voz: String,
    val modo: ModoJanela,
    val capitulo: Int,
    @SerialName("titulo_capitulo")
    val tituloCapitulo: String,
    @SerialName("indice_capitulos")
    val indiceCapitulos: List<IndiceCapituloDto>,
    val frases: List<ManifestoFraseDto>,
)

@Serializable
private data class PosicaoRespDto(
    val capitulo: Int,
    val frase: Int,
    @SerialName("atualizado_ms")
    val atualizadoMs: Long,
)

@Serializable
private data class PosicaoReqDto(
    val capitulo: Int,
    val frase: Int,
    val tocando: Boolean = false,
)

private class CorpoExcedidoException : Exception("Corpo da requisição ultrapassa 64 KiB.")

private class BoundedPinInputStream(
    private val delegate: InputStream,
    private var restante: Long,
    private val lease: AutoCloseable,
) : InputStream() {
    private val fechado = AtomicBoolean(false)

    override fun read(): Int {
        if (restante <= 0L) return -1
        val b = delegate.read()
        if (b >= 0) restante -= 1L
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (restante <= 0L) return -1
        val maxLer = minOf(len.toLong(), restante).toInt()
        val lido = delegate.read(b, off, maxLer)
        if (lido > 0) restante -= lido.toLong()
        return lido
    }

    override fun close() {
        if (fechado.compareAndSet(false, true)) {
            try {
                delegate.close()
            } finally {
                lease.close()
            }
        }
    }
}

/**
 * Servidor HTTPS local do protocolo Narrador v1 implementado sobre NanoHTTPD.
 *
 * Recebe [sslServerSocketFactory] (ou [SSLContext]) de fora para permitir o uso do
 * `AndroidKeyStore` no aplicativo ou certificados temporários gerados com `keytool` em testes.
 *
 * @property biblioteca Biblioteca de livros e caminhos de áudio.
 * @property gerador Gerador responsável por status, planos de janela e registro de posição.
 * @property pareamento Gerenciador de pareamento, autenticação Bearer e revogação de TVs.
 * @property protetor Protetor de arquivos usado para travar `.ogg` durante streaming à TV.
 * @property sslServerSocketFactory Fábrica TLS injetada externamente.
 * @property host Interface local onde escutar (ex.: IP Wi-Fi ou `"127.0.0.1"`; `null` escuta em todas).
 * @property portaInicial Porta inicial desejada (padrão `8757`; `0` escolhe porta efêmera livre).
 * @property tentativasPorta Quantas portas consecutivas tentar se [portaInicial] estiver ocupada.
 * @property aoTvTocar Callback chamado quando a TV informa `tocando: true`, para pausar a reprodução local.
 */
class ServidorProtocolo(
    private val biblioteca: Biblioteca,
    private val gerador: Gerador,
    private val pareamento: GerenciadorPareamento,
    private val protetor: ProtetorArquivos = gerador.protetor,
    private val sslServerSocketFactory: SSLServerSocketFactory,
    private val host: String? = null,
    private val portaInicial: Int = PORTA_PROTOCOLO_PADRAO,
    private val tentativasPorta: Int = 20,
    private val aoTvTocar: ((livroId: String) -> Unit)? = null,
) : AutoCloseable {

    /** Construtor alternativo que recebe diretamente um [SSLContext]. */
    constructor(
        biblioteca: Biblioteca,
        gerador: Gerador,
        pareamento: GerenciadorPareamento,
        sslContext: SSLContext,
        protetor: ProtetorArquivos = gerador.protetor,
        host: String? = null,
        portaInicial: Int = PORTA_PROTOCOLO_PADRAO,
        tentativasPorta: Int = 20,
        aoTvTocar: ((livroId: String) -> Unit)? = null,
    ) : this(
        biblioteca = biblioteca,
        gerador = gerador,
        pareamento = pareamento,
        protetor = protetor,
        sslServerSocketFactory = sslContext.serverSocketFactory,
        host = host,
        portaInicial = portaInicial,
        tentativasPorta = tentativasPorta,
        aoTvTocar = aoTvTocar,
    )

    private val lock = Any()
    private var instancia: NanoServidorInterno? = null

    /** Endereço de escuta configurado (por exemplo, IP local ou `"127.0.0.1"` para `adb forward`). */
    val hostEscuta: String?
        get() = host

    /** Porta efetivamente vinculada, ou `-1` se o servidor estiver parado. */
    val portaAtual: Int
        get() = synchronized(lock) { instancia?.listeningPort ?: -1 }

    /** Indica se o servidor está em execução. */
    val ativo: Boolean
        get() = synchronized(lock) { instancia?.isAlive == true }

    /**
     * Inicia o servidor HTTPS. Se [portaInicial] > 0 estiver ocupada, tenta as próximas portas
     * livres até [tentativasPorta].
     *
     * @return Número da porta efetivamente vinculada.
     */
    fun iniciar(): Int = synchronized(lock) {
        val existente = instancia
        if (existente != null && existente.isAlive) {
            return existente.listeningPort
        }
        val maxTentativas = if (portaInicial == 0) 1 else maxOf(1, tentativasPorta)
        var ultimoErro: IOException? = null
        for (offset in 0 until maxTentativas) {
            val porta = if (portaInicial == 0) 0 else portaInicial + offset
            val srv = NanoServidorInterno(host, porta)
            srv.makeSecure(sslServerSocketFactory, null)
            try {
                srv.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
                instancia = srv
                return srv.listeningPort
            } catch (e: BindException) {
                ultimoErro = e
                ignorarErro { srv.stop() }
            } catch (e: IOException) {
                ignorarErro { srv.stop() }
                throw e
            }
        }
        throw ultimoErro ?: IOException("Não foi possível vincular nenhuma porta a partir de $portaInicial.")
    }

    /** Para o servidor HTTPS e libera a porta. */
    fun parar() = synchronized(lock) {
        instancia?.stop()
        instancia = null
    }

    override fun close() = parar()

    private inner class NanoServidorInterno(
        hostname: String?,
        port: Int,
    ) : NanoHTTPD(hostname, port) {

        /**
         * Comprime texto e áudio quando a TV aceita. Só em respostas 200: comprimir uma resposta sem
         * corpo (204, 304) escreveria bytes que estragam a conexão reaproveitada, e 206 usa intervalos.
         */
        override fun useGzipWhenAccepted(r: Response): Boolean {
            val tipo = r.mimeType?.lowercase() ?: return false
            return r.status.requestStatus == 200 && ("/json" in tipo || tipo == "audio/ogg")
        }

        override fun serve(session: IHTTPSession): Response {
            val resposta = try {
                rotear(session)
            } catch (_: CorpoExcedidoException) {
                respostaErro(
                    StatusHttp.PAYLOAD_TOO_LARGE,
                    "corpo_grande",
                    "O corpo da requisição ultrapassa o limite de 64 KiB.",
                ).apply {
                    setKeepAlive(false)
                }
            } catch (e: Exception) {
                respostaErro(
                    StatusHttp.INTERNAL_ERROR,
                    "erro_interno",
                    e.message ?: "Erro interno ao processar o pedido.",
                )
            }
            resposta.addHeader(CABECALHO_PROTOCOLO, VERSAO_PROTOCOLO)
            return resposta
        }
    }

    private fun rotear(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val metodo = session.method
        val uriBruta = session.uri ?: "/"
        // Rejeita caminhos com bytes nulos ou travessia explícita antes de qualquer roteamento
        if ('\u0000' in uriBruta || '\\' in uriBruta) {
            return respostaErro(StatusHttp.BAD_REQUEST, "caminho_invalido", "Caminho de requisição inválido.")
        }

        // Rotas públicas de pareamento
        if (uriBruta == "/v1/pareamento") {
            return if (metodo == NanoHTTPD.Method.POST) {
                tratarCriarPareamento(session)
            } else {
                respostaErro(StatusHttp.METHOD_NOT_ALLOWED, "metodo_nao_permitido", "Use POST em /v1/pareamento.")
            }
        }
        if (uriBruta.startsWith("/v1/pareamento/")) {
            val pedidoId = uriBruta.removePrefix("/v1/pareamento/")
            if ('/' in pedidoId || pedidoId.isEmpty()) {
                return respostaErro(StatusHttp.GONE, "pareamento_encerrado", "Pedido de pareamento encerrado ou inválido.")
            }
            return if (metodo == NanoHTTPD.Method.GET) {
                tratarConsultarPareamento(pedidoId)
            } else {
                respostaErro(StatusHttp.METHOD_NOT_ALLOWED, "metodo_nao_permitido", "Use GET em /v1/pareamento/{pedido}.")
            }
        }

        // Todas as demais rotas exigem Bearer token válido
        val chave = extrairBearer(session.headers["authorization"])
        if (chave == null || pareamento.autenticar(chave) == null) {
            return respostaErro(
                StatusHttp.UNAUTHORIZED,
                "nao_autorizado",
                "Chave de acesso ausente, inválida ou revogada.",
            )
        }

        if (uriBruta == "/v1/livros") {
            return if (metodo == NanoHTTPD.Method.GET) {
                tratarListarLivros()
            } else {
                respostaErro(StatusHttp.METHOD_NOT_ALLOWED, "metodo_nao_permitido", "Use GET em /v1/livros.")
            }
        }

        if (uriBruta.startsWith("/v1/livros/")) {
            val resto = uriBruta.removePrefix("/v1/livros/")
            val barra = resto.indexOf('/')
            if (barra <= 0) {
                return respostaErro(StatusHttp.NOT_FOUND, "nao_encontrado", "Rota não encontrada.")
            }
            val livroId = resto.substring(0, barra)
            val subrota = resto.substring(barra + 1)

            if (runCatching { validarIdSeguro(livroId) }.isFailure) {
                return respostaErro(StatusHttp.BAD_REQUEST, "id_invalido", "Identificador de livro inválido.")
            }

            if (subrota == "manifesto") {
                return if (metodo == NanoHTTPD.Method.GET) {
                    tratarManifesto(session, livroId)
                } else {
                    respostaErro(StatusHttp.METHOD_NOT_ALLOWED, "metodo_nao_permitido", "Use GET no manifesto.")
                }
            }

            if (subrota == "posicao") {
                return when (metodo) {
                    NanoHTTPD.Method.GET -> tratarObterPosicao(livroId)
                    NanoHTTPD.Method.PUT -> tratarAtualizarPosicao(session, livroId)
                    else -> respostaErro(StatusHttp.METHOD_NOT_ALLOWED, "metodo_nao_permitido", "Use GET ou PUT em posição.")
                }
            }

            if (subrota.startsWith("audio/")) {
                val arquivo = subrota.removePrefix("audio/")
                return if (metodo == NanoHTTPD.Method.GET) {
                    tratarAudio(session, livroId, arquivo)
                } else {
                    respostaErro(StatusHttp.METHOD_NOT_ALLOWED, "metodo_nao_permitido", "Use GET em áudio.")
                }
            }
        }

        return respostaErro(StatusHttp.NOT_FOUND, "nao_encontrado", "Recurso não encontrado.")
    }

    private fun tratarCriarPareamento(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val corpo = lerCorpoLimitado(session)
        val req = runCatching {
            JSON_PROTOCOLO.decodeFromString(PedidoPareamentoReqDto.serializer(), corpo)
        }.getOrElse {
            return respostaErro(StatusHttp.BAD_REQUEST, "json_invalido", "Corpo JSON inválido para pareamento.")
        }

        return when (val res = pareamento.criarPedido(req.nome, req.codigo)) {
            is ResultadoPedido.Criado -> respostaJson(
                StatusHttp.ACCEPTED,
                JSON_PROTOCOLO.encodeToString(PedidoPareamentoRespDto.serializer(), PedidoPareamentoRespDto(res.pedido)),
            )
            is ResultadoPedido.Invalido -> respostaErro(StatusHttp.BAD_REQUEST, "dados_invalidos", res.mensagem)
            ResultadoPedido.LimiteExcedido -> respostaErro(
                StatusHttp.TOO_MANY_REQUESTS,
                "limite_pareamento",
                "Muitos pedidos de pareamento pendentes. Aguarde antes de tentar novamente.",
            )
        }
    }

    private fun tratarConsultarPareamento(pedidoId: String): NanoHTTPD.Response {
        return when (val st = pareamento.consultarPedido(pedidoId)) {
            EstadoPedido.Aguardando -> respostaJson(
                StatusHttp.ACCEPTED,
                JSON_PROTOCOLO.encodeToString(EstadoAguardandoDto.serializer(), EstadoAguardandoDto()),
            )
            is EstadoPedido.Aprovado -> respostaJson(
                StatusHttp.OK,
                JSON_PROTOCOLO.encodeToString(ChavePareamentoRespDto.serializer(), ChavePareamentoRespDto(st.chave)),
            )
            EstadoPedido.Encerrado -> respostaErro(
                StatusHttp.GONE,
                "pareamento_encerrado",
                "O pedido de pareamento expirou, foi recusado ou já foi entregue.",
            )
        }
    }

    private fun tratarListarLivros(): NanoHTTPD.Response {
        val livros = gerador.obterResumoLivros()
        val json = JSON_PROTOCOLO.encodeToString(ListaLivrosRespDto.serializer(), ListaLivrosRespDto(livros))
        return respostaJson(StatusHttp.OK, json)
    }

    private fun tratarManifesto(session: NanoHTTPD.IHTTPSession, livroId: String): NanoHTTPD.Response {
        val meta = biblioteca.obterLivro(livroId)
            ?: return respostaErro(StatusHttp.NOT_FOUND, "livro_nao_encontrado", "Livro não encontrado.")
        val capitulos = biblioteca.obterCapitulos(livroId)
            ?: return respostaErro(StatusHttp.NOT_FOUND, "livro_nao_encontrado", "Capítulos do livro não encontrados.")
        gerador.priorizar(livroId)
        val pos = biblioteca.obterPosicao(livroId) ?: PosicaoLeitura()

        val capParam = session.parameters["capitulo"]?.firstOrNull()
        val capIdx = if (capParam == null) {
            pos.capitulo
        } else {
            capParam.toIntOrNull()
                ?: return respostaErro(StatusHttp.BAD_REQUEST, "capitulo_invalido", "Parâmetro 'capitulo' deve ser um número inteiro.")
        }
        val cap = capitulos.getOrNull(capIdx)
            ?: return respostaErro(StatusHttp.NOT_FOUND, "capitulo_nao_encontrado", "Capítulo $capIdx não encontrado.")

        val voz = meta.vozAtiva
        val modo = gerador.obterModoAtual(livroId, voz)
        val reg = biblioteca.lerEstadoGeracao(livroId, voz)
        val duracoes = reg?.duracoesMs.orEmpty()
        val blocos = reg?.blocos.orEmpty()

        val frasesDto = cap.frases.map { f ->
            val blocoDaFrase = blocos.firstOrNull {
                it.capitulo == cap.indice && f.indice in it.fraseInicio..it.fraseFim
            }
            val apagado = blocoDaFrase?.estado == EstadoBloco.APAGADO
            val nome = nomeArquivoAudio(voz, f.texto)
            val arquivo = biblioteca.caminhoAudio(livroId, voz, nome)
            val existe = !apagado &&
                !Files.isSymbolicLink(arquivo) &&
                Files.isRegularFile(arquivo) &&
                runCatching { Files.size(arquivo) }.getOrDefault(0L) > 0L
            val ms = duracoes[nome]
            if (existe && ms != null && ms > 0L) {
                ManifestoFraseDto(
                    i = f.indice,
                    texto = f.texto,
                    audio = nome,
                    ms = ms,
                    pausaMs = f.pausaMs,
                )
            } else {
                ManifestoFraseDto(
                    i = f.indice,
                    texto = f.texto,
                    audio = null,
                    ms = null,
                    pausaMs = f.pausaMs,
                )
            }
        }

        val dto = ManifestoCapituloDto(
            versao = 1,
            livro = ManifestoLivroDto(
                id = meta.id,
                titulo = meta.titulo,
                autor = meta.autor,
                capitulos = capitulos.size,
            ),
            voz = voz,
            modo = modo,
            capitulo = cap.indice,
            tituloCapitulo = cap.titulo,
            indiceCapitulos = capitulos.map { IndiceCapituloDto(i = it.indice, titulo = it.titulo) },
            frases = frasesDto,
        )
        val json = JSON_PROTOCOLO.encodeToString(ManifestoCapituloDto.serializer(), dto)
        val etag = "\"${sha256Hex(json).take(32)}\""

        val ifNoneMatch = session.headers["if-none-match"]
        if (etagCombina(ifNoneMatch, etag)) {
            return NanoHTTPD.newFixedLengthResponse(StatusHttp.NOT_MODIFIED, "application/json; charset=utf-8", "").apply {
                addHeader("ETag", etag)
            }
        }

        return respostaJson(StatusHttp.OK, json).apply {
            addHeader("ETag", etag)
        }
    }

    private fun tratarAudio(
        session: NanoHTTPD.IHTTPSession,
        livroId: String,
        arquivoNome: String,
    ): NanoHTTPD.Response {
        // Validação estrita: rejeita qualquer tentativa de travessia de caminho ou nome fora do formato SHA-256.ogg
        if (!validarNomeArquivoAudio(arquivoNome)) {
            return respostaErro(StatusHttp.BAD_REQUEST, "arquivo_invalido", "Nome de arquivo de áudio inválido.")
        }
        val meta = biblioteca.obterLivro(livroId)
            ?: return respostaErro(StatusHttp.NOT_FOUND, "livro_nao_encontrado", "Livro não encontrado.")

        val caminho = try {
            biblioteca.caminhoAudio(livroId, meta.vozAtiva, arquivoNome)
        } catch (_: IllegalArgumentException) {
            return respostaErro(StatusHttp.BAD_REQUEST, "arquivo_invalido", "Caminho de áudio inválido.")
        }

        // Trava o arquivo ANTES de verificar existência e abrir o stream, evitando corrida com a janela.
        val lease = protetor.proteger(caminho)
        try {
            if (Files.isSymbolicLink(caminho) || !Files.isRegularFile(caminho)) {
                lease.close()
                return respostaErro(StatusHttp.NOT_FOUND, "audio_nao_encontrado", "Áudio não encontrado ou já apagado.")
            }
            val tamanho = Files.size(caminho)
            if (tamanho <= 0L) {
                lease.close()
                return respostaErro(StatusHttp.NOT_FOUND, "audio_nao_encontrado", "Áudio vazio ou indisponível.")
            }

            val rangeHeader = session.headers["range"]
            if (rangeHeader != null && rangeHeader.isNotBlank()) {
                val intervalo = parsearRange(rangeHeader, tamanho)
                if (intervalo == null) {
                    lease.close()
                    return respostaErro(
                        StatusHttp.RANGE_NOT_SATISFIABLE,
                        "intervalo_invalido",
                        "Intervalo de bytes solicitado fora dos limites do arquivo.",
                    ).apply {
                        addHeader("Content-Range", "bytes */$tamanho")
                    }
                }
                val (inicio, fim) = intervalo
                val comprimento = fim - inicio + 1L
                val rawStream = Files.newInputStream(caminho)
                try {
                    pularExato(rawStream, inicio)
                } catch (e: Exception) {
                    ignorarErro { rawStream.close() }
                    lease.close()
                    throw e
                }
                val bounded = BoundedPinInputStream(rawStream, comprimento, lease)
                return NanoHTTPD.newFixedLengthResponse(StatusHttp.PARTIAL_CONTENT, "audio/ogg", bounded, comprimento).apply {
                    addHeader("Accept-Ranges", "bytes")
                    addHeader("Content-Range", "bytes $inicio-$fim/$tamanho")
                }
            }

            val rawStream = Files.newInputStream(caminho)
            val pinStream = BoundedPinInputStream(rawStream, tamanho, lease)
            return NanoHTTPD.newFixedLengthResponse(StatusHttp.OK, "audio/ogg", pinStream, tamanho).apply {
                addHeader("Accept-Ranges", "bytes")
            }
        } catch (e: Exception) {
            lease.close()
            throw e
        }
    }

    private fun tratarObterPosicao(livroId: String): NanoHTTPD.Response {
        val pos = biblioteca.obterPosicao(livroId)
            ?: return respostaErro(StatusHttp.NOT_FOUND, "livro_nao_encontrado", "Livro não encontrado.")
        val json = JSON_PROTOCOLO.encodeToString(
            PosicaoRespDto.serializer(),
            PosicaoRespDto(pos.capitulo, pos.frase, pos.atualizadoMs),
        )
        return respostaJson(StatusHttp.OK, json)
    }

    private fun tratarAtualizarPosicao(session: NanoHTTPD.IHTTPSession, livroId: String): NanoHTTPD.Response {
        if (biblioteca.obterLivro(livroId) == null) {
            return respostaErro(StatusHttp.NOT_FOUND, "livro_nao_encontrado", "Livro não encontrado.")
        }
        val corpo = lerCorpoLimitado(session)
        val req = runCatching {
            JSON_PROTOCOLO.decodeFromString(PosicaoReqDto.serializer(), corpo)
        }.getOrElse {
            return respostaErro(StatusHttp.BAD_REQUEST, "json_invalido", "Corpo JSON inválido para posição.")
        }

        try {
            gerador.registrarPosicao(livroId, req.capitulo, req.frase, tocando = req.tocando)
        } catch (e: IllegalArgumentException) {
            return respostaErro(StatusHttp.BAD_REQUEST, "posicao_invalida", e.message ?: "Posição inválida.")
        } catch (_: NoSuchElementException) {
            return respostaErro(StatusHttp.NOT_FOUND, "livro_nao_encontrado", "Livro não encontrado.")
        }

        if (req.tocando) {
            aoTvTocar?.invoke(livroId)
        }
        return NanoHTTPD.newFixedLengthResponse(StatusHttp.NO_CONTENT, "application/json; charset=utf-8", "")
    }

    private fun lerCorpoLimitado(session: NanoHTTPD.IHTTPSession): String {
        val clHeader = session.headers["content-length"]?.trim()
        val contentLength = if (clHeader != null) {
            val parsed = clHeader.toLongOrNull()
                ?: throw IllegalArgumentException("Content-Length inválido.")
            if (parsed < 0L) throw IllegalArgumentException("Content-Length negativo.")
            if (parsed > LIMITE_CORPO_REQUISICAO_BYTES) {
                // Descarta corpos moderadamente excedentes em O(1) memória para evitar TCP RST antes do cliente ler o 413
                if (parsed <= 256L * 1024L) {
                    val descarte = ByteArray(4096)
                    var falta = parsed
                    val inp = session.inputStream
                    while (falta > 0L) {
                        val n = inp.read(descarte, 0, minOf(descarte.size.toLong(), falta).toInt())
                        if (n <= 0) break
                        falta -= n.toLong()
                    }
                }
                throw CorpoExcedidoException()
            }
            parsed
        } else {
            0L
        }

        if (contentLength == 0L) return ""
        val input = session.inputStream
        val out = ByteArrayOutputStream(contentLength.toInt())
        val buf = ByteArray(4096)
        var restante = contentLength
        while (restante > 0L) {
            val ler = minOf(buf.size.toLong(), restante).toInt()
            val n = input.read(buf, 0, ler)
            if (n <= 0) break
            out.write(buf, 0, n)
            restante -= n.toLong()
        }
        return out.toString("UTF-8")
    }

    private fun extrairBearer(header: String?): String? {
        if (header == null) return null
        val t = header.trim()
        if (!t.startsWith("Bearer ", ignoreCase = true)) return null
        val chave = t.substring(7).trim()
        return chave.ifEmpty { null }
    }

    private fun etagCombina(ifNoneMatch: String?, etagAtual: String): Boolean {
        if (ifNoneMatch.isNullOrBlank()) return false
        val normalizar = { s: String -> s.trim().removePrefix("W/").trim() }
        val alvo = normalizar(etagAtual)
        return ifNoneMatch.split(',').any { item ->
            val limpo = item.trim()
            limpo == "*" || normalizar(limpo) == alvo
        }
    }

    private fun parsearRange(header: String, tamanho: Long): Pair<Long, Long>? {
        val limpo = header.trim()
        if (!limpo.startsWith("bytes=", ignoreCase = true)) return null
        val spec = limpo.substring(6).trim()
        if (',' in spec || spec.isEmpty()) return null // aceita um único intervalo
        val hifen = spec.indexOf('-')
        if (hifen < 0) return null
        val parteIni = spec.substring(0, hifen).trim()
        val parteFim = spec.substring(hifen + 1).trim()

        if (parteIni.isEmpty()) {
            // bytes=-N (últimos N bytes)
            val sufixo = parteFim.toLongOrNull() ?: return null
            if (sufixo <= 0L) return null
            val ini = maxOf(0L, tamanho - sufixo)
            return ini to (tamanho - 1L)
        }

        val ini = parteIni.toLongOrNull() ?: return null
        if (ini < 0L || ini >= tamanho) return null
        val fim = if (parteFim.isEmpty()) {
            tamanho - 1L
        } else {
            val f = parteFim.toLongOrNull() ?: return null
            minOf(f, tamanho - 1L)
        }
        if (fim < ini) return null
        return ini to fim
    }

    private fun pularExato(input: InputStream, bytes: Long) {
        var faltam = bytes
        val descarte = ByteArray(4096)
        while (faltam > 0L) {
            val pulado = input.skip(faltam)
            if (pulado > 0L) {
                faltam -= pulado
            } else {
                val lido = input.read(descarte, 0, minOf(descarte.size.toLong(), faltam).toInt())
                if (lido < 0) throw IOException("EOF inesperado ao posicionar stream.")
                faltam -= lido.toLong()
            }
        }
    }

    private fun respostaJson(status: NanoHTTPD.Response.IStatus, json: String): NanoHTTPD.Response =
        NanoHTTPD.newFixedLengthResponse(status, "application/json; charset=utf-8", json)

    private fun respostaErro(
        status: NanoHTTPD.Response.IStatus,
        codigo: String,
        mensagem: String,
    ): NanoHTTPD.Response {
        val json = JSON_PROTOCOLO.encodeToString(ErroProtocoloDto.serializer(), ErroProtocoloDto(codigo, mensagem))
        return respostaJson(status, json)
    }
}
