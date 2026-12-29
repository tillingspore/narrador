package br.narrador.pc

import br.narrador.nucleo.AudioGerado
import br.narrador.nucleo.SintetizadorAudio
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit

data class VozPc(val id: String, val nome: String, val motor: String)

val VOZES_PC = listOf(
    VozPc("chatterbox:contadora", "Contadora (com emoção)", "emocao"),
    VozPc("chatterbox:suspense", "Suspense (com emoção)", "emocao"),
    VozPc("kokoro:pf_dora", "Dora", "kokoro"),
    VozPc("kokoro:pm_alex", "Alex", "kokoro"),
    VozPc("kokoro:pm_santa", "Santa", "kokoro"),
)

/** Processo auxiliar de um motor de voz: um pedido e uma resposta por linha. */
private class Auxiliar(comando: List<String>, private val limiteSeg: Long) : AutoCloseable {
    private val processo = ProcessBuilder(comando).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    private val entrada: BufferedWriter = processo.outputStream.bufferedWriter()
    private val saida: BufferedReader = processo.inputStream.bufferedReader()
    val vivo get() = processo.isAlive

    init {
        val pronto = ler()
        if (pronto["pronto"]?.jsonPrimitive?.booleanOrNull != true) {
            close()
            throw IOException("A voz não carregou: ${pronto["erro"]?.jsonPrimitive?.content}")
        }
    }

    private fun ler() = vigiado { saida.readLine() }
        ?.let { Json.parseToJsonElement(it).jsonObject }
        ?: throw IOException("O processo de voz encerrou.")

    /** Mata o processo se ele passar do limite, para a leitura não ficar presa para sempre. */
    private fun <T> vigiado(bloco: () -> T): T {
        val vigia = Thread {
            try {
                if (!processo.waitFor(limiteSeg, TimeUnit.SECONDS)) processo.destroyForcibly()
            } catch (_: InterruptedException) {
            }
        }.apply { isDaemon = true; start() }
        try {
            return bloco()
        } finally {
            vigia.interrupt()
        }
    }

    fun pedir(voz: String, texto: String, destino: Path): Long {
        entrada.write(buildJsonObject { put("voz", voz); put("texto", texto); put("destino", destino.toString()) }.toString())
        entrada.newLine()
        entrada.flush()
        val r = ler()
        if (r["ok"]?.jsonPrimitive?.booleanOrNull != true) {
            throw IOException("Falha ao gerar a voz: ${r["erro"]?.jsonPrimitive?.content}")
        }
        return r["ms"]?.jsonPrimitive?.longOrNull ?: throw IOException("Resposta sem duração.")
    }

    override fun close() {
        processo.destroy()
    }
}

/**
 * Gera o áudio pelos auxiliares Python. [comando] devolve a linha de comando de cada motor
 * (`emocao` ou `kokoro`), o que permite trocar por um auxiliar falso nos testes.
 */
class SintetizadorPc(
    private val comando: (motor: String) -> List<String>,
    private val limiteSeg: Long = 600,
) : SintetizadorAudio, AutoCloseable {
    private val auxiliares = mutableMapOf<String, Auxiliar>()

    @Synchronized
    override fun gerar(vozId: String, texto: String, destino: Path): AudioGerado {
        val voz = VOZES_PC.firstOrNull { it.id == vozId } ?: throw IOException("Voz desconhecida: $vozId")
        val auxiliar = auxiliares[voz.motor]?.takeIf { it.vivo }
            ?: Auxiliar(comando(voz.motor), limiteSeg).also { auxiliares[voz.motor] = it }
        Files.createDirectories(destino.toAbsolutePath().parent)
        val temporario = destino.resolveSibling(".${destino.fileName}.tmp")
        try {
            val ms = auxiliar.pedir(vozId.substringAfter(':'), texto, temporario.toAbsolutePath())
            val bytes = Files.size(temporario)
            if (bytes <= 0 || ms <= 0) throw IOException("Áudio gerado vazio.")
            Files.move(temporario, destino, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            return AudioGerado(destino, ms, bytes)
        } finally {
            Files.deleteIfExists(temporario)
        }
    }

    @Synchronized
    override fun close() {
        auxiliares.values.forEach { it.close() }
        auxiliares.clear()
    }
}
