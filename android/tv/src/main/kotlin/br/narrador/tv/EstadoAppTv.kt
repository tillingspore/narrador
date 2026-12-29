package br.narrador.tv

import android.content.Context
import br.narrador.cliente.CertificadoDivergenteException
import br.narrador.cliente.ClienteProtocoloTv
import br.narrador.cliente.EstadoTv
import br.narrador.cliente.FraseTocada
import br.narrador.cliente.IndiceCapituloTv
import br.narrador.cliente.LivroTv
import br.narrador.cliente.ManifestoCapituloTv
import br.narrador.cliente.NaoAutorizadoException
import br.narrador.cliente.OuvinteTocadorTv
import br.narrador.cliente.PORTA_PROTOCOLO_PADRAO
import br.narrador.cliente.PosicaoConfirmada
import br.narrador.cliente.TocadorTv
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

enum class TelaTv {
    CONECTAR,
    BIBLIOTECA,
    LEITOR,
}

data class UiEstadoTv(
    val tela: TelaTv = TelaTv.CONECTAR,
    val hostDigitado: String = "",
    val portaDigitada: String = PORTA_PROTOCOLO_PADRAO.toString(),
    val servidoresNsd: List<ServidorDescoberto> = emptyList(),
    val conectando: Boolean = false,
    val pareando: Boolean = false,
    val codigoPareamento: String? = null,
    val mensagemConexao: String? = null,
    val erroConexao: String? = null,
    val estadoPareado: EstadoTv? = null,
    val livros: List<LivroTv> = emptyList(),
    val carregandoLivros: Boolean = false,
    val erroBiblioteca: String? = null,
    // Estado do leitor
    val livroAtual: LivroTv? = null,
    val capituloAtual: Int = 0,
    val fraseAtual: Int = 0,
    val tituloCapitulo: String = "",
    val indiceCapitulos: List<IndiceCapituloTv> = emptyList(),
    val frasesCapitulo: List<String> = emptyList(),
    val tocando: Boolean = false,
    val pausado: Boolean = false,
    val preparando: Boolean = false,
    val precisaPrepararNoTelefone: Boolean = false,
    val semConexao: Boolean = false,
    val erroLeitor: String? = null,
)

class EstadoAppTv(context: Context) {

    private val appContext = context.applicationContext
    private val arquivoEstado = File(appContext.filesDir, "estado_tv.json")
    private val pastaCacheAudio = File(appContext.cacheDir, "audio_tv")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _ui = MutableStateFlow(UiEstadoTv())
    val ui: StateFlow<UiEstadoTv> = _ui.asStateFlow()

    private val reprodutor = ReprodutorExoPlayer(appContext)
    private val descobertaNsd = DescobertaNsd(appContext) { lista ->
        _ui.update { it.copy(servidoresNsd = lista) }
    }

    @Volatile
    private var estadoSalvo: EstadoTv? = null

    @Volatile
    private var tocadorAtivo: TocadorTv? = null
    private var threadTocador: Thread? = null
    private var jobPareamento: Job? = null
    private var ultimaVerificacaoEstadoMs = 0L
    private val inicializado = AtomicBoolean(false)

    fun inicializar(hostExtra: String?, portaExtra: Int?) {
        if (!inicializado.compareAndSet(false, true)) return

        limparCacheAudio()
        if (BuildConfig.DEBUG) {
            if (!hostExtra.isNullOrBlank()) {
                _ui.update { it.copy(hostDigitado = hostExtra) }
                LogTv.info("Host preenchido por extra de depuração: $hostExtra")
            }
            if (portaExtra != null && portaExtra > 0) {
                _ui.update { it.copy(portaDigitada = portaExtra.toString()) }
                LogTv.info("Porta preenchida por extra de depuração: $portaExtra")
            }
        }

        descobertaNsd.iniciar()

        val salvo = EstadoTv.carregar(arquivoEstado)
        if (salvo != null) {
            estadoSalvo = salvo
            // Pareamentos anteriores à lista de servidores entram nela já na abertura.
            salvarEstado(salvo)
            _ui.update {
                it.copy(
                    estadoPareado = salvo,
                    hostDigitado = if (it.hostDigitado.isBlank()) salvo.host else it.hostDigitado,
                    portaDigitada = if (portaExtra != null && portaExtra > 0) portaExtra.toString() else salvo.porta.toString(),
                    mensagemConexao = "Reconectando ao telefone...",
                )
            }
            reconectarComRedescoberta(salvo)
        }
    }

