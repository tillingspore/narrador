package br.narrador.nucleo

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.security.SecureRandom

internal val JSON_PADRAO: Json = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
    prettyPrint = false
}

private val RANDOM_SEGURO = SecureRandom()

private val RE_ID_SEGURO = Regex("""^[A-Za-z0-9_-]{1,64}$""")
private val RE_NOME_AUDIO_SEGURO = Regex("""^[0-9a-f]{64}\.ogg$""")
private val RE_CHAR_INSEGURO = Regex("""[^A-Za-z0-9_-]+""")

private const val DIGITOS_HEX = "0123456789abcdef"

/** Calcula SHA-256 em hexadecimal minúsculo de [bytes]. */
fun sha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    // Sem String.format: no Android ele custa caro e o estado de um romance pede milhares de hashes.
    val hex = CharArray(digest.size * 2)
    for ((i, b) in digest.withIndex()) {
        val v = b.toInt() and 0xFF
        hex[i * 2] = DIGITOS_HEX[v ushr 4]
        hex[i * 2 + 1] = DIGITOS_HEX[v and 0x0F]
    }
    return String(hex)
}

/** Calcula SHA-256 em hexadecimal minúsculo da string UTF-8 [texto]. */
fun sha256Hex(texto: String): String = sha256Hex(texto.toByteArray(Charsets.UTF_8))

/** Valida que [id] contém apenas `[A-Za-z0-9_-]` (sem pontos, barras ou travessia). */
internal fun validarIdSeguro(id: String): String {
    require(RE_ID_SEGURO.matches(id)) { "Identificador inválido: $id" }
    return id
}

/** Valida que [nome] segue estritamente `<sha256-hex>.ogg` sem travessia de caminho. */
fun validarNomeArquivoAudio(nome: String): Boolean = RE_NOME_AUDIO_SEGURO.matches(nome)

/** Sanitiza um identificador (como `vozId`) para nome de diretório seguro. */
internal fun sanitizarParaPasta(valor: String): String {
    val limpo = RE_CHAR_INSEGURO.replace(valor.trim(), "_").trim('_')
    require(limpo.isNotEmpty() && limpo != "." && limpo != "..") { "Nome de pasta inválido: $valor" }
    return limpo
}

/**
 * Resolve [relativo] dentro de [base] garantindo que não escape do diretório [base]
 * nem atravesse links simbólicos.
 */
internal fun resolverDentroDe(base: Path, relativo: String): Path {
    require(relativo.isNotEmpty() && !relativo.contains('\u0000')) { "Caminho relativo inválido" }
    val baseNorm = base.toAbsolutePath().normalize()
    val alvo = baseNorm.resolve(relativo).normalize()
    require(alvo.startsWith(baseNorm) && alvo != baseNorm) {
        "Caminho escapa do diretório permitido: $relativo"
    }
    return alvo
}

/**
 * Grava [conteudo] em [destino] de forma atômica: arquivo temporário na mesma pasta,
 * `fsync` (`FileChannel.force(true)`) e rename atômico.
 */
internal fun gravarAtomico(destino: Path, conteudo: ByteArray) {
    val pasta = destino.toAbsolutePath().parent
        ?: throw IOException("Destino sem diretório pai: $destino")
    Files.createDirectories(pasta)

    val sufixo = Long.toHexString(RANDOM_SEGURO.nextLong())
    val tmp = pasta.resolve(".${destino.fileName}.$sufixo.tmp")
    var movido = false
    try {
        FileChannel.open(
            tmp,
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.WRITE,
        ).use { canal ->
            val buf = ByteBuffer.wrap(conteudo)
            while (buf.hasRemaining()) {
                canal.write(buf)
            }
            canal.force(true)
        }

        try {
            Files.move(
                tmp,
                destino,
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tmp, destino, StandardCopyOption.REPLACE_EXISTING)
        }
        movido = true

        // Melhor esforço para fsync do diretório pai no Linux.
        ignorarErro {
            FileChannel.open(pasta, StandardOpenOption.READ).use { it.force(true) }
        }
    } finally {
        if (!movido) {
            ignorarErro { Files.deleteIfExists(tmp) }
        }
    }
}

/** Executa [bloco] descartando qualquer exceção sem gerar aviso de retorno não usado. */
internal inline fun ignorarErro(bloco: () -> Unit) {
    try {
        bloco()
    } catch (_: Throwable) {
        // Melhor esforço
    }
}

/** Serializa [valor] em JSON UTF-8 e grava atomicamente em [destino]. */
internal fun <T> gravarJsonAtomico(destino: Path, valor: T, serializer: KSerializer<T>) {
    val bytes = JSON_PADRAO.encodeToString(serializer, valor).toByteArray(Charsets.UTF_8)
    gravarAtomico(destino, bytes)
}

/** Lê e desserializa um arquivo JSON, retornando `null` se não existir. */
internal fun <T> lerJson(caminho: Path, serializer: KSerializer<T>): T? {
    if (!Files.isRegularFile(caminho)) return null
    val texto = String(Files.readAllBytes(caminho), Charsets.UTF_8)
    return JSON_PADRAO.decodeFromString(serializer, texto)
}

/** Move um arquivo já gravado (como áudio temporário) atomicamente com fsync prévio. */
internal fun moverComFsync(origemTmp: Path, destino: Path) {
    val pasta = destino.toAbsolutePath().parent
        ?: throw IOException("Destino sem diretório pai: $destino")
    Files.createDirectories(pasta)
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
}

private fun Long.Companion.toHexString(valor: Long): String = java.lang.Long.toHexString(valor)
