package br.narrador.nucleo

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.nio.file.Path
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID

/** Validade padrão de um pedido de pareamento (2 minutos). */
const val PAREAMENTO_VALIDADE_MS: Long = 120_000L

/** Máximo de pedidos de pareamento pendentes simultaneamente. */
const val PAREAMENTO_MAX_PENDENTES: Int = 3

/** Quantidade de códigos errados no telefone que cancela todos os pendentes. */
const val PAREAMENTO_MAX_ERROS_CONSECUTIVOS: Int = 5

private val RE_CODIGO_PAREAMENTO = Regex("""^\d{6}$""")

/** Informações públicas de uma TV já pareada (armazena apenas o SHA-256 da chave). */
@Serializable
data class DispositivoPareado(
    val id: String,
    val nome: String,
    @SerialName("chave_hash")
    val chaveHashSha256: String,
    @SerialName("criado_em_ms")
    val criadoEmMs: Long,
)

/** Informações de um pedido de pareamento pendente (exibido na tela do telefone se desejado). */
data class PedidoPareamentoInfo(
    val pedido: String,
    val nome: String,
    val criadoEmMs: Long,
    val expiraEmMs: Long,
)

/** Resultado da criação de um pedido de pareamento pela TV. */
sealed interface ResultadoPedido {
    data class Criado(val pedido: String) : ResultadoPedido
    data class Invalido(val mensagem: String) : ResultadoPedido
    data object LimiteExcedido : ResultadoPedido
}

/** Estado retornado na consulta `GET /v1/pareamento/{pedido}`. */
sealed interface EstadoPedido {
    data object Aguardando : EstadoPedido
    data class Aprovado(val chave: String) : EstadoPedido
    data object Encerrado : EstadoPedido
}

/** Resultado da tentativa de aprovação pelo usuário no telefone. */
sealed interface ResultadoAprovacao {
    data class Aprovado(val dispositivo: DispositivoPareado) : ResultadoAprovacao
    data class CodigoIncorreto(
        val tentativasRestantes: Int,
        val pendentesCancelados: Boolean,
    ) : ResultadoAprovacao
}

@Serializable
private data class EstadoPareamentoPersistido(
    val dispositivos: List<DispositivoPareado> = emptyList(),
)

private enum class SituacaoInterna {
    AGUARDANDO,
    APROVADO,
    ENTREGUE,
    ENCERRADO,
}

private data class PedidoInterno(
    val pedido: String,
    val nome: String,
    val codigo: String,
    val criadoEmMs: Long,
    val expiraEmMs: Long,
    var situacao: SituacaoInterna = SituacaoInterna.AGUARDANDO,
    var chaveParaEntregaUnica: String? = null,
)

/**
 * Gerencia o fluxo de pareamento e a revogação de TVs conforme `contrato/PROTOCOLO.md`.
 *
 * - Pedidos valem 2 minutos (`[validadeMs]`).
 * - No máximo 3 pedidos pendentes (`429`).
 * - 5 códigos errados digitados no telefone cancelam todos os pendentes.
 * - Chaves têm 32 bytes aleatórios em base64url; apenas o SHA-256 é persistido em disco.
 * - A chave é entregue uma única vez em `GET /v1/pareamento/{pedido}`; consultas seguintes recebem `410`.
 */
