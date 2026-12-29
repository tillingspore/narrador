package br.narrador.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.BatteryManager
import android.util.Log
import br.narrador.nucleo.AudioGerado
import br.narrador.nucleo.Biblioteca
import br.narrador.nucleo.Capitulo
import br.narrador.nucleo.DispositivoPareado
import br.narrador.nucleo.EstadoLivro
import br.narrador.nucleo.Gerador
import br.narrador.nucleo.GerenciadorPareamento
import br.narrador.nucleo.LivroMeta
import br.narrador.nucleo.PORTA_PROTOCOLO_PADRAO
import br.narrador.nucleo.PedidoPareamentoInfo
import br.narrador.nucleo.PosicaoLeitura
import br.narrador.nucleo.ResultadoAprovacao
import br.narrador.nucleo.ResumoLivro
import br.narrador.nucleo.ServidorProtocolo
import br.narrador.nucleo.SintetizadorAudio
import br.narrador.nucleo.SintetizadorPadrao
import br.narrador.nucleo.StatusGeracao
import br.narrador.nucleo.VOZES_KOKORO
import br.narrador.nucleo.VOZ_PADRAO
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

data class EstadoServidor(
    val ativo: Boolean = false,
    val host: String? = null,
    val porta: Int = -1,
    val loopback: Boolean = false,
    val nsdAtivo: Boolean = false,
    val impressaoSha256: String? = null,
    val erro: String? = null,
) {
    val endereco: String?
        get() = if (ativo && !host.isNullOrBlank() && porta > 0) "$host:$porta" else null
}

data class DetalhesLivro(
    val meta: LivroMeta,
    val capitulos: List<Capitulo>,
    val posicao: PosicaoLeitura,
    val status: StatusGeracao,
)

class NucleoInstancia(
    val biblioteca: Biblioteca,
    val motor: MotorKokoro,
    val codificador: CodificadorOpus,
    val gerador: Gerador,
    val pareamento: GerenciadorPareamento,
)

/**
 * Objeto único do aplicativo que monta [Biblioteca], [Gerador] (com [MotorKokoro] +
 * [CodificadorOpus]), [GerenciadorPareamento], [ServidorProtocolo] e [ControladorTocador].
 *
 * Todas as chamadas ao núcleo (disco e `fsync`) e preferências são executadas exclusivamente em
 * `Dispatchers.IO`, nunca na thread principal.
 */
class NarradorApp(context: Context) {

    private val appContext: Context = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val preferencias = PreferenciasNarrador(appContext)
    private val anunciadorNsd = RedeLocal.AnunciadorNsd(appContext)

    private val servidorMutex = Mutex()
    private val energiaMutex = Mutex()
    private val amostraMutex = Mutex()

    private var servidorAtual: ServidorProtocolo? = null
    private val nucleoPronto = CompletableDeferred<NucleoInstancia>()
    private val inicializacaoConcluida = CompletableDeferred<Unit>()
    private val ultimoLogGeracao = ConcurrentHashMap<String, Triple<EstadoLivro, Int, Boolean>>()

    val tocador: ControladorTocador = ControladorTocador(appContext, this)

    private val _resumoLivros = MutableStateFlow<List<ResumoLivro>>(emptyList())
    val resumoLivros: StateFlow<List<ResumoLivro>> = _resumoLivros.asStateFlow()

    private val _livrosAguardandoCarregador = MutableStateFlow<Set<String>>(emptySet())
    val livrosAguardandoCarregador: StateFlow<Set<String>> = _livrosAguardandoCarregador.asStateFlow()

    private val _soGerarCarregando = MutableStateFlow(false)
    val soGerarCarregando: StateFlow<Boolean> = _soGerarCarregando.asStateFlow()

    private val _estaCarregandoEnergia = MutableStateFlow(false)
    val estaCarregandoEnergia: StateFlow<Boolean> = _estaCarregandoEnergia.asStateFlow()

    private val _estadoServidor = MutableStateFlow(EstadoServidor())
    val estadoServidor: StateFlow<EstadoServidor> = _estadoServidor.asStateFlow()

    private val _pendentesPareamento = MutableStateFlow<List<PedidoPareamentoInfo>>(emptyList())
    val pendentesPareamento: StateFlow<List<PedidoPareamentoInfo>> = _pendentesPareamento.asStateFlow()

