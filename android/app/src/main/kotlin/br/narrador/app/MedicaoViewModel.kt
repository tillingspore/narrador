package br.narrador.app

import android.app.Application
import android.media.MediaPlayer
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import br.narrador.nucleo.VOZ_PADRAO
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class EstadoTelaMedicao(
    val vozSelecionada: String = VOZ_PADRAO,
    val threadsSelecionados: Int = MotorKokoro.THREADS_PADRAO,
    val medindo: Boolean = false,
    val progresso: String = "",
    val resultado: ResultadoMedicao? = null,
    val erro: String? = null,
    val tocando: Boolean = false,
)

class MedicaoViewModel(application: Application) : AndroidViewModel(application) {

    private val app: NarradorApp = NarradorApplication.obter(application)

    private val _estado = MutableStateFlow(EstadoTelaMedicao())
    val estado: StateFlow<EstadoTelaMedicao> = _estado.asStateFlow()

    private var jobMedicao: Job? = null
    private var mediaPlayer: MediaPlayer? = null

    fun escolherVoz(vozId: String) {
        if (_estado.value.medindo) return
        _estado.update { it.copy(vozSelecionada = vozId, erro = null) }
    }

    fun escolherThreads(threads: Int) {
        if (_estado.value.medindo) return
        _estado.update { it.copy(threadsSelecionados = threads, erro = null) }
    }

    fun iniciarMedicao(vozOverride: String? = null, threadsOverride: Int? = null) {
        if (jobMedicao?.isActive == true) return
        pararReproducao()

        val vozSolicitada = vozOverride ?: _estado.value.vozSelecionada
        val threadsSolicitados = threadsOverride ?: _estado.value.threadsSelecionados

        val vozParaUi = runCatching { MotorKokoro.normalizarVozId(vozSolicitada) }
            .getOrDefault(_estado.value.vozSelecionada)
        val threadsParaUi = if (threadsSolicitados >= 1) {
            threadsSolicitados
        } else {
            _estado.value.threadsSelecionados
        }

        _estado.update {
            it.copy(
                vozSelecionada = vozParaUi,
                threadsSelecionados = threadsParaUi,
                medindo = true,
                progresso = "Preparando medição...",
                erro = null,
            )
        }

        jobMedicao = viewModelScope.launch {
            try {
                val resultado = MedidorKokoro.executar(
                    context = getApplication(),
                    voz = vozSolicitada,
                    threads = threadsSolicitados,
                    aoProgresso = { msg ->
                        _estado.update { it.copy(progresso = msg) }
                    },
                )
                if (resultado.segGeracaoPorSegAudio > 0.0 && resultado.segGeracaoPorSegAudio.isFinite()) {
                    app.registrarVelocidadeMedida(1.0 / resultado.segGeracaoPorSegAudio)
                }
                _estado.update {
                    it.copy(
                        vozSelecionada = resultado.vozId,
                        threadsSelecionados = resultado.threads,
                        medindo = false,
                        progresso = "",
                        resultado = resultado,
                        erro = null,
                    )
                }
            } catch (e: Throwable) {
                _estado.update {
                    it.copy(
                        medindo = false,
                        progresso = "",
                        erro = e.message ?: e::class.java.simpleName,
                    )
                }
            }
        }
    }

    fun alternarReproducao() {
        if (_estado.value.tocando) {
            pararReproducao()
            return
        }
        val arquivo = _estado.value.resultado?.arquivoOpus ?: return
        if (!arquivo.isFile) {
            _estado.update { it.copy(erro = "Arquivo Opus não encontrado: ${arquivo.absolutePath}") }
            return
        }

        pararReproducao()
        val player = MediaPlayer()
        try {
            player.setDataSource(arquivo.absolutePath)
            player.setOnCompletionListener {
                pararReproducao()
            }
            player.setOnErrorListener { _, what, extra ->
                pararReproducao()
                _estado.update {
                    it.copy(erro = "Erro ao reproduzir áudio ($what/$extra).")
                }
                true
            }
            player.prepare()
            player.start()
            mediaPlayer = player
            _estado.update { it.copy(tocando = true, erro = null) }
        } catch (e: Throwable) {
            try {
                player.release()
            } catch (_: Throwable) {
            }
            _estado.update {
                it.copy(
                    tocando = false,
                    erro = "Falha ao reproduzir Opus: ${e.message ?: e::class.java.simpleName}",
                )
            }
        }
    }

    fun pararReproducao() {
        val atual = mediaPlayer
        mediaPlayer = null
        if (atual != null) {
            try {
                if (atual.isPlaying) {
                    atual.stop()
                }
            } catch (_: Throwable) {
            }
            try {
                atual.release()
            } catch (_: Throwable) {
            }
        }
        if (_estado.value.tocando) {
            _estado.update { it.copy(tocando = false) }
        }
    }

    override fun onCleared() {
        pararReproducao()
        super.onCleared()
    }
}
