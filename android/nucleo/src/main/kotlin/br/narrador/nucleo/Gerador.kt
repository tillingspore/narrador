package br.narrador.nucleo

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.roundToInt

/**
 * Gerencia a fila de geração de áudio em segundo plano seguindo a regra da janela,
 * com pausa, retomada, reconciliação no disco, proteção de arquivos em uso e controle de saltos.
 *
 * Garantias estruturais (`docs/ANDROID.md`):
 * - Blocos marcados como `PRONTO` são conferidos no disco ao abrir e ao retomar.
 * - Um bloco é marcado como `APAGADO` em disco antes da remoção de seus arquivos `.ogg`.
 * - `apagarAudio` e `preparar` do mesmo livro são serializados e nunca se atravessam.
 * - Salto não apaga nada antes de 5 minutos efetivamente ouvidos no destino (sobrevive a reinício).
 * - Frase que falha duas vezes é registrada e informada sem derrubar o gerador; a janela continua.
 * - Registrar posição replaneja na mesma operação; `pronto` é decidido sempre sobre a posição atual.
 * - Nenhum arquivo travado pelo tocador local ou pelo servidor da TV é apagado enquanto estiver em uso.
 */
class Gerador(
    val biblioteca: Biblioteca,
    private val sintetizador: SintetizadorAudio,
    val protetor: ProtetorArquivos = ProtetorArquivos(),
    val cfgJanela: ConfigJanela = ConfigJanela(),
    val alvoBlocoSeg: Double = 900.0,
    val tempoConfirmacaoSaltoSeg: Double = SALTO_CONFIRMACAO_SEG_PADRAO,
    val reservaMinimaRapidaSeg: Double = RESERVA_MINIMA_RAPIDA_SEG,
    private val relogio: Relogio = RelogioSistema,
    private val validadorArquivoAudio: ((Path) -> Boolean)? = null,
    private val aoAntesDeRemoverArquivo: ((Path) -> Unit)? = null,
) : AutoCloseable {

    private val condLock = ReentrantLock()
    private val cond = condLock.newCondition()

    private var fechado = false
    private var workerThread: Thread? = null
    private var trabalhoAtual: Pair<String, String>? = null
    private var pausarAtual = false
    private val cancelados = mutableSetOf<Pair<String, String>>()
    private val posicoesAlteradas = mutableSetOf<String>()

    /** Livro que alguém está ouvindo (telefone ou TV): passa na frente da fila. */
    private var livroPrioritario: String? = null
    private var cederAtual = false
    private val blocosFalhos = mutableMapOf<Pair<String, String>, MutableSet<Int>>()
    private val operacaoLocks = ConcurrentHashMap<String, ReentrantLock>()
    private val arquivosPendentesApagar = ConcurrentHashMap.newKeySet<Path>()

    // Métricas simples: segundos de geração e segundos de áudio
    private val metricasLock = Any()
    private val segGeracaoTotal = mutableMapOf<Pair<String, String>, Double>()
    private val segAudioTotal = mutableMapOf<Pair<String, String>, Double>()
    private var segGeracaoGlobal: Double = 0.0
    private var segAudioGlobal: Double = 0.0
    private var velocidadeInicialGlobal: Double? = null

    init {
        protetor.registrarOuvinteLiberacao { caminho ->
            aoLiberarArquivoProtegido(caminho)
        }
        recuperarEReconciliarAoAbrir()
    }

    private fun lockLivro(livroId: String): ReentrantLock =
        operacaoLocks.computeIfAbsent(livroId) { ReentrantLock() }

    /** Inicia a thread trabalhadora em segundo plano (idempotente). */
    fun iniciar() {
        condLock.withLock {
            if (fechado) return
            val atual = workerThread
            if (atual == null || !atual.isAlive) {
                workerThread = Thread(::loopTrabalhador, "narrador-gerador").apply {
                    isDaemon = true
                    start()
                }
            }
            cond.signalAll()
        }
    }

    /** Encerra a thread trabalhadora de forma limpa sem perder trabalhos para retomada. */
    fun fechar() {
        val thread: Thread?
        condLock.withLock {
            fechado = true
            pausarAtual = true
            cond.signalAll()
            thread = workerThread
        }
        if (thread != null && thread.isAlive && thread !== Thread.currentThread()) {
            thread.join(5_000L)
        }
    }

    override fun close() = fechar()

    /**
     * Trava um arquivo de áudio específico contra apagamento enquanto é reproduzido ou enviado.
     */
    fun protegerAudio(livroId: String, vozId: String, nomeArquivo: String): AutoCloseable =
        protetor.proteger(biblioteca.caminhoAudio(livroId, vozId, nomeArquivo))

    /**
     * Inicia ou retoma o preparo de um livro na voz informada (ou na voz ativa do livro).
     * Confere blocos `PRONTO` no disco antes de decidir o plano.
     */
    fun preparar(livroId: String, vozId: String? = null): StatusGeracao {
        validarIdSeguro(livroId)
        return lockLivro(livroId).withLock {
            val meta = biblioteca.obterLivro(livroId)
                ?: throw NoSuchElementException("Livro não encontrado: $livroId")
            val capitulos = biblioteca.obterCapitulos(livroId)
                ?: throw NoSuchElementException("Capítulos não encontrados: $livroId")
            val voz = (vozId ?: meta.vozAtiva).trim().ifEmpty { VOZ_PADRAO }
            val chave = livroId to voz

            val agora = relogio.agoraEpochMs()
            var reg = biblioteca.lerEstadoGeracao(livroId, voz)
            val blocosIniciais = if (reg != null && reg.blocos.isNotEmpty()) {
                reg.blocos
            } else {
                construirBlocosIniciais(livroId, voz, capitulos, reg?.duracoesMs.orEmpty())
            }
            reg = (reg ?: EstadoGeracaoPersistido(
                livroId = livroId,
                vozId = voz,
                estado = EstadoLivro.NA_FILA,
                criadoEmMs = agora,
                atualizadoEmMs = agora,
            )).copy(blocos = blocosIniciais)

            // Confere no disco todo bloco marcado PRONTO ao retomar.
            reg = reconciliarBlocosNoDisco(reg, capitulos)

            val pos = biblioteca.obterPosicao(livroId) ?: PosicaoLeitura()
            val plano = planejarParaEstado(pos, reg)
            val novoJaPronto = if (plano.modo == ModoJanela.INTEIRO) false else (reg.jaPronto || plano.pronto)

            if (plano.apagar.isEmpty() && plano.gerar.isEmpty() && plano.pronto) {
                condLock.withLock { blocosFalhos.remove(chave) }
                val prontoReg = reg.copy(
                    estado = EstadoLivro.PRONTO,
                    mensagem = "",
                    modo = plano.modo,
                    jaPronto = true,
                    frasesFalhas = emptyList(),
                    atualizadoEmMs = agora,
                )
                biblioteca.salvarEstadoGeracao(prontoReg)
                return@withLock calcularStatus(meta, capitulos, pos, prontoReg)
            }

            val enfileirado = reg.copy(
                estado = EstadoLivro.NA_FILA,
                mensagem = "",
                modo = plano.modo,
                jaPronto = novoJaPronto,
                frasesFalhas = emptyList(),
                atualizadoEmMs = agora,
            )
            biblioteca.salvarEstadoGeracao(enfileirado)

            condLock.withLock {
                cancelados.remove(chave)
                blocosFalhos.remove(chave)
                if (trabalhoAtual == chave) {
                    pausarAtual = false
                }
                iniciar()
                avaliarCessao()
                cond.signalAll()
            }
            calcularStatus(meta, capitulos, pos, enfileirado)
        }
    }

    /**
     * Marca o livro que está sendo ouvido. Se outro livro estiver sendo gerado e este tiver trabalho
     * pendente, o gerador troca na próxima frase; o que já foi gerado é mantido.
     */
    fun priorizar(livroId: String) {
        validarIdSeguro(livroId)
        condLock.withLock {
            livroPrioritario = livroId
            avaliarCessao()
        }
    }

    /** Chamar com [condLock] em posse. */
    private fun avaliarCessao() {
        val alvo = livroPrioritario
        val atual = trabalhoAtual?.first
        cederAtual = alvo != null && atual != null && atual != alvo && biblioteca.listarGeracoes(alvo).any {
            it.estado == EstadoLivro.PREPARANDO || it.estado == EstadoLivro.NA_FILA
        }
        if (cederAtual) cond.signalAll()
    }

    /** Retoma uma geração pausada ou com falha, conferindo os blocos em disco. */
    fun retomar(livroId: String, vozId: String? = null): StatusGeracao = preparar(livroId, vozId)

    /** Pausa a geração do livro na voz informada (ou na voz ativa). */
    fun pausar(livroId: String, vozId: String? = null): StatusGeracao {
        validarIdSeguro(livroId)
        val meta = biblioteca.obterLivro(livroId)
            ?: throw NoSuchElementException("Livro não encontrado: $livroId")
        val capitulos = biblioteca.obterCapitulos(livroId)
            ?: throw NoSuchElementException("Capítulos não encontrados: $livroId")
        val voz = (vozId ?: meta.vozAtiva).trim().ifEmpty { VOZ_PADRAO }
        val chave = livroId to voz

        condLock.withLock {
            val reg = biblioteca.lerEstadoGeracao(livroId, voz)
            if (reg != null && (reg.estado == EstadoLivro.PREPARANDO || reg.estado == EstadoLivro.NA_FILA)) {
                biblioteca.salvarEstadoGeracao(
                    reg.copy(estado = EstadoLivro.PAUSADO, atualizadoEmMs = relogio.agoraEpochMs())
                )
            }
            if (trabalhoAtual == chave) {
                pausarAtual = true
            }
            cond.signalAll()
        }
        return obterStatus(livroId, voz)
    }

    /**
     * Cancela a geração e apaga o áudio do livro na voz informada.
     *
     * Serializado com [preparar] pelo lock do livro, aguarda o trabalhador sair da tarefa,
     * marca os blocos como `APAGADO` antes de remover arquivos e preserva qualquer arquivo
     * atualmente em reprodução ou transmissão.
     */
    fun apagarAudio(livroId: String, vozId: String? = null) {
        validarIdSeguro(livroId)
        lockLivro(livroId).withLock {
            val meta = biblioteca.obterLivro(livroId)
                ?: throw NoSuchElementException("Livro não encontrado: $livroId")
            val voz = (vozId ?: meta.vozAtiva).trim().ifEmpty { VOZ_PADRAO }
            val chave = livroId to voz

            condLock.withLock {
                cancelados.add(chave)
                blocosFalhos.remove(chave)
                if (trabalhoAtual == chave) {
                    pausarAtual = true
                }
                cond.signalAll()
                while (trabalhoAtual == chave) {
                    cond.awaitNanos(100_000_000L)
                }
            }

            try {
                // Regra: marcar blocos como apagados em disco ANTES de remover arquivos.
                val reg = biblioteca.lerEstadoGeracao(livroId, voz)
                if (reg != null) {
                    val blocosApagados = reg.blocos.map { b ->
                        if (b.estado == EstadoBloco.PRONTO || b.estado == EstadoBloco.GERANDO) {
                            b.copy(estado = EstadoBloco.APAGADO)
                        } else {
                            b
                        }
                    }
                    biblioteca.salvarEstadoGeracao(
                        reg.copy(
                            estado = EstadoLivro.PAUSADO,
                            jaPronto = false,
                            blocos = blocosApagados,
                            duracoesMs = emptyMap(),
                            frasesFalhas = emptyList(),
                            mensagem = "",
                            atualizadoEmMs = relogio.agoraEpochMs(),
                        )
                    )
                }

                val pastaAudio = biblioteca.pastaAudio(livroId, voz)
                if (Files.isDirectory(pastaAudio)) {
                    val arquivos = Files.list(pastaAudio).use { it.collect(java.util.stream.Collectors.toList()) }
                    for (arq in arquivos) {
                        if (Files.isSymbolicLink(arq) || !Files.isRegularFile(arq)) continue
                        removerArquivoSeguro(arq, adiarSeProtegido = true)
                    }
                }
                biblioteca.excluirEstadoGeracao(livroId, voz)
            } finally {
                condLock.withLock {
                    cancelados.remove(chave)
                    cond.signalAll()
                }
            }
        }
    }

    /**
     * Registra uma nova posição de leitura, atualiza o estado de salto e replaneja a geração
     * na mesma operação.
     */
    fun registrarPosicao(
        livroId: String,
        capitulo: Int,
        frase: Int,
        tocando: Boolean = false,
    ): PosicaoLeitura {
        validarIdSeguro(livroId)
        if (tocando) priorizar(livroId)
        return lockLivro(livroId).withLock {
            val geracoes = biblioteca.listarGeracoes(livroId)
            val novaPos = biblioteca.atualizarPosicao(
                livroId = livroId,
                capitulo = capitulo,
                frase = frase,
                tempoConfirmacaoSaltoSeg = tempoConfirmacaoSaltoSeg,
                duracaoFraseSeg = { _, _, texto ->
                    var encontrada: Double? = null
                    for (g in geracoes) {
                        val nome = nomeArquivoAudio(g.vozId, texto)
                        val ms = g.duracoesMs[nome]
                        if (ms != null && ms > 0L) {
                            encontrada = ms / 1000.0
                            break
                        }
                    }
                    encontrada ?: estimarFrase(texto).first
                },
            )
            replanejarInterno(livroId, novaPos)
            novaPos
        }
    }

    /** Replaneja as gerações do livro para a posição atual. */
    fun replanejar(livroId: String) {
        validarIdSeguro(livroId)
        lockLivro(livroId).withLock {
            val pos = biblioteca.obterPosicao(livroId) ?: return
            replanejarInterno(livroId, pos)
        }
    }

    private fun replanejarInterno(livroId: String, pos: PosicaoLeitura) {
        val capitulos = biblioteca.obterCapitulos(livroId) ?: return
        val geracoes = biblioteca.listarGeracoes(livroId)
        var acordar = false

        for (regOriginal in geracoes) {
            if (regOriginal.estado !in setOf(EstadoLivro.PRONTO, EstadoLivro.PREPARANDO, EstadoLivro.NA_FILA, EstadoLivro.FALHOU)) {
                continue
            }
            val reg = if (regOriginal.blocos.isEmpty()) {
                regOriginal.copy(blocos = construirBlocosIniciais(livroId, regOriginal.vozId, capitulos, regOriginal.duracoesMs))
            } else {
                regOriginal
            }
            if (reg.blocos.isEmpty()) continue

            val plano = planejarParaEstado(pos, reg)
            val novoJaPronto = if (plano.modo == ModoJanela.INTEIRO) {
                plano.pronto
            } else {
                reg.jaPronto || plano.pronto
            }
            val falhos = condLock.withLock { blocosFalhos[livroId to reg.vozId]?.toSet().orEmpty() }
            val apagarEfetivo = plano.apagar.filter { idx -> !blocoTemArquivoProtegido(reg, capitulos, idx) }
            val gerarEfetivo = plano.gerar.filter { it !in falhos }

            val precisaTrabalho = apagarEfetivo.isNotEmpty() || gerarEfetivo.isNotEmpty()
            val novoEstado = when {
                precisaTrabalho && reg.estado in setOf(EstadoLivro.PRONTO, EstadoLivro.FALHOU) -> EstadoLivro.NA_FILA
                !precisaTrabalho && reg.estado in setOf(EstadoLivro.PREPARANDO, EstadoLivro.NA_FILA) && plano.pronto -> EstadoLivro.PRONTO
                else -> reg.estado
            }

            if (novoEstado != reg.estado || plano.modo != reg.modo || novoJaPronto != reg.jaPronto || reg.blocos != regOriginal.blocos) {
                biblioteca.salvarEstadoGeracao(
                    reg.copy(
                        estado = novoEstado,
                        modo = plano.modo,
                        jaPronto = novoJaPronto,
                        atualizadoEmMs = relogio.agoraEpochMs(),
                    )
                )
            }
            if (precisaTrabalho || novoEstado in setOf(EstadoLivro.NA_FILA, EstadoLivro.PREPARANDO)) {
                acordar = true
            }
        }

        if (acordar) {
            condLock.withLock {
                posicoesAlteradas.add(livroId)
                iniciar()
                avaliarCessao()
                cond.signalAll()
            }
        }
    }

    /**
     * Consulta o status atual da geração de um livro em uma voz.
     * O campo `pronto` é sempre calculado sobre a posição atual de leitura.
     */
    fun obterStatus(livroId: String, vozId: String? = null): StatusGeracao {
        validarIdSeguro(livroId)
        val meta = biblioteca.obterLivro(livroId)
            ?: throw NoSuchElementException("Livro não encontrado: $livroId")
        val capitulos = biblioteca.obterCapitulos(livroId)
            ?: throw NoSuchElementException("Capítulos não encontrados: $livroId")
        val pos = biblioteca.obterPosicao(livroId) ?: PosicaoLeitura()
        val voz = (vozId ?: meta.vozAtiva).trim().ifEmpty { VOZ_PADRAO }
        val reg = biblioteca.lerEstadoGeracao(livroId, voz)
        return calcularStatus(meta, capitulos, pos, reg, vozOverride = voz)
    }

    /**
     * Define uma medição inicial de velocidade (`v`: segundos de áudio gerados por segundo de relógio),
     * usada como fallback antes de gerar novas frases nesta sessão.
     */
    fun definirVelocidadeMedida(audioPorSeg: Double?) {
        require(audioPorSeg == null || (audioPorSeg > 0.0 && audioPorSeg.isFinite())) {
            "Velocidade deve ser positiva e finita."
        }
        synchronized(metricasLock) {
            velocidadeInicialGlobal = audioPorSeg
        }
    }

    /** Devolve o resumo de todos os livros para exibição na biblioteca e para `GET /v1/livros`. */
    fun obterResumoLivros(): List<ResumoLivro> {
        return biblioteca.listarLivros().map { meta ->
            val st = obterStatus(meta.id, meta.vozAtiva)
            ResumoLivro(
                id = meta.id,
                titulo = meta.titulo,
                autor = meta.autor,
                voz = st.vozId,
                estado = st.estado,
                porcentagem = st.porcentagem,
                pronto = st.pronto,
                esperaSeg = st.esperaSeg,
            )
        }
    }

    /**
     * Aguarda até que não haja nenhuma geração em `NA_FILA` ou `PREPARANDO` nem trabalho ativo.
     * Útil em testes determinísticos e encerramento controlado.
     */
    fun aguardarOcioso(timeoutMs: Long = 10_000L): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        condLock.withLock {
            while (true) {
                val pendentes = biblioteca.listarGeracoes().any {
                    it.estado == EstadoLivro.NA_FILA || it.estado == EstadoLivro.PREPARANDO
                }
                if (trabalhoAtual == null && !pendentes) return true
                val restante = deadline - System.nanoTime()
                if (restante <= 0L) return false
                cond.awaitNanos(minOf(restante, 50_000_000L))
            }
        }
    }

    internal fun obterDuracaoAudioMs(livroId: String, vozId: String, nomeArquivo: String): Long? {
        val reg = biblioteca.lerEstadoGeracao(livroId, vozId) ?: return null
        return reg.duracoesMs[nomeArquivo]
    }

    internal fun obterModoAtual(livroId: String, vozId: String): ModoJanela {
        val st = obterStatus(livroId, vozId)
        return st.modo
    }

    // --- Reconciliação e recuperação ---

    private fun recuperarEReconciliarAoAbrir() {
        for (regOriginal in biblioteca.listarGeracoes()) {
            val capitulos = biblioteca.obterCapitulos(regOriginal.livroId) ?: continue
            val pos = biblioteca.obterPosicao(regOriginal.livroId) ?: PosicaoLeitura()
            var alterado = false
            val blocosRecuperados = regOriginal.blocos.map { b ->
                if (b.estado == EstadoBloco.GERANDO) {
                    alterado = true
                    b.copy(estado = EstadoBloco.PENDENTE)
                } else {
                    b
                }
            }
            val base = if (alterado) regOriginal.copy(blocos = blocosRecuperados) else regOriginal
            val reconciliado = reconciliarBlocosNoDisco(base, capitulos)
            if (reconciliado != regOriginal) {
                val plano = if (reconciliado.blocos.isNotEmpty()) planejarParaEstado(pos, reconciliado) else null
                val novoEstado = if (reconciliado.estado == EstadoLivro.PRONTO && plano != null && plano.gerar.isNotEmpty()) {
                    EstadoLivro.PAUSADO
                } else {
                    reconciliado.estado
                }
                val novoJaPronto = if (plano != null && plano.modo == ModoJanela.INTEIRO && plano.gerar.isNotEmpty()) {
                    false
                } else {
                    reconciliado.jaPronto
                }
                biblioteca.salvarEstadoGeracao(
                    reconciliado.copy(
                        estado = novoEstado,
                        jaPronto = novoJaPronto,
                        atualizadoEmMs = relogio.agoraEpochMs(),
                    )
                )
            }
        }
    }

    private fun reconciliarBlocosNoDisco(
        reg: EstadoGeracaoPersistido,
        capitulos: List<Capitulo>,
    ): EstadoGeracaoPersistido {
        var mudou = false
        val blocosAtualizados = reg.blocos.map { bloco ->
            if (bloco.estado != EstadoBloco.PRONTO) return@map bloco
            val frases = frasesDoBloco(capitulos, bloco)
            val valido = frases.isNotEmpty() && frases.all { (_, _, texto) ->
                val nome = nomeArquivoAudio(reg.vozId, texto)
                val arquivo = biblioteca.caminhoAudio(reg.livroId, reg.vozId, nome)
                val durMs = reg.duracoesMs[nome]
                arquivoAudioValidoNoDisco(arquivo, durMs)
            }
            if (!valido) {
                mudou = true
                bloco.copy(estado = EstadoBloco.PENDENTE)
            } else {
                bloco
            }
        }
        return if (mudou) reg.copy(blocos = blocosAtualizados) else reg
    }

    private fun arquivoAudioValidoNoDisco(arquivo: Path, duracaoMs: Long?): Boolean {
        if (Files.isSymbolicLink(arquivo) || !Files.isRegularFile(arquivo)) return false
        val tam = runCatching { Files.size(arquivo) }.getOrDefault(0L)
        if (tam <= 0L) return false
        if (duracaoMs != null && duracaoMs <= 0L) return false
        val validador = validadorArquivoAudio
        if (validador != null && !validador(arquivo)) return false
        return true
    }

    private fun construirBlocosIniciais(
        livroId: String,
        vozId: String,
        capitulos: List<Capitulo>,
        duracoesConhecidas: Map<String, Long>,
    ): List<BlocoEstado> {
        val base = dividirCapitulosEmBlocos(capitulos, alvoBlocoSeg = alvoBlocoSeg)
        return base.map { bloco ->
            val frases = frasesDoBloco(capitulos, bloco)
            val medida = inspecionarBlocoNoDisco(livroId, vozId, frases, duracoesConhecidas)
            if (medida != null) {
                bloco.copy(
                    estado = EstadoBloco.PRONTO,
                    bytesReal = medida.first,
                    segundosReal = arredondar3(medida.second),
                )
            } else {
                bloco
            }
        }
    }

    private fun inspecionarBlocoNoDisco(
        livroId: String,
        vozId: String,
        frases: List<Triple<Int, Int, String>>,
        duracoesMs: Map<String, Long>,
    ): Pair<Long, Double>? {
        if (frases.isEmpty()) return null
        val bytesPorArquivo = linkedMapOf<Path, Long>()
        var totalSeg = 0.0
        for ((_, _, texto) in frases) {
            val nome = nomeArquivoAudio(vozId, texto)
            val arquivo = biblioteca.caminhoAudio(livroId, vozId, nome)
            val durMs = duracoesMs[nome]
            if (durMs == null || durMs <= 0L || !arquivoAudioValidoNoDisco(arquivo, durMs)) {
                return null
            }
            bytesPorArquivo[arquivo] = Files.size(arquivo)
            totalSeg += durMs / 1000.0
        }
        if (totalSeg <= 0.0) return null
        return bytesPorArquivo.values.sum() to totalSeg
    }

    // --- Loop trabalhador ---

    private fun deveParar(livroId: String, vozId: String): Boolean = condLock.withLock {
        val chave = livroId to vozId
        fechado || pausarAtual || chave in cancelados || (cederAtual && chave == trabalhoAtual)
    }

    private fun loopTrabalhador() {
        while (true) {
            var proximo: EstadoGeracaoPersistido? = null
            condLock.withLock {
                while (!fechado) {
                    val pendentes = biblioteca.listarGeracoes().filter {
                        (it.estado == EstadoLivro.PREPARANDO || it.estado == EstadoLivro.NA_FILA) &&
                            (it.livroId to it.vozId) !in cancelados
                    }
                    if (pendentes.isNotEmpty()) {
                        // Primeiro o livro que está sendo ouvido; depois o que já estava PREPARANDO.
                        val escolhido = pendentes.firstOrNull { it.livroId == livroPrioritario }
                            ?: pendentes.firstOrNull { it.estado == EstadoLivro.PREPARANDO }
                            ?: pendentes.first()
                        proximo = escolhido
                        trabalhoAtual = escolhido.livroId to escolhido.vozId
                        pausarAtual = false
                        cederAtual = false
                        break
                    }
                    cond.awaitNanos(1_000_000_000L)
                }
                if (fechado || proximo == null) return
            }

            val alvo = proximo!!
            try {
                executarTrabalho(alvo.livroId, alvo.vozId)
            } catch (e: Exception) {
                if (!deveParar(alvo.livroId, alvo.vozId)) {
                    val reg = biblioteca.lerEstadoGeracao(alvo.livroId, alvo.vozId)
                    if (reg != null) {
                        biblioteca.salvarEstadoGeracao(
                            reg.copy(
                                estado = EstadoLivro.FALHOU,
                                mensagem = "Erro ao preparar livro: ${e.message ?: e::class.simpleName}",
                                atualizadoEmMs = relogio.agoraEpochMs(),
                            )
                        )
                    }
                }
            } finally {
                condLock.withLock {
                    if (cederAtual) devolverParaFila(alvo.livroId, alvo.vozId)
                    cederAtual = false
                    trabalhoAtual = null
                    pausarAtual = false
                    cond.signalAll()
                }
            }
        }
    }

    /** Chamar com [condLock] em posse: o trabalho interrompido volta a esperar a vez. */
    private fun devolverParaFila(livroId: String, vozId: String) {
        val reg = biblioteca.lerEstadoGeracao(livroId, vozId) ?: return
        if (reg.estado == EstadoLivro.PREPARANDO) {
            biblioteca.salvarEstadoGeracao(
                reg.copy(estado = EstadoLivro.NA_FILA, atualizadoEmMs = relogio.agoraEpochMs())
            )
        }
    }

    private fun executarTrabalho(livroId: String, vozId: String) {
        val chave = livroId to vozId
        val capitulos = biblioteca.obterCapitulos(livroId) ?: return

        val falhosRun = condLock.withLock { blocosFalhos[chave]?.toMutableSet() ?: mutableSetOf() }
        val frasesFalhasRun = mutableListOf<FraseFalha>()

        while (true) {
            if (deveParar(livroId, vozId)) return

            condLock.withLock { posicoesAlteradas.remove(livroId) }

            val pos = biblioteca.obterPosicao(livroId) ?: return
            var reg = biblioteca.lerEstadoGeracao(livroId, vozId) ?: return
            if (reg.estado != EstadoLivro.PREPARANDO && reg.estado != EstadoLivro.NA_FILA) {
                return
            }

            if (reg.estado == EstadoLivro.NA_FILA) {
                reg = reg.copy(estado = EstadoLivro.PREPARANDO, atualizadoEmMs = relogio.agoraEpochMs())
                biblioteca.salvarEstadoGeracao(reg)
            }

            if (reg.blocos.isEmpty()) {
                val blocos = construirBlocosIniciais(livroId, vozId, capitulos, reg.duracoesMs)
                if (blocos.isEmpty()) {
                    biblioteca.salvarEstadoGeracao(
                        reg.copy(
                            estado = EstadoLivro.PRONTO,
                            modo = ModoJanela.INTEIRO,
                            jaPronto = true,
                            atualizadoEmMs = relogio.agoraEpochMs(),
                        )
                    )
                    return
                }
                reg = reg.copy(blocos = blocos, atualizadoEmMs = relogio.agoraEpochMs())
                biblioteca.salvarEstadoGeracao(reg)
            }

            val plano = planejarParaEstado(pos, reg)
            val novoJaPronto = if (plano.modo == ModoJanela.INTEIRO) plano.pronto else (reg.jaPronto || plano.pronto)
            if (plano.modo != reg.modo || novoJaPronto != reg.jaPronto) {
                reg = reg.copy(modo = plano.modo, jaPronto = novoJaPronto, atualizadoEmMs = relogio.agoraEpochMs())
                biblioteca.salvarEstadoGeracao(reg)
            }

            val apagarEfetivo = plano.apagar.filter { idx -> !blocoTemArquivoProtegido(reg, capitulos, idx) }
            if (apagarEfetivo.isNotEmpty()) {
                apagarBlocos(livroId, vozId, capitulos, apagarEfetivo)
                if (deveParar(livroId, vozId)) return
                reg = biblioteca.lerEstadoGeracao(livroId, vozId) ?: return
            }

            val planoPosApagar = planejarParaEstado(biblioteca.obterPosicao(livroId) ?: pos, reg)
            val restantesGerar = planoPosApagar.gerar.filter { it !in falhosRun }

            if (restantesGerar.isEmpty()) {
                val mudouPos = condLock.withLock { livroId in posicoesAlteradas }
                if (mudouPos) continue

                val msgFinal = if (frasesFalhasRun.isNotEmpty()) {
                    formatarMensagemFalhas(frasesFalhasRun)
                } else {
                    reg.mensagem
                }
                val estadoFinal = if (planoPosApagar.gerar.isNotEmpty()) EstadoLivro.FALHOU else EstadoLivro.PRONTO
                val jaProntoFinal = if (planoPosApagar.modo == ModoJanela.INTEIRO) {
                    planoPosApagar.pronto
                } else {
                    reg.jaPronto || planoPosApagar.pronto
                }

                // Confere novamente a posição antes de encerrar como PRONTO/FALHOU
                val posAtual = biblioteca.obterPosicao(livroId) ?: pos
                if (posAtual.capitulo != pos.capitulo || posAtual.frase != pos.frase || posAtual.saltoAtivo != pos.saltoAtivo) {
                    continue
                }
                biblioteca.salvarEstadoGeracao(
                    reg.copy(
                        estado = estadoFinal,
                        mensagem = msgFinal,
                        modo = planoPosApagar.modo,
                        jaPronto = jaProntoFinal,
                        frasesFalhas = frasesFalhasRun.toList(),
                        atualizadoEmMs = relogio.agoraEpochMs(),
                    )
                )
                return
            }

            val idxGerar = restantesGerar.first()
            reg = atualizarBloco(reg, idxGerar) { it.copy(estado = EstadoBloco.GERANDO) }
            biblioteca.salvarEstadoGeracao(reg)

            val blocoAlvo = reg.blocos[idxGerar]
            val frasesBloco = frasesDoBloco(capitulos, blocoAlvo)
            val (novasDuracoes, falhasBloco, interrompido) = gerarFrasesDoBloco(livroId, vozId, frasesBloco, reg.duracoesMs)

            // Recarrega estado mais recente (caso posição/metadados tenham mudado durante a síntese)
            reg = biblioteca.lerEstadoGeracao(livroId, vozId) ?: return
            val duracoesCombinadas = reg.duracoesMs + novasDuracoes

            if (interrompido || deveParar(livroId, vozId)) {
                reg = atualizarBloco(reg, idxGerar) { it.copy(estado = EstadoBloco.PENDENTE) }
                    .copy(duracoesMs = duracoesCombinadas, atualizadoEmMs = relogio.agoraEpochMs())
                biblioteca.salvarEstadoGeracao(reg)
                if (deveParar(livroId, vozId)) return
                continue
            }

            if (falhasBloco.isNotEmpty()) {
                falhosRun.add(idxGerar)
                condLock.withLock { blocosFalhos.getOrPut(chave) { mutableSetOf() }.add(idxGerar) }
                frasesFalhasRun.addAll(falhasBloco)
                reg = atualizarBloco(reg, idxGerar) { it.copy(estado = EstadoBloco.PENDENTE) }
                    .copy(
                        duracoesMs = duracoesCombinadas,
                        frasesFalhas = frasesFalhasRun.toList(),
                        mensagem = formatarMensagemFalhas(frasesFalhasRun),
                        atualizadoEmMs = relogio.agoraEpochMs(),
                    )
                biblioteca.salvarEstadoGeracao(reg)
                // Não morre: continua a janela nos próximos blocos!
                continue
            }

            val medida = inspecionarBlocoNoDisco(livroId, vozId, frasesBloco, duracoesCombinadas)
            if (medida != null) {
                reg = atualizarBloco(reg, idxGerar) {
                    it.copy(
                        estado = EstadoBloco.PRONTO,
                        bytesReal = medida.first,
                        segundosReal = arredondar3(medida.second),
                    )
                }.copy(
                    duracoesMs = duracoesCombinadas,
                    atualizadoEmMs = relogio.agoraEpochMs(),
                )
                biblioteca.salvarEstadoGeracao(reg)
            } else {
                falhosRun.add(idxGerar)
                condLock.withLock { blocosFalhos.getOrPut(chave) { mutableSetOf() }.add(idxGerar) }
                val faltando = frasesBloco.filter { (_, _, t) ->
                    val n = nomeArquivoAudio(vozId, t)
                    !arquivoAudioValidoNoDisco(biblioteca.caminhoAudio(livroId, vozId, n), duracoesCombinadas[n])
                }.map { (c, f, t) ->
                    FraseFalha(c, f, t, "Áudio ausente ou sem duração válida após geração.")
                }
                frasesFalhasRun.addAll(faltando.ifEmpty {
                    val (c, f, t) = frasesBloco.first()
                    listOf(FraseFalha(c, f, t, "Bloco incompleto após geração."))
                })
                reg = atualizarBloco(reg, idxGerar) { it.copy(estado = EstadoBloco.PENDENTE) }
                    .copy(
                        duracoesMs = duracoesCombinadas,
                        frasesFalhas = frasesFalhasRun.toList(),
                        mensagem = formatarMensagemFalhas(frasesFalhasRun),
                        atualizadoEmMs = relogio.agoraEpochMs(),
                    )
                biblioteca.salvarEstadoGeracao(reg)
            }
        }
    }

    private fun gerarFrasesDoBloco(
        livroId: String,
        vozId: String,
        frasesBloco: List<Triple<Int, Int, String>>,
        duracoesExistentes: Map<String, Long>,
    ): Triple<Map<String, Long>, List<FraseFalha>, Boolean> {
        val novasDuracoes = mutableMapOf<String, Long>()
        val falhas = mutableListOf<FraseFalha>()

        for ((capIdx, fraseIdx, texto) in frasesBloco) {
            if (deveParar(livroId, vozId)) {
                return Triple(novasDuracoes, falhas, true)
            }
            val nome = nomeArquivoAudio(vozId, texto)
            val destino = biblioteca.caminhoAudio(livroId, vozId, nome)
            val durExistente = novasDuracoes[nome] ?: duracoesExistentes[nome]
            if (durExistente != null && durExistente > 0L && arquivoAudioValidoNoDisco(destino, durExistente)) {
                continue
            }

            var sucesso = false
            var ultimoErro = ""
            for (tentativa in 1..2) {
                if (deveParar(livroId, vozId)) {
                    return Triple(novasDuracoes, falhas, true)
                }
                val t0 = relogio.agoraMonotonicoSeg()
                try {
                    val gerado = sintetizador.gerar(vozId, texto, destino)
                    if (gerado.duracaoMs <= 0L || !arquivoAudioValidoNoDisco(destino, gerado.duracaoMs)) {
                        ignorarErro { Files.deleteIfExists(destino) }
                        throw IllegalStateException("Áudio gerado está vazio ou sem duração.")
                    }
                    novasDuracoes[nome] = gerado.duracaoMs
                    val dt = maxOf(0.001, relogio.agoraMonotonicoSeg() - t0)
                    val audioSeg = gerado.duracaoMs / 1000.0
                    synchronized(metricasLock) {
                        val chave = livroId to vozId
                        segGeracaoTotal[chave] = (segGeracaoTotal[chave] ?: 0.0) + dt
                        segAudioTotal[chave] = (segAudioTotal[chave] ?: 0.0) + audioSeg
                        segGeracaoGlobal += dt
                        segAudioGlobal += audioSeg
                    }
                    biblioteca.mesclarDuracaoGeracao(livroId, vozId, nome, gerado.duracaoMs, relogio.agoraEpochMs())
                    sucesso = true
                    break
                } catch (e: Exception) {
                    ultimoErro = e.message ?: e::class.simpleName.orEmpty()
                }
            }

            if (deveParar(livroId, vozId)) {
                return Triple(novasDuracoes, falhas, true)
            }
            if (!sucesso) {
                falhas.add(FraseFalha(capIdx, fraseIdx, texto, ultimoErro))
            }
        }
        return Triple(novasDuracoes, falhas, false)
    }

    private fun apagarBlocos(
        livroId: String,
        vozId: String,
        capitulos: List<Capitulo>,
        indicesApagar: List<Int>,
    ) {
        for (idx in indicesApagar) {
            if (deveParar(livroId, vozId)) return

            val posAtual = biblioteca.obterPosicao(livroId) ?: return
            val regAtual = biblioteca.lerEstadoGeracao(livroId, vozId) ?: return
            if (idx !in regAtual.blocos.indices) continue

            // Reconfere posição e plano atuais antes de marcar apagado ou remover arquivos.
            val planoAtual = planejarParaEstado(posAtual, regAtual)
            if (idx !in planoAtual.apagar) return

            // Nunca apaga bloco com arquivo atualmente sendo tocado ou enviado à TV.
            if (blocoTemArquivoProtegido(regAtual, capitulos, idx)) continue

            val setApagar = planoAtual.apagar.toSet()
            val setGerar = planoAtual.gerar.toSet()
            val nomesProtegidos = mutableSetOf<String>()
            for (b in regAtual.blocos) {
                val mantido = (b.estado in setOf(EstadoBloco.PRONTO, EstadoBloco.GERANDO) && b.indice !in setApagar) ||
                    (b.indice in setGerar) ||
                    (b.indice != idx && blocoTemArquivoProtegido(regAtual, capitulos, b.indice))
                if (!mantido) continue
                for ((_, _, texto) in frasesDoBloco(capitulos, b)) {
                    nomesProtegidos.add(nomeArquivoAudio(vozId, texto))
                }
            }

            // REGRA CRÍTICA: marca o bloco como APAGADO em disco ANTES de remover os arquivos!
            val regMarcado = atualizarBloco(regAtual, idx) { it.copy(estado = EstadoBloco.APAGADO) }
                .copy(atualizadoEmMs = relogio.agoraEpochMs())
            biblioteca.salvarEstadoGeracao(regMarcado)

            val blocoAlvo = regMarcado.blocos[idx]
            val removidos = mutableSetOf<String>()
            for ((_, _, texto) in frasesDoBloco(capitulos, blocoAlvo)) {
                val posAgora = biblioteca.obterPosicao(livroId)
                if (posAgora != null && blocoParaPosicao(regMarcado.blocos, posAgora.capitulo, posAgora.frase) == idx) {
                    return
                }
                val nome = nomeArquivoAudio(vozId, texto)
                if (nome in nomesProtegidos) continue
                val caminho = biblioteca.caminhoAudio(livroId, vozId, nome)
                if (removerArquivoSeguro(caminho, adiarSeProtegido = false)) {
                    removidos.add(nome)
                }
            }

            if (removidos.isNotEmpty()) {
                val regLimpo = biblioteca.lerEstadoGeracao(livroId, vozId)
                if (regLimpo != null) {
                    biblioteca.salvarEstadoGeracao(
                        regLimpo.copy(
                            duracoesMs = regLimpo.duracoesMs - removidos,
                            atualizadoEmMs = relogio.agoraEpochMs(),
                        )
                    )
                }
            }
        }
    }

    private fun removerArquivoSeguro(caminho: Path, adiarSeProtegido: Boolean): Boolean {
        val norm = caminho.toAbsolutePath().normalize()
        if (Files.isSymbolicLink(norm)) return false
        val removido = protetor.executarSeLivre(norm) {
            aoAntesDeRemoverArquivo?.invoke(norm)
            ignorarErro { Files.deleteIfExists(norm) }
        }
        if (!removido && adiarSeProtegido) {
            arquivosPendentesApagar.add(norm)
        }
        return removido
    }

    private fun aoLiberarArquivoProtegido(caminho: Path) {
        val norm = caminho.toAbsolutePath().normalize()
        if (arquivosPendentesApagar.remove(norm)) {
            // Só remove se nenhum bloco mantido de alguma geração ainda referenciar este arquivo.
            if (!arquivoReferenciadoPorAlgumBlocoMantido(norm)) {
                removerArquivoSeguro(norm, adiarSeProtegido = true)
            }
        }
        if (!fechado) {
            // Replaneja livros que possam ter tido remoção adiada durante reprodução/envio à TV.
            for (reg in biblioteca.listarGeracoes()) {
                val pastaAudio = biblioteca.pastaAudio(reg.livroId, reg.vozId).toAbsolutePath().normalize()
                if (norm.startsWith(pastaAudio)) {
                    ignorarErro { replanejar(reg.livroId) }
                }
            }
        }
    }

    private fun arquivoReferenciadoPorAlgumBlocoMantido(caminho: Path): Boolean {
        val nomeArq = caminho.fileName?.toString() ?: return false
        for (reg in biblioteca.listarGeracoes()) {
            val pastaAudio = biblioteca.pastaAudio(reg.livroId, reg.vozId).toAbsolutePath().normalize()
            if (!caminho.startsWith(pastaAudio)) continue
            val capitulos = biblioteca.obterCapitulos(reg.livroId) ?: continue
            for (b in reg.blocos) {
                if (b.estado != EstadoBloco.PRONTO && b.estado != EstadoBloco.GERANDO) continue
                if (frasesDoBloco(capitulos, b).any { (_, _, txt) -> nomeArquivoAudio(reg.vozId, txt) == nomeArq }) {
                    return true
                }
            }
        }
        return false
    }

    private fun blocoTemArquivoProtegido(
        reg: EstadoGeracaoPersistido,
        capitulos: List<Capitulo>,
        blocoIdx: Int,
    ): Boolean {
        val bloco = reg.blocos.getOrNull(blocoIdx) ?: return false
        return frasesDoBloco(capitulos, bloco).any { (_, _, texto) ->
            val arq = biblioteca.caminhoAudioFrase(reg.livroId, reg.vozId, texto)
            protetor.estaProtegido(arq)
        }
    }

    // --- Auxiliares de planejamento e status ---

    private fun planejarParaEstado(pos: PosicaoLeitura, reg: EstadoGeracaoPersistido): PlanoJanela {
        val posBloco = blocoParaPosicao(reg.blocos, pos.capitulo, pos.frase)
        return planejarJanela(
            blocos = reg.blocos.map { it.paraBlocoJanela() },
            posicao = posBloco,
            modo = reg.modo,
            jaPronto = reg.jaPronto,
            confirmada = !pos.saltoAtivo,
            cfg = cfgJanela,
            preservar = reg.preservar,
        )
    }

    private fun atrasDeOutro(livroId: String): Boolean = condLock.withLock {
        trabalhoAtual?.first.let { it != null && it != livroId } && livroPrioritario != livroId
    }

    private fun calcularStatus(
        meta: LivroMeta,
        capitulos: List<Capitulo>,
        pos: PosicaoLeitura,
        reg: EstadoGeracaoPersistido?,
        vozOverride: String? = null,
    ): StatusGeracao {
        val voz = vozOverride ?: reg?.vozId ?: meta.vozAtiva
        val pastaAudio = biblioteca.pastaAudio(meta.id, voz)
        val arquivosNoDisco = mutableMapOf<String, Long>()
        if (Files.isDirectory(pastaAudio)) {
            Files.list(pastaAudio).use { stream ->
                stream.forEach { p ->
                    if (!Files.isSymbolicLink(p) && Files.isRegularFile(p)) {
                        val tam = runCatching { Files.size(p) }.getOrDefault(0L)
                        if (tam > 0L) arquivosNoDisco[p.fileName.toString()] = tam
                    }
                }
            }
        }

        var totalFrases = 0
        var frasesProntas = 0
        for (cap in capitulos) {
            for (f in cap.frases) {
                totalFrases += 1
                val nome = nomeArquivoAudio(voz, f.texto)
                if (nome in arquivosNoDisco) frasesProntas += 1
            }
        }
        val bytesEmDisco = arquivosNoDisco.values.sum()

        val modo: ModoJanela
        val porcentagem: Int
        val estado: EstadoLivro
        val blocosEfetivos: List<BlocoEstado>
        val planoEfetivo: PlanoJanela?
        val posBlocoEfetivo: Int

        if (reg != null && reg.blocos.isNotEmpty()) {
            val plano = planejarParaEstado(pos, reg)
            val posBloco = blocoParaPosicao(reg.blocos, pos.capitulo, pos.frase)
            modo = plano.modo
            estado = reg.estado
            blocosEfetivos = reg.blocos
            planoEfetivo = plano
            posBlocoEfetivo = posBloco
            porcentagem = calcularPorcentagem(
                voz = voz,
                capitulos = capitulos,
                blocos = reg.blocos,
                plano = plano,
                posBloco = posBloco,
                jaPronto = reg.jaPronto,
                arquivosNoDisco = arquivosNoDisco.keys,
                prontasTotal = frasesProntas,
                totalFrases = totalFrases,
            )
        } else {
            val virtuais = dividirCapitulosEmBlocos(capitulos, alvoBlocoSeg = alvoBlocoSeg)
            blocosEfetivos = virtuais
            posBlocoEfetivo = blocoParaPosicao(virtuais, pos.capitulo, pos.frase)
            planoEfetivo = if (virtuais.isNotEmpty()) {
                planejarJanela(
                    blocos = virtuais.map { it.paraBlocoJanela() },
                    posicao = posBlocoEfetivo,
                    cfg = cfgJanela,
                )
            } else {
                null
            }
            modo = planoEfetivo?.modo ?: ModoJanela.INTEIRO
            estado = reg?.estado ?: EstadoLivro.PAUSADO
            porcentagem = 0
        }

        val duracoes = reg?.duracoesMs.orEmpty()
        val blocosPorCap = blocosEfetivos.groupBy { it.capitulo }
        fun duracaoProntaFraseSeg(capIdx: Int, frase: Frase): Double? {
            val bloco = blocosPorCap[capIdx]?.firstOrNull { frase.indice in it.fraseInicio..it.fraseFim }
            if (bloco?.estado == EstadoBloco.APAGADO) return null
            val nome = nomeArquivoAudio(voz, frase.texto)
            if (nome !in arquivosNoDisco) return null
            val ms = duracoes[nome] ?: return null
            return if (ms > 0L) ms / 1000.0 else null
        }

        // A: segundos prontos contíguos a partir da posição atual
        var segundosProntosContiguos = 0.0
        loopContiguo@ for (cIdx in pos.capitulo until capitulos.size) {
            val cap = capitulos[cIdx]
            val fIni = if (cIdx == pos.capitulo) pos.frase else 0
            for (fIdx in fIni until cap.frases.size) {
                val dur = duracaoProntaFraseSeg(cap.indice, cap.frases[fIdx])
                if (dur != null) {
                    segundosProntosContiguos += dur
                } else {
                    break@loopContiguo
                }
            }
        }

        // R: segundos estimados ainda por gerar (no modo janela, limitado ao que a janela vai gerar)
        var segundosRestantesGerar = 0.0
        val contadasRestantes = mutableSetOf<Pair<Int, Int>>()
        if (planoEfetivo != null) {
            for (blocoIdx in planoEfetivo.gerar) {
                val bloco = blocosEfetivos.getOrNull(blocoIdx) ?: continue
                for ((cIdx, fIdx, texto) in frasesDoBloco(capitulos, bloco)) {
                    if (blocoIdx == posBlocoEfetivo && cIdx == pos.capitulo && fIdx < pos.frase) continue
                    val fraseObj = capitulos.getOrNull(cIdx)?.frases?.firstOrNull { it.indice == fIdx } ?: continue
                    if (duracaoProntaFraseSeg(cIdx, fraseObj) == null && contadasRestantes.add(cIdx to fIdx)) {
                        segundosRestantesGerar += estimarFrase(texto).first
                    }
                }
            }
        }
        val fraseAtual = capitulos.getOrNull(pos.capitulo)?.frases?.firstOrNull { it.indice == pos.frase }
        if (fraseAtual != null && duracaoProntaFraseSeg(pos.capitulo, fraseAtual) == null) {
            if (contadasRestantes.add(pos.capitulo to fraseAtual.indice)) {
                segundosRestantesGerar += estimarFrase(fraseAtual.texto).first
            }
        }

        val velocidadeAudioPorSeg: Double? = synchronized(metricasLock) {
            val chave = meta.id to voz
            val g = segGeracaoTotal[chave]
            val a = segAudioTotal[chave]
            when {
                g != null && a != null && g > 0.0 && a > 0.0 -> a / g
                segGeracaoGlobal > 0.0 && segAudioGlobal > 0.0 -> segAudioGlobal / segGeracaoGlobal
                else -> velocidadeInicialGlobal
            }
        }

        val reserva = calcularReservaReproducao(
            segundosProntosContiguos = segundosProntosContiguos,
            segundosRestantesGerar = segundosRestantesGerar,
            velocidadeAudioPorSeg = velocidadeAudioPorSeg,
            reservaMinimaRapidaSeg = reservaMinimaRapidaSeg,
        )

        return StatusGeracao(
            livroId = meta.id,
            vozId = voz,
            estado = estado,
            modo = modo,
            pronto = reserva.podeTocar,
            esperaSeg = if (reg?.estado == EstadoLivro.NA_FILA && atrasDeOutro(meta.id)) {
                null
            } else {
                reserva.esperaSeg
            },
            porcentagem = porcentagem,
            frasesProntas = frasesProntas,
            totalFrases = totalFrases,
            bytesEmDisco = bytesEmDisco,
            mensagem = reg?.mensagem.orEmpty(),
            frasesFalhas = reg?.frasesFalhas.orEmpty(),
            segundosProntosContiguos = arredondar3(segundosProntosContiguos),
            segundosRestantesGerar = arredondar3(segundosRestantesGerar),
            velocidadeAudioPorSeg = velocidadeAudioPorSeg,
            segGeracaoPorSegAudio = velocidadeAudioPorSeg?.let { 1.0 / it },
        )
    }

    private fun calcularPorcentagem(
        voz: String,
        capitulos: List<Capitulo>,
        blocos: List<BlocoEstado>,
        plano: PlanoJanela,
        posBloco: Int,
        jaPronto: Boolean,
        arquivosNoDisco: Set<String>,
        prontasTotal: Int,
        totalFrases: Int,
    ): Int {
        if (plano.pronto) return 100
        if (totalFrases <= 0 || blocos.isEmpty()) return 100
        if (plano.modo == ModoJanela.INTEIRO) {
            return ((prontasTotal.toDouble() / totalFrases) * 100.0).roundToInt().coerceIn(0, 99)
        }

        val gerarSet = plano.gerar.toSet()
        val alvoIndices = if (!jaPronto && gerarSet.isNotEmpty()) {
            val fimAlvo = gerarSet.max()
            blocos.filter {
                it.indice in posBloco..fimAlvo && (it.estado == EstadoBloco.PRONTO || it.indice in gerarSet)
            }.map { it.indice }
        } else {
            if (posBloco in blocos.indices) listOf(posBloco) else emptyList()
        }

        var alvoProntas = 0
        var alvoTotal = 0
        for (idx in alvoIndices) {
            for ((_, _, texto) in frasesDoBloco(capitulos, blocos[idx])) {
                alvoTotal += 1
                if (nomeArquivoAudio(voz, texto) in arquivosNoDisco) alvoProntas += 1
            }
        }
        if (alvoTotal <= 0) return 0
        return ((alvoProntas.toDouble() / alvoTotal) * 100.0).roundToInt().coerceIn(0, 99)
    }

    private fun atualizarBloco(
        reg: EstadoGeracaoPersistido,
        idx: Int,
        transformar: (BlocoEstado) -> BlocoEstado,
    ): EstadoGeracaoPersistido {
        val novos = reg.blocos.toMutableList()
        novos[idx] = transformar(novos[idx])
        return reg.copy(blocos = novos)
    }

    private fun formatarMensagemFalhas(falhas: List<FraseFalha>): String {
        val primeira = falhas.first()
        val trecho = primeira.texto.trim().let {
            if (it.length > 80) it.take(77).trimEnd() + "..." else it
        }
        return if (falhas.size == 1) {
            """1 frase falhou ao preparar (capítulo ${primeira.capitulo + 1}, frase ${primeira.frase + 1}): "$trecho""""
        } else {
            """${falhas.size} frases falharam ao preparar, incluindo (capítulo ${primeira.capitulo + 1}, frase ${primeira.frase + 1}): "$trecho""""
        }
    }
}

internal fun blocoParaPosicao(blocos: List<BlocoEstado>, capitulo: Int, frase: Int): Int {
    if (blocos.isEmpty()) return 0
    for (b in blocos) {
        if (b.capitulo == capitulo && frase in b.fraseInicio..b.fraseFim) {
            return b.indice
        }
    }
    val doCap = blocos.filter { it.capitulo == capitulo }
    if (doCap.isNotEmpty()) return doCap.last().indice
    val depois = blocos.firstOrNull { it.capitulo > capitulo }
    if (depois != null) return depois.indice
    return blocos.last().indice
}

internal fun frasesDoBloco(
    capitulos: List<Capitulo>,
    bloco: BlocoEstado,
): List<Triple<Int, Int, String>> {
    val cap = capitulos.getOrNull(bloco.capitulo) ?: return emptyList()
    return cap.frases
        .filter { it.indice in bloco.fraseInicio..bloco.fraseFim }
        .map { Triple(cap.indice, it.indice, it.texto) }
}
