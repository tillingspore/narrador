package br.narrador.app

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import br.narrador.nucleo.Capitulo
import br.narrador.nucleo.EstadoLivro
import br.narrador.nucleo.LivroMeta
import br.narrador.nucleo.nomeArquivoAudio
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.file.Files
import java.nio.file.Path
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class EstadoTocador(
    val livroId: String? = null,
    val tituloLivro: String = "",
    val capitulo: Int = 0,
    val frase: Int = 0,
    val tocando: Boolean = false,
    val aguardandoPronto: Boolean = false,
    val aguardandoFrase: Boolean = false,
    val esperaSeg: Int? = null,
    val mensagem: String? = null,
) {
    val ativo: Boolean
        get() = tocando || aguardandoPronto || aguardandoFrase
}

/**
 * Interface implementada por [ServicoTocador] para expor o `ExoPlayer`, o wake lock
 * e o estado da `MediaSession` ao [ControladorTocador].
 */
internal interface HostTocador {
    fun prepararETocar(mediaItem: MediaItem, aoTerminar: () -> Unit, aoErro: (PlaybackException) -> Unit)
    fun pararItemAtual()
    fun sincronizarEstadoSessao(manterPrimeiroPlano: Boolean)
}

/**
 * Orquestra a reprodução frase a frase com `Media3` (`ExoPlayer` + `MediaSessionService`),
 * respeitando `pausa_ms`, travessia de capítulos, `pronto` do núcleo, `protegerAudio` e pausa pela TV.
 *
 * Toda chamada ao núcleo (`Biblioteca` / `Gerador`) é feita em `Dispatchers.IO`; interações com
 * `ExoPlayer` / `MediaController` ficam na thread principal.
 */
