package br.narrador.app

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import br.narrador.nucleo.AudioPcm
import br.narrador.nucleo.calcularPausaMs
import br.narrador.nucleo.dividirEmFrases
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/** Leitura instantânea de bateria e margem térmica do aparelho. */
data class LeituraTermica(
    val temperaturaBateriaC: Float?,
    val nivelBateriaPct: Int?,
    val thermalHeadroom: Float?,
)

/** Resultado consolidado de uma execução de medição do Kokoro + Opus. */
data class ResultadoMedicao(
    val vozId: String,
    val threads: Int,
    val qtdFrases: Int,
    val tempoCarregarMs: Long,
    val tempoSinteseMs: Long,
    val tempoCodificacaoMs: Long,
    val tempoGeracaoMs: Long,
    val duracaoAudioMs: Long,
    val segGeracaoPorSegAudio: Double,
    val tamanhoOpusBytes: Long,
    val antes: LeituraTermica,
    val depois: LeituraTermica,
    val arquivoOpus: File,
)

/** Executa a medição de desempenho do Kokoro + CodificadorOpus fora da thread principal. */
object MedidorKokoro {

    const val TAG_LOG: String = "NarradorMedicao"

    /** Texto fixo em português (~63 palavras) dividido em frases para medição reproduzível. */
    const val TEXTO_MEDICAO: String =
        "A manhã começou clara sobre os telhados da cidade antiga, enquanto o vento suave " +
            "balançava as árvores da praça central. Na biblioteca silenciosa, leitores abriam " +
            "cadernos e acompanhavam cada página com atenção tranquila. Ouvir uma boa história " +
            "em voz natural transforma o caminho de volta para casa em um momento de descanso, " +
            "descoberta e imaginação, sem precisar olhar para a tela do celular."

    val FRASES_MEDICAO: List<String> = dividirEmFrases(TEXTO_MEDICAO)

