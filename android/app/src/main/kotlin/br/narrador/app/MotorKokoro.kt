package br.narrador.app

import android.content.Context
import android.content.res.AssetManager
import android.os.Looper
import android.os.SystemClock
import br.narrador.nucleo.AudioPcm
import br.narrador.nucleo.MotorVoz
import br.narrador.nucleo.VOZES_KOKORO
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Implementação de [MotorVoz] usando Kokoro multi-lang v1.0 via sherpa-onnx 1.13.8.
 *
 * - Lê `model.onnx`, `voices.bin` e `tokens.txt` diretamente dos assets (`assets/kokoro/`).
 * - Copia `assets/kokoro/espeak-ng-data` uma única vez para `filesDir/espeak-ng-data`
 *   de forma atômica (refazendo se a cópia estiver incompleta).
 * - Exige execução fora da thread principal e serializa carregamento e síntese (uma por vez).
 */
class MotorKokoro(
    context: Context,
    val numThreads: Int = THREADS_PADRAO,
) : MotorVoz, AutoCloseable {

    init {
        require(numThreads >= 1) { "Número de threads deve ser >= 1: $numThreads" }
    }

    private val appContext: Context = context.applicationContext
    private val lock = ReentrantLock()
    private var tts: OfflineTts? = null
    private var fechado: Boolean = false
    private var tempoUltimaCargaMs: Long = 0L

    /**
     * Carrega o modelo Kokoro se ainda não estiver carregado e devolve o tempo de carga em ms.
     * Deve ser chamado fora da thread principal.
     */
    fun carregar(): Long {
        exigirForaDaThreadPrincipal("carregar o modelo Kokoro")
        return lock.withLock {
            check(!fechado) { "MotorKokoro já foi fechado." }
            if (tts != null) {
                return@withLock tempoUltimaCargaMs
            }

            val espeakDir = garantirEspeakData(appContext)
            val inicioNs = SystemClock.elapsedRealtimeNanos()
            val config = OfflineTtsConfig(
                model = OfflineTtsModelConfig(
                    kokoro = OfflineTtsKokoroModelConfig(
                        model = ASSET_MODELO,
                        voices = ASSET_VOZES,
                        tokens = ASSET_TOKENS,
                        dataDir = espeakDir.absolutePath,
                        lexicon = "",
                        lang = LANG_PT_BR,
                    ),
                    numThreads = numThreads,
                    debug = false,
                    provider = "cpu",
                ),
            )
            val instancia = OfflineTts(
                assetManager = appContext.assets,
                config = config,
            )
            val duracaoMs = (SystemClock.elapsedRealtimeNanos() - inicioNs) / 1_000_000L
            tts = instancia
            tempoUltimaCargaMs = duracaoMs
            duracaoMs
        }
    }

    /**
     * Sintetiza [texto] com a voz [vozId] fora da thread principal, executando uma síntese por vez.
     */
    override fun sintetizar(vozId: String, texto: String): AudioPcm {
        exigirForaDaThreadPrincipal("sintetizar áudio com Kokoro")
        val falanteId = resolverFalanteId(vozId)
        return lock.withLock {
            check(!fechado) { "MotorKokoro já foi fechado." }
            val instancia = tts ?: run {
                carregar()
                checkNotNull(tts) { "Falha ao inicializar OfflineTts." }
            }
            val gerado = instancia.generate(
                text = texto,
                sid = falanteId,
                speed = 1.0f,
            )
            val taxa = if (gerado.sampleRate > 0) {
                gerado.sampleRate
            } else {
                instancia.sampleRate().takeIf { it > 0 } ?: TAXA_PADRAO_HZ
            }
            AudioPcm(
                amostras = gerado.samples,
                taxaAmostragem = taxa,
            )
        }
    }

    override fun close() {
        lock.withLock {
            fechado = true
            val instancia = tts
            tts = null
            instancia?.release()
        }
    }

    companion object {
        const val THREADS_PADRAO: Int = 4
        const val TAXA_PADRAO_HZ: Int = 24_000

        private const val ASSET_MODELO = "kokoro/model.onnx"
        private const val ASSET_VOZES = "kokoro/voices.bin"
        private const val ASSET_TOKENS = "kokoro/tokens.txt"
        private const val ASSET_ESPEAK_DIR = "kokoro/espeak-ng-data"
        private const val LANG_PT_BR = "pt-br"

        private const val DIR_ESPEAK_NOME = "espeak-ng-data"
        private const val ARQUIVO_MARCADOR = ".completo"
        private const val PREFIXO_VERSAO_MARCADOR = "v1:"
        private val ARQUIVOS_ESSENCIAIS_ESPEAK = listOf(
            "phontab",
            "phondata",
            "phonindex",
            "intonations",
            "pt_dict",
        )

        private val copyLock = Any()

        /**
         * Resolve o ID canônico de voz (ex.: `"kokoro:pf_dora"`) a partir de nomes aceitos
         * como `"kokoro:pf_dora"`, `"pf_dora"` ou `"dora"`.
         */
        fun normalizarVozId(voz: String): String {
            val limpo = voz.trim()
            if (limpo.isEmpty()) {
                throw IllegalArgumentException("Voz vazia.")
            }
            val lower = limpo.lowercase()
            for (info in VOZES_KOKORO) {
                val curto = info.id.removePrefix("kokoro:")
                if (lower == info.id.lowercase() ||
                    lower == curto.lowercase() ||
                    lower == info.nome.lowercase()
                ) {
                    return info.id
                }
            }
            throw IllegalArgumentException("Voz Kokoro desconhecida: $voz")
        }

        /** Resolve o `sid` numérico do falante Kokoro (`pf_dora=42`, `pm_alex=43`, `pm_santa=44`). */
        fun resolverFalanteId(vozId: String): Int {
            val canonico = normalizarVozId(vozId)
            val info = VOZES_KOKORO.firstOrNull { it.id == canonico }
                ?: throw IllegalArgumentException("Voz Kokoro desconhecida: $vozId")
            return info.falanteId
        }

        /**
         * Garante que `assets/kokoro/espeak-ng-data` esteja copiado completamente em
         * `context.filesDir/espeak-ng-data`. A cópia é feita em diretório temporário e
         * promovida atomicamente; se estiver ausente ou incompleta, é refeita.
         */
        fun garantirEspeakData(context: Context): File {
            exigirForaDaThreadPrincipal("copiar espeak-ng-data")
            val filesDir = context.applicationContext.filesDir
            val destino = File(filesDir, DIR_ESPEAK_NOME)

            synchronized(copyLock) {
                if (espeakCompleto(destino)) {
                    return destino
                }

                limparDiretoriosTemporarios(filesDir)

                val tmpDir = File(filesDir, "$DIR_ESPEAK_NOME.tmp-${System.nanoTime()}")
                var promovido = false
                try {
                    if (!tmpDir.mkdirs()) {
                        throw IOException("Não foi possível criar diretório temporário: $tmpDir")
                    }
                    val totalArquivos = copiarAssetRecursivo(
                        assets = context.applicationContext.assets,
                        assetPath = ASSET_ESPEAK_DIR,
                        destino = tmpDir,
                    )
                    if (totalArquivos <= 0) {
                        throw IOException("Nenhum arquivo encontrado em assets/$ASSET_ESPEAK_DIR")
                    }
                    for (essencial in ARQUIVOS_ESSENCIAIS_ESPEAK) {
                        val arq = File(tmpDir, essencial)
                        if (!arq.isFile || arq.length() <= 0L) {
                            throw IOException("Arquivo essencial do espeak-ng-data ausente: $essencial")
                        }
                    }

                    gravarMarcadorComSync(File(tmpDir, ARQUIVO_MARCADOR), totalArquivos)

                    var antigo: File? = null
                    if (destino.exists()) {
                        antigo = File(filesDir, "$DIR_ESPEAK_NOME.old-${System.nanoTime()}")
                        moverDiretorioAtomico(destino, antigo)
                    }

                    try {
                        moverDiretorioAtomico(tmpDir, destino)
                        promovido = true
                    } catch (e: IOException) {
                        if (antigo != null && antigo.exists() && !destino.exists()) {
                            try {
                                moverDiretorioAtomico(antigo, destino)
                            } catch (_: Throwable) {
                            }
                        }
                        throw e
                    } finally {
                        if (antigo != null && antigo.exists()) {
                            antigo.deleteRecursively()
                        }
                    }
                } finally {
                    if (!promovido && tmpDir.exists()) {
                        tmpDir.deleteRecursively()
                    }
                }

                if (!espeakCompleto(destino)) {
                    throw IOException("Cópia de espeak-ng-data falhou na validação final.")
                }
                return destino
            }
        }

        private fun exigirForaDaThreadPrincipal(acao: String) {
            check(Looper.myLooper() != Looper.getMainLooper()) {
                "Não é permitido $acao na thread principal."
            }
        }

        private fun espeakCompleto(dir: File): Boolean {
            if (!dir.isDirectory) return false
            val marcador = File(dir, ARQUIVO_MARCADOR)
            if (!marcador.isFile) return false
            val texto = runCatching { marcador.readText(Charsets.UTF_8).trim() }.getOrNull()
                ?: return false
            if (!texto.startsWith(PREFIXO_VERSAO_MARCADOR)) return false
            val esperado = texto.removePrefix(PREFIXO_VERSAO_MARCADOR).toIntOrNull()
                ?: return false
            if (esperado <= 0) return false

            for (essencial in ARQUIVOS_ESSENCIAIS_ESPEAK) {
                val arq = File(dir, essencial)
                if (!arq.isFile || arq.length() <= 0L) return false
            }

            var encontrados = 0
            for (item in dir.walkTopDown()) {
                if (item.isFile && item.name != ARQUIVO_MARCADOR) {
                    encontrados++
                }
            }
            return encontrados == esperado
        }

        private fun copiarAssetRecursivo(
            assets: AssetManager,
            assetPath: String,
            destino: File,
        ): Int {
            val filhos = assets.list(assetPath)
            if (filhos != null && filhos.isNotEmpty()) {
                if (!destino.exists() && !destino.mkdirs()) {
                    throw IOException("Não foi possível criar diretório: $destino")
                }
                var total = 0
                for (filho in filhos) {
                    total += copiarAssetRecursivo(
                        assets = assets,
                        assetPath = "$assetPath/$filho",
                        destino = File(destino, filho),
                    )
                }
                return total
            }

            return try {
                assets.open(assetPath).use { entrada ->
                    destino.parentFile?.mkdirs()
                    FileOutputStream(destino).use { saida ->
                        entrada.copyTo(saida, bufferSize = 16 * 1024)
                    }
                }
                1
            } catch (_: FileNotFoundException) {
                destino.mkdirs()
                0
            }
        }

        private fun gravarMarcadorComSync(arquivo: File, totalArquivos: Int) {
            FileOutputStream(arquivo).use { fos ->
                fos.write("$PREFIXO_VERSAO_MARCADOR$totalArquivos\n".toByteArray(Charsets.UTF_8))
                fos.flush()
                fos.fd.sync()
            }
        }

        private fun moverDiretorioAtomico(origem: File, destino: File) {
            try {
                Files.move(
                    origem.toPath(),
                    destino.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                if (!origem.renameTo(destino)) {
                    Files.move(origem.toPath(), destino.toPath())
                }
            }
        }

        private fun limparDiretoriosTemporarios(filesDir: File) {
            val filhos = filesDir.listFiles() ?: return
            for (filho in filhos) {
                if (filho.name.startsWith("$DIR_ESPEAK_NOME.tmp-") ||
                    filho.name.startsWith("$DIR_ESPEAK_NOME.old-")
                ) {
                    filho.deleteRecursively()
                }
            }
        }
    }
}