class ControladorTocador(
    context: Context,
    private val app: NarradorApp,
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _estado = MutableStateFlow(EstadoTocador())
    val estado: StateFlow<EstadoTocador> = _estado.asStateFlow()

    @Volatile
    private var desejaTocar: Boolean = false

    private var host: HostTocador? = null
    private var mediaController: MediaController? = null
    private var jobReproducao: Job? = null
    private var leaseAtual: AutoCloseable? = null

    fun deveManterPrimeiroPlano(): Boolean = desejaTocar

    internal fun vincularHost(novoHost: HostTocador) {
        host = novoHost
        novoHost.sincronizarEstadoSessao(desejaTocar)
    }

    internal fun desvincularHost(antigoHost: HostTocador) {
        if (host === antigoHost) {
            host = null
        }
    }

    fun tocarLivro(livroId: String, capituloInicial: Int? = null, fraseInicial: Int? = null) {
        scope.launch {
            iniciarReproducao(livroId, capituloInicial, fraseInicial)
        }
    }

    fun retomarOuTocar() {
        val livro = _estado.value.livroId ?: app.livroAbertoId.value ?: return
        scope.launch {
            iniciarReproducao(livro, null, null)
        }
    }

    fun alternarTocarPausar(livroId: String) {
        val atual = _estado.value
        if (atual.livroId == livroId && (desejaTocar || atual.ativo)) {
            pausar("Pausado")
        } else {
            tocarLivro(livroId)
        }
    }

    fun irParaPosicao(livroId: String, capitulo: Int, frase: Int) {
        scope.launch {
            val eraTocandoEste = desejaTocar && _estado.value.livroId == livroId
            val novaPos = runCatching {
                app.registrarPosicaoLocal(livroId, capitulo, frase, tocando = eraTocandoEste)
            }.getOrNull() ?: return@launch

            if (eraTocandoEste) {
                iniciarReproducao(livroId, novaPos.capitulo, novaPos.frase)
            } else {
                _estado.update {
                    if (it.livroId == livroId || it.livroId == null) {
                        it.copy(
                            livroId = livroId,
                            capitulo = novaPos.capitulo,
                            frase = novaPos.frase,
                            mensagem = null,
                        )
                    } else {
                        it
                    }
                }
            }
        }
    }

    fun proximaFrase() {
        val livroId = _estado.value.livroId ?: app.livroAbertoId.value ?: return
        scope.launch {
            val detalhes = app.obterDetalhesLivro(livroId) ?: return@launch
            val atualCap = if (_estado.value.livroId == livroId) _estado.value.capitulo else detalhes.posicao.capitulo
            val atualFrase = if (_estado.value.livroId == livroId) _estado.value.frase else detalhes.posicao.frase
            val prox = calcularProximaPosicao(detalhes.capitulos, atualCap, atualFrase) ?: return@launch
            irParaPosicao(livroId, prox.first, prox.second)
        }
    }

    fun fraseAnterior() {
        val livroId = _estado.value.livroId ?: app.livroAbertoId.value ?: return
        scope.launch {
            val detalhes = app.obterDetalhesLivro(livroId) ?: return@launch
            val atualCap = if (_estado.value.livroId == livroId) _estado.value.capitulo else detalhes.posicao.capitulo
            val atualFrase = if (_estado.value.livroId == livroId) _estado.value.frase else detalhes.posicao.frase
            val ant = calcularPosicaoAnterior(detalhes.capitulos, atualCap, atualFrase) ?: return@launch
            irParaPosicao(livroId, ant.first, ant.second)
        }
    }

    fun pausar(motivo: String = "Pausado") {
        scope.launch {
            pausarInterno(motivo)
        }
    }

    fun pausarPorTv(livroId: String) {
        scope.launch {
            val atual = _estado.value
            if (atual.livroId == livroId && (desejaTocar || atual.ativo)) {
                pausarInterno("Pausado: reproduzindo na TV")
            }
        }
    }

    fun pararSeLivro(livroId: String) {
        scope.launch {
            if (_estado.value.livroId == livroId) {
                pausarInterno("Livro encerrado")
                _estado.value = EstadoTocador()
            }
        }
    }

    internal fun aoPerderFocoOuAudioNoisy() {
        scope.launch {
            if (desejaTocar) {
                pausarInterno("Pausado (foco de áudio)")
            }
        }
    }

    private fun pausarInterno(motivo: String) {
        val livro = _estado.value.livroId
        val estavaAtivo = desejaTocar || _estado.value.ativo
        desejaTocar = false
        jobReproducao?.cancel()
        jobReproducao = null

        host?.pararItemAtual()
        liberarLeaseAtual()
        host?.sincronizarEstadoSessao(false)

        _estado.update {
            it.copy(
                tocando = false,
                aguardandoPronto = false,
                aguardandoFrase = false,
                esperaSeg = null,
                mensagem = if (motivo == "Pausado") null else motivo,
            )
        }
        if (estavaAtivo) {
            LogTeste.tocadorPausado(appContext, livro, motivo)
        }
    }

    private suspend fun iniciarReproducao(
        livroId: String,
        capituloInicial: Int?,
        fraseInicial: Int?,
    ) {
        jobReproducao?.cancel()
        host?.pararItemAtual()
        liberarLeaseAtual()

        val detalhes = app.obterDetalhesLivro(livroId) ?: run {
            pausarInterno("Livro não encontrado")
            return
        }
        if (detalhes.capitulos.isEmpty()) {
            pausarInterno("Livro sem texto")
            return
        }

        val capIni = (capituloInicial ?: detalhes.posicao.capitulo).coerceIn(0, detalhes.capitulos.lastIndex)
        val capObj = detalhes.capitulos[capIni]
        val fraseIni = (fraseInicial ?: detalhes.posicao.frase).coerceIn(0, maxOf(0, capObj.frases.lastIndex))

        desejaTocar = true
        _estado.value = EstadoTocador(
            livroId = livroId,
            tituloLivro = detalhes.meta.titulo,
            capitulo = capIni,
            frase = fraseIni,
            tocando = false,
            aguardandoPronto = true,
            aguardandoFrase = false,
            esperaSeg = detalhes.status.esperaSeg,
            mensagem = null,
        )

        jobReproducao = scope.launch {
            try {
                garantirServicoConectado()
                host?.sincronizarEstadoSessao(true)
                executarLoopReproducao(livroId, capIni, fraseIni)
            } catch (_: CancellationException) {
                // Cancelamento esperado ao pausar ou trocar de posição/livro.
            } catch (e: Throwable) {
                Log.e(TAG, "Erro no tocador: ${e.message}", e)
                pausarInterno("Erro ao reproduzir: ${e.message ?: e::class.java.simpleName}")
            } finally {
                host?.pararItemAtual()
                liberarLeaseAtual()
                if (!desejaTocar) {
                    host?.sincronizarEstadoSessao(false)
                }
            }
        }
    }

    private suspend fun executarLoopReproducao(
        livroId: String,
        capInicial: Int,
        fraseInicial: Int,
    ) {
        var capAtual = capInicial
        var fraseAtual = fraseInicial
        var jaIniciouReproducao = false

        // Garante que a posição inicial está registrada no núcleo antes de avaliar `pronto`.
        app.registrarPosicaoLocal(livroId, capAtual, fraseAtual, tocando = true)

        while (desejaTocar) {
            val detalhes = app.obterDetalhesLivro(livroId) ?: run {
                pausarInterno("Livro removido")
                return
            }
            val meta = detalhes.meta
            val capitulos = detalhes.capitulos
            val capObj = capitulos.getOrNull(capAtual) ?: run {
                finalizarFimDoLivro(meta)
                return
            }
            val fraseObj = capObj.frases.getOrNull(fraseAtual) ?: run {
                val prox = calcularProximaPosicao(capitulos, capAtual, fraseAtual)
                if (prox == null) {
                    finalizarFimDoLivro(meta)
                    return
                }
                capAtual = prox.first
                fraseAtual = prox.second
                continue
            }

            // Respeita `pronto` do núcleo antes de começar a tocar e sempre que o buffer secar.
            if (!jaIniciouReproducao) {
                app.registrarPosicaoLocal(livroId, capAtual, fraseAtual, tocando = true)
                val prontidaoOk = aguardarProntidaoParaPosicao(livroId, meta, capAtual, fraseAtual)
                if (!desejaTocar) return
                if (prontidaoOk == ResultadoEspera.PULAR_FRASE_FALHA) {
                    val prox = calcularProximaPosicao(capitulos, capAtual, fraseAtual)
                    if (prox == null) {
                        finalizarFimDoLivro(meta)
                        return
                    }
                    capAtual = prox.first
                    fraseAtual = prox.second
                    continue
                }
                if (prontidaoOk == ResultadoEspera.PARAR) {
                    return
                }
            }

            // Protege o arquivo em uso com `protegerAudio` ANTES de abrir no ExoPlayer.
            val arquivoProtegido = adquirirArquivoProtegido(livroId, meta.vozAtiva, fraseObj.texto)
            if (arquivoProtegido == null) {
                // Próxima frase ainda não existe no disco: volta a respeitar `pronto` e aguarda geração.
                jaIniciouReproducao = false
                _estado.update {
                    it.copy(
                        capitulo = capAtual,
                        frase = fraseAtual,
                        tocando = false,
                        aguardandoPronto = false,
                        aguardandoFrase = true,
                    )
                }
                val podeContinuar = garantirGeracaoSeNecessario(livroId)
                if (!podeContinuar) return
                esperarAtualizacaoGeracao()
                continue
            }

            val (caminhoAudio, lease) = arquivoProtegido
            var leaseTransferido = false
            try {
                // Grava a posição no núcleo a cada frase iniciada.
                app.registrarPosicaoLocal(livroId, capAtual, fraseAtual, tocando = true)
                LogTeste.fraseTocando(appContext, livroId, capAtual, fraseAtual)
                jaIniciouReproducao = true

                _estado.update {
                    it.copy(
                        livroId = livroId,
                        tituloLivro = meta.titulo,
                        capitulo = capAtual,
                        frase = fraseAtual,
                        tocando = true,
                        aguardandoPronto = false,
                        aguardandoFrase = false,
                        esperaSeg = null,
                        mensagem = null,
                    )
                }

                val item = construirMediaItem(meta, capObj, fraseObj.texto, caminhoAudio)
                liberarLeaseAtual()
                leaseAtual = lease
                leaseTransferido = true

                val resultadoPlay = reproduzirMediaItemAteFim(item)
                host?.pararItemAtual()
                liberarLeaseAtual()

                if (!desejaTocar) return
                if (resultadoPlay != null) {
                    Log.w(TAG, "Erro ExoPlayer na frase ($capAtual, $fraseAtual): ${resultadoPlay.message}")
                }
            } finally {
                if (!leaseTransferido) {
                    fecharLeaseNoIo(lease)
                }
            }

            // Pausa configurada da frase (pausa_ms), mantendo o serviço em primeiro plano e o wake lock.
            if (fraseObj.pausaMs > 0) {
                delay(fraseObj.pausaMs.toLong())
            }
            if (!desejaTocar) return

            val prox = calcularProximaPosicao(capitulos, capAtual, fraseAtual)
            if (prox == null) {
                finalizarFimDoLivro(meta)
                return
            }
            capAtual = prox.first
            fraseAtual = prox.second
        }
    }

    private enum class ResultadoEspera { PRONTO, PULAR_FRASE_FALHA, PARAR }

    private suspend fun aguardarProntidaoParaPosicao(
        livroId: String,
        meta: LivroMeta,
        capAtual: Int,
        fraseAtual: Int,
    ): ResultadoEspera {
        var iniciouPreparo = false
        while (desejaTocar) {
            val status = app.obterStatusLivro(livroId, meta.vozAtiva) ?: run {
                pausarInterno("Livro não encontrado")
                return ResultadoEspera.PARAR
            }

            val fraseFalhou = status.frasesFalhas.any { it.capitulo == capAtual && it.frase == fraseAtual }
            if (fraseFalhou) {
                _estado.update {
                    it.copy(mensagem = "Frase pulada após falha na síntese (cap. ${capAtual + 1}, frase ${fraseAtual + 1}).")
                }
                return ResultadoEspera.PULAR_FRASE_FALHA
            }

            if (status.pronto) {
                return ResultadoEspera.PRONTO
            }

            _estado.update {
                it.copy(
                    capitulo = capAtual,
                    frase = fraseAtual,
                    tocando = false,
                    aguardandoPronto = true,
                    aguardandoFrase = false,
                    esperaSeg = status.esperaSeg,
                    mensagem = null,
                )
            }

            if (!iniciouPreparo &&
                status.estado != EstadoLivro.PREPARANDO &&
                status.estado != EstadoLivro.NA_FILA
            ) {
                iniciouPreparo = true
                val podeGerar = garantirGeracaoSeNecessario(livroId)
                if (!podeGerar) return ResultadoEspera.PARAR
            } else if (status.estado == EstadoLivro.PAUSADO && !app.estaAguardandoCarregador(livroId) && iniciouPreparo) {
                pausarInterno("Preparação pausada")
                return ResultadoEspera.PARAR
            } else if (status.estado == EstadoLivro.FALHOU &&
                status.frasesFalhas.any { it.capitulo == capAtual && it.frase == fraseAtual }
            ) {
                return ResultadoEspera.PULAR_FRASE_FALHA
            }

            esperarAtualizacaoGeracao()
        }
        return ResultadoEspera.PARAR
    }

    private suspend fun garantirGeracaoSeNecessario(livroId: String): Boolean {
        val status = app.prepararLivro(livroId)
        if (status == null && app.estaAguardandoCarregador(livroId)) {
            pausarInterno("Conecte o carregador para gerar o áudio (opção 'só gerar carregando' ativa).")
            return false
        }
        return true
    }

    private suspend fun adquirirArquivoProtegido(
        livroId: String,
        vozId: String,
        textoFrase: String,
    ): Pair<Path, AutoCloseable>? = withContext(Dispatchers.IO) {
        val nucleo = app.obterNucleo()
        val nomeArquivo = nomeArquivoAudio(vozId, textoFrase)
        val lease = nucleo.gerador.protegerAudio(livroId, vozId, nomeArquivo)
        val caminho = nucleo.biblioteca.caminhoAudio(livroId, vozId, nomeArquivo)
        val valido = !Files.isSymbolicLink(caminho) &&
            Files.isRegularFile(caminho) &&
            runCatching { Files.size(caminho) }.getOrDefault(0L) > 0L
        if (valido) {
            caminho to lease
        } else {
            ignorarFalha { lease.close() }
            null
        }
    }

    private suspend fun reproduzirMediaItemAteFim(item: MediaItem): PlaybackException? {
        val hostAtivo = host ?: run {
            garantirServicoConectado()
            host
        } ?: throw IllegalStateException("Serviço de reprodução indisponível.")

        val concluido = CompletableDeferred<PlaybackException?>()
        hostAtivo.prepararETocar(
            mediaItem = item,
            aoTerminar = { concluido.complete(null) },
            aoErro = { erro -> concluido.complete(erro) },
        )
        return try {
            concluido.await()
        } catch (e: CancellationException) {
            hostAtivo.pararItemAtual()
            throw e
        }
    }

    private suspend fun esperarAtualizacaoGeracao() {
        withTimeoutOrNull(500L) {
            app.eventoFraseGerada.first()
        }
    }

    private fun construirMediaItem(
        meta: LivroMeta,
        cap: Capitulo,
        textoFrase: String,
        caminhoAudio: Path,
    ): MediaItem {
        val metadata = MediaMetadata.Builder()
            .setTitle(cap.titulo)
            .setArtist(meta.autor.ifBlank { meta.titulo })
            .setAlbumTitle(meta.titulo)
            .setSubtitle(textoFrase.take(100))
            .build()
        return MediaItem.Builder()
            .setUri(Uri.fromFile(caminhoAudio.toFile()))
            .setMediaMetadata(metadata)
            .build()
    }

    private fun finalizarFimDoLivro(meta: LivroMeta) {
        desejaTocar = false
        host?.pararItemAtual()
        liberarLeaseAtual()
        host?.sincronizarEstadoSessao(false)
        _estado.update {
            it.copy(
                tocando = false,
                aguardandoPronto = false,
                aguardandoFrase = false,
                esperaSeg = null,
                mensagem = "Fim do livro: ${meta.titulo}",
            )
        }
        LogTeste.tocadorPausado(appContext, meta.id, "fim_do_livro")
    }

    private fun liberarLeaseAtual() {
        val atual = leaseAtual
        leaseAtual = null
        fecharLeaseNoIo(atual)
    }

    private fun fecharLeaseNoIo(lease: AutoCloseable?) {
        if (lease == null) return
        // `lease.close()` dispara replanejamento do Gerador (disco/fsync), portanto nunca roda na main thread.
        ioScope.launch {
            ignorarFalha { lease.close() }
        }
    }

    @OptIn(UnstableApi::class)
    private suspend fun garantirServicoConectado() {
        if (host != null && mediaController != null) return
        val existente = mediaController
        if (existente != null && existente.isConnected && host != null) return

        val token = SessionToken(appContext, ComponentName(appContext, ServicoTocador::class.java))
        val future = MediaController.Builder(appContext, token).buildAsync()
        val controller = suspendCancellableCoroutine<MediaController> { cont ->
            future.addListener(
                {
                    try {
                        val mc = future.get()
                        if (cont.isActive) cont.resume(mc)
                    } catch (e: Throwable) {
                        if (cont.isActive) cont.resumeWithException(e)
                    }
                },
                ContextCompat.getMainExecutor(appContext),
            )
            cont.invokeOnCancellation {
                MediaController.releaseFuture(future)
            }
        }
        mediaController = controller

        // Aguarda onCreate do ServicoTocador vincular o host (normalmente já vinculado antes do future completar).
        var tentativas = 0
        while (host == null && tentativas < 40) {
            delay(25L)
            tentativas++
        }
    }

    companion object {
        private const val TAG = "NarradorTocador"

        fun calcularProximaPosicao(
            capitulos: List<Capitulo>,
            capAtual: Int,
            fraseAtual: Int,
        ): Pair<Int, Int>? {
            val cap = capitulos.getOrNull(capAtual) ?: return null
            if (fraseAtual + 1 < cap.frases.size) {
                return capAtual to (fraseAtual + 1)
            }
            for (proxCap in (capAtual + 1) until capitulos.size) {
                if (capitulos[proxCap].frases.isNotEmpty()) {
                    return proxCap to 0
                }
            }
            return null
        }

        fun calcularPosicaoAnterior(
            capitulos: List<Capitulo>,
            capAtual: Int,
            fraseAtual: Int,
        ): Pair<Int, Int>? {
            if (fraseAtual > 0) {
                return capAtual to (fraseAtual - 1)
            }
            for (antCap in (capAtual - 1) downTo 0) {
                val frases = capitulos[antCap].frases
                if (frases.isNotEmpty()) {
                    return antCap to frases.lastIndex
                }
            }
            return null
        }
    }
}