    fun atualizarHost(host: String) {
        _ui.update { it.copy(hostDigitado = host, erroConexao = null) }
    }

    fun atualizarPorta(porta: String) {
        _ui.update { it.copy(portaDigitada = porta.filter { ch -> ch.isDigit() }, erroConexao = null) }
    }

    fun selecionarServidorNsd(servidor: ServidorDescoberto) {
        _ui.update {
            it.copy(
                hostDigitado = servidor.host,
                portaDigitada = servidor.porta.toString(),
                erroConexao = null,
            )
        }
        conectarOuParear(servidor.host, servidor.porta)
    }

    fun conectarOuParearManual() {
        val host = _ui.value.hostDigitado.trim()
        val porta = _ui.value.portaDigitada.trim().toIntOrNull() ?: PORTA_PROTOCOLO_PADRAO
        if (host.isEmpty()) {
            _ui.update { it.copy(erroConexao = "Informe o endereço IP do telefone ou do PC.") }
            return
        }
        if (porta !in 1..65535) {
            _ui.update { it.copy(erroConexao = "Porta inválida (use 1 a 65535).") }
            return
        }
        conectarOuParear(host, porta)
    }

    /**
     * Entra em um servidor já pareado (reconhecido pelo certificado) ou inicia o pareamento.
     * Assim a TV guarda o telefone e o PC ao mesmo tempo.
     */
    private fun conectarOuParear(host: String, porta: Int) {
        cancelarPareamento()
        _ui.update { it.copy(conectando = true, erroConexao = null, mensagemConexao = "Conectando...") }
        jobPareamento = scope.launch {
            for (conhecido in servidoresConhecidos()) {
                val tentativa = conhecido.copy(host = host, porta = porta)
                try {
                    val livros = novoCliente(tentativa).use { it.listarLivros() }
                    estadoSalvo = tentativa
                    salvarEstado(tentativa)
                    _ui.update {
                        it.copy(
                            conectando = false,
                            estadoPareado = tentativa,
                            mensagemConexao = null,
                            erroConexao = null,
                            livros = livros,
                            erroBiblioteca = null,
                            tela = TelaTv.BIBLIOTECA,
                        )
                    }
                    return@launch
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: CertificadoDivergenteException) {
                    // É outro servidor: tenta a próxima chave.
                } catch (e: NaoAutorizadoException) {
                    esquecer(conhecido)
                } catch (e: Exception) {
                    LogTv.aviso("Falha ao conectar em $host:$porta: ${e.message}")
                    _ui.update {
                        it.copy(conectando = false, mensagemConexao = null, erroConexao = "Não foi possível conectar a $host.")
                    }
                    return@launch
                }
            }
            _ui.update { it.copy(conectando = false) }
            iniciarPareamento(host, porta)
        }
    }

    /** Volta à tela de conexão sem perder os pareamentos já feitos. */
    fun trocarServidor() {
        estadoSalvo?.let(::salvarEstado)
        pararLeitor()
        cancelarPareamento()
        estadoSalvo = null
        _ui.update {
            it.copy(
                tela = TelaTv.CONECTAR,
                estadoPareado = null,
                livros = emptyList(),
                livroAtual = null,
                erroConexao = null,
                mensagemConexao = null,
                erroBiblioteca = null,
                erroLeitor = null,
            )
        }
    }

    private fun arquivoDoServidor(st: EstadoTv) =
        java.io.File(arquivoEstado.parentFile, "servidor-${st.impressaoCertSha256.filter { it.isLetterOrDigit() }.take(16)}.json")

    private fun servidoresConhecidos(): List<EstadoTv> =
        arquivoEstado.parentFile?.listFiles { f -> f.name.startsWith("servidor-") && f.name.endsWith(".json") }
            .orEmpty()
            .mapNotNull { EstadoTv.carregar(it) }

    private fun esquecer(st: EstadoTv) {
        arquivoDoServidor(st).delete()
    }

