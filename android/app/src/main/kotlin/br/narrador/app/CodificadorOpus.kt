package br.narrador.app

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import br.narrador.nucleo.AudioGerado
import br.narrador.nucleo.AudioPcm
import br.narrador.nucleo.CodificadorAudio
import java.io.IOException
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.SecureRandom
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Codifica PCM mono em ponto flutuante (24 kHz) para OGG Opus usando
 * `MediaCodec` (`audio/opus`) e `MediaMuxer` (`MUXER_OUTPUT_OGG`, API 29+).
 *
 * - Grava sempre em arquivo temporário na pasta de destino, faz `fsync` e rename atômico.
 * - Compensa o lookahead do Opus e drena até `BUFFER_FLAG_END_OF_STREAM` sem cortar o final.
 * - Devolve a duração real medida no arquivo OGG gravado.
 */
class CodificadorOpus(
    private val taxaBitsBps: Int = BITRATE_PADRAO_BPS,
) : CodificadorAudio {

    init {
        require(taxaBitsBps in 6_000..510_000) { "Taxa de bits Opus inválida: $taxaBitsBps" }
    }

    private val random = SecureRandom()

    override fun codificar(pcm: AudioPcm, destino: Path): AudioGerado {
        require(pcm.taxaAmostragem > 0) { "Taxa de amostragem inválida: ${pcm.taxaAmostragem}" }
        require(pcm.amostras.isNotEmpty()) { "PCM vazio não pode ser codificado." }

        val pasta = destino.toAbsolutePath().parent
            ?: throw IOException("Destino sem diretório pai: $destino")
        Files.createDirectories(pasta)

        val pcmPronto = garantirTaxaSuportada(pcm)
        val sufixo = java.lang.Long.toHexString(random.nextLong())
        val tmp = pasta.resolve(".${destino.fileName}.$sufixo.tmp")
        var movido = false

        try {
            codificarParaOgg(pcmPronto, tmp)

            if (!Files.isRegularFile(tmp)) {
                throw IOException("Codificador Opus não gerou o arquivo temporário.")
            }
            val tamanho = Files.size(tmp)
            if (tamanho <= 0L) {
                throw IOException("Arquivo Opus gerado está vazio.")
            }

            val duracaoRealMs = lerDuracaoRealMs(tmp, pcmPronto.duracaoMs)
            moverAtomicoComFsync(tmp, destino)
            movido = true

            return AudioGerado(
                arquivo = destino,
                duracaoMs = duracaoRealMs,
                bytes = Files.size(destino),
            )
        } finally {
            if (!movido) {
                try {
                    Files.deleteIfExists(tmp)
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun codificarParaOgg(pcm: AudioPcm, destinoTmp: Path) {
        val taxa = pcm.taxaAmostragem
        val amostras = pcm.amostras
        // Compensa o lookahead algorítmico do Opus (~312 amostras @ 48 kHz = 6,5 ms)
        // para que o encoder emita todas as amostras reais antes do EOS.
        val amostrasLookahead = ceil(taxa * (OPUS_LOOKAHEAD_48K.toDouble() / 48_000.0)).toInt()
        val totalAmostrasEnviar = amostras.size + amostrasLookahead

        val formatoEntrada = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_OPUS,
            taxa,
            1,
        ).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, taxaBitsBps)
            setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
        }

        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
        var muxer: MediaMuxer? = null
        var codecIniciado = false
        var muxerIniciado = false
        var muxerParado = false

        try {
            codec.configure(formatoEntrada, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            codecIniciado = true

            muxer = MediaMuxer(
                destinoTmp.toAbsolutePath().toString(),
                MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG,
            )

            val bufferInfo = MediaCodec.BufferInfo()
            var faixaMuxer = -1
            var amostrasEnviadas = 0
            var inputEos = false
            var outputEos = false
            var ultimoPtsUs = 0L
            var timeoutsAposEos = 0

            while (!outputEos) {
                if (!inputEos) {
                    val inputIndex = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (inputIndex >= 0) {
                        val inputBuffer = codec.getInputBuffer(inputIndex)
                            ?: throw IOException("Buffer de entrada nulo no MediaCodec Opus.")
                        inputBuffer.clear()
                        inputBuffer.order(ByteOrder.LITTLE_ENDIAN)

                        if (amostrasEnviadas < totalAmostrasEnviar) {
                            val capacidadeAmostras = inputBuffer.remaining() / 2
                            check(capacidadeAmostras > 0) { "Buffer de entrada pequeno demais no MediaCodec Opus." }
                            val qtd = minOf(capacidadeAmostras, totalAmostrasEnviar - amostrasEnviadas)
                            val ptsUs = (amostrasEnviadas.toLong() * 1_000_000L) / taxa
                            for (i in 0 until qtd) {
                                val idx = amostrasEnviadas + i
                                val valor = if (idx < amostras.size) {
                                    floatParaPcm16(amostras[idx])
                                } else {
                                    0.toShort()
                                }
                                inputBuffer.putShort(valor)
                            }
                            codec.queueInputBuffer(inputIndex, 0, qtd * 2, ptsUs, 0)
                            amostrasEnviadas += qtd
                        } else {
                            val ptsUs = (amostrasEnviadas.toLong() * 1_000_000L) / taxa
                            codec.queueInputBuffer(
                                inputIndex,
                                0,
                                0,
                                ptsUs,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                            inputEos = true
                        }
                    }
                }

                // Drena toda a saída disponível até esvaziar ou receber EOS.
                var continuarDrenando = true
                while (continuarDrenando && !outputEos) {
                    val esperaUs = if (inputEos) TIMEOUT_US else 0L
                    val outputIndex = codec.dequeueOutputBuffer(bufferInfo, esperaUs)
                    when {
                        outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            continuarDrenando = false
                            if (inputEos) {
                                timeoutsAposEos++
                                if (timeoutsAposEos > MAX_TIMEOUTS_APOS_EOS) {
                                    throw IOException("Tempo esgotado aguardando EOS do codificador Opus.")
                                }
                            }
                        }

                        outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (muxerIniciado) {
                                throw IOException("Formato de saída do codificador Opus mudou após o início do muxer.")
                            }
                            faixaMuxer = muxer.addTrack(codec.outputFormat)
                            muxer.start()
                            muxerIniciado = true
                        }

                        outputIndex >= 0 -> {
                            timeoutsAposEos = 0
                            val ehConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            val ehEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0

                            if (!ehConfig && bufferInfo.size > 0) {
                                if (!muxerIniciado) {
                                    faixaMuxer = muxer.addTrack(codec.outputFormat)
                                    muxer.start()
                                    muxerIniciado = true
                                }
                                val outputBuffer = codec.getOutputBuffer(outputIndex)
                                    ?: throw IOException("Buffer de saída nulo no MediaCodec Opus.")
                                outputBuffer.position(bufferInfo.offset)
                                outputBuffer.limit(bufferInfo.offset + bufferInfo.size)
                                if (bufferInfo.presentationTimeUs < ultimoPtsUs) {
                                    bufferInfo.presentationTimeUs = ultimoPtsUs
                                }
                                muxer.writeSampleData(faixaMuxer, outputBuffer, bufferInfo)
                                ultimoPtsUs = bufferInfo.presentationTimeUs
                            }

                            codec.releaseOutputBuffer(outputIndex, false)
                            if (ehEos) {
                                outputEos = true
                            }
                        }
                    }
                }
            }

            if (!muxerIniciado) {
                throw IOException("Codificador Opus terminou sem produzir pacotes de áudio.")
            }
            muxer.stop()
            muxerParado = true
        } finally {
            if (codecIniciado) {
                ignorarErro { codec.stop() }
            }
            ignorarErro { codec.release() }

            if (muxer != null) {
                if (muxerIniciado && !muxerParado) {
                    ignorarErro { muxer.stop() }
                }
                ignorarErro { muxer.release() }
            }
        }
    }

    private fun lerDuracaoRealMs(arquivo: Path, fallbackMs: Long): Long {
        val caminho = arquivo.toAbsolutePath().toString()

        val porRetriever = runCatching {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(caminho)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            } finally {
                ignorarErro { retriever.release() }
            }
        }.getOrNull()
        if (porRetriever != null && porRetriever > 0L) {
            return porRetriever
        }

        val porExtractor = runCatching {
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(caminho)
                var duracaoUs: Long? = null
                for (i in 0 until extractor.trackCount) {
                    val fmt = extractor.getTrackFormat(i)
                    if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
                        duracaoUs = fmt.getLong(MediaFormat.KEY_DURATION)
                        break
                    }
                }
                duracaoUs?.let { it / 1_000L }
            } finally {
                ignorarErro { extractor.release() }
            }
        }.getOrNull()
        if (porExtractor != null && porExtractor > 0L) {
            return porExtractor
        }

        return maxOf(1L, fallbackMs)
    }

    private fun moverAtomicoComFsync(origemTmp: Path, destino: Path) {
        FileChannel.open(origemTmp, StandardOpenOption.WRITE).use { it.force(true) }
        try {
            Files.move(
                origemTmp,
                destino,
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(origemTmp, destino, StandardCopyOption.REPLACE_EXISTING)
        }
        destino.toAbsolutePath().parent?.let { pasta ->
            ignorarErro {
                FileChannel.open(pasta, StandardOpenOption.READ).use { it.force(true) }
            }
        }
    }

    private fun garantirTaxaSuportada(pcm: AudioPcm): AudioPcm {
        if (pcm.taxaAmostragem in TAXAS_OPUS_SUPORTADAS) {
            return pcm
        }
        val destinoHz = 24_000
        val origem = pcm.amostras
        val novoTamanho = maxOf(
            1,
            ((origem.size.toDouble() * destinoHz) / pcm.taxaAmostragem).roundToInt(),
        )
        val reamostrado = FloatArray(novoTamanho)
        val fator = pcm.taxaAmostragem.toDouble() / destinoHz.toDouble()
        for (i in 0 until novoTamanho) {
            val pos = i * fator
            val i0 = floor(pos).toInt().coerceIn(0, origem.lastIndex)
            val i1 = (i0 + 1).coerceAtMost(origem.lastIndex)
            val frac = (pos - i0).toFloat()
            reamostrado[i] = origem[i0] + (origem[i1] - origem[i0]) * frac
        }
        return AudioPcm(amostras = reamostrado, taxaAmostragem = destinoHz)
    }

    private fun floatParaPcm16(amostra: Float): Short {
        val limitada = amostra.coerceIn(-1.0f, 1.0f)
        val escalada = (limitada * 32767.0f).roundToInt().coerceIn(-32768, 32767)
        return escalada.toShort()
    }

    private inline fun ignorarErro(bloco: () -> Unit) {
        try {
            bloco()
        } catch (_: Throwable) {
        }
    }

    companion object {
        const val BITRATE_PADRAO_BPS: Int = 32_000
        private const val TIMEOUT_US: Long = 10_000L
        private const val MAX_TIMEOUTS_APOS_EOS: Int = 500
        private const val OPUS_LOOKAHEAD_48K: Int = 312
        private val TAXAS_OPUS_SUPORTADAS = setOf(8_000, 12_000, 16_000, 24_000, 48_000)
    }
}
