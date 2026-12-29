package br.narrador.nucleo

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** 1 MiB em bytes. */
const val MIB: Long = 1024L * 1024L

/** Modo de armazenamento de áudio de um livro. */
@Serializable
enum class ModoJanela {
    @SerialName("inteiro")
    INTEIRO,

    @SerialName("janela")
    JANELA,
}

/**
 * Representação pura de um bloco de áudio para entrada na regra da janela.
 *
 * @property indice Índice sequencial do bloco no livro (0..N-1).
 * @property capitulo Índice do capítulo ao qual o bloco pertence (não decrescente).
 * @property bytes Tamanho real (se já foi gerado alguma vez) ou estimado em bytes.
 * @property segundos Duração real (se já foi gerado alguma vez) ou estimada em segundos.
 * @property pronto Indica se o bloco está atualmente pronto em disco.
 */
@Serializable
data class BlocoJanela(
    val indice: Int,
    val capitulo: Int,
    val bytes: Long,
    val segundos: Double,
    val pronto: Boolean = false,
)

/**
 * Parâmetros configuráveis da regra de armazenamento em janela (docs/PROJETO.md, seção 6).
 *
 * @property limite Limite alvo de armazenamento por livro e voz (padrão: 100 MiB).
 * @property teto Teto máximo ao fechar o capítulo que atinge [limite] (padrão: 150 MiB).
 * @property minimoSegundos Reserva mínima à frente da posição atual (padrão: 3600 s = 1 hora).
 * @property capitulosAtras Quantos capítulos anteriores ao atual são mantidos (padrão: 2).
 * @property blocosOuvidosMinimos Quantidade mínima de blocos prontos imediatamente anteriores a `p` protegidos (padrão: 2).
 */
@Serializable
data class ConfigJanela(
    val limite: Long = 100L * MIB,
    val teto: Long = 150L * MIB,
    @SerialName("minimo_segundos")
    val minimoSegundos: Double = 3600.0,
    @SerialName("capitulos_atras")
    val capitulosAtras: Int = 2,
    @SerialName("blocos_ouvidos_minimos")
    val blocosOuvidosMinimos: Int = 2,
)

/**
 * Resultado da função pura [planejarJanela].
 *
 * @property modo Modo efetivo decidido para o livro (`INTEIRO` ou `JANELA`).
 * @property apagar Índices de blocos prontos a remover, na ordem de prioridade.
 * @property gerar Índices de blocos ausentes a gerar, na ordem de prioridade.
 * @property pronto Indica se o livro já pode ser reproduzido na posição atual.
 */
@Serializable
data class PlanoJanela(
    val modo: ModoJanela,
    val apagar: List<Int>,
    val gerar: List<Int>,
    val pronto: Boolean,
)

private fun validarEntradaJanela(
    blocos: List<BlocoJanela>,
    posicao: Int,
    cfg: ConfigJanela,
) {
    require(cfg.limite >= 0L) { "cfg.limite deve ser >= 0" }
    require(cfg.teto >= cfg.limite) { "cfg.teto deve ser >= cfg.limite" }
    require(cfg.minimoSegundos >= 0.0) { "cfg.minimoSegundos deve ser >= 0" }
    require(cfg.capitulosAtras >= 0) { "cfg.capitulosAtras deve ser >= 0" }
    require(cfg.blocosOuvidosMinimos >= 0) { "cfg.blocosOuvidosMinimos deve ser >= 0" }
    require(blocos.isNotEmpty()) { "blocos não pode ser vazio" }
    require(posicao in blocos.indices) { "posicao fora do intervalo: $posicao" }

    var capAnterior: Int? = null
    for ((i, bloco) in blocos.withIndex()) {
        require(bloco.indice == i) { "índice esperado $i, recebido ${bloco.indice}" }
        require(bloco.bytes >= 0L && bloco.segundos >= 0.0) {
            "bytes e segundos devem ser >= 0 no bloco $i"
        }
        if (capAnterior != null) {
            require(bloco.capitulo >= capAnterior) { "capítulo decrescente no bloco $i" }
        }
        capAnterior = bloco.capitulo
    }
}

/**
 * Planeja quais blocos apagar e gerar a partir da posição de leitura.
 *
 * Função pura, sem E/S, fiel a `servidor/janela.py` e aos casos de `contrato/casos-janela/`.
 *
 * Contrato com o chamador: ao apagar um bloco que já foi gerado, o chamador deve guardar
 * o último tamanho real (`bytes` e `segundos`) em vez de restaurar a estimativa inicial.
 */
