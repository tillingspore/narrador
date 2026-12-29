package br.narrador.app

import android.app.Application
import android.media.MediaPlayer
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import br.narrador.nucleo.Capitulo
import br.narrador.nucleo.LivroMeta
import br.narrador.nucleo.StatusGeracao
import br.narrador.nucleo.VOZES_KOKORO
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class EstadoLeitor(
    val carregando: Boolean = false,
    val livro: LivroMeta? = null,
    val capitulos: List<Capitulo> = emptyList(),
    val capituloAtual: Int = 0,
    val fraseAtual: Int = 0,
    val statusGeracao: StatusGeracao? = null,
    val aguardandoCarregador: Boolean = false,
    val tocador: EstadoTocador = EstadoTocador(),
    val amostraVozCarregando: String? = null,
    val amostraVozTocando: String? = null,
    val mensagemInfo: String? = null,
    val mensagemErro: String? = null,
) {
    val capituloSelecionado: Capitulo?
        get() = capitulos.getOrNull(capituloAtual)

    val tocandoEsteLivro: Boolean
        get() = livro != null && tocador.livroId == livro.id && tocador.tocando

    val aguardandoEsteLivro: Boolean
        get() = livro != null && tocador.livroId == livro.id && (tocador.aguardandoPronto || tocador.aguardandoFrase)
}

class LeitorViewModel(application: Application) : AndroidViewModel(application) {

    private val app: NarradorApp = NarradorApplication.obter(application)

    private val _estado = MutableStateFlow(EstadoLeitor())
    val estado: StateFlow<EstadoLeitor> = _estado.asStateFlow()

    private var jobAmostra: Job? = null
    private var playerAmostra: MediaPlayer? = null

    init {
        viewModelScope.launch {
            app.tocador.estado.collect { estadoTocador ->
                _estado.update { atual ->
                    val livroAtual = atual.livro
                    if (livroAtual != null && estadoTocador.livroId == livroAtual.id) {
                        atual.copy(
                            tocador = estadoTocador,
                            capituloAtual = estadoTocador.capitulo.coerceIn(0, maxOf(0, atual.capitulos.lastIndex)),
                            fraseAtual = estadoTocador.frase,
                        )
                    } else {
                        atual.copy(tocador = estadoTocador)
                    }
                }
            }
        }

        viewModelScope.launch {
            app.resumoLivros.collect {
                val id = _estado.value.livro?.id ?: return@collect
                recarregarStatus(id)
            }
        }

        viewModelScope.launch {
            app.livrosAguardandoCarregador.collect { aguardando ->
                val id = _estado.value.livro?.id ?: return@collect
                _estado.update { it.copy(aguardandoCarregador = id in aguardando) }
            }
        }

        viewModelScope.launch {
            app.eventoPosicaoTv.collect { livroIdTv ->
                val id = _estado.value.livro?.id ?: return@collect
                if (livroIdTv == id) {
                    carregarLivro(id, silencioso = true)
                }
            }
        }
    }

    fun abrirLivro(livroId: String) {
        app.definirLivroAberto(livroId)
        viewModelScope.launch {
            carregarLivro(livroId, silencioso = false)
        }
    }

    fun alternarTocarPausar() {
        val id = _estado.value.livro?.id ?: return
        _estado.update { it.copy(mensagemErro = null, mensagemInfo = null) }
        app.tocador.alternarTocarPausar(id)
    }

    fun irParaFrase(capitulo: Int, frase: Int) {
        val id = _estado.value.livro?.id ?: return
        _estado.update {
            it.copy(
                capituloAtual = capitulo.coerceIn(0, maxOf(0, it.capitulos.lastIndex)),
                fraseAtual = frase.coerceAtLeast(0),
                mensagemErro = null,
            )
        }
        app.tocador.irParaPosicao(id, capitulo, frase)
    }

    fun irParaCapitulo(capitulo: Int) {
        irParaFrase(capitulo, 0)
    }

    fun proximaFrase() {
        val atual = _estado.value
        val id = atual.livro?.id ?: return
        val prox = ControladorTocador.calcularProximaPosicao(atual.capitulos, atual.capituloAtual, atual.fraseAtual)
            ?: return
        irParaFrase(prox.first, prox.second)
    }

    fun fraseAnterior() {
        val atual = _estado.value
        val id = atual.livro?.id ?: return
        val ant = ControladorTocador.calcularPosicaoAnterior(atual.capitulos, atual.capituloAtual, atual.fraseAtual)
            ?: return
        irParaFrase(ant.first, ant.second)
    }

    fun preparar() {
        val id = _estado.value.livro?.id ?: return
        viewModelScope.launch {
            try {
                val st = app.prepararLivro(id)
                if (st == null) {
                    _estado.update {
                        it.copy(
                            aguardandoCarregador = true,
                            mensagemInfo = "Aguardando carregador (opção 'só gerar carregando' ativa).",
                            mensagemErro = null,
                        )
                    }
                } else {
                    _estado.update {
                        it.copy(
                            statusGeracao = st,
                            aguardandoCarregador = false,
                            mensagemInfo = null,
                            mensagemErro = null,
                        )
                    }
                }
            } catch (e: Throwable) {
                _estado.update { it.copy(mensagemErro = e.message ?: "Falha ao preparar livro.") }
            }
        }
    }