    fun iniciarPareamento(host: String, porta: Int) {
        cancelarPareamento()
        val codigo = "%06d".format(SecureRandom().nextInt(1_000_000))
        LogTv.info("Iniciando pareamento com $host:$porta, código=$codigo")
        _ui.update {
            it.copy(
                pareando = true,
                conectando = false,
                codigoPareamento = codigo,
                erroConexao = null,
                mensagemConexao = "Digite este código no telefone ou no PC.",
            )
        }
        jobPareamento = scope.launch {
            try {
                ClienteProtocoloTv(host = host, porta = porta).use { cli ->
                    val novoEstado = cli.parear(
                        nome = "TV",
                        codigo = codigo,
                        aoMostrarCodigo = { cod ->
                            LogTv.info("Código exibido na TV: $cod")
                        },
                        intervaloConsultaMs = 2_000L,
                    )
                    estadoSalvo = novoEstado
                    salvarEstado(novoEstado)
                    LogTv.info("Pareamento concluído com $host:$porta")
                    _ui.update {
                        it.copy(
                            estadoPareado = novoEstado,
                            pareando = false,
                            codigoPareamento = null,
                            mensagemConexao = null,
                            erroConexao = null,
                            tela = TelaTv.BIBLIOTECA,
                        )
                    }
                    carregarLivros()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                LogTv.erro("Erro no pareamento com $host:$porta", e)
                _ui.update {
                    it.copy(
                        pareando = false,
                        codigoPareamento = null,
                        mensagemConexao = null,
                        erroConexao = e.message ?: "Falha no pareamento.",
                    )
                }
            }
        }
    }

    fun cancelarPareamento() {
        jobPareamento?.cancel()
        jobPareamento = null
        _ui.update {
            it.copy(
                pareando = false,
                codigoPareamento = null,
                mensagemConexao = null,
            )
        }
    }

    fun desparear(mensagem: String? = null) {
        pararLeitor()
        cancelarPareamento()
        (estadoSalvo ?: EstadoTv.carregar(arquivoEstado))?.let(::esquecer)
        estadoSalvo = null
        runCatching {
            if (arquivoEstado.exists() && !arquivoEstado.delete()) {
                LogTv.aviso("Não foi possível apagar ${arquivoEstado.absolutePath}")
            }
        }.onFailure {
            LogTv.erro("Erro ao apagar estado salvo da TV", it)
        }
        _ui.update {
            it.copy(
                tela = TelaTv.CONECTAR,
                estadoPareado = null,
                livros = emptyList(),
                livroAtual = null,
                conectando = false,
                pareando = false,
                codigoPareamento = null,
                mensagemConexao = null,
                erroConexao = mensagem,
                erroBiblioteca = null,
                erroLeitor = null,
            )
        }
    }

    fun reconectarComRedescoberta(base: EstadoTv, usarDireto: Boolean = false) {
        if (_ui.value.conectando) return
        _ui.update { it.copy(conectando = true, erroConexao = null, mensagemConexao = "Reconectando ao telefone...") }
        scope.launch {
            val candidatos = linkedSetOf<Pair<String, Int>>()
            if (!usarDireto) {
                // Tenta redescobrir por NSD primeiro (IP/porta do telefone podem mudar).
                val achados = _ui.value.servidoresNsd
                if (achados.isEmpty()) {
                    // Breve espera para dar tempo à descoberta mDNS.
                    for (i in 0 until 6) {
                        if (_ui.value.servidoresNsd.isNotEmpty()) break
                        kotlinx.coroutines.delay(500L)
                    }
                }
                for (s in _ui.value.servidoresNsd) {
                    candidatos.add(s.host to s.porta)
                }
            }
            candidatos.add(base.host to base.porta)

            var ultimoErro: Exception? = null
            for ((host, porta) in candidatos) {
                try {
                    LogTv.info("Tentando conectar em $host:$porta")
                    val livros = ClienteProtocoloTv(
                        host = host,
                        porta = porta,
                        chave = base.chave,
                        impressaoCertEsperada = base.impressaoCertSha256,
                    ).use { it.listarLivros() }

                    val atualizado = base.copy(host = host, porta = porta)
                    estadoSalvo = atualizado
                    salvarEstado(atualizado)
                    LogTv.info("Conectado a $host:$porta (${livros.size} livro(s))")
                    _ui.update {
                        it.copy(
                            conectando = false,
                            estadoPareado = atualizado,
                            hostDigitado = host,
                            portaDigitada = porta.toString(),
                            mensagemConexao = null,
                            erroConexao = null,
                            livros = livros,
                            erroBiblioteca = null,
                            tela = TelaTv.BIBLIOTECA,
                        )
                    }
                    return@launch
                } catch (e: NaoAutorizadoException) {
                    LogTv.erro("TV revogada (401) ao conectar em $host:$porta", e)
                    desparear("Esta TV foi revogada no telefone. Pareie novamente.")
                    return@launch
                } catch (e: CertificadoDivergenteException) {
                    // Não ignora pinning: se o certificado não bate, pode ser outro telefone na rede.
                    LogTv.aviso("Certificado diferente em $host:$porta: ${e.message}")
                    ultimoErro = e
                } catch (e: Exception) {
                    LogTv.aviso("Falha ao conectar em $host:$porta: ${e.message}")
                    ultimoErro = e
                }
            }

            LogTv.erro("Não foi possível reconectar ao telefone.", ultimoErro)
            val msg = when (ultimoErro) {
                is CertificadoDivergenteException ->
                    "O certificado do telefone mudou. Despareie e pareie novamente se trocou de aparelho."
                else ->
                    "Não foi possível conectar. Confira se o telefone ou o PC está ligado, ou escolha outro abaixo."
            }
            _ui.update {
                it.copy(
                    conectando = false,
                    mensagemConexao = null,
                    erroConexao = msg,
                )
            }
        }
    }

    fun carregarLivros() {
        val st = estadoSalvo ?: return
        _ui.update { it.copy(carregandoLivros = true, erroBiblioteca = null) }
        scope.launch {
            try {
                val livros = novoCliente(st).use { it.listarLivros() }
                LogTv.info("Biblioteca carregada: ${livros.size} livro(s)")
                _ui.update {
                    it.copy(
                        livros = livros,
                        carregandoLivros = false,
                        erroBiblioteca = null,
                    )
                }
            } catch (e: NaoAutorizadoException) {
                LogTv.erro("TV revogada (401) ao listar livros", e)
                desparear("Esta TV foi revogada no telefone. Pareie novamente.")
            } catch (e: Exception) {
                LogTv.erro("Erro ao listar livros", e)
                _ui.update {
                    it.copy(
                        carregandoLivros = false,
                        erroBiblioteca = "Erro ao carregar biblioteca: ${e.message}",
                    )
                }
            }
        }
    }

    fun abrirLivro(livro: LivroTv) {
        pararLeitor()
        val precisaPreparar = !livro.pronto && livro.estado != "preparando"
        _ui.update {
            it.copy(
                tela = TelaTv.LEITOR,
                livroAtual = livro,
                capituloAtual = 0,
                fraseAtual = 0,
                tituloCapitulo = "",
                indiceCapitulos = emptyList(),
                frasesCapitulo = emptyList(),
                tocando = false,
                pausado = false,
                preparando = !livro.pronto && !precisaPreparar,
                precisaPrepararNoTelefone = precisaPreparar,
                semConexao = false,
                erroLeitor = null,
            )
        }
        iniciarTocador(livro)
    }

    fun voltarParaBiblioteca() {
        pararLeitor()
        _ui.update {
            it.copy(
                tela = TelaTv.BIBLIOTECA,
                livroAtual = null,
                tocando = false,
                pausado = false,
                preparando = false,
                precisaPrepararNoTelefone = false,
                erroLeitor = null,
            )
        }
        carregarLivros()
    }

    /** No fim do livro o tocador se encerra; um comando depois disso precisa de um novo. */
    private fun reabrirSeEncerrado(): Boolean {
        if (threadTocador?.isAlive == true) return false
        val livro = _ui.value.livroAtual ?: return false
        iniciarTocador(livro)
        return true
    }

    fun alternarTocarPausar() {
        if (reabrirSeEncerrado()) return
        val t = tocadorAtivo ?: return
        val agoraPausado = t.alternarPausa()
        _ui.update { it.copy(pausado = agoraPausado, tocando = !agoraPausado) }
    }

    fun pausarAoSair() {
        val t = tocadorAtivo ?: return
        if (!t.estaPausado) {
            t.pausar()
        }
        _ui.update { it.copy(pausado = true, tocando = false) }
        val st = estadoSalvo ?: return
        val livro = _ui.value.livroAtual ?: return
        val cap = _ui.value.capituloAtual
        val frase = _ui.value.fraseAtual
        scope.launch {
            runCatching {
                novoCliente(st).use { cli ->
                    cli.enviarPosicao(livro.id, cap, frase, tocando = false)
                }
            }.onFailure {
                LogTv.aviso("Falha ao enviar pausa em onStop: ${it.message}")
            }
        }
    }

    fun fraseAnterior() {
        reabrirSeEncerrado()
        tocadorAtivo?.fraseAnterior()
    }

    fun proximaFrase() {
        reabrirSeEncerrado()
        tocadorAtivo?.proximaFrase()
    }

    fun saltarCapitulo(capitulo: Int) {
        reabrirSeEncerrado()
        tocadorAtivo?.saltarCapitulo(capitulo)
    }

    fun definirTocandoPorTecla(tocar: Boolean) {
        val t = tocadorAtivo ?: return
        if (tocar) {
            t.continuar()
            _ui.update { it.copy(pausado = false, tocando = true) }
        } else {
            t.pausar()
            _ui.update { it.copy(pausado = true, tocando = false) }
        }
    }

    private fun iniciarTocador(livro: LivroTv) {
        val st = estadoSalvo ?: return
        val ouvinte = object : OuvinteTocadorTv {
            private val manifestos = java.util.concurrent.ConcurrentHashMap<Int, ManifestoCapituloTv>()

            private fun mostrarCapitulo(capitulo: Int) {
                val manifesto = manifestos[capitulo] ?: return
                _ui.update { atual ->
                    atual.copy(
                        tituloCapitulo = manifesto.tituloCapitulo,
                        indiceCapitulos = manifesto.indiceCapitulos,
                        frasesCapitulo = manifesto.frases.map { f -> f.texto },
                    )
                }
            }

            override fun aoManifestoCarregado(manifesto: ManifestoCapituloTv) {
                manifestos[manifesto.capitulo] = manifesto
                if (manifesto.capitulo == _ui.value.capituloAtual || _ui.value.frasesCapitulo.isEmpty()) {
                    mostrarCapitulo(manifesto.capitulo)
                }
            }

            override fun aoIniciarFrase(frase: FraseTocada) {
                mostrarCapitulo(frase.capitulo)
                LogTv.info("Tocando cap=${frase.capitulo} frase=${frase.frase}: ${frase.texto.take(60)}")
                _ui.update {
                    it.copy(
                        capituloAtual = frase.capitulo,
                        fraseAtual = frase.frase,
                        tocando = true,
                        pausado = false,
                        preparando = false,
                        precisaPrepararNoTelefone = false,
                        semConexao = false,
                        erroLeitor = null,
                    )
                }
            }

            override fun aoPreparando(capitulo: Int, frase: Int) {
                mostrarCapitulo(capitulo)
                _ui.update {
                    it.copy(
                        capituloAtual = capitulo,
                        fraseAtual = frase,
                        tocando = false,
                        preparando = true,
                    )
                }
                verificarEstadoLivroNoTelefone(livro.id)
            }

            override fun aoPerderConexao(erro: Throwable, tentativaEmMs: Long) {
                LogTv.aviso("Conexão perdida (${erro.message}); tentando em ${tentativaEmMs}ms")
                _ui.update { it.copy(semConexao = true) }
            }

            override fun aoReconectar(adotouPosicaoTelefone: Boolean, capitulo: Int, frase: Int) {
                LogTv.info("Reconectado (adotouTelefone=$adotouPosicaoTelefone, cap=$capitulo, frase=$frase)")
                _ui.update {
                    it.copy(
                        semConexao = false,
                        capituloAtual = capitulo,
                        fraseAtual = frase,
                    )
                }
            }

            override fun aoMudarPausa(pausado: Boolean) {
                _ui.update { it.copy(pausado = pausado, tocando = !pausado) }
            }

            override fun aoNavegar(capitulo: Int, frase: Int) {
                mostrarCapitulo(capitulo)
                _ui.update {
                    it.copy(
                        capituloAtual = capitulo,
                        fraseAtual = frase,
                        erroLeitor = null,
                    )
                }
            }
        }

        val tocador = TocadorTv(
            clienteProvider = {
                val atual = estadoSalvo ?: st
                novoCliente(atual)
            },
            livroId = livro.id,
            pastaCache = pastaCacheAudio.toPath(),
            ultimaPosicaoConfirmadaInicial = st.ultimaPosicaoConfirmada,
            ouvinte = ouvinte,
            aoAtualizarConfirmada = { conf: PosicaoConfirmada ->
                val atual = estadoSalvo
                if (atual != null) {
                    val novo = atual.copy(ultimaPosicaoConfirmada = conf)
                    estadoSalvo = novo
                    salvarEstado(novo)
                }
            },
            reprodutor = reprodutor,
        )
        tocadorAtivo = tocador

        val thread = Thread({
            try {
                tocador.tocar()
                LogTv.info("Reprodução encerrada para ${livro.id}")
                _ui.update { it.copy(tocando = false) }
            } catch (e: NaoAutorizadoException) {
                LogTv.erro("TV revogada (401) durante reprodução", e)
                desparear("Esta TV foi revogada no telefone. Pareie novamente.")
            } catch (e: CertificadoDivergenteException) {
                LogTv.erro("Certificado alterado durante reprodução", e)
                _ui.update {
                    it.copy(
                        tocando = false,
                        erroLeitor = "Certificado do telefone mudou. Despareie e pareie novamente.",
                    )
                }
            } catch (e: Exception) {
                LogTv.erro("Erro na reprodução do livro ${livro.id}", e)
                _ui.update {
                    it.copy(
                        tocando = false,
                        erroLeitor = e.message ?: "Erro ao reproduzir o livro.",
                    )
                }
            } finally {
                tocador.fechar()
            }
        }, "NarradorTvTocador")
        thread.isDaemon = true
        threadTocador = thread
        thread.start()
    }

    private fun verificarEstadoLivroNoTelefone(livroId: String) {
        val agora = System.currentTimeMillis()
        if (agora - ultimaVerificacaoEstadoMs < 4_000L) return
        ultimaVerificacaoEstadoMs = agora
        val st = estadoSalvo ?: return
        scope.launch {
            runCatching {
                val livros = novoCliente(st).use { it.listarLivros() }
                val livro = livros.firstOrNull { it.id == livroId } ?: return@launch
                val precisa = !livro.pronto && livro.estado != "preparando"
                _ui.update {
                    if (it.livroAtual?.id == livroId) {
                        it.copy(
                            livroAtual = livro,
                            precisaPrepararNoTelefone = precisa,
                            preparando = !precisa && it.preparando,
                        )
                    } else {
                        it
                    }
                }
            }.onFailure {
                LogTv.aviso("Falha ao consultar estado do livro $livroId: ${it.message}")
            }
        }
    }

    private fun pararLeitor() {
        val t = tocadorAtivo
        tocadorAtivo = null
        t?.parar()
        threadTocador?.interrupt()
        threadTocador = null
    }

    private fun novoCliente(st: EstadoTv): ClienteProtocoloTv =
        ClienteProtocoloTv(
            host = st.host,
            porta = st.porta,
            chave = st.chave,
            impressaoCertEsperada = st.impressaoCertSha256,
        )

    private fun salvarEstado(st: EstadoTv) {
        runCatching {
            st.salvar(arquivoEstado)
            st.salvar(arquivoDoServidor(st))
        }.onFailure {
            LogTv.erro("Falha ao salvar estado da TV", it)
        }
    }

    private fun limparCacheAudio() {
        runCatching {
            if (!pastaCacheAudio.exists()) {
                pastaCacheAudio.mkdirs()
                return
            }
            pastaCacheAudio.listFiles()?.forEach { arq ->
                if (!arq.delete()) {
                    LogTv.aviso("Não foi possível limpar sobra de cache: ${arq.name}")
                }
            }
            LogTv.info("Cache de áudio limpo em ${pastaCacheAudio.absolutePath}")
        }.onFailure {
            LogTv.erro("Erro ao limpar cache de áudio", it)
        }
    }

    fun destruir() {
        pararLeitor()
        cancelarPareamento()
        descobertaNsd.parar()
        reprodutor.liberar()
        scope.cancel()
    }
}
