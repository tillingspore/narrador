package br.narrador.cliente

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.Executors
import java.util.concurrent.ExecutionException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Uma frase reproduzida (ou em reprodução) pelo [TocadorTv]. */
data class FraseTocada(
    val capitulo: Int,
    val frase: Int,
    val arquivo: String,
    val ms: Long,
    val pausaMs: Int,
    val texto: String = "",
)

/** Resultado da reprodução de um único arquivo de áudio de frase. */
enum class ResultadoAudio {
    CONCLUIDO,
    INTERROMPIDO,
}

/**
 * Abstração para tocar um único arquivo de áudio de frase.
 *
 * - No simulador (`:tvteste`), [ReprodutorSimulado] apenas espera o tempo da frase + pausa.
 * - No app da TV (`:tv`), ExoPlayer toca o arquivo local e aplica a pausa.
 */
interface ReprodutorAudio {
    fun tocar(frase: FraseTocada, caminho: Path, estaInterrompido: () -> Boolean): ResultadoAudio
    fun pausar() { interromper() }
    fun interromper() {}
}

/** Reprodutor que apenas simula o tempo da frase + pausa (usado em `:tvteste` e em testes JVM). */
class ReprodutorSimulado(
    private val aceleracao: Double = 1.0,
    private val dormirMs: (Long) -> Unit = { if (it > 0L) Thread.sleep(it) },
) : ReprodutorAudio {
    override fun tocar(frase: FraseTocada, caminho: Path, estaInterrompido: () -> Boolean): ResultadoAudio {
        if (estaInterrompido()) return ResultadoAudio.INTERROMPIDO
        val esperaRealMs = ((frase.ms + frase.pausaMs) / maxOf(0.001, aceleracao)).toLong()
        if (esperaRealMs > 0L) {
            dormirMs(esperaRealMs)
        }
        return if (estaInterrompido()) ResultadoAudio.INTERROMPIDO else ResultadoAudio.CONCLUIDO
    }
}

/** Configuração de tempos e cache do [TocadorTv]. */
data class ConfigTocadorTv(
    /** Janela de áudio mantida baixada à frente (padrão: 15 minutos). */
    val janelaCacheMs: Long = 15L * 60L * 1000L,
    /** Intervalo mínimo entre consultas ao manifesto quando falta áudio (padrão: 2 s). */
    val intervaloEsperaManifestoMs: Long = 2_000L,
    /** Intervalo mínimo antes de rebuscar manifesto após um `404` de áudio. */
    val intervaloApos404Ms: Long = 500L,
    /** Intervalo mínimo entre envios de posição `PUT` (padrão: 1 s). */
    val intervaloMinPosicaoMs: Long = 1_000L,
    /** Backoff inicial após perda de conexão (padrão: 1 s). */
    val backoffInicialMs: Long = 1_000L,
    /** Backoff máximo após perda de conexão (padrão: 30 s). */
    val backoffMaxMs: Long = 30_000L,
    /** Fator de aceleração da reprodução simulada (ex.: `60.0` = 1 min em 1 s). */
    val aceleracao: Double = 1.0,
)

/** Ouvinte opcional para acompanhar eventos do [TocadorTv] no CLI, app da TV ou em testes. */
interface OuvinteTocadorTv {
    fun aoIniciarFrase(frase: FraseTocada) {}
    fun aoApagarCache(capitulo: Int, frase: Int, arquivo: String) {}
    fun aoPreparando(capitulo: Int, frase: Int) {}
    fun aoAudio404(capitulo: Int, frase: Int, arquivo: String) {}
    fun aoPerderConexao(erro: Throwable, tentativaEmMs: Long) {}
    fun aoReconectar(adotouPosicaoTelefone: Boolean, capitulo: Int, frase: Int) {}
    fun aoPosicaoConfirmada(capitulo: Int, frase: Int) {}
    fun aoManifestoCarregado(manifesto: ManifestoCapituloTv) {}
    fun aoMudarPausa(pausado: Boolean) {}
    fun aoNavegar(capitulo: Int, frase: Int) {}
}

