package br.narrador.app

import android.app.PendingIntent
import android.content.Intent
import android.os.PowerManager
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Serviço de mídia Media3 (`mediaPlayback`) que hospeda o `ExoPlayer` e a `MediaSession`,
 * mantendo a reprodução ativa com a tela apagada inclusive durante `pausa_ms` e espera por geração.
 */
@OptIn(UnstableApi::class)
class ServicoTocador : MediaSessionService(), HostTocador {

    private lateinit var exoPlayer: ExoPlayer
    private lateinit var playerSessao: PlayerSessaoNarrador
    private var mediaSession: MediaSession? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var callbackFim: (() -> Unit)? = null
    private var callbackErro: ((PlaybackException) -> Unit)? = null
    private var itemAtivo = false

    private val listenerExo = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED && itemAtivo) {
                itemAtivo = false
                val cb = callbackFim
                callbackFim = null
                callbackErro = null
                cb?.invoke()
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            if (itemAtivo) {
                itemAtivo = false
                val cb = callbackErro
                callbackFim = null
                callbackErro = null
                cb?.invoke(error)
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (!playWhenReady &&
                itemAtivo &&
                (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS ||
                    reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY)
            ) {
                NarradorApplication.obter(this@ServicoTocador).tocador.aoPerderFocoOuAudioNoisy()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        val app = NarradorApplication.obter(this)

        val atributosAudio = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
            .build()

        exoPlayer = ExoPlayer.Builder(this)
            .setAudioAttributes(atributosAudio, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
        exoPlayer.addListener(listenerExo)

        playerSessao = PlayerSessaoNarrador(exoPlayer, app.tocador)

        val intentAbrir = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val piAbrir = PendingIntent.getActivity(
            this,
            0,
            intentAbrir,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        mediaSession = MediaSession.Builder(this, playerSessao)
            .setSessionActivity(piAbrir)
            .build()

        app.tocador.vincularHost(this)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        val manter = startInForegroundRequired ||
            NarradorApplication.obter(this).tocador.deveManterPrimeiroPlano()
        super.onUpdateNotification(session, manter)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val manter = NarradorApplication.obter(this).tocador.deveManterPrimeiroPlano()
        if (!manter) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        val app = NarradorApplication.obter(this)
        app.tocador.desvincularHost(this)
        liberarWakeLock()

        mediaSession?.release()
        mediaSession = null

        exoPlayer.removeListener(listenerExo)
        exoPlayer.release()
        super.onDestroy()
    }

    override fun prepararETocar(
        mediaItem: MediaItem,
        aoTerminar: () -> Unit,
        aoErro: (PlaybackException) -> Unit,
    ) {
        adquirirWakeLock()
        callbackFim = aoTerminar
        callbackErro = aoErro
        itemAtivo = true

        exoPlayer.setMediaItem(mediaItem)
        exoPlayer.prepare()
        exoPlayer.play()
    }

    override fun pararItemAtual() {
        itemAtivo = false
        callbackFim = null
        callbackErro = null
        exoPlayer.pause()
        exoPlayer.stop()
        exoPlayer.clearMediaItems()
    }

    override fun sincronizarEstadoSessao(manterPrimeiroPlano: Boolean) {
        if (manterPrimeiroPlano) {
            adquirirWakeLock()
        } else {
            liberarWakeLock()
        }
        playerSessao.notificarEstadoSessao(manterPrimeiroPlano)
        mediaSession?.let { sessao ->
            ignorarFalha { onUpdateNotification(sessao, manterPrimeiroPlano) }
        }
    }

    private fun adquirirWakeLock() {
        val atual = wakeLock
        if (atual != null && atual.isHeld) return
        val pm = getSystemService(PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG).apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun liberarWakeLock() {
        val atual = wakeLock
        wakeLock = null
        if (atual != null && atual.isHeld) {
            ignorarFalha { atual.release() }
        }
    }

    /**
     * Envolve o [ExoPlayer] na `MediaSession` para:
     * - encaminhar comandos de notificação/fone/tela bloqueada ao [ControladorTocador];
     * - reportar `STATE_BUFFERING` + `playWhenReady = true` durante `pausa_ms` e espera por
     *   frases, evitando que a notificação pisque ou perca primeiro plano entre frases.
     */
    private class PlayerSessaoNarrador(
        player: Player,
        private val controlador: ControladorTocador,
    ) : ForwardingPlayer(player) {

        private val ouvintesSessao = CopyOnWriteArrayList<Player.Listener>()
        private val mapaProxies = mutableMapOf<Player.Listener, Player.Listener>()

        override fun addListener(listener: Player.Listener) {
            ouvintesSessao.add(listener)
            val proxy = object : Player.Listener by listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    val efetivo = if (controlador.deveManterPrimeiroPlano() &&
                        (playbackState == STATE_ENDED || playbackState == STATE_IDLE)
                    ) {
                        STATE_BUFFERING
                    } else {
                        playbackState
                    }
                    listener.onPlaybackStateChanged(efetivo)
                }

                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    val efetivo = controlador.deveManterPrimeiroPlano() || playWhenReady
                    listener.onPlayWhenReadyChanged(efetivo, reason)
                }
            }
            synchronized(mapaProxies) {
                mapaProxies[listener] = proxy
            }
            super.addListener(proxy)
        }

        override fun removeListener(listener: Player.Listener) {
            ouvintesSessao.remove(listener)
            val proxy = synchronized(mapaProxies) { mapaProxies.remove(listener) }
            if (proxy != null) {
                super.removeListener(proxy)
            } else {
                super.removeListener(listener)
            }
        }

        fun notificarEstadoSessao(ativo: Boolean) {
            val estado = getPlaybackState()
            for (l in ouvintesSessao) {
                l.onPlayWhenReadyChanged(ativo, PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                l.onPlaybackStateChanged(estado)
            }
        }

        override fun play() {
            controlador.retomarOuTocar()
        }

        override fun pause() {
            controlador.pausar("Pausado")
        }

        override fun stop() {
            controlador.pausar("Parado")
        }

        override fun setPlayWhenReady(playWhenReady: Boolean) {
            if (playWhenReady) {
                controlador.retomarOuTocar()
            } else {
                controlador.pausar("Pausado")
            }
        }

        override fun seekToNext() {
            controlador.proximaFrase()
        }

        override fun seekToNextMediaItem() {
            controlador.proximaFrase()
        }

        override fun seekToPrevious() {
            controlador.fraseAnterior()
        }

        override fun seekToPreviousMediaItem() {
            controlador.fraseAnterior()
        }

        override fun hasNextMediaItem(): Boolean = true

        override fun hasPreviousMediaItem(): Boolean = true

        override fun getPlayWhenReady(): Boolean =
            controlador.deveManterPrimeiroPlano() || super.getPlayWhenReady()

        override fun getPlaybackState(): Int {
            val base = super.getPlaybackState()
            return if (controlador.deveManterPrimeiroPlano() &&
                (base == STATE_ENDED || base == STATE_IDLE)
            ) {
                STATE_BUFFERING
            } else {
                base
            }
        }

        override fun getAvailableCommands(): Player.Commands =
            super.getAvailableCommands().buildUpon()
                .addAll(
                    COMMAND_PLAY_PAUSE,
                    COMMAND_STOP,
                    COMMAND_SEEK_TO_NEXT,
                    COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                    COMMAND_SEEK_TO_PREVIOUS,
                    COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                    COMMAND_GET_CURRENT_MEDIA_ITEM,
                    COMMAND_GET_METADATA,
                )
                .build()
    }

    companion object {
        private const val WAKELOCK_TAG = "br.narrador.app:ServicoTocador"
    }
}
