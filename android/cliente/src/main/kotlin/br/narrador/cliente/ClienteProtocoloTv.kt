package br.narrador.cliente

import java.util.zip.GZIPInputStream
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.nio.file.Path
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

private val JSON_TV: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

// --- DTOs do protocolo v1 ---

@Serializable
data class LivroTv(
    val id: String,
    val titulo: String,
    val autor: String = "",
    val voz: String,
    val estado: String,
    val porcentagem: Int,
    val pronto: Boolean,
    @SerialName("espera_seg")
    val esperaSeg: Double? = null,
)

@Serializable
private data class ListaLivrosResp(
    val livros: List<LivroTv>,
)

@Serializable
data class ManifestoLivroTv(
    val id: String,
    val titulo: String,
    val autor: String = "",
    val capitulos: Int,
)

@Serializable
data class IndiceCapituloTv(
    val i: Int,
    val titulo: String,
)

@Serializable
data class ManifestoFraseTv(
    val i: Int,
    val texto: String,
    val audio: String? = null,
    val ms: Long? = null,
    @SerialName("pausa_ms")
    val pausaMs: Int = 250,
)

@Serializable
data class ManifestoCapituloTv(
    val versao: Int,
    val livro: ManifestoLivroTv,
    val voz: String,
    val modo: String,
    val capitulo: Int,
    @SerialName("titulo_capitulo")
    val tituloCapitulo: String,
    @SerialName("indice_capitulos")
    val indiceCapitulos: List<IndiceCapituloTv> = emptyList(),
    val frases: List<ManifestoFraseTv>,
)

@Serializable
data class PosicaoTv(
    val capitulo: Int,
    val frase: Int,
    @SerialName("atualizado_ms")
    val atualizadoMs: Long = 0L,
)

@Serializable
private data class PosicaoReqTv(
    val capitulo: Int,
    val frase: Int,
    val tocando: Boolean,
)

@Serializable
private data class PedidoPareamentoReq(
    val nome: String,
    val codigo: String,
)

@Serializable
private data class PedidoPareamentoResp(
    val pedido: String,
)

@Serializable
private data class ChavePareamentoResp(
    val chave: String,
)

@Serializable
private data class ErroResp(
    val erro: String = "erro",
    val mensagem: String = "",
)

/** Resultado de `GET /v1/pareamento/{pedido}`. */
sealed interface RespostaPareamento {
    data object Aguardando : RespostaPareamento
    data class Aprovado(val chave: String) : RespostaPareamento
    data object Encerrado : RespostaPareamento
}

/** Resultado de `GET /v1/livros/{id}/manifesto`. */
sealed interface RespostaManifesto {
    data class Modificado(val manifesto: ManifestoCapituloTv, val etag: String?) : RespostaManifesto
    data object NaoModificado : RespostaManifesto
}

// --- Exceções tipadas ---

open class ProtocoloTvException(
    val status: Int,
    val codigo: String,
    mensagem: String,
) : IOException("HTTP $status ($codigo): $mensagem")

class NaoAutorizadoException(mensagem: String) :
    ProtocoloTvException(401, "nao_autorizado", mensagem)

class AudioNaoEncontradoException(val arquivo: String, mensagem: String) :
    ProtocoloTvException(404, "audio_nao_encontrado", mensagem)

class CertificadoDivergenteException(
    val esperada: String,
    val recebida: String,
) : SSLHandshakeException(
    "Certificado do servidor mudou! Esperado SHA-256 $esperada, recebido $recebida.",
)

class CabecalhoProtocoloInvalidoException(val valorRecebido: String?) :
    IOException("Cabeçalho $CABECALHO_PROTOCOLO inválido ou ausente: $valorRecebido")

/**
 * `X509TrustManager` que implementa TOFU + pinning por SHA-256 exato do certificado folha.
 *
 * - Quando [impressaoEsperada] é `null` (primeiro pareamento), aceita o certificado apresentado
 *   e grava sua impressão SHA-256 em [impressaoCapturada].
 * - Quando [impressaoEsperada] não é `null`, exige igualdade exata em tempo constante.
 */
