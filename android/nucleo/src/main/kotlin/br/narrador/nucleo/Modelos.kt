package br.narrador.nucleo

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/** Fonte de tempo injetável para testes determinísticos de saltos, expiração e timestamps. */
interface Relogio {
    /** Tempo monotônico em segundos (não sofre ajustes do relógio do sistema). */
    fun agoraMonotonicoSeg(): Double

    /** Timestamp Unix em milissegundos (UTC). */
    fun agoraEpochMs(): Long
}

/** Implementação padrão de [Relogio] usando o relógio do sistema. */
object RelogioSistema : Relogio {
    override fun agoraMonotonicoSeg(): Double = System.nanoTime() / 1_000_000_000.0
    override fun agoraEpochMs(): Long = System.currentTimeMillis()
}

/**
 * Estado de alto nível de um livro/geração conforme `contrato/PROTOCOLO.md`.
 */
@Serializable
enum class EstadoLivro {
    @SerialName("importando")
    IMPORTANDO,

    @SerialName("na_fila")
    NA_FILA,

    @SerialName("preparando")
    PREPARANDO,

    @SerialName("pausado")
    PAUSADO,

    @SerialName("pronto")
    PRONTO,

    @SerialName("falhou")
    FALHOU,
}

/** Estado de um bloco individual de áudio. */
@Serializable
enum class EstadoBloco {
    @SerialName("pendente")
    PENDENTE,

    @SerialName("gerando")
    GERANDO,

    @SerialName("pronto")
    PRONTO,

    @SerialName("apagado")
    APAGADO,
}

/** Uma frase de um capítulo, com pausa sugerida para o tocador. */
@Serializable
data class Frase(
    @SerialName("i")
    val indice: Int,
    val texto: String,
    @SerialName("pausa_ms")
    val pausaMs: Int = 250,
    @SerialName("eh_titulo")
    val ehTitulo: Boolean = false,
)

/** Capítulo de um livro importado. */
@Serializable
data class Capitulo(
    val indice: Int,
    val titulo: String,
    val frases: List<Frase>,
)

/** Metadados persistidos de um livro na biblioteca. */
@Serializable
data class LivroMeta(
    val id: String,
    val titulo: String,
    val autor: String = "",
    @SerialName("voz_ativa")
    val vozAtiva: String = VOZ_PADRAO,
    @SerialName("capitulos_count")
    val capitulosCount: Int,
    @SerialName("total_frases")
    val totalFrases: Int,
    @SerialName("total_caracteres")
    val totalCaracteres: Int,
    @SerialName("tem_capa")
    val temCapa: Boolean = false,
    @SerialName("criado_em_ms")
    val criadoEmMs: Long,
    @SerialName("aberto_em_ms")
    val abertoEmMs: Long? = null,
)

/**
 * Posição de leitura e estado de salto não confirmado persistidos atomicamente em disco.
 *
 * @property capitulo Índice do capítulo atual (0-based).
 * @property frase Índice da frase atual dentro do capítulo (0-based).
 * @property atualizadoMs Timestamp UTC em milissegundos da última atualização.
 * @property saltoAtivo `true` enquanto o usuário saltou e ainda não ouviu 5 min no destino.
 * @property saltoCapConfirmado Último capítulo confirmado antes do salto.
 * @property saltoOuvidoSeg Segundos efetivamente ouvidos por avanços contíguos no destino.
 */
@Serializable
data class PosicaoLeitura(
    val capitulo: Int = 0,
    val frase: Int = 0,
    @SerialName("atualizado_ms")
    val atualizadoMs: Long = 0L,
    @SerialName("salto_ativo")
    val saltoAtivo: Boolean = false,
    @SerialName("salto_cap_confirmado")
    val saltoCapConfirmado: Int = 0,
    @SerialName("salto_ouvido_seg")
    val saltoOuvidoSeg: Double = 0.0,
)

/** Estado persistido de um bloco de geração. */
@Serializable
data class BlocoEstado(
    val indice: Int,
    val capitulo: Int,
    @SerialName("frase_inicio")
    val fraseInicio: Int,
    @SerialName("frase_fim")
    val fraseFim: Int,
    val estado: EstadoBloco = EstadoBloco.PENDENTE,
    @SerialName("bytes_estimado")
    val bytesEstimado: Long,
    @SerialName("segundos_estimado")
    val segundosEstimado: Double,
    @SerialName("bytes_real")
    val bytesReal: Long? = null,
    @SerialName("segundos_real")
    val segundosReal: Double? = null,
) {
    /** Converte para o modelo puro da regra da janela, preferindo sempre o tamanho real guardado. */
    fun paraBlocoJanela(): BlocoJanela = BlocoJanela(
        indice = indice,
        capitulo = capitulo,
        bytes = bytesReal ?: bytesEstimado,
        segundos = segundosReal ?: segundosEstimado,
        pronto = estado == EstadoBloco.PRONTO,
    )
}

/** Registro de uma frase que falhou nas duas tentativas de geração. */
@Serializable
data class FraseFalha(
    val capitulo: Int,
    val frase: Int,
    val texto: String,
    val erro: String,
)