fun planejarJanela(
    blocos: List<BlocoJanela>,
    posicao: Int,
    modo: ModoJanela = ModoJanela.INTEIRO,
    jaPronto: Boolean = false,
    confirmada: Boolean = true,
    cfg: ConfigJanela = ConfigJanela(),
    preservar: Boolean = false,
): PlanoJanela {
    // modo é mantido na assinatura para compatibilidade com o contrato (não altera a regra pura).
    @Suppress("UNUSED_EXPRESSION")
    modo
    validarEntradaJanela(blocos, posicao, cfg)
    val n = blocos.size

    if (preservar || blocos.sumOf { it.bytes } <= cfg.limite) {
        val pendentes = blocos.filter { !it.pronto }.map { it.indice }
        return PlanoJanela(
            modo = ModoJanela.INTEIRO,
            apagar = emptyList(),
            gerar = pendentes,
            pronto = pendentes.isEmpty(),
        )
    }

    // Prioridades (1) p, sempre; (2) blocos a partir de p até somar minimoSegundos.
    var mEnd = posicao
    var somaSeg = blocos[posicao].segundos
    while (somaSeg < cfg.minimoSegundos && mEnd + 1 < n) {
        mEnd += 1
        somaSeg += blocos[mEnd].segundos
    }
    val obrigatorios = (posicao..mEnd).toList()

    if (!confirmada) {
        val gerar = obrigatorios.filter { !blocos[it].pronto }
        val pronto = blocos[posicao].pronto && (gerar.isEmpty() || jaPronto)
        return PlanoJanela(
            modo = ModoJanela.JANELA,
            apagar = emptyList(),
            gerar = gerar,
            pronto = pronto,
        )
    }

    val capAtual = blocos[posicao].capitulo
    val capMinimo = capAtual - cfg.capitulosAtras

    // Nunca apaga os blocosOuvidosMinimos imediatamente antes de p.
    val inicioProtegido = maxOf(0, posicao - cfg.blocosOuvidosMinimos)
    val protegidosAtras = (inicioProtegido until posicao)
        .filter { blocos[it].pronto }
        .toSet()

    val antigosApagar = mutableListOf<Int>()
    val histElegiveis = mutableListOf<Int>()
    for (i in 0 until posicao) {
        if (!blocos[i].pronto || i in protegidosAtras) continue
        if (blocos[i].capitulo < capMinimo) {
            antigosApagar.add(i)
        } else {
            histElegiveis.add(i)
        }
    }

    // Prioridade (3): manter o já lido de c antes de p, c-1, ..., c-capitulosAtras,
    // do mais recente ao mais antigo, até o limite junto com (1), (2) e protegidos.
    val usoObrigatorios = obrigatorios.sumOf { blocos[it].bytes }
    val usoProtegidos = protegidosAtras.sumOf { blocos[it].bytes }
    var uso = usoObrigatorios + usoProtegidos

    val histMantidos = mutableSetOf<Int>()
    val histApagarRev = mutableListOf<Int>()
    var estourouHist = false
    for (i in histElegiveis.asReversed()) {
        if (!estourouHist && uso + blocos[i].bytes <= cfg.limite) {
            histMantidos.add(i)
            uso += blocos[i].bytes
        } else {
            estourouHist = true
            histApagarRev.add(i)
        }
    }
    val histApagar = histApagarRev.asReversed()

    val usoHistoria = usoProtegidos + histMantidos.sumOf { blocos[it].bytes }

    // Prioridade (4): o que sobrar vai para a frente de forma contínua a partir de p.
    val frente = obrigatorios.toMutableList()
    var k = mEnd + 1
    while (k < n && uso < cfg.limite) {
        if (uso + blocos[k].bytes > cfg.teto) break
        frente.add(k)
        uso += blocos[k].bytes
        k += 1
    }

    // Avança bloco a bloco até fechar o capítulo em que o limite foi atingido,
    // enquanto uso + bloco <= teto.
    var capLimite: Int? = null
    var acc = usoHistoria
    for (i in frente) {
        if (acc < cfg.limite && cfg.limite <= acc + blocos[i].bytes) {
            capLimite = blocos[i].capitulo
            break
        }
        acc += blocos[i].bytes
    }

    if (capLimite != null && blocos[frente.last()].capitulo == capLimite) {
        while (k < n && blocos[k].capitulo == capLimite) {
            if (uso + blocos[k].bytes > cfg.teto) break
            frente.add(k)
            uso += blocos[k].bytes
            k += 1
        }
    }

    // Prontos além da frente contínua: só ficam se ainda couberem no limite.
    val frenteApagarAsc = mutableListOf<Int>()
    var estourouFrente = false
    for (i in k until n) {
        if (!blocos[i].pronto) continue
        if (!estourouFrente && uso + blocos[i].bytes <= cfg.limite) {
            uso += blocos[i].bytes
        } else {
            estourouFrente = true
            frenteApagarAsc.add(i)
        }
    }
    val frenteApagar = frenteApagarAsc.asReversed()

    val apagar = antigosApagar + frenteApagar + histApagar
    val gerar = frente.filter { !blocos[it].pronto }
    val pronto = blocos[posicao].pronto && (gerar.isEmpty() || jaPronto)
    return PlanoJanela(
        modo = ModoJanela.JANELA,
        apagar = apagar,
        gerar = gerar,
        pronto = pronto,
    )
}