/** Item baixado no cache temporário local da TV. */
private data class ItemCache(
    val capitulo: Int,
    val frase: Int,
    val arquivo: String,
    val caminho: Path,
    val ms: Long,
    val pausaMs: Int,
    val texto: String,
)

private sealed interface ComandoNavegacao {
    data object FraseAnterior : ComandoNavegacao
    data object ProximaFrase : ComandoNavegacao
    data class Capitulo(val indice: Int) : ComandoNavegacao
}

/**
 * Resultado de uma sessão de reprodução no [TocadorTv].
 */
data class ResultadoReproducao(
    val frasesTocadas: List<FraseTocada>,
    val arquivosApagados: List<String>,
    val capituloFinal: Int,
    val fraseFinal: Int,
    val ultimaPosicaoConfirmada: PosicaoConfirmada?,
)

private const val MINIMO_POR_VEZ = 2

/**
 * Coordena a reprodução de um livro como a TV descrita em `contrato/PROTOCOLO.md`:
 *
 * - Mantém até 15 minutos de áudio à frente em [pastaCache] e apaga o que já tocou.
 * - Atravessa capítulos automaticamente.
 * - Em `404` no áudio, aguarda intervalo e busca o manifesto novamente.
 * - Se a próxima frase não tem áudio, avisa "preparando" e consulta o manifesto a cada 2 s.
 * - Envia a posição a cada frase iniciada (no máximo uma vez por segundo).
 * - Se perder a conexão, toca o que tem em cache, avisa e tenta reconectar com espera crescente (1 a 30 s).
 * - Ao reconectar, consulta `GET posicao`: se igual à última confirmada por `PUT`, envia a posição
 *   atual da TV; se diferente, adota a do telefone.
 * - Suporta [pausar], [continuar], [alternarPausa], [fraseAnterior], [proximaFrase], [saltarCapitulo] e [parar].
 */
