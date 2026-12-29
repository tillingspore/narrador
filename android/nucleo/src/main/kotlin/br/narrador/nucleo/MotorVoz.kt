package br.narrador.nucleo

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom

/** Voz padrão do aplicativo Android (Kokoro multi-lang v1.0). */
const val VOZ_PADRAO: String = "kokoro:pf_dora"

/** Metadados de uma voz disponível para síntese. */
data class VozInfo(
    val id: String,
    val nome: String,
    val motor: String,
    val falanteId: Int,
    val descricao: String,
)

/** Vozes Kokoro fixas conforme `docs/ANDROID.md`. */
val VOZES_KOKORO: List<VozInfo> = listOf(
    VozInfo(
        id = "kokoro:pf_dora",
        nome = "Dora",
        motor = "kokoro",
        falanteId = 42,
        descricao = "Feminina, expressiva (Kokoro)",
    ),
    VozInfo(
        id = "kokoro:pm_alex",
        nome = "Alex",
        motor = "kokoro",
        falanteId = 43,
        descricao = "Masculina, expressiva (Kokoro)",
    ),
    VozInfo(
        id = "kokoro:pm_santa",
        nome = "Santa",
        motor = "kokoro",
        falanteId = 44,
        descricao = "Masculina, madura (Kokoro)",
    ),
)

/**
 * Calcula o nome canônico de arquivo de áudio de uma frase conforme `contrato/PROTOCOLO.md`
 * e `docs/ANDROID.md`: SHA-256 (hex minúsculo) de `voz + "\n" + texto`, seguido de `.ogg`.
 */
fun nomeArquivoAudio(vozId: String, texto: String): String {
    val chave = "$vozId\n$texto"
    nomesDeAudio[chave]?.let { return it }
    // Limite simples de memória: cabe mais de um romance antes de recomeçar.
    if (nomesDeAudio.size >= MAXIMO_NOMES_EM_MEMORIA) nomesDeAudio.clear()
    return "${sha256Hex(chave)}.ogg".also { nomesDeAudio[chave] = it }
}

private const val MAXIMO_NOMES_EM_MEMORIA = 60_000
private val nomesDeAudio = java.util.concurrent.ConcurrentHashMap<String, String>()

/** Áudio PCM mono em ponto flutuante `[-1.0, 1.0]` devolvido pelo motor de voz. */
class AudioPcm(
    val amostras: FloatArray,
    val taxaAmostragem: Int,
) {
    /** Duração estimada das amostras PCM em milissegundos. */
    val duracaoMs: Long
        get() = if (taxaAmostragem <= 0 || amostras.isEmpty()) {
            0L
        } else {
            ((amostras.size.toDouble() / taxaAmostragem) * 1000.0).toLong()
        }
}

/** Resultado da gravação de um arquivo de áudio de frase. */
data class AudioGerado(
    val arquivo: Path,
    val duracaoMs: Long,
    val bytes: Long,
)

/**
 * Porta do motor de síntese de voz (ex.: Kokoro via sherpa-onnx ou Piper).
 * O módulo `app` implementa esta interface usando o motor nativo.
 */
interface MotorVoz {
    /** Sintetiza [texto] com a voz [vozId] e devolve áudio PCM mono. */
    fun sintetizar(vozId: String, texto: String): AudioPcm

    /** Gera silêncio PCM para frases sem conteúdo pronunciável. */
    fun silencio(duracaoMs: Long = 250L, taxaAmostragem: Int = 24_000): AudioPcm {
        val qtd = maxOf(1, ((taxaAmostragem * duracaoMs) / 1000L).toInt())
        return AudioPcm(FloatArray(qtd), taxaAmostragem)
    }
}

/**
 * Porta do codificador de áudio que grava PCM em um arquivo `.ogg` (Opus) e devolve
 * o arquivo gravado com sua duração real.
 */
interface CodificadorAudio {
    /** Codifica [pcm] em [destino] e informa a duração real em milissegundos e o tamanho em bytes. */
    fun codificar(pcm: AudioPcm, destino: Path): AudioGerado
}

/**
 * Contrato de síntese usado pelo [Gerador]: recebe voz, texto e arquivo de destino e produz
 * um arquivo de áudio válido com duração positiva.
 */
interface SintetizadorAudio {
    fun gerar(vozId: String, texto: String, destino: Path): AudioGerado
}

/**
 * Implementação padrão de [SintetizadorAudio] que combina [MotorVoz] e [CodificadorAudio],
 * gravando sempre em arquivo temporário com fsync e rename atômico.
 */
class SintetizadorPadrao(
    private val motor: MotorVoz,
    private val codificador: CodificadorAudio,
) : SintetizadorAudio {
    private val random = SecureRandom()

    override fun gerar(vozId: String, texto: String, destino: Path): AudioGerado {
        val pasta = destino.toAbsolutePath().parent
            ?: throw IOException("Destino de áudio sem diretório pai: $destino")
        Files.createDirectories(pasta)

        val pcm = if (!temConteudoPronunciavel(texto)) {
            motor.silencio()
        } else {
            val gerado = motor.sintetizar(vozId, texto)
            if (gerado.amostras.isEmpty()) motor.silencio() else gerado
        }

        val sufixo = java.lang.Long.toHexString(random.nextLong())
        val tmp = pasta.resolve(".${destino.fileName}.$sufixo.tmp")
        var movido = false
        try {
            val res = codificador.codificar(pcm, tmp)
            if (!Files.isRegularFile(tmp)) {
                throw IOException("Codificador não gravou o arquivo temporário de áudio.")
            }
            val tamanho = Files.size(tmp)
            if (tamanho <= 0L || res.duracaoMs <= 0L) {
                throw IOException("Áudio codificado está vazio ou sem duração.")
            }
            moverComFsync(tmp, destino)
            movido = true
            return AudioGerado(
                arquivo = destino,
                duracaoMs = res.duracaoMs,
                bytes = tamanho,
            )
        } finally {
            if (!movido) {
                ignorarErro { Files.deleteIfExists(tmp) }
            }
        }
    }
}