    private val _dispositivosPareados = MutableStateFlow<List<DispositivoPareado>>(emptyList())
    val dispositivosPareados: StateFlow<List<DispositivoPareado>> = _dispositivosPareados.asStateFlow()

    private val _livroAbertoId = MutableStateFlow<String?>(null)
    val livroAbertoId: StateFlow<String?> = _livroAbertoId.asStateFlow()

    private val _eventoFraseGerada = MutableSharedFlow<Unit>(extraBufferCapacity = 32)
    val eventoFraseGerada: SharedFlow<Unit> = _eventoFraseGerada.asSharedFlow()

    private val _eventoPosicaoTv = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val eventoPosicaoTv: SharedFlow<String> = _eventoPosicaoTv.asSharedFlow()

    private val receptorEnergia = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action == Intent.ACTION_POWER_CONNECTED || action == Intent.ACTION_POWER_DISCONNECTED) {
                scope.launch {
                    val conectado = action == Intent.ACTION_POWER_CONNECTED || consultarCarregandoAgora()
                    aoMudarEstadoEnergia(conectado)
                }
            }
        }
    }

    fun iniciarEmSegundoPlano() {
        val filtroEnergia = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        ignorarFalha { appContext.registerReceiver(receptorEnergia, filtroEnergia) }

        scope.launch {
            try {
                val dadosDir = File(appContext.filesDir, "dados").apply { mkdirs() }
                val biblioteca = Biblioteca(dadosDir.toPath())
                val motor = MotorKokoro(appContext, numThreads = MotorKokoro.THREADS_PADRAO)
                val codificador = CodificadorOpus()
                val sintetizadorBase = SintetizadorPadrao(motor, codificador)
                val sintetizador = object : SintetizadorAudio {
                    override fun gerar(vozId: String, texto: String, destino: Path): AudioGerado {
                        val res = sintetizadorBase.gerar(vozId, texto, destino)
                        _eventoFraseGerada.tryEmit(Unit)
                        return res
                    }
                }
                val gerador = Gerador(
                    biblioteca = biblioteca,
                    sintetizador = sintetizador,
                )
                preferencias.lerUltimaVelocidadeAudioPorSeg()?.let { vel ->
                    ignorarFalha { gerador.definirVelocidadeMedida(vel) }
                }
                val pareamento = GerenciadorPareamento(File(dadosDir, "pareamento.json").toPath())

                val instancia = NucleoInstancia(
                    biblioteca = biblioteca,
                    motor = motor,
                    codificador = codificador,
                    gerador = gerador,
                    pareamento = pareamento,
                )
                nucleoPronto.complete(instancia)

                _soGerarCarregando.value = preferencias.lerSoGerarCarregando()
                _livrosAguardandoCarregador.value = preferencias.lerLivrosAguardandoCarregador()
                _estaCarregandoEnergia.value = consultarCarregandoAgora()

                retomarPendentesInterno(instancia)
                atualizarResumoLivrosInterno(instancia)
                atualizarPareamentoInterno(instancia)
            } catch (e: Throwable) {
                Log.e(TAG, "Falha ao inicializar núcleo: ${e.message}", e)
                if (!nucleoPronto.isCompleted) {
                    nucleoPronto.completeExceptionally(e)
                }
            } finally {
                if (!inicializacaoConcluida.isCompleted) {
                    inicializacaoConcluida.complete(Unit)
                }
            }
        }

        // Loop leve de atualização enquanto houver geração ativa ou servidor ligado.
        scope.launch {
            inicializacaoConcluida.await()
            val nucleo = runCatching { nucleoPronto.await() }.getOrNull() ?: return@launch
            while (isActive) {
                val temGeracao = _resumoLivros.value.any {
                    it.estado == EstadoLivro.PREPARANDO || it.estado == EstadoLivro.NA_FILA
                }
                val srvAtivo = _estadoServidor.value.ativo
                if (temGeracao) {
                    ignorarFalha { atualizarResumoLivrosInterno(nucleo) }
                }
                if (srvAtivo) {
                    ignorarFalha { atualizarPareamentoInterno(nucleo) }
                }
                delay(if (temGeracao) 1_000L else 1_500L)
            }
        }

        // Atualiza imediatamente sempre que uma frase termina de ser sintetizada.
        scope.launch {
            inicializacaoConcluida.await()
            val nucleo = runCatching { nucleoPronto.await() }.getOrNull() ?: return@launch
            eventoFraseGerada.collect {
                ignorarFalha { atualizarResumoLivrosInterno(nucleo) }
            }
        }
    }

    suspend fun aguardarPronto() {
        inicializacaoConcluida.await()
    }

    suspend fun obterNucleo(): NucleoInstancia = nucleoPronto.await()

    fun definirLivroAberto(livroId: String?) {
        _livroAbertoId.value = livroId
    }

    fun estaAguardandoCarregador(livroId: String): Boolean =
        livroId in _livrosAguardandoCarregador.value

    suspend fun retomarPendentesAoAbrir() = withContext(Dispatchers.IO) {
        aguardarPronto()
        val nucleo = obterNucleo()
        energiaMutex.withLock {
            _estaCarregandoEnergia.value = consultarCarregandoAgora()
            retomarPendentesInterno(nucleo)
            atualizarResumoLivrosInterno(nucleo)
        }
    }

    suspend fun atualizarResumoLivros() = withContext(Dispatchers.IO) {
        val nucleo = obterNucleo()
        atualizarResumoLivrosInterno(nucleo)
    }

    suspend fun importarUri(uri: Uri): LivroMeta = withContext(Dispatchers.IO) {
        val nucleo = obterNucleo()
        val vozPadrao = preferencias.lerVozPadrao()
        try {
            val meta = ImportadorAndroid.importarDeUri(appContext, uri, nucleo.biblioteca, vozPadrao)
            LogTeste.livroImportado(appContext, meta)
            atualizarResumoLivrosInterno(nucleo)
            meta
        } catch (e: Throwable) {
            LogTeste.erroImportacao(appContext, e.message ?: e::class.java.simpleName)
            throw e
        }
    }

    suspend fun importarExternalFilesDir(nomeArquivo: String): LivroMeta = withContext(Dispatchers.IO) {
        val nucleo = obterNucleo()
        val vozPadrao = preferencias.lerVozPadrao()
        try {
            val meta = ImportadorAndroid.importarDeExternalFilesDir(appContext, nomeArquivo, nucleo.biblioteca, vozPadrao)
            LogTeste.livroImportado(appContext, meta)
            atualizarResumoLivrosInterno(nucleo)
            meta
        } catch (e: Throwable) {
            LogTeste.erroImportacao(appContext, e.message ?: e::class.java.simpleName)
            throw e
        }
    }

    /**
     * Inicia ou retoma a preparação de [livroId]. Se "só gerar carregando" estiver ativo e o
     * aparelho não estiver carregando, agenda em `livrosAguardandoCarregador` e devolve `null`.
     */
    suspend fun prepararLivro(livroId: String): StatusGeracao? = withContext(Dispatchers.IO) {
        val nucleo = obterNucleo()
        energiaMutex.withLock {
            val carregando = consultarCarregandoAgora()
            _estaCarregandoEnergia.value = carregando
            if (_soGerarCarregando.value && !carregando) {
                val atuais = _livrosAguardandoCarregador.value + livroId
                _livrosAguardandoCarregador.value = atuais
                preferencias.salvarLivrosAguardandoCarregador(atuais)
                atualizarResumoLivrosInterno(nucleo)
                return@withLock null
            }

            if (livroId in _livrosAguardandoCarregador.value) {
                val novos = _livrosAguardandoCarregador.value - livroId
                _livrosAguardandoCarregador.value = novos
                preferencias.salvarLivrosAguardandoCarregador(novos)
            }

            val st = nucleo.gerador.preparar(livroId)
            registrarLogGeracaoSeMudou(st)
            atualizarResumoLivrosInterno(nucleo)
            if (st.estado == EstadoLivro.PREPARANDO || st.estado == EstadoLivro.NA_FILA) {
                ServicoNarrador.garantirAtivo(appContext)
            }
            st
        }
    }

    suspend fun pausarLivro(livroId: String): StatusGeracao? = withContext(Dispatchers.IO) {
        val nucleo = obterNucleo()
        energiaMutex.withLock {
            if (livroId in _livrosAguardandoCarregador.value) {
                val novos = _livrosAguardandoCarregador.value - livroId
                _livrosAguardandoCarregador.value = novos
                preferencias.salvarLivrosAguardandoCarregador(novos)
            }
            val st = runCatching { nucleo.gerador.pausar(livroId) }.getOrNull()
            if (st != null) registrarLogGeracaoSeMudou(st)
            atualizarResumoLivrosInterno(nucleo)
            st
        }
    }

    suspend fun excluirLivro(livroId: String) = withContext(Dispatchers.IO) {
        val nucleo = obterNucleo()
        tocador.pararSeLivro(livroId)

        energiaMutex.withLock {
            if (livroId in _livrosAguardandoCarregador.value) {
                val novos = _livrosAguardandoCarregador.value - livroId
                _livrosAguardandoCarregador.value = novos
                preferencias.salvarLivrosAguardandoCarregador(novos)
            }
        }

        val meta = nucleo.biblioteca.obterLivro(livroId)
        val vozes = VOZES_KOKORO.map { it.id }.toMutableSet()
        if (meta != null) vozes.add(meta.vozAtiva)
        for (voz in vozes) {
            ignorarFalha { nucleo.gerador.apagarAudio(livroId, voz) }
        }
        ultimoLogGeracao.remove(livroId)
        nucleo.biblioteca.excluirLivro(livroId)
        if (_livroAbertoId.value == livroId) {
            _livroAbertoId.value = null
        }
        atualizarResumoLivrosInterno(nucleo)
    }

    suspend fun alterarVozLivro(livroId: String, vozId: String): LivroMeta = withContext(Dispatchers.IO) {
        val nucleo = obterNucleo()
        val vozCanon = MotorKokoro.normalizarVozId(vozId)
        val metaAntes = nucleo.biblioteca.obterLivro(livroId)
            ?: throw NoSuchElementException("Livro não encontrado: $livroId")

        if (metaAntes.vozAtiva != vozCanon) {
            if (tocador.estado.value.livroId == livroId && tocador.estado.value.ativo) {
                tocador.pausar("Voz alterada")
            }
            ignorarFalha { nucleo.gerador.pausar(livroId, metaAntes.vozAtiva) }
        }

        val novoMeta = nucleo.biblioteca.alterarVozAtiva(livroId, vozCanon)
        preferencias.salvarVozPadrao(vozCanon)
        ultimoLogGeracao.remove(livroId)
        atualizarResumoLivrosInterno(nucleo)
        novoMeta
    }

    suspend fun temGeracaoAtiva(): Boolean = withContext(Dispatchers.IO) {
        val nucleo = obterNucleo()
        nucleo.gerador.obterResumoLivros().any {
            it.estado == EstadoLivro.PREPARANDO || it.estado == EstadoLivro.NA_FILA
        }
    }

    /**
     * Gera (ou reutiliza em cache) um pequeno arquivo `.ogg` de amostra da voz [vozId].
     * Nunca compete com a fila de geração nem executa o motor em paralelo com ela: se houver
     * livro em preparo ou na fila e não existir cache ainda, devolve erro amigável.
     */
    suspend fun gerarOuObterAmostraVoz(vozId: String): File = withContext(Dispatchers.IO) {
        val vozCanon = MotorKokoro.normalizarVozId(vozId)
        val nomeVoz = VOZES_KOKORO.firstOrNull { it.id == vozCanon }?.nome ?: vozCanon
        val chaveArquivo = vozCanon.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        val pastaCache = File(appContext.cacheDir, "amostras").apply { mkdirs() }
        val destino = File(pastaCache, "$chaveArquivo.ogg")
        if (destino.isFile && destino.length() > 0L) {
            return@withContext destino
        }

        amostraMutex.withLock {
            if (destino.isFile && destino.length() > 0L) {
                return@withLock destino
            }
            val nucleo = obterNucleo()
            val gerandoAgora = nucleo.gerador.obterResumoLivros().any {
                it.estado == EstadoLivro.PREPARANDO || it.estado == EstadoLivro.NA_FILA
            }
            if (gerandoAgora) {
                throw IllegalStateException("Pause o preparo do livro para gerar uma amostra de voz.")
            }

            val frase = "Olá! Esta é uma amostra da voz $nomeVoz em português."
            val pcm = nucleo.motor.sintetizar(vozCanon, frase)
            nucleo.codificador.codificar(pcm, destino.toPath())
            if (!destino.isFile || destino.length() <= 0L) {
                throw IllegalStateException("Amostra gerada vazia.")
            }
            destino
        }
    }

    suspend fun obterDetalhesLivro(livroId: String): DetalhesLivro? = withContext(Dispatchers.IO) {
        val nucleo = obterNucleo()
        val meta = nucleo.biblioteca.obterLivro(livroId) ?: return@withContext null
        val capitulos = nucleo.biblioteca.obterCapitulos(livroId) ?: return@withContext null
        val posicao = nucleo.biblioteca.obterPosicao(livroId) ?: PosicaoLeitura()
        val status = nucleo.gerador.obterStatus(livroId, meta.vozAtiva)
        DetalhesLivro(
            meta = meta,
            capitulos = capitulos,
            posicao = posicao,
            status = status,
        )
    }

    suspend fun obterStatusLivro(livroId: String, vozId: String? = null): StatusGeracao? =
        withContext(Dispatchers.IO) {
            val nucleo = obterNucleo()
            runCatching { nucleo.gerador.obterStatus(livroId, vozId) }.getOrNull()
        }

    suspend fun registrarPosicaoLocal(
        livroId: String,
        capitulo: Int,
        frase: Int,
        tocando: Boolean,
    ): PosicaoLeitura = withContext(Dispatchers.IO) {
        val nucleo = obterNucleo()
        val pos = nucleo.gerador.registrarPosicao(livroId, capitulo, frase, tocando = tocando)
        val st = runCatching { nucleo.gerador.obterStatus(livroId) }.getOrNull()
        if (st != null && (st.estado == EstadoLivro.PREPARANDO || st.estado == EstadoLivro.NA_FILA)) {
            val carregando = consultarCarregandoAgora()
            if (_soGerarCarregando.value && !carregando) {
                nucleo.gerador.pausar(livroId)
                val atuais = _livrosAguardandoCarregador.value + livroId
                _livrosAguardandoCarregador.value = atuais
                preferencias.salvarLivrosAguardandoCarregador(atuais)
            } else {
                ServicoNarrador.garantirAtivo(appContext)
            }
        }
        atualizarResumoLivrosInterno(nucleo)
        pos
    }

    suspend fun definirSoGerarCarregando(ativo: Boolean) = withContext(Dispatchers.IO) {
        val nucleo = obterNucleo()
        energiaMutex.withLock {
            _soGerarCarregando.value = ativo
            preferencias.salvarSoGerarCarregando(ativo)
            val carregando = consultarCarregandoAgora()
            _estaCarregandoEnergia.value = carregando

            if (ativo && !carregando) {
                pausarAtivosPorFaltaDeCarregador(nucleo)
            } else if (!ativo || carregando) {
                retomarAguardandoCarregador(nucleo)
            }
            atualizarResumoLivrosInterno(nucleo)
        }
    }

    suspend fun ligarServidor(loopback: Boolean = false): EstadoServidor = withContext(Dispatchers.IO) {
        val nucleo = obterNucleo()
        servidorMutex.withLock {
            val atual = _estadoServidor.value
            if (atual.ativo && atual.loopback == loopback && servidorAtual?.ativo == true) {
                return@withLock atual
            }
            desligarServidorSemLock()

            val host = if (loopback) {
                "127.0.0.1"
            } else {
                RedeLocal.obterIpLocalWifiOuEthernet(appContext)
            }
            if (host == null) {
                val msg = "Conecte-se a uma rede Wi-Fi ou Ethernet para ligar o servidor da TV."
                val erroEstado = EstadoServidor(ativo = false, erro = msg)
                _estadoServidor.value = erroEstado
                LogTeste.servidorErro(appContext, msg)
                return@withLock erroEstado
            }

            try {
                val tls = CertificadoTls.obterOuCriarContexto()
                val srv = ServidorProtocolo(
                    biblioteca = nucleo.biblioteca,
                    gerador = nucleo.gerador,
                    pareamento = nucleo.pareamento,
                    sslContext = tls.sslContext,
                    host = host,
                    portaInicial = PORTA_PROTOCOLO_PADRAO,
                    aoTvTocar = { livroId -> aoTvInformarTocando(livroId) },
                )
                val porta = srv.iniciar()
                servidorAtual = srv

                val novoEstado = EstadoServidor(
                    ativo = true,
                    host = host,
                    porta = porta,
                    loopback = loopback,
                    nsdAtivo = false,
                    impressaoSha256 = tls.impressaoSha256,
                    erro = null,
                )
                _estadoServidor.value = novoEstado

                if (!loopback) {
                    anunciadorNsd.registrar(porta) { registrado ->
                        _estadoServidor.update { st ->
                            if (st.ativo && st.porta == porta) st.copy(nsdAtivo = registrado) else st
                        }
                    }
                }

                ServicoNarrador.garantirAtivo(appContext)
                atualizarPareamentoInterno(nucleo)
                LogTeste.servidorAtivo(appContext, host, porta, loopback)
                _estadoServidor.value
            } catch (e: Throwable) {
                val detalhe = e.message ?: e::class.java.simpleName
                Log.e(TAG, "Erro ao iniciar servidor TV: $detalhe", e)
                val erroEstado = EstadoServidor(ativo = false, erro = "Erro ao iniciar servidor: $detalhe")
                _estadoServidor.value = erroEstado
                LogTeste.servidorErro(appContext, detalhe)
                erroEstado
            }
        }
    }

    suspend fun desligarServidor() = withContext(Dispatchers.IO) {
        servidorMutex.withLock {
            desligarServidorSemLock()
        }
    }

    suspend fun aprovarCodigoPareamento(codigo: String): ResultadoAprovacao = withContext(Dispatchers.IO) {
        val nucleo = obterNucleo()
        val res = nucleo.pareamento.aprovarCodigo(codigo)
        LogTeste.pareamento(appContext, res)
        atualizarPareamentoInterno(nucleo)
        res
    }

    suspend fun recusarPedidoPareamento(pedidoId: String): Boolean = withContext(Dispatchers.IO) {
        val nucleo = obterNucleo()
        val ok = nucleo.pareamento.recusarPedido(pedidoId)
        atualizarPareamentoInterno(nucleo)
        ok
    }

    suspend fun revogarDispositivo(id: String): Boolean = withContext(Dispatchers.IO) {
        val nucleo = obterNucleo()
        val ok = nucleo.pareamento.revogarDispositivo(id)
        atualizarPareamentoInterno(nucleo)
        ok
    }

    suspend fun atualizarEstadoPareamento() = withContext(Dispatchers.IO) {
        val nucleo = obterNucleo()
        atualizarPareamentoInterno(nucleo)
    }

    suspend fun registrarVelocidadeMedida(audioPorSeg: Double) = withContext(Dispatchers.IO) {
        if (!audioPorSeg.isFinite() || audioPorSeg <= 0.0) return@withContext
        val nucleo = obterNucleo()
        nucleo.gerador.definirVelocidadeMedida(audioPorSeg)
        preferencias.salvarUltimaVelocidadeAudioPorSeg(audioPorSeg)
        atualizarResumoLivrosInterno(nucleo)
    }

    private fun desligarServidorSemLock() {
        val estavaAtivo = _estadoServidor.value.ativo || servidorAtual != null
        anunciadorNsd.cancelar()
        ignorarFalha { servidorAtual?.parar() }
        servidorAtual = null
        _estadoServidor.value = EstadoServidor(ativo = false)
        if (estavaAtivo) {
            LogTeste.servidorParado(appContext)
        }
    }

    private fun aoTvInformarTocando(livroId: String) {
        tocador.pausarPorTv(livroId)
        _eventoPosicaoTv.tryEmit(livroId)
        scope.launch {
            val nucleo = runCatching { obterNucleo() }.getOrNull() ?: return@launch
            atualizarResumoLivrosInterno(nucleo)
        }
    }

    private suspend fun aoMudarEstadoEnergia(conectado: Boolean) {
        aguardarPronto()
        val nucleo = runCatching { obterNucleo() }.getOrNull() ?: return
        energiaMutex.withLock {
            _estaCarregandoEnergia.value = conectado
            if (_soGerarCarregando.value) {
                if (conectado) {
                    retomarAguardandoCarregador(nucleo)
                } else {
                    pausarAtivosPorFaltaDeCarregador(nucleo)
                }
                atualizarResumoLivrosInterno(nucleo)
            }
        }
    }

    private fun retomarPendentesInterno(nucleo: NucleoInstancia) {
        val idsExistentes = nucleo.biblioteca.listarLivros().map { it.id }.toSet()
        val aguardandoLimpos = _livrosAguardandoCarregador.value.filter { it in idsExistentes }.toSet()
        if (aguardandoLimpos != _livrosAguardandoCarregador.value) {
            _livrosAguardandoCarregador.value = aguardandoLimpos
            preferencias.salvarLivrosAguardandoCarregador(aguardandoLimpos)
        }

        val podeGerar = !_soGerarCarregando.value || _estaCarregandoEnergia.value
        if (podeGerar) {
            retomarAguardandoCarregador(nucleo)
            val pendentes = nucleo.gerador.obterResumoLivros().filter {
                it.estado == EstadoLivro.PREPARANDO || it.estado == EstadoLivro.NA_FILA
            }
            if (pendentes.isNotEmpty()) {
                nucleo.gerador.iniciar()
                ServicoNarrador.garantirAtivo(appContext)
            }
        } else {
            pausarAtivosPorFaltaDeCarregador(nucleo)
        }
    }

    private fun pausarAtivosPorFaltaDeCarregador(nucleo: NucleoInstancia) {
        val ativos = nucleo.gerador.obterResumoLivros().filter {
            it.estado == EstadoLivro.PREPARANDO || it.estado == EstadoLivro.NA_FILA
        }
        if (ativos.isEmpty()) return
        val novosAguardando = _livrosAguardandoCarregador.value.toMutableSet()
        for (livro in ativos) {
            ignorarFalha { nucleo.gerador.pausar(livro.id) }
            novosAguardando.add(livro.id)
        }
        _livrosAguardandoCarregador.value = novosAguardando
        preferencias.salvarLivrosAguardandoCarregador(novosAguardando)
    }

    private fun retomarAguardandoCarregador(nucleo: NucleoInstancia) {
        val aguardando = _livrosAguardandoCarregador.value
        if (aguardando.isEmpty()) return
        val idsExistentes = nucleo.biblioteca.listarLivros().map { it.id }.toSet()
        var iniciouAlgum = false
        for (id in aguardando) {
            if (id !in idsExistentes) continue
            val st = runCatching { nucleo.gerador.preparar(id) }.getOrNull()
            if (st != null && (st.estado == EstadoLivro.PREPARANDO || st.estado == EstadoLivro.NA_FILA)) {
                iniciouAlgum = true
            }
        }
        _livrosAguardandoCarregador.value = emptySet()
        preferencias.salvarLivrosAguardandoCarregador(emptySet())
        if (iniciouAlgum) {
            ServicoNarrador.garantirAtivo(appContext)
        }
    }

    private fun atualizarResumoLivrosInterno(nucleo: NucleoInstancia) {
        val livros = nucleo.biblioteca.listarLivros()
        val resumos = livros.map { meta ->
            val st = nucleo.gerador.obterStatus(meta.id, meta.vozAtiva)
            registrarLogGeracaoSeMudou(st)
            st.velocidadeAudioPorSeg?.let { vel ->
                if (vel.isFinite() && vel > 0.0) {
                    preferencias.salvarUltimaVelocidadeAudioPorSeg(vel)
                }
            }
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
        _resumoLivros.value = resumos
    }

    private fun registrarLogGeracaoSeMudou(status: StatusGeracao) {
        val chave = Triple(status.estado, status.porcentagem, status.pronto)
        val anterior = ultimoLogGeracao.put(status.livroId, chave)
        if (anterior != chave) {
            LogTeste.geracao(appContext, status)
        }
    }

    private fun atualizarPareamentoInterno(nucleo: NucleoInstancia) {
        _pendentesPareamento.value = nucleo.pareamento.listarPendentes()
        _dispositivosPareados.value = nucleo.pareamento.listarDispositivos()
    }

    private fun consultarCarregandoAgora(): Boolean {
        val intent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return false
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        if (plugged != 0) return true
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        return status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
    }

    companion object {
        private const val TAG = "NarradorApp"
    }
}

internal inline fun ignorarFalha(bloco: () -> Unit) {
    try {
        bloco()
    } catch (e: Throwable) {
        // Melhor esforço, mas a falha fica registrada.
        android.util.Log.w("Narrador", "falha ignorada", e)
    }
}