class TocadorTv(
    private val clienteProvider: () -> ClienteProtocoloTv,
    private val livroId: String,
    private val pastaCache: Path,
    private val config: ConfigTocadorTv = ConfigTocadorTv(),
    ultimaPosicaoConfirmadaInicial: PosicaoConfirmada? = null,
    private val ouvinte: OuvinteTocadorTv = object : OuvinteTocadorTv {},
    private val relogioMs: () -> Long = { System.currentTimeMillis() },
    private val dormirMs: (Long) -> Unit = { if (it > 0L) Thread.sleep(it) },
    private val aoAtualizarConfirmada: (PosicaoConfirmada) -> Unit = {},
    private val reprodutor: ReprodutorAudio = ReprodutorSimulado(config.aceleracao, dormirMs),
) {
    private val lock = ReentrantLock()
    private val eventoCond = lock.newCondition()

    @Volatile
    private var pausadoFlag: Boolean = false

    @Volatile
    private var paradoFlag: Boolean = false

    @Volatile
    private var interromperFraseAtual: Boolean = false

    private var comandoNavegacaoPendente: ComandoNavegacao? = null

    private var cliente: ClienteProtocoloTv = clienteProvider()
    private val redeEmParalelo = Executors.newSingleThreadExecutor { tarefa ->
        Thread(tarefa, "NarradorTvRede").apply { isDaemon = true }
    }
    private val manifestos = mutableMapOf<Int, ManifestoCapituloTv>()
    private val etags = mutableMapOf<Int, String>()
    private val cache = ArrayDeque<ItemCache>()
    private var totalCapitulos: Int = 1

    @Volatile
    private var capAtual: Int = 0

    @Volatile
    private var fraseAtual: Int = 0

    private var ultimoEnvioPosicaoMs: Long = Long.MIN_VALUE / 4
    private var ultimaConfirmada: PosicaoConfirmada? = ultimaPosicaoConfirmadaInicial
    private var semConexao: Boolean = false
    private var backoffAtualMs: Long = config.backoffInicialMs

    private val frasesTocadas = mutableListOf<FraseTocada>()
    private val arquivosApagados = mutableListOf<String>()

    /** Indica se a reprodução está pausada. */
    val estaPausado: Boolean
        get() = pausadoFlag

    /** Pausa a reprodução mantendo a frase atual pronta para continuar. */
    fun pausar() {
        val mudou: Boolean
        lock.withLock {
            mudou = !pausadoFlag
            pausadoFlag = true
            interromperFraseAtual = true
            eventoCond.signalAll()
        }
        reprodutor.pausar()
        if (mudou) {
            ouvinte.aoMudarPausa(true)
        }
    }

    /** Retoma a reprodução a partir da frase pausada. */
    fun continuar() {
        val mudou: Boolean
        lock.withLock {
            mudou = pausadoFlag
            pausadoFlag = false
            eventoCond.signalAll()
        }
        if (mudou) {
            ouvinte.aoMudarPausa(false)
        }
    }

    /** Alterna entre pausado e tocando. */
    fun alternarPausa(): Boolean {
        val novoPausado = lock.withLock {
            val proximo = !pausadoFlag
            pausadoFlag = proximo
            if (proximo) {
                interromperFraseAtual = true
            }
            eventoCond.signalAll()
            proximo
        }
        if (novoPausado) {
            reprodutor.pausar()
        }
        ouvinte.aoMudarPausa(novoPausado)
        return novoPausado
    }

    /** Volta uma frase (ou para a última frase do capítulo anterior). */
    fun fraseAnterior() {
        enfileirarNavegacao(ComandoNavegacao.FraseAnterior)
    }

    /** Avança uma frase (ou para o início do próximo capítulo). */
    fun proximaFrase() {
        enfileirarNavegacao(ComandoNavegacao.ProximaFrase)
    }

    /** Salta para o início do capítulo [capitulo]. */
    fun saltarCapitulo(capitulo: Int) {
        enfileirarNavegacao(ComandoNavegacao.Capitulo(capitulo))
    }

    /** Encerra o laço de reprodução de forma limpa. */
    fun parar() {
        lock.withLock {
            paradoFlag = true
            interromperFraseAtual = true
            eventoCond.signalAll()
        }
        reprodutor.interromper()
    }

    private fun enfileirarNavegacao(comando: ComandoNavegacao) {
        lock.withLock {
            comandoNavegacaoPendente = comando
            interromperFraseAtual = true
            eventoCond.signalAll()
        }
        reprodutor.interromper()
    }

    private fun consumirComandoNavegacao(): ComandoNavegacao? = lock.withLock {
        val cmd = comandoNavegacaoPendente
        comandoNavegacaoPendente = null
        cmd
    }

    private fun aguardarEnquantoPausado() {
        var enviouPausa = false
        while (true) {
            val esperar = lock.withLock {
                pausadoFlag && !paradoFlag && comandoNavegacaoPendente == null
            }
            if (!esperar) break
            if (!enviouPausa) {
                enviouPausa = true
                if (!semConexao) {
                    tentarEnviarPosicao(capAtual, fraseAtual, tocando = false, forcar = true)
                }
            }
            lock.withLock {
                if (pausadoFlag && !paradoFlag && comandoNavegacaoPendente == null) {
                    try {
                        eventoCond.await(250L, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        paradoFlag = true
                    }
                }
            }
        }
    }

    private fun dormirOuInterromper(ms: Long) {
        if (ms <= 0L) return
        val inicio = System.nanoTime()
        val prazo = inicio + TimeUnit.MILLISECONDS.toNanos(ms)
        while (true) {
            val deveParar = lock.withLock {
                paradoFlag || comandoNavegacaoPendente != null || pausadoFlag
            }
            if (deveParar) return
            val faltaNs = prazo - System.nanoTime()
            if (faltaNs <= 0L) return
            lock.withLock {
                if (!paradoFlag && comandoNavegacaoPendente == null && !pausadoFlag) {
                    try {
                        eventoCond.awaitNanos(minOf(faltaNs, TimeUnit.MILLISECONDS.toNanos(100L)))
                    } catch (_: InterruptedException) {
                        paradoFlag = true
                        return
                    }
                }
            }
        }
    }

    /** Executa a reconciliação de posição após uma queda ou ao reconectar. */
    fun sincronizarPosicaoAoReconectar(): Boolean {
        val posTel = cliente.obterPosicao(livroId)
        val conf = ultimaConfirmada
        val igual = conf != null &&
            conf.livroId == livroId &&
            conf.capitulo == posTel.capitulo &&
            conf.frase == posTel.frase

        if (igual) {
            cliente.enviarPosicao(livroId, capAtual, fraseAtual, tocando = !pausadoFlag && !paradoFlag)
            val novaConf = PosicaoConfirmada(livroId, capAtual, fraseAtual)
            ultimaConfirmada = novaConf
            ultimoEnvioPosicaoMs = relogioMs()
            aoAtualizarConfirmada(novaConf)
            ouvinte.aoPosicaoConfirmada(capAtual, fraseAtual)
            ouvinte.aoReconectar(adotouPosicaoTelefone = false, capAtual, fraseAtual)
            return false
        } else {
            limparCache()
            capAtual = posTel.capitulo
            fraseAtual = posTel.frase
            val novaConf = PosicaoConfirmada(livroId, posTel.capitulo, posTel.frase)
            ultimaConfirmada = novaConf
            aoAtualizarConfirmada(novaConf)
            manifestos.clear()
            etags.clear()
            ouvinte.aoReconectar(adotouPosicaoTelefone = true, capAtual, fraseAtual)
            return true
        }
    }

    /**
     * Reproduz o livro a partir da posição atual do telefone até o fim (ou até [maxFrases],
     * se informado, ou até [parar] ser chamado).
     */
    fun tocar(
        capituloInicial: Int? = null,
        fraseInicial: Int? = null,
        maxFrases: Int? = null,
    ): ResultadoReproducao {
        Files.createDirectories(pastaCache)

        if (capituloInicial != null && fraseInicial != null) {
            capAtual = capituloInicial
            fraseAtual = fraseInicial
        } else {
            val pos = cliente.obterPosicao(livroId)
            capAtual = pos.capitulo
            fraseAtual = pos.frase
            val conf = PosicaoConfirmada(livroId, pos.capitulo, pos.frase)
            ultimaConfirmada = conf
            aoAtualizarConfirmada(conf)
        }

        // Busca inicial do manifesto para descobrir total de capítulos.
        carregarManifesto(capAtual, forcar = true)

        var cursorCap = capAtual
        var cursorFrase = fraseAtual
        var aguardandoReconexaoEmMs = 0L

        while (!paradoFlag && (maxFrases == null || frasesTocadas.size < maxFrases)) {
            // 0) Aplica navegação pendente (frase anterior/próxima ou salto de capítulo)
            val cmd = consumirComandoNavegacao()
            if (cmd != null) {
                val destino = aplicarNavegacao(cmd)
                cursorCap = destino.first
                cursorFrase = destino.second
                interromperFraseAtual = false
                continue
            }

            // 0.5) Se pausado, notifica o telefone (tocando=false) e aguarda
            if (pausadoFlag) {
                aguardarEnquantoPausado()
                interromperFraseAtual = false
                continue
            }

            // 1) Se estamos sem conexão e chegou a hora de tentar reconectar:
            if (semConexao && relogioMs() >= aguardandoReconexaoEmMs) {
                tentarReconectar()?.let { adotou ->
                    if (adotou) {
                        cursorCap = capAtual
                        cursorFrase = fraseAtual
                    }
                } ?: run {
                    val espera = backoffAtualMs
                    backoffAtualMs = minOf(config.backoffMaxMs, backoffAtualMs * 2L)
                    aguardandoReconexaoEmMs = relogioMs() + espera
                }
            }

            // 2) Cache vazio: busca agora. Com áudio na mão, a busca acontece durante a reprodução.
            if (!semConexao && cache.isEmpty()) {
                // Só o bastante para começar a tocar; o resto vem durante a reprodução.
                val cursor = preencherCache(cursorCap, cursorFrase) { true }
                cursorCap = cursor.first
                cursorFrase = cursor.second
            }

            // 3) Se há frase em cache, toca e apaga depois (se concluída):
            val item = cache.removeFirstOrNull()
            if (item != null) {
                capAtual = item.capitulo
                fraseAtual = item.frase
                val tocada = FraseTocada(
                    capitulo = item.capitulo,
                    frase = item.frase,
                    arquivo = item.arquivo,
                    ms = item.ms,
                    pausaMs = item.pausaMs,
                    texto = item.texto,
                )
                ouvinte.aoIniciarFrase(tocada)

                lock.withLock {
                    if (comandoNavegacaoPendente != null || paradoFlag || pausadoFlag) {
                        interromperFraseAtual = true
                    } else {
                        interromperFraseAtual = false
                    }
                }

                // A conversa com o telefone acontece enquanto a frase toca, para não haver silêncio
                // entre elas. Este laço só volta a mexer no cache depois que a tarefa termina.
                val inicioCap = cursorCap
                val inicioFrase = cursorFrase
                val fraseTerminou = AtomicBoolean(false)
                val rede = redeEmParalelo.submit<Pair<Int, Int>> {
                    if (semConexao) return@submit inicioCap to inicioFrase
                    tentarEnviarPosicao(item.capitulo, item.frase, tocando = true)
                    // Pré-carrega sem parar enquanto a frase toca, até completar a reserva.
                    if (semConexao) inicioCap to inicioFrase else preencherCache(inicioCap, inicioFrase) { fraseTerminou.get() }
                }

                val resultado = reprodutor.tocar(tocada, item.caminho) {
                    interromperFraseAtual || paradoFlag || pausadoFlag
                }

                fraseTerminou.set(true)

                val cursorDepois = try {
                    rede.get()
                } catch (e: ExecutionException) {
                    throw e.cause ?: e
                }
                cursorCap = cursorDepois.first
                cursorFrase = cursorDepois.second

                if (resultado == ResultadoAudio.INTERROMPIDO) {
                    // Se pausou (e não navegou), devolve a frase ao início do cache para retomar.
                    val navegando = lock.withLock { comandoNavegacaoPendente != null }
                    if (pausadoFlag && !navegando && !paradoFlag) {
                        cache.addFirst(item)
                    } else {
                        runCatching { Files.deleteIfExists(item.caminho) }
                    }
                    continue
                }

                frasesTocadas.add(tocada)
                runCatching { Files.deleteIfExists(item.caminho) }
                arquivosApagados.add(item.arquivo)
                ouvinte.aoApagarCache(item.capitulo, item.frase, item.arquivo)
                continue
            }

            // 4) Cache vazio: se terminou o livro, encerra.
            if (cursorCap >= totalCapitulos) {
                break
            }

            // 5) Se sem conexão e cache vazio, aguarda o backoff e tenta de novo.
            if (semConexao) {
                val falta = aguardandoReconexaoEmMs - relogioMs()
                dormirOuInterromper(maxOf(100L, falta))
                continue
            }

            // 6) Próxima frase ainda não tem áudio -> "preparando" e consulta a cada 2 s.
            ouvinte.aoPreparando(cursorCap, cursorFrase)
            dormirOuInterromper(config.intervaloEsperaManifestoMs)
            if (paradoFlag || pausadoFlag || lock.withLock { comandoNavegacaoPendente != null }) {
                continue
            }
            try {
                carregarManifesto(cursorCap, forcar = true)
            } catch (e: CertificadoDivergenteException) {
                throw e
            } catch (e: NaoAutorizadoException) {
                throw e
            } catch (e: IOException) {
                registrarQueda(e)
            }
        }

        if (paradoFlag && !semConexao) {
            runCatching {
                cliente.enviarPosicao(livroId, capAtual, fraseAtual, tocando = false)
            }
        }

        return ResultadoReproducao(
            frasesTocadas = frasesTocadas.toList(),
            arquivosApagados = arquivosApagados.toList(),
            capituloFinal = capAtual,
            fraseFinal = fraseAtual,
            ultimaPosicaoConfirmada = ultimaConfirmada,
        )
    }

    private fun aplicarNavegacao(cmd: ComandoNavegacao): Pair<Int, Int> {
        val (novoCap, novaFrase) = when (cmd) {
            is ComandoNavegacao.Capitulo -> {
                val cap = cmd.indice.coerceIn(0, maxOf(0, totalCapitulos - 1))
                cap to 0
            }
            ComandoNavegacao.ProximaFrase -> {
                val man = obterManifestoParaNavegacao(capAtual)
                if (man != null && fraseAtual + 1 < man.frases.size) {
                    capAtual to (fraseAtual + 1)
                } else if (capAtual + 1 < totalCapitulos) {
                    (capAtual + 1) to 0
                } else {
                    capAtual to fraseAtual
                }
            }
            ComandoNavegacao.FraseAnterior -> {
                if (fraseAtual > 0) {
                    capAtual to (fraseAtual - 1)
                } else if (capAtual > 0) {
                    val capAnt = capAtual - 1
                    val manAnt = obterManifestoParaNavegacao(capAnt)
                    val ultima = if (manAnt != null && manAnt.frases.isNotEmpty()) manAnt.frases.size - 1 else 0
                    capAnt to ultima
                } else {
                    0 to 0
                }
            }
        }

        limparCache()
        capAtual = novoCap
        fraseAtual = novaFrase
        ouvinte.aoNavegar(novoCap, novaFrase)
        if (!semConexao) {
            tentarEnviarPosicao(novoCap, novaFrase, tocando = !pausadoFlag, forcar = true)
            runCatching { carregarManifesto(novoCap, forcar = false) }
        }
        return novoCap to novaFrase
    }

    private fun obterManifestoParaNavegacao(cap: Int): ManifestoCapituloTv? {
        manifestos[cap]?.let { return it }
        if (semConexao) return null
        return try {
            carregarManifesto(cap, forcar = false)
        } catch (e: CertificadoDivergenteException) {
            throw e
        } catch (e: NaoAutorizadoException) {
            throw e
        } catch (e: IOException) {
            registrarQueda(e)
            null
        }
    }

    private fun tentarReconectar(): Boolean? {
        return try {
            val novo = clienteProvider()
            cliente.close()
            cliente = novo
            val adotou = sincronizarPosicaoAoReconectar()
            semConexao = false
            backoffAtualMs = config.backoffInicialMs
            adotou
        } catch (e: CertificadoDivergenteException) {
            throw e
        } catch (e: NaoAutorizadoException) {
            throw e
        } catch (e: IOException) {
            ouvinte.aoPerderConexao(e, minOf(config.backoffMaxMs, backoffAtualMs * 2L))
            null
        }
    }

    private fun registrarQueda(e: IOException) {
        if (!semConexao) {
            semConexao = true
            backoffAtualMs = config.backoffInicialMs
        }
        ouvinte.aoPerderConexao(e, backoffAtualMs)
    }

    private fun tentarEnviarPosicao(
        capitulo: Int,
        frase: Int,
        tocando: Boolean,
        forcar: Boolean = false,
    ) {
        val agora = relogioMs()
        if (!forcar && agora - ultimoEnvioPosicaoMs < config.intervaloMinPosicaoMs) {
            return
        }
        try {
            cliente.enviarPosicao(livroId, capitulo, frase, tocando)
            ultimoEnvioPosicaoMs = agora
            val conf = PosicaoConfirmada(livroId, capitulo, frase)
            ultimaConfirmada = conf
            aoAtualizarConfirmada(conf)
            ouvinte.aoPosicaoConfirmada(capitulo, frase)
        } catch (e: CertificadoDivergenteException) {
            throw e
        } catch (e: NaoAutorizadoException) {
            throw e
        } catch (e: IOException) {
            registrarQueda(e)
        }
    }

    /**
     * Baixa áudio a partir de ([inicioCap], [inicioFrase]) até completar a reserva. Quando [deveParar]
     * responde verdadeiro, encerra depois de ter baixado ao menos [MINIMO_POR_VEZ] arquivos.
     */
    private fun preencherCache(inicioCap: Int, inicioFrase: Int, deveParar: () -> Boolean): Pair<Int, Int> {
        var cap = inicioCap
        var frase = inicioFrase
        var acumuladoMs = cache.sumOf { it.ms + it.pausaMs }
        var baixados = 0

        while (cap < totalCapitulos && acumuladoMs < config.janelaCacheMs && !(baixados >= MINIMO_POR_VEZ && deveParar())) {
            if (paradoFlag || lock.withLock { comandoNavegacaoPendente != null }) {
                return cap to frase
            }
            val man = try {
                manifestos[cap] ?: carregarManifesto(cap, forcar = false)
            } catch (e: CertificadoDivergenteException) {
                throw e
            } catch (e: NaoAutorizadoException) {
                throw e
            } catch (e: IOException) {
                registrarQueda(e)
                return cap to frase
            } ?: return cap to frase

            if (frase >= man.frases.size) {
                cap += 1
                frase = 0
                continue
            }

            val f = man.frases[frase]
            val audio = f.audio
            val ms = f.ms
            if (audio == null || ms == null) {
                return cap to frase
            }

            val destino = pastaCache.resolve("${cap}_${frase}_$audio")
            try {
                cliente.baixarAudio(livroId, audio, destino)
                cache.addLast(ItemCache(cap, frase, audio, destino, ms, f.pausaMs, f.texto))
                acumuladoMs += ms + f.pausaMs
                frase += 1
                baixados += 1
            } catch (_: AudioNaoEncontradoException) {
                ouvinte.aoAudio404(cap, frase, audio)
                dormirOuInterromper(config.intervaloApos404Ms)
                etags.remove(cap)
                manifestos.remove(cap)
                return cap to frase
            } catch (e: CertificadoDivergenteException) {
                throw e
            } catch (e: NaoAutorizadoException) {
                throw e
            } catch (e: IOException) {
                registrarQueda(e)
                return cap to frase
            }
        }
        return cap to frase
    }

    private fun carregarManifesto(capitulo: Int, forcar: Boolean): ManifestoCapituloTv? {
        val etag = if (forcar) null else etags[capitulo]
        return when (val res = cliente.obterManifesto(livroId, capitulo, etag)) {
            is RespostaManifesto.Modificado -> {
                totalCapitulos = maxOf(totalCapitulos, res.manifesto.livro.capitulos)
                manifestos[capitulo] = res.manifesto
                if (res.etag != null) {
                    etags[capitulo] = res.etag
                }
                ouvinte.aoManifestoCarregado(res.manifesto)
                res.manifesto
            }
            RespostaManifesto.NaoModificado -> manifestos[capitulo]
        }
    }

    private fun limparCache() {
        while (cache.isNotEmpty()) {
            val item = cache.removeFirst()
            runCatching { Files.deleteIfExists(item.caminho) }
        }
    }

    /** Fecha o cliente HTTP atual. */
    fun fechar() {
        redeEmParalelo.shutdownNow()
        cliente.close()
    }
}