    fun lerTelemetria(context: Context): LeituraTermica {
        val appContext = context.applicationContext
        val intent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))

        val tempDecimos = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        val tempC = if (tempDecimos != null && tempDecimos != Int.MIN_VALUE) {
            tempDecimos / 10.0f
        } else {
            null
        }

        val nivel = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val escala = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val nivelPct = if (nivel >= 0 && escala > 0) (nivel * 100) / escala else null

        val headroom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val pm = appContext.getSystemService(PowerManager::class.java)
                val valor = pm?.getThermalHeadroom(0)
                if (valor != null && valor.isFinite() && !valor.isNaN()) valor else null
            }.getOrNull()
        } else {
            null
        }

        return LeituraTermica(
            temperaturaBateriaC = tempC,
            nivelBateriaPct = nivelPct,
            thermalHeadroom = headroom,
        )
    }

    suspend fun executar(
        context: Context,
        voz: String,
        threads: Int,
        aoProgresso: (String) -> Unit = {},
    ): ResultadoMedicao = withContext(Dispatchers.Default) {
        val appContext = context.applicationContext
        try {
            val vozId = MotorKokoro.normalizarVozId(voz)
            require(threads >= 1) { "Número de threads inválido: $threads" }

            val frases = FRASES_MEDICAO
            check(frases.isNotEmpty()) { "Texto de medição sem frases." }

            val antes = lerTelemetria(appContext)
            val partesPcm = mutableListOf<AudioPcm>()
            var taxaAmostragem = MotorKokoro.TAXA_PADRAO_HZ
            var tempoCarregarMs = 0L
            var tempoSinteseMs = 0L

            MotorKokoro(appContext, numThreads = threads).use { motor ->
                aoProgresso("Carregando modelo ($threads threads)...")
                tempoCarregarMs = motor.carregar()

                var sinteseNs = 0L
                frases.forEachIndexed { indice, frase ->
                    aoProgresso("Sintetizando frase ${indice + 1} de ${frases.size}...")
                    val inicioFraseNs = SystemClock.elapsedRealtimeNanos()
                    val pcm = motor.sintetizar(vozId, frase)
                    sinteseNs += SystemClock.elapsedRealtimeNanos() - inicioFraseNs

                    if (pcm.taxaAmostragem > 0) {
                        taxaAmostragem = pcm.taxaAmostragem
                    }
                    partesPcm.add(pcm)
                    if (indice < frases.lastIndex) {
                        val pausaMs = calcularPausaMs(frase).toLong()
                        partesPcm.add(motor.silencio(duracaoMs = pausaMs, taxaAmostragem = taxaAmostragem))
                    }
                }
                tempoSinteseMs = sinteseNs / 1_000_000L
            }

            aoProgresso("Codificando Opus...")
            val pcmTotal = concatenarPcm(partesPcm, taxaAmostragem)
            val arquivoDestino = arquivoSaidaMedicao(appContext, vozId, threads)

            val inicioCodNs = SystemClock.elapsedRealtimeNanos()
            val audioGerado = CodificadorOpus().codificar(pcmTotal, arquivoDestino.toPath())
            val tempoCodificacaoMs = (SystemClock.elapsedRealtimeNanos() - inicioCodNs) / 1_000_000L

            val depois = lerTelemetria(appContext)
            val tempoGeracaoMs = tempoSinteseMs + tempoCodificacaoMs
            val duracaoAudioMs = maxOf(1L, audioGerado.duracaoMs)
            val segPorSeg = tempoGeracaoMs.toDouble() / duracaoAudioMs.toDouble()

            val resultado = ResultadoMedicao(
                vozId = vozId,
                threads = threads,
                qtdFrases = frases.size,
                tempoCarregarMs = tempoCarregarMs,
                tempoSinteseMs = tempoSinteseMs,
                tempoCodificacaoMs = tempoCodificacaoMs,
                tempoGeracaoMs = tempoGeracaoMs,
                duracaoAudioMs = duracaoAudioMs,
                segGeracaoPorSegAudio = segPorSeg,
                tamanhoOpusBytes = audioGerado.bytes,
                antes = antes,
                depois = depois,
                arquivoOpus = audioGerado.arquivo.toFile(),
            )
            registrarLogOk(resultado)
            resultado
        } catch (e: Throwable) {
            val detalhe = e.message?.takeIf { it.isNotBlank() } ?: e::class.java.simpleName
            Log.e(TAG_LOG, "FIM erro: $detalhe", e)
            throw e
        }
    }

    private fun concatenarPcm(partes: List<AudioPcm>, taxaPadrao: Int): AudioPcm {
        val total = partes.sumOf { it.amostras.size }
        val combinado = FloatArray(total)
        var offset = 0
        for (parte in partes) {
            parte.amostras.copyInto(combinado, destinationOffset = offset)
            offset += parte.amostras.size
        }
        return AudioPcm(amostras = combinado, taxaAmostragem = taxaPadrao)
    }

    private fun arquivoSaidaMedicao(context: Context, vozId: String, threads: Int): File {
        val baseDir = context.getExternalFilesDir(null) ?: context.filesDir
        if (!baseDir.exists()) {
            baseDir.mkdirs()
        }
        val vozCurta = vozId.removePrefix("kokoro:").replace(Regex("[^A-Za-z0-9_-]"), "_")
        return File(baseDir, "medicao_${vozCurta}_${threads}t.ogg")
    }

    private fun registrarLogOk(r: ResultadoMedicao) {
        Log.i(TAG_LOG, "voz=${r.vozId}")
        Log.i(TAG_LOG, "threads=${r.threads}")
        Log.i(TAG_LOG, "frases=${r.qtdFrases}")
        Log.i(TAG_LOG, "tempo_carregar_ms=${r.tempoCarregarMs}")
        Log.i(TAG_LOG, "tempo_sintese_ms=${r.tempoSinteseMs}")
        Log.i(TAG_LOG, "tempo_codificacao_ms=${r.tempoCodificacaoMs}")
        Log.i(TAG_LOG, "tempo_geracao_ms=${r.tempoGeracaoMs}")
        Log.i(TAG_LOG, "duracao_audio_ms=${r.duracaoAudioMs}")
        Log.i(
            TAG_LOG,
            "seg_geracao_por_seg_audio=${String.format(Locale.US, "%.4f", r.segGeracaoPorSegAudio)}",
        )
        Log.i(TAG_LOG, "tamanho_opus_bytes=${r.tamanhoOpusBytes}")
        Log.i(TAG_LOG, "bateria_temp_antes_c=${formatarFloatLog(r.antes.temperaturaBateriaC, "%.1f")}")
        Log.i(TAG_LOG, "bateria_temp_depois_c=${formatarFloatLog(r.depois.temperaturaBateriaC, "%.1f")}")
        Log.i(TAG_LOG, "thermal_headroom_antes=${formatarFloatLog(r.antes.thermalHeadroom, "%.3f")}")
        Log.i(TAG_LOG, "thermal_headroom_depois=${formatarFloatLog(r.depois.thermalHeadroom, "%.3f")}")
        Log.i(TAG_LOG, "bateria_nivel_antes_pct=${r.antes.nivelBateriaPct ?: "nd"}")
        Log.i(TAG_LOG, "bateria_nivel_depois_pct=${r.depois.nivelBateriaPct ?: "nd"}")
        Log.i(TAG_LOG, "arquivo_opus=${r.arquivoOpus.absolutePath}")
        Log.i(TAG_LOG, "FIM ok")
    }

    private fun formatarFloatLog(valor: Float?, formato: String): String =
        if (valor != null) String.format(Locale.US, formato, valor) else "nd"
}