    fun pausarGeracao() {
        val id = _estado.value.livro?.id ?: return
        viewModelScope.launch {
            try {
                val st = app.pausarLivro(id)
                _estado.update {
                    it.copy(
                        statusGeracao = st ?: it.statusGeracao,
                        aguardandoCarregador = false,
                        mensagemErro = null,
                    )
                }
            } catch (e: Throwable) {
                _estado.update { it.copy(mensagemErro = e.message ?: "Falha ao pausar geração.") }
            }
        }
    }

    fun escolherVoz(vozId: String) {
        val id = _estado.value.livro?.id ?: return
        pararAmostra()
        viewModelScope.launch {
            try {
                val meta = app.alterarVozLivro(id, vozId)
                val status = app.obterStatusLivro(id, meta.vozAtiva)
                val nomeVoz = VOZES_KOKORO.firstOrNull { it.id == meta.vozAtiva }?.nome ?: meta.vozAtiva
                _estado.update {
                    it.copy(
                        livro = meta,
                        statusGeracao = status,
                        mensagemInfo = "Voz alterada para $nomeVoz.",
                        mensagemErro = null,
                    )
                }
            } catch (e: Throwable) {
                _estado.update { it.copy(mensagemErro = e.message ?: "Falha ao alterar voz.") }
            }
        }
    }

    fun ouvirAmostraVoz(vozId: String) {
        val atual = _estado.value
        if (atual.amostraVozTocando == vozId) {
            pararAmostra()
            return
        }
        if (atual.amostraVozCarregando != null) {
            return
        }
        pararAmostra()
        val livroId = atual.livro?.id
        if (livroId != null && atual.tocador.livroId == livroId && atual.tocador.ativo) {
            app.tocador.pausar("Ouvindo amostra de voz")
        }
        _estado.update {
            it.copy(
                amostraVozCarregando = vozId,
                mensagemErro = null,
            )
        }
        jobAmostra = viewModelScope.launch {
            try {
                val arquivo = app.gerarOuObterAmostraVoz(vozId)
                val player = MediaPlayer()
                try {
                    player.setDataSource(arquivo.absolutePath)
                    player.setOnCompletionListener { pararAmostra() }
                    player.setOnErrorListener { _, _, _ ->
                        pararAmostra()
                        _estado.update { it.copy(mensagemErro = "Não foi possível tocar a amostra de voz.") }
                        true
                    }
                    player.prepare()
                    player.start()
                    playerAmostra = player
                    _estado.update {
                        it.copy(
                            amostraVozCarregando = null,
                            amostraVozTocando = vozId,
                        )
                    }
                } catch (e: Throwable) {
                    runCatching { player.release() }
                    throw e
                }
            } catch (e: Throwable) {
                _estado.update {
                    it.copy(
                        amostraVozCarregando = null,
                        amostraVozTocando = null,
                        mensagemErro = e.message ?: "Não foi possível gerar a amostra de voz.",
                    )
                }
            }
        }
    }

    fun pararAmostra() {
        jobAmostra?.cancel()
        jobAmostra = null
        val p = playerAmostra
        playerAmostra = null
        if (p != null) {
            runCatching { if (p.isPlaying) p.stop() }
            runCatching { p.release() }
        }
        _estado.update {
            if (it.amostraVozTocando != null || it.amostraVozCarregando != null) {
                it.copy(amostraVozTocando = null, amostraVozCarregando = null)
            } else {
                it
            }
        }
    }

    override fun onCleared() {
        pararAmostra()
        super.onCleared()
    }

    fun limparMensagens() {
        _estado.update { it.copy(mensagemErro = null, mensagemInfo = null) }
    }

    private suspend fun carregarLivro(livroId: String, silencioso: Boolean) {
        if (!silencioso) {
            _estado.update { it.copy(carregando = true, mensagemErro = null) }
        }
        try {
            val detalhes = app.obterDetalhesLivro(livroId)
            if (detalhes == null) {
                _estado.update {
                    it.copy(
                        carregando = false,
                        livro = null,
                        capitulos = emptyList(),
                        statusGeracao = null,
                    )
                }
                return
            }
            val tocadorEstado = app.tocador.estado.value
            val cap = if (tocadorEstado.livroId == livroId && tocadorEstado.ativo) {
                tocadorEstado.capitulo
            } else {
                detalhes.posicao.capitulo
            }
            val frase = if (tocadorEstado.livroId == livroId && tocadorEstado.ativo) {
                tocadorEstado.frase
            } else {
                detalhes.posicao.frase
            }
            _estado.update {
                it.copy(
                    carregando = false,
                    livro = detalhes.meta,
                    capitulos = detalhes.capitulos,
                    capituloAtual = cap.coerceIn(0, maxOf(0, detalhes.capitulos.lastIndex)),
                    fraseAtual = frase.coerceAtLeast(0),
                    statusGeracao = detalhes.status,
                    aguardandoCarregador = app.estaAguardandoCarregador(livroId),
                    tocador = tocadorEstado,
                )
            }
        } catch (e: Throwable) {
            _estado.update {
                it.copy(
                    carregando = false,
                    mensagemErro = e.message ?: "Falha ao abrir livro.",
                )
            }
        }
    }

    private suspend fun recarregarStatus(livroId: String) {
        val detalhes = app.obterDetalhesLivro(livroId)
        if (detalhes == null) {
            _estado.update {
                it.copy(livro = null, capitulos = emptyList(), statusGeracao = null)
            }
            return
        }
        _estado.update { atual ->
            if (atual.livro?.id != livroId) return@update atual
            atual.copy(
                livro = detalhes.meta,
                statusGeracao = detalhes.status,
                aguardandoCarregador = app.estaAguardandoCarregador(livroId),
            )
        }
    }
}