class GerenciadorPareamento(
    private val arquivoEstado: Path,
    private val relogio: Relogio = RelogioSistema,
    private val validadeMs: Long = PAREAMENTO_VALIDADE_MS,
    private val maxPendentes: Int = PAREAMENTO_MAX_PENDENTES,
    private val maxErrosConsecutivos: Int = PAREAMENTO_MAX_ERROS_CONSECUTIVOS,
) {
    private val lock = Any()
    private val random = SecureRandom()
    private val pedidos = linkedMapOf<String, PedidoInterno>()
    private val dispositivos = mutableListOf<DispositivoPareado>()
    private var errosConsecutivos: Int = 0

    init {
        val carregado = runCatching {
            lerJson(arquivoEstado, EstadoPareamentoPersistido.serializer())
        }.getOrNull()
        if (carregado != null) {
            dispositivos.addAll(carregado.dispositivos)
        }
    }

    /** Cria um novo pedido de pareamento vindo da TV (`POST /v1/pareamento`). */
    fun criarPedido(nome: String, codigo: String): ResultadoPedido {
        val nomeLimpo = limparLinha(nome)
        val codLimpo = codigo.trim()
        if (nomeLimpo.isEmpty() || nomeLimpo.length > 100) {
            return ResultadoPedido.Invalido("Informe um nome válido para o aparelho (1 a 100 caracteres).")
        }
        if (!RE_CODIGO_PAREAMENTO.matches(codLimpo)) {
            return ResultadoPedido.Invalido("O código de pareamento deve ter exatamente 6 dígitos.")
        }

        val agora = relogio.agoraEpochMs()
        return synchronized(lock) {
            expirarAntigos(agora)
            val ativos = pedidos.values.count { it.situacao == SituacaoInterna.AGUARDANDO }
            if (ativos >= maxPendentes) {
                return@synchronized ResultadoPedido.LimiteExcedido
            }
            val pedidoId = gerarTokenBase64Url(16)
            pedidos[pedidoId] = PedidoInterno(
                pedido = pedidoId,
                nome = nomeLimpo,
                codigo = codLimpo,
                criadoEmMs = agora,
                expiraEmMs = agora + validadeMs,
            )
            ResultadoPedido.Criado(pedidoId)
        }
    }

    /**
     * Consulta o estado de um pedido (`GET /v1/pareamento/{pedido}`).
     * Se aprovado, entrega a chave uma única vez e limpa a cópia em memória.
     */
    fun consultarPedido(pedidoId: String): EstadoPedido {
        val agora = relogio.agoraEpochMs()
        return synchronized(lock) {
            expirarAntigos(agora)
            val p = pedidos[pedidoId] ?: return@synchronized EstadoPedido.Encerrado
            when (p.situacao) {
                SituacaoInterna.AGUARDANDO -> EstadoPedido.Aguardando
                SituacaoInterna.APROVADO -> {
                    val chave = p.chaveParaEntregaUnica
                    p.chaveParaEntregaUnica = null
                    p.situacao = SituacaoInterna.ENTREGUE
                    if (chave != null) EstadoPedido.Aprovado(chave) else EstadoPedido.Encerrado
                }
                SituacaoInterna.ENTREGUE, SituacaoInterna.ENCERRADO -> EstadoPedido.Encerrado
            }
        }
    }

    /** Lista os pedidos atualmente aguardando aprovação no telefone. */
    fun listarPendentes(): List<PedidoPareamentoInfo> {
        val agora = relogio.agoraEpochMs()
        return synchronized(lock) {
            expirarAntigos(agora)
            pedidos.values
                .filter { it.situacao == SituacaoInterna.AGUARDANDO }
                .map { PedidoPareamentoInfo(it.pedido, it.nome, it.criadoEmMs, it.expiraEmMs) }
        }
    }

    /**
     * Tenta aprovar um pedido pendente usando o código de 6 dígitos digitado pelo usuário no telefone.
     * Cinco códigos errados cancelam todos os pedidos pendentes.
     */
    fun aprovarCodigo(codigo: String): ResultadoAprovacao {
        val codLimpo = codigo.trim()
        val agora = relogio.agoraEpochMs()
        val codBytes = codLimpo.toByteArray(Charsets.UTF_8)

        return synchronized(lock) {
            expirarAntigos(agora)
            var encontrado: PedidoInterno? = null
            for (p in pedidos.values) {
                if (p.situacao != SituacaoInterna.AGUARDANDO) continue
                val pBytes = p.codigo.toByteArray(Charsets.UTF_8)
                if (MessageDigest.isEqual(pBytes, codBytes) && encontrado == null) {
                    encontrado = p
                }
            }

            if (encontrado == null) {
                errosConsecutivos += 1
                val cancelou = errosConsecutivos >= maxErrosConsecutivos
                if (cancelou) {
                    for (p in pedidos.values) {
                        if (p.situacao == SituacaoInterna.AGUARDANDO) {
                            p.situacao = SituacaoInterna.ENCERRADO
                            p.chaveParaEntregaUnica = null
                        }
                    }
                    errosConsecutivos = 0
                }
                val restantes = if (cancelou) 0 else maxOf(0, maxErrosConsecutivos - errosConsecutivos)
                return@synchronized ResultadoAprovacao.CodigoIncorreto(restantes, cancelou)
            }

            errosConsecutivos = 0
            val chave = gerarTokenBase64Url(32)
            val hash = sha256Hex(chave)
            val disp = DispositivoPareado(
                id = UUID.randomUUID().toString().replace("-", "").take(16),
                nome = encontrado.nome,
                chaveHashSha256 = hash,
                criadoEmMs = agora,
            )
            dispositivos.add(disp)
            salvarPersistido()

            encontrado.chaveParaEntregaUnica = chave
            encontrado.situacao = SituacaoInterna.APROVADO
            ResultadoAprovacao.Aprovado(disp)
        }
    }

    /** Recusa explicitamente um pedido pendente. */
    fun recusarPedido(pedidoId: String): Boolean {
        val agora = relogio.agoraEpochMs()
        return synchronized(lock) {
            expirarAntigos(agora)
            val p = pedidos[pedidoId] ?: return@synchronized false
            if (p.situacao == SituacaoInterna.AGUARDANDO || p.situacao == SituacaoInterna.APROVADO) {
                p.situacao = SituacaoInterna.ENCERRADO
                p.chaveParaEntregaUnica = null
                true
            } else {
                false
            }
        }
    }

    /** Lista todas as TVs atualmente pareadas (não revogadas). */
    fun listarDispositivos(): List<DispositivoPareado> = synchronized(lock) {
        dispositivos.toList()
    }

    /** Revoga o acesso de uma TV pareada pelo [id]. A partir deste ponto a chave retorna `401`. */
    fun revogarDispositivo(id: String): Boolean = synchronized(lock) {
        val removeu = dispositivos.removeIf { it.id == id }
        if (removeu) {
            salvarPersistido()
        }
        removeu
    }

    /** Valida uma chave Bearer contra os hashes SHA-256 persistidos em tempo constante. */
    fun autenticar(chave: String): DispositivoPareado? {
        if (chave.isEmpty()) return null
        val hashBytes = sha256Hex(chave).toByteArray(Charsets.UTF_8)
        return synchronized(lock) {
            var achado: DispositivoPareado? = null
            for (d in dispositivos) {
                val stored = d.chaveHashSha256.toByteArray(Charsets.UTF_8)
                if (MessageDigest.isEqual(stored, hashBytes) && achado == null) {
                    achado = d
                }
            }
            achado
        }
    }

    private fun expirarAntigos(agora: Long) {
        for (p in pedidos.values) {
            if ((p.situacao == SituacaoInterna.AGUARDANDO || p.situacao == SituacaoInterna.APROVADO) &&
                agora >= p.expiraEmMs
            ) {
                p.situacao = SituacaoInterna.ENCERRADO
                p.chaveParaEntregaUnica = null
            }
        }
        // Limpa registros muito antigos já encerrados para não crescer indefinidamente.
        if (pedidos.size > 64) {
            val limite = agora - validadeMs * 5
            pedidos.entries.removeIf {
                (it.value.situacao == SituacaoInterna.ENCERRADO || it.value.situacao == SituacaoInterna.ENTREGUE) &&
                    it.value.expiraEmMs < limite
            }
        }
    }

    private fun salvarPersistido() {
        gravarJsonAtomico(
            arquivoEstado,
            EstadoPareamentoPersistido(dispositivos = dispositivos.toList()),
            EstadoPareamentoPersistido.serializer(),
        )
    }

    private fun gerarTokenBase64Url(numBytes: Int): String {
        val bytes = ByteArray(numBytes)
        random.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}
