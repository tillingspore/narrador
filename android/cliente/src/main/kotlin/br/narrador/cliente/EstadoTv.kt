package br.narrador.cliente

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption

private val JSON_ESTADO = Json {
    ignoreUnknownKeys = true
    prettyPrint = true
    encodeDefaults = true
}

internal fun gravarArquivoAtomico(destino: Path, bytes: ByteArray) {
    val pasta = destino.toAbsolutePath().parent
    if (pasta != null) Files.createDirectories(pasta)
    val tmp = if (pasta != null) {
        pasta.resolve(".${destino.fileName}.tmp")
    } else {
        Paths.get("${destino}.tmp")
    }
    FileOutputStream(tmp.toFile()).use { out ->
        out.write(bytes)
        out.flush()
        runCatching { out.fd.sync() }
    }
    try {
        Files.move(tmp, destino, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    } catch (_: AtomicMoveNotSupportedException) {
        Files.move(tmp, destino, StandardCopyOption.REPLACE_EXISTING)
    }
}

/** Última posição que o telefone confirmou com `204` em `PUT /v1/livros/{id}/posicao`. */
@Serializable
data class PosicaoConfirmada(
    val livroId: String,
    val capitulo: Int,
    val frase: Int,
)

/** Estado persistido da TV (chave de acesso e impressão SHA-256 do certificado). */
@Serializable
data class EstadoTv(
    val host: String,
    val porta: Int = PORTA_PROTOCOLO_PADRAO,
    val nome: String = "TV",
    val chave: String,
    @SerialName("impressao_cert_sha256")
    val impressaoCertSha256: String,
    @SerialName("ultima_posicao_confirmada")
    val ultimaPosicaoConfirmada: PosicaoConfirmada? = null,
) {
    /** Salva o estado de forma atômica em [arquivo]. */
    fun salvar(arquivo: Path) {
        val json = JSON_ESTADO.encodeToString(serializer(), this)
        gravarArquivoAtomico(arquivo, json.toByteArray(Charsets.UTF_8))
    }

    /** Salva o estado de forma atômica em [arquivo]. */
    fun salvar(arquivo: File) = salvar(arquivo.toPath())

    companion object {
        /** Lê o estado salvo em [arquivo], ou retorna `null` se não existir ou for inválido. */
        fun carregar(arquivo: Path): EstadoTv? = runCatching {
            val file = arquivo.toFile()
            if (!file.isFile) return null
            val texto = String(file.readBytes(), Charsets.UTF_8)
            JSON_ESTADO.decodeFromString(serializer(), texto)
        }.getOrNull()

        /** Lê o estado salvo em [arquivo], ou retorna `null` se não existir ou for inválido. */
        fun carregar(arquivo: File): EstadoTv? = carregar(arquivo.toPath())

        /** Caminho padrão do arquivo de estado do CLI. */
        fun caminhoPadrao(): Path =
            Paths.get(System.getProperty("user.home"), ".config", "narrador-tv", "estado.json")
    }
}
