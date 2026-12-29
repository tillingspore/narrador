package br.narrador.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import br.narrador.nucleo.EstadoLivro
import br.narrador.nucleo.ResumoLivro
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Serviço em primeiro plano (`specialUse`) que mantém a geração de áudio e o servidor HTTPS da TV
 * ativos com notificação e wake lock parcial, encerrando-se automaticamente quando não há trabalho
 * de geração nem servidor ligado.
 */
class ServicoNarrador : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var wakeLock: PowerManager.WakeLock? = null
    private var observacaoJob: Job? = null
    private var jaEntrouPrimeiroPlano = false

    override fun onCreate() {
        super.onCreate()
        criarCanalNotificacao()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        entrarPrimeiroPlano("Iniciando Narrador...")
        adquirirWakeLock()
        iniciarObservacao()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        observacaoJob?.cancel()
        observacaoJob = null
        liberarWakeLock()
        scope.cancel()
        super.onDestroy()
    }

    private fun iniciarObservacao() {
        if (observacaoJob?.isActive == true) return
        val app = NarradorApplication.obter(this)
        observacaoJob = scope.launch {
            // Garante que o núcleo terminou de carregar e retomar pendências antes de decidir parar.
            app.aguardarPronto()

            combine(
                app.resumoLivros,
                app.estadoServidor,
            ) { livros, servidor ->
                livros to servidor
            }.collect { (livros, servidor) ->
                val gerando = livros.filter {
                    it.estado == EstadoLivro.PREPARANDO || it.estado == EstadoLivro.NA_FILA
                }
                val temTrabalho = gerando.isNotEmpty() || servidor.ativo

                if (temTrabalho) {
                    adquirirWakeLock()
                    val texto = montarTextoNotificacao(gerando, servidor)
                    entrarOuAtualizarPrimeiroPlano(texto)
                } else {
                    // Pequena margem para evitar corrida entre iniciar serviço e enfileirar trabalho.
                    delay(1_500L)
                    val livrosAgora = app.resumoLivros.value
                    val servidorAgora = app.estadoServidor.value
                    val aindaAtivo = servidorAgora.ativo || livrosAgora.any {
                        it.estado == EstadoLivro.PREPARANDO || it.estado == EstadoLivro.NA_FILA
                    }
                    if (!aindaAtivo) {
                        liberarWakeLock()
                        jaEntrouPrimeiroPlano = false
                        ServiceCompat.stopForeground(this@ServicoNarrador, ServiceCompat.STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }
        }
    }

    private fun montarTextoNotificacao(
        gerando: List<ResumoLivro>,
        servidor: EstadoServidor,
    ): String {
        val partes = mutableListOf<String>()
        val principal = gerando.firstOrNull { it.estado == EstadoLivro.PREPARANDO } ?: gerando.firstOrNull()
        if (principal != null) {
            val extraFila = if (gerando.size > 1) " (+${gerando.size - 1} na fila)" else ""
            partes.add("Preparando ${principal.titulo} (${principal.porcentagem}%)$extraFila")
        }
        if (servidor.ativo && servidor.endereco != null) {
            partes.add("Servidor TV em ${servidor.endereco}")
        }
        return partes.joinToString(" • ").ifEmpty { "Narrador em execução" }
    }

    private fun entrarPrimeiroPlano(texto: String) {
        val notificacao = construirNotificacao(texto)
        val tipo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICACAO_ID, notificacao, tipo)
        jaEntrouPrimeiroPlano = true
    }

    private fun entrarOuAtualizarPrimeiroPlano(texto: String) {
        if (!jaEntrouPrimeiroPlano) {
            entrarPrimeiroPlano(texto)
        } else {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(NOTIFICACAO_ID, construirNotificacao(texto))
        }
    }

    private fun construirNotificacao(texto: String): Notification {
        val intentAbrir = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val piAbrir = PendingIntent.getActivity(
            this,
            0,
            intentAbrir,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        return NotificationCompat.Builder(this, CANAL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Narrador")
            .setContentText(texto)
            .setStyle(NotificationCompat.BigTextStyle().bigText(texto))
            .setContentIntent(piAbrir)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun criarCanalNotificacao() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val existente = nm.getNotificationChannel(CANAL_ID)
        if (existente != null) return
        val canal = NotificationChannel(
            CANAL_ID,
            "Geração e servidor local",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Mantém a síntese local de audiolivros e o servidor da TV em funcionamento."
            setShowBadge(false)
        }
        nm.createNotificationChannel(canal)
    }

    private fun adquirirWakeLock() {
        val atual = wakeLock
        if (atual != null && atual.isHeld) return
        val pm = getSystemService(PowerManager::class.java) ?: return
        val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG).apply {
            setReferenceCounted(false)
            acquire()
        }
        wakeLock = wl
    }

    private fun liberarWakeLock() {
        val atual = wakeLock
        wakeLock = null
        if (atual != null && atual.isHeld) {
            ignorarFalha { atual.release() }
        }
    }

    companion object {
        private const val CANAL_ID = "narrador_servico"
        private const val NOTIFICACAO_ID = 1001
        private const val WAKELOCK_TAG = "br.narrador.app:ServicoNarrador"

        fun garantirAtivo(context: Context) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, ServicoNarrador::class.java)
            ignorarFalha {
                ContextCompat.startForegroundService(appCtx, intent)
            }
        }
    }
}