/** Estado persistido da geração de um livro em uma voz específica. */
@Serializable
internal data class EstadoGeracaoPersistido(
    @SerialName("livro_id")
    val livroId: String,
    @SerialName("voz_id")
    val vozId: String,
    val estado: EstadoLivro,
    val mensagem: String = "",
    val modo: ModoJanela = ModoJanela.INTEIRO,
    @SerialName("ja_pronto")
    val jaPronto: Boolean = false,
    val preservar: Boolean = false,
    val blocos: List<BlocoEstado> = emptyList(),
    @SerialName("duracoes_ms")
    val duracoesMs: Map<String, Long> = emptyMap(),
    @SerialName("frases_falhas")
    val frasesFalhas: List<FraseFalha> = emptyList(),
    @SerialName("criado_em_ms")
    val criadoEmMs: Long = 0L,
    @SerialName("atualizado_em_ms")
    val atualizadoEmMs: Long = 0L,
)

/**
 * Visão consolidada do estado de geração de um livro em uma voz, sempre calculada sobre
 * a posição atual de leitura.
 *
 * @property pronto `true` se já se pode começar a tocar a partir da posição atual (mesmo com geração em andamento).
 * @property esperaSeg Estimativa de segundos de relógio que faltam para começar a tocar (`0` se pronto, `null` se sem medida).
 * @property segundosProntosContiguos Segundos prontos contíguos (`A`) a partir da posição atual.
 * @property segundosRestantesGerar Segundos estimados ainda por gerar (`R`, limitado à janela no modo janela).
 * @property velocidadeAudioPorSeg Velocidade medida (`v`: segundos de áudio gerados por segundo de relógio).
 * @property segGeracaoPorSegAudio Inverso de `v` (segundos de relógio gastos por segundo de áudio, para a tela de medição).
 */
data class StatusGeracao(
    val livroId: String,
    val vozId: String,
    val estado: EstadoLivro,
    val modo: ModoJanela,
    val pronto: Boolean,
    val esperaSeg: Int?,
    val porcentagem: Int,
    val frasesProntas: Int,
    val totalFrases: Int,
    val bytesEmDisco: Long,
    val mensagem: String,
    val frasesFalhas: List<FraseFalha>,
    val segundosProntosContiguos: Double = 0.0,
    val segundosRestantesGerar: Double = 0.0,
    val velocidadeAudioPorSeg: Double? = null,
    val segGeracaoPorSegAudio: Double? = null,
)

/** Item de resumo de livro exposto pela biblioteca e por `GET /v1/livros`. */
@Serializable
data class ResumoLivro(
    val id: String,
    val titulo: String,
    val autor: String,
    val voz: String,
    val estado: EstadoLivro,
    val porcentagem: Int,
    val pronto: Boolean,
    @SerialName("espera_seg")
    val esperaSeg: Int? = null,
)

/**
 * Controla trava de uso (lease) para arquivos de áudio atualmente tocados localmente
 * ou transmitidos para a TV, garantindo que nenhum arquivo em uso seja apagado.
 */
class ProtetorArquivos {
    private val lock = Any()
    private val usos = mutableMapOf<Path, Int>()
    private val ouvintes = CopyOnWriteArrayList<(Path) -> Unit>()

    /** Registra um ouvinte chamado quando o último uso de um arquivo é liberado. */
    fun registrarOuvinteLiberacao(ouvinte: (Path) -> Unit) {
        ouvintes.add(ouvinte)
    }

    /**
     * Trava [caminho] contra exclusão até o fechamento do [AutoCloseable] retornado.
     * Deve ser adquirido antes de abrir o arquivo para reprodução ou envio HTTP.
     */
    fun proteger(caminho: Path): AutoCloseable {
        val norm = caminho.toAbsolutePath().normalize()
        synchronized(lock) {
            usos[norm] = (usos[norm] ?: 0) + 1
        }
        val liberado = AtomicBoolean(false)
        return AutoCloseable {
            if (!liberado.compareAndSet(false, true)) return@AutoCloseable
            var zerou = false
            synchronized(lock) {
                val atual = usos[norm] ?: 0
                if (atual <= 1) {
                    usos.remove(norm)
                    zerou = atual >= 1
                } else {
                    usos[norm] = atual - 1
                }
            }
            if (zerou) {
                for (ouvinte in ouvintes) {
                    ignorarErro { ouvinte(norm) }
                }
            }
        }
    }

    /** Retorna `true` se [caminho] está atualmente protegido por alguma reprodução ou envio. */
    fun estaProtegido(caminho: Path): Boolean {
        val norm = caminho.toAbsolutePath().normalize()
        synchronized(lock) {
            return (usos[norm] ?: 0) > 0
        }
    }

    /**
     * Executa [acao] sob trava somente se [caminho] não estiver protegido no momento.
     * Elimina corrida entre verificação de uso e remoção de arquivo.
     *
     * @return `true` se [acao] foi executada; `false` se o arquivo estava protegido.
     */
    fun executarSeLivre(caminho: Path, acao: () -> Unit): Boolean {
        val norm = caminho.toAbsolutePath().normalize()
        synchronized(lock) {
            if ((usos[norm] ?: 0) > 0) return false
            acao()
            return true
        }
    }
}
