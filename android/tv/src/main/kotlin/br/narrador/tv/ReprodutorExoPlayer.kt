package br.narrador.tv

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import br.narrador.cliente.FraseTocada
import br.narrador.cliente.ReprodutorAudio
import br.narrador.cliente.ResultadoAudio
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Implementação de [ReprodutorAudio] com Media3 ExoPlayer para arquivos `.ogg` (Opus)
 * baixados no cache da TV.
 */
class ReprodutorExoPlayer(
    context: Context,
) : ReprodutorAudio {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val playerRef = AtomicReference<ExoPlayer?>(null)
    private val latchAtual = AtomicReference<CountDownLatch?>(null)
    private val interrompidoAtual = AtomicBoolean(false)

    private fun obterOuCriarPlayer(): ExoPlayer {
        playerRef.get()?.let { return it }
        val criado = ExoPlayer.Builder(appContext)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                    .build(),
                true,
            )
            .build()
        playerRef.set(criado)
        return criado
    }

    override fun tocar(
        frase: FraseTocada,
        caminho: Path,
        estaInterrompido: () -> Boolean,
    ): ResultadoAudio {
        if (estaInterrompido()) return ResultadoAudio.INTERROMPIDO

        interrompidoAtual.set(false)
        val latch = CountDownLatch(1)
        latchAtual.set(latch)

        var listenerCriado: Player.Listener? = null
        mainHandler.post {
            if (interrompidoAtual.get() || estaInterrompido()) {
                latch.countDown()
                return@post
            }
            val player = try {
                obterOuCriarPlayer()
            } catch (e: Exception) {
                LogTv.erro("Falha ao criar ExoPlayer", e)
                latch.countDown()
                return@post
            }

            val listener = object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_ENDED) {
                        latch.countDown()
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    LogTv.erro("Erro no ExoPlayer ao tocar ${frase.arquivo}: ${error.message}", error)
                    interrompidoAtual.set(true)
                    latch.countDown()
                }
            }
            listenerCriado = listener
            player.addListener(listener)
            try {
                val uri = Uri.fromFile(caminho.toFile())
                player.setMediaItem(MediaItem.fromUri(uri))
                player.prepare()
                player.play()
            } catch (e: Exception) {
                LogTv.erro("Falha ao iniciar reprodução de ${frase.arquivo}", e)
                interrompidoAtual.set(true)
                latch.countDown()
            }
        }

        try {
            latch.await()
        } catch (_: InterruptedException) {
            interrompidoAtual.set(true)
        } finally {
            latchAtual.compareAndSet(latch, null)
            val l = listenerCriado
            mainHandler.post {
                val player = playerRef.get()
                if (player != null) {
                    if (l != null) player.removeListener(l)
                    player.stop()
                    player.clearMediaItems()
                }
            }
        }

        if (interrompidoAtual.get() || estaInterrompido()) {
            return ResultadoAudio.INTERROMPIDO
        }

        // Aplica a pausa entre frases (não embutida no .ogg).
        val pausaRestante = frase.pausaMs.toLong()
        if (pausaRestante > 0L) {
            val passoMs = 50L
            var dormido = 0L
            while (dormido < pausaRestante) {
                if (interrompidoAtual.get() || estaInterrompido()) {
                    return ResultadoAudio.INTERROMPIDO
                }
                val fatia = minOf(passoMs, pausaRestante - dormido)
                try {
                    Thread.sleep(fatia)
                } catch (_: InterruptedException) {
                    return ResultadoAudio.INTERROMPIDO
                }
                dormido += fatia
            }
        }

        return if (interrompidoAtual.get() || estaInterrompido()) {
            ResultadoAudio.INTERROMPIDO
        } else {
            ResultadoAudio.CONCLUIDO
        }
    }

    override fun pausar() {
        interromper()
    }

    override fun interromper() {
        interrompidoAtual.set(true)
        latchAtual.get()?.countDown()
        mainHandler.post {
            runCatching {
                playerRef.get()?.pause()
            }.onFailure {
                LogTv.aviso("Falha ao pausar ExoPlayer: ${it.message}")
            }
        }
    }

    fun liberar() {
        interromper()
        mainHandler.post {
            val p = playerRef.getAndSet(null)
            runCatching { p?.release() }.onFailure {
                LogTv.aviso("Falha ao liberar ExoPlayer: ${it.message}")
            }
        }
    }
}