class TrustManagerPinado(
    private val impressaoEsperada: String?,
) : X509TrustManager {

    private val capturada = AtomicReference<String?>(null)

    val impressaoCapturada: String?
        get() = capturada.get()

    private fun validar(chain: Array<out X509Certificate>?) {
        if (chain.isNullOrEmpty()) {
            throw CertificateException("Servidor não apresentou certificado TLS.")
        }
        val atual = sha256Hex(chain[0].encoded)
        if (impressaoEsperada == null) {
            capturada.compareAndSet(null, atual)
            return
        }
        val esperadaLimpa = impressaoEsperada.trim().lowercase(Locale.ROOT)
        val ok = MessageDigest.isEqual(
            esperadaLimpa.toByteArray(Charsets.UTF_8),
            atual.toByteArray(Charsets.UTF_8),
        )
        if (!ok) {
            throw CertificadoDivergenteException(esperadaLimpa, atual)
        }
        capturada.compareAndSet(null, atual)
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = validar(chain)
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

private data class RespostaHttpBruta(
    val status: Int,
    val protocolo: String?,
    val etag: String?,
    val bytes: ByteArray,
) {
    fun texto(): String = String(bytes, Charsets.UTF_8)
}

/**
 * Cliente HTTPS do protocolo Narrador v1 compatível com Android (minSdk 29) e JVM.
 *
 * Usa [HttpsURLConnection] sem redirecionamento automático, com [SSLSocketFactory] própria
 * que valida a impressão SHA-256 exata do certificado folha.
 */
class ClienteProtocoloTv(
    val host: String,
    val porta: Int,
    @Volatile var chave: String? = null,
    impressaoCertEsperada: String? = null,
    private val timeoutConexaoMs: Int = 5_000,
    private val timeoutLeituraMs: Int = 45_000,
) : AutoCloseable {

    private val baseUrl: String = formatarBaseUrl(host, porta)
    private val trustManager = TrustManagerPinado(impressaoCertEsperada)
    private val sslSocketFactory: SSLSocketFactory = criarSslSocketFactory(trustManager)

    /**
     * Em LAN com certificado autoassinado fixado por SHA-256 exato em [TrustManagerPinado],
     * a identidade do servidor é garantida pela impressão digital do certificado e não pelo
     * hostname ou IP presente no SAN.
     */
    private val hostnameVerifier = HostnameVerifier { _, _ -> true }

    /** Impressão SHA-256 do certificado folha visto na conexão TLS. */
    val impressaoCertCapturada: String?
        get() = trustManager.impressaoCapturada

    /**
     * Inicia um pedido de pareamento (`POST /v1/pareamento`).
     * @return o `pedido` aleatório retornado pelo servidor.
     */
    fun iniciarPareamento(nome: String, codigo: String): String {
        val corpo = JSON_TV.encodeToString(PedidoPareamentoReq.serializer(), PedidoPareamentoReq(nome, codigo))
        val resp = executar(
            metodo = "POST",
            caminho = "/v1/pareamento",
            autenticado = false,
            corpoJson = corpo,
        )
        validarCabecalhoProtocolo(resp)
        if (resp.status != 202) {
            throw erroDeResposta(resp.status, resp.texto())
        }
        return JSON_TV.decodeFromString(PedidoPareamentoResp.serializer(), resp.texto()).pedido
    }

    /** Consulta o andamento de um pedido de pareamento (`GET /v1/pareamento/{pedido}`). */
    fun consultarPareamento(pedido: String): RespostaPareamento {
        val resp = executar(
            metodo = "GET",
            caminho = "/v1/pareamento/$pedido",
            autenticado = false,
        )
        validarCabecalhoProtocolo(resp)
        return when (resp.status) {
            202 -> RespostaPareamento.Aguardando
            200 -> {
                val dto = JSON_TV.decodeFromString(ChavePareamentoResp.serializer(), resp.texto())
                chave = dto.chave
                RespostaPareamento.Aprovado(dto.chave)
            }
            410 -> RespostaPareamento.Encerrado
            else -> throw erroDeResposta(resp.status, resp.texto())
        }
    }

    /**
     * Executa o fluxo completo de pareamento: envia o pedido, chama [aoMostrarCodigo] com o
     * código de 6 dígitos e consulta a cada [intervaloConsultaMs] até aprovação ou `410`.
     */
    fun parear(
        nome: String,
        codigo: String,
        aoMostrarCodigo: (String) -> Unit = {},
        intervaloConsultaMs: Long = 2_000L,
        esperarMs: (Long) -> Unit = { Thread.sleep(it) },
    ): EstadoTv {
        aoMostrarCodigo(codigo)
        val pedido = iniciarPareamento(nome, codigo)
        while (true) {
            when (val res = consultarPareamento(pedido)) {
                RespostaPareamento.Aguardando -> {
                    if (intervaloConsultaMs > 0L) esperarMs(intervaloConsultaMs)
                }
                is RespostaPareamento.Aprovado -> {
                    val impressao = impressaoCertCapturada
                        ?: throw IOException("Não foi possível capturar a impressão SHA-256 do certificado.")
                    return EstadoTv(
                        host = host,
                        porta = porta,
                        nome = nome,
                        chave = res.chave,
                        impressaoCertSha256 = impressao,
                    )
                }
                RespostaPareamento.Encerrado -> {
                    throw ProtocoloTvException(410, "pareamento_encerrado", "Pedido de pareamento expirou ou foi recusado.")
                }
            }
        }
    }

    /** Lista os livros disponíveis (`GET /v1/livros`). */
    fun listarLivros(): List<LivroTv> {
        val resp = executar(metodo = "GET", caminho = "/v1/livros", autenticado = true)
        validarCabecalhoProtocolo(resp)
        if (resp.status != 200) {
            throw erroDeResposta(resp.status, resp.texto())
        }
        return JSON_TV.decodeFromString(ListaLivrosResp.serializer(), resp.texto()).livros
    }

    /**
     * Obtém o manifesto de um capítulo (`GET /v1/livros/{id}/manifesto`).
     * Envia `If-None-Match` se [etag] for fornecido e devolve [RespostaManifesto.NaoModificado] em `304`.
     */
    fun obterManifesto(
        livroId: String,
        capitulo: Int? = null,
        etag: String? = null,
    ): RespostaManifesto {
        val query = if (capitulo != null) "?capitulo=$capitulo" else ""
        val extras = if (!etag.isNullOrBlank()) mapOf("If-None-Match" to etag) else emptyMap()
        val resp = executar(
            metodo = "GET",
            caminho = "/v1/livros/$livroId/manifesto$query",
            autenticado = true,
            cabecalhosExtras = extras,
        )
        validarCabecalhoProtocolo(resp)
        return when (resp.status) {
            304 -> RespostaManifesto.NaoModificado
            200 -> {
                val manifesto = JSON_TV.decodeFromString(ManifestoCapituloTv.serializer(), resp.texto())
                RespostaManifesto.Modificado(manifesto, resp.etag)
            }
            else -> throw erroDeResposta(resp.status, resp.texto())
        }
    }

    /**
     * Baixa um arquivo de áudio `.ogg` (`GET /v1/livros/{id}/audio/{arquivo}`) para [destino]
     * de forma atômica (arquivo temporário + rename).
     *
     * @throws AudioNaoEncontradoException se o servidor responder `404`.
     */
    fun baixarAudio(livroId: String, arquivo: String, destino: Path): Long {
        val resp = executar(
            metodo = "GET",
            caminho = "/v1/livros/$livroId/audio/$arquivo",
            autenticado = true,
        )
        validarCabecalhoProtocolo(resp)
        if (resp.status == 404) {
            val texto = resp.texto()
            val msg = runCatching { JSON_TV.decodeFromString(ErroResp.serializer(), texto).mensagem }
                .getOrDefault("Áudio não encontrado ou já apagado.")
            throw AudioNaoEncontradoException(arquivo, msg)
        }
        if (resp.status != 200) {
            throw erroDeResposta(resp.status, resp.texto())
        }
        gravarArquivoAtomico(destino, resp.bytes)
        return resp.bytes.size.toLong()
    }

    /** Obtém a posição atual do livro no telefone (`GET /v1/livros/{id}/posicao`). */
    fun obterPosicao(livroId: String): PosicaoTv {
        val resp = executar(
            metodo = "GET",
            caminho = "/v1/livros/$livroId/posicao",
            autenticado = true,
        )
        validarCabecalhoProtocolo(resp)
        if (resp.status != 200) {
            throw erroDeResposta(resp.status, resp.texto())
        }
        return JSON_TV.decodeFromString(PosicaoTv.serializer(), resp.texto())
    }

    /** Envia a posição atual da TV para o telefone (`PUT /v1/livros/{id}/posicao`). */
    fun enviarPosicao(livroId: String, capitulo: Int, frase: Int, tocando: Boolean) {
        val corpo = JSON_TV.encodeToString(PosicaoReqTv.serializer(), PosicaoReqTv(capitulo, frase, tocando))
        val resp = executar(
            metodo = "PUT",
            caminho = "/v1/livros/$livroId/posicao",
            autenticado = true,
            corpoJson = corpo,
        )
        validarCabecalhoProtocolo(resp)
        if (resp.status != 204) {
            throw erroDeResposta(resp.status, resp.texto())
        }
    }

    override fun close() {
        // Conexões ociosas são reaproveitadas e fechadas pela própria plataforma.
    }

    private fun executar(
        metodo: String,
        caminho: String,
        autenticado: Boolean,
        corpoJson: String? = null,
        cabecalhosExtras: Map<String, String> = emptyMap(),
    ): RespostaHttpBruta {
        val url = URL("$baseUrl$caminho")
        val conn = (url.openConnection() as? HttpsURLConnection)
            ?: throw IOException("Esperada conexão HTTPS para $url")
        var terminou = false
        try {
            conn.sslSocketFactory = sslSocketFactory
            conn.hostnameVerifier = hostnameVerifier
            conn.connectTimeout = timeoutConexaoMs
            conn.readTimeout = timeoutLeituraMs
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.requestMethod = metodo
            // Pedido explícito (e descompactação abaixo) para o mesmo comportamento no Android e na JVM.
            conn.setRequestProperty("Accept-Encoding", "gzip")

            if (autenticado) {
                val c = chave
                if (!c.isNullOrBlank()) {
                    conn.setRequestProperty("Authorization", "Bearer $c")
                }
            }
            for ((k, v) in cabecalhosExtras) {
                conn.setRequestProperty(k, v)
            }

            if (corpoJson != null) {
                val payload = corpoJson.toByteArray(Charsets.UTF_8)
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.setFixedLengthStreamingMode(payload.size)
                conn.outputStream.use { out ->
                    out.write(payload)
                    out.flush()
                }
            }

            val status = conn.responseCode
            val protocolo = conn.getHeaderField(CABECALHO_PROTOCOLO)
            val etag = conn.getHeaderField("ETag")
            val stream: InputStream? = if (status >= 400) conn.errorStream else conn.inputStream
            val comprimido = "gzip".equals(conn.getHeaderField("Content-Encoding"), ignoreCase = true)
            val bytes = stream?.use { bruto ->
                if (comprimido) {
                    val conteudo = lerTudo(GZIPInputStream(bruto))
                    lerTudo(bruto) // consome o fim da resposta para a conexão poder ser reaproveitada
                    conteudo
                } else {
                    lerTudo(bruto)
                }
            } ?: ByteArray(0)
            terminou = true
            return RespostaHttpBruta(
                status = status,
                protocolo = protocolo,
                etag = etag,
                bytes = bytes,
            )
        } catch (e: SSLException) {
            var causa: Throwable? = e
            while (causa != null) {
                if (causa is CertificadoDivergenteException) throw causa
                causa = causa.cause
            }
            throw e
        } finally {
            // A resposta lida até o fim devolve a conexão para reuso, sem novo aperto de mão TLS.
            if (!terminou) conn.disconnect()
        }
    }

    private fun validarCabecalhoProtocolo(resp: RespostaHttpBruta) {
        if (resp.protocolo != VERSAO_PROTOCOLO) {
            throw CabecalhoProtocoloInvalidoException(resp.protocolo)
        }
    }

    private fun erroDeResposta(status: Int, corpo: String): ProtocoloTvException {
        val erro = runCatching { JSON_TV.decodeFromString(ErroResp.serializer(), corpo) }.getOrNull()
        val codigo = erro?.erro ?: "http_$status"
        val mensagem = erro?.mensagem?.ifBlank { corpo } ?: corpo
        return if (status == 401) {
            NaoAutorizadoException(mensagem)
        } else {
            ProtocoloTvException(status, codigo, mensagem)
        }
    }

    companion object {
        private fun formatarBaseUrl(host: String, porta: Int): String {
            val h = host.trim()
            val hostUrl = if (':' in h && !h.startsWith("[")) "[$h]" else h
            return "https://$hostUrl:$porta"
        }

        private fun criarSslSocketFactory(trustManager: TrustManagerPinado): SSLSocketFactory {
            val ctx = SSLContext.getInstance("TLS")
            ctx.init(null, arrayOf(trustManager), null)
            return ctx.socketFactory
        }

        private fun lerTudo(input: InputStream): ByteArray {
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                out.write(buffer, 0, n)
            }
            return out.toByteArray()
        }
    }
}
