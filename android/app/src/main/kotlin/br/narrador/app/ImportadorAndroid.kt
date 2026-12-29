package br.narrador.app

import android.content.Context
import android.net.Uri
import android.os.Looper
import android.provider.OpenableColumns
import br.narrador.nucleo.Biblioteca
import br.narrador.nucleo.ErroImportacao
import br.narrador.nucleo.LivroMeta
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.util.Locale

/**
 * Importação segura de arquivos TXT e EPUB a partir do seletor do sistema (URI)
 * ou de arquivo local em `getExternalFilesDir` (somente teste debug), com limite de tamanho.
 */
object ImportadorAndroid {

    const val LIMITE_TXT_BYTES: Long = 20L * 1024L * 1024L
    const val LIMITE_EPUB_BYTES: Long = 100L * 1024L * 1024L

    fun importarDeUri(
        context: Context,
        uri: Uri,
        biblioteca: Biblioteca,
        vozPadrao: String,
    ): LivroMeta {
        exigirForaDaMain()
        val resolver = context.applicationContext.contentResolver

        var nomeArquivo: String? = null
        var tamanhoInformado: Long? = null
        resolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idxNome = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idxNome >= 0 && !cursor.isNull(idxNome)) {
                    nomeArquivo = cursor.getString(idxNome)
                }
                val idxTam = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (idxTam >= 0 && !cursor.isNull(idxTam)) {
                    val tam = cursor.getLong(idxTam)
                    if (tam >= 0L) tamanhoInformado = tam
                }
            }
        }

        val mime = resolver.getType(uri)?.lowercase(Locale.ROOT).orEmpty()
        val nomeLimpo = nomeArquivo?.trim()?.takeIf { it.isNotEmpty() } ?: "livro"
        val lowerNome = nomeLimpo.lowercase(Locale.ROOT)
        val limiteBytes = if (lowerNome.endsWith(".txt")) LIMITE_TXT_BYTES else LIMITE_EPUB_BYTES

        if (tamanhoInformado != null && tamanhoInformado > limiteBytes) {
            throw ErroImportacao(mensagemLimiteExcedido(limiteBytes))
        }

        val tmp = File.createTempFile("import_narrador_", ".tmp", context.applicationContext.cacheDir)
        try {
            val entrada = resolver.openInputStream(uri)
                ?: throw ErroImportacao("Não foi possível abrir o arquivo selecionado.")
            var lidosTotal = 0L
            entrada.use { input ->
                FileOutputStream(tmp).use { output ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        lidosTotal += n.toLong()
                        if (lidosTotal > limiteBytes) {
                            throw ErroImportacao(mensagemLimiteExcedido(limiteBytes))
                        }
                        output.write(buf, 0, n)
                    }
                    output.flush()
                }
            }
            if (lidosTotal <= 0L) {
                throw ErroImportacao("O arquivo selecionado está vazio.")
            }

            val formato = detectarFormato(tmp, nomeLimpo, mime)
            if (formato == FormatoLivro.TXT && lidosTotal > LIMITE_TXT_BYTES) {
                throw ErroImportacao(mensagemLimiteExcedido(LIMITE_TXT_BYTES))
            }
            val tituloPadrao = nomeSemExtensao(nomeLimpo)
            return when (formato) {
                FormatoLivro.EPUB -> biblioteca.importarEpub(tmp.toPath(), tituloPadrao, vozPadrao)
                FormatoLivro.TXT -> biblioteca.importarTxt(tmp.toPath(), tituloPadrao, vozPadrao)
            }
        } finally {
            ignorarFalha { tmp.delete() }
        }
    }

    /**
     * Importa um arquivo colocado em `context.getExternalFilesDir(null)` (usado pelos testes debug).
     * Rejeita qualquer tentativa de travessia de diretório.
     */
    fun importarDeExternalFilesDir(
        context: Context,
        nomeArquivo: String,
        biblioteca: Biblioteca,
        vozPadrao: String,
    ): LivroMeta {
        exigirForaDaMain()
        val limpo = nomeArquivo.trim()
        if (limpo.isEmpty() || '/' in limpo || '\\' in limpo || ".." in limpo || '\u0000' in limpo) {
            throw ErroImportacao("Nome de arquivo inválido para importação: $nomeArquivo")
        }

        val baseDir = context.applicationContext.getExternalFilesDir(null)
            ?: throw IOException("Diretório getExternalFilesDir indisponível.")
        val baseCanon = baseDir.canonicalFile
        val alvo = File(baseCanon, limpo).canonicalFile
        if (alvo.parentFile != baseCanon || !alvo.isFile) {
            throw ErroImportacao("Arquivo não encontrado em externalFilesDir: $limpo")
        }

        val tamanho = Files.size(alvo.toPath())
        if (tamanho <= 0L) {
            throw ErroImportacao("Arquivo vazio: $limpo")
        }

        val formato = detectarFormato(alvo, limpo, "")
        val limite = if (formato == FormatoLivro.EPUB) LIMITE_EPUB_BYTES else LIMITE_TXT_BYTES
        if (tamanho > limite) {
            throw ErroImportacao(mensagemLimiteExcedido(limite))
        }
        val tituloPadrao = nomeSemExtensao(limpo)
        return when (formato) {
            FormatoLivro.EPUB -> biblioteca.importarEpub(alvo.toPath(), tituloPadrao, vozPadrao)
            FormatoLivro.TXT -> biblioteca.importarTxt(alvo.toPath(), tituloPadrao, vozPadrao)
        }
    }

    private enum class FormatoLivro { TXT, EPUB }

    private fun detectarFormato(arquivo: File, nome: String, mime: String): FormatoLivro {
        val lower = nome.lowercase(Locale.ROOT)
        val ehZip = temAssinaturaZip(arquivo)
        return when {
            lower.endsWith(".epub") -> FormatoLivro.EPUB
            lower.endsWith(".txt") -> FormatoLivro.TXT
            mime == "application/epub+zip" || ehZip -> FormatoLivro.EPUB
            mime.startsWith("text/") -> FormatoLivro.TXT
            else -> throw ErroImportacao("Formato não suportado ($nome). Escolha um arquivo .txt ou .epub.")
        }
    }

    private fun temAssinaturaZip(arquivo: File): Boolean {
        val cab = ByteArray(4)
        val lidos = runCatching {
            arquivo.inputStream().use { it.read(cab) }
        }.getOrDefault(0)
        return lidos == 4 &&
            cab[0] == 0x50.toByte() &&
            cab[1] == 0x4B.toByte() &&
            cab[2] == 0x03.toByte() &&
            cab[3] == 0x04.toByte()
    }

    private fun nomeSemExtensao(nome: String): String {
        val ponto = nome.lastIndexOf('.')
        val base = if (ponto > 0) nome.substring(0, ponto) else nome
        return base.trim().ifEmpty { "Livro" }
    }

    private fun mensagemLimiteExcedido(limiteBytes: Long): String {
        val mb = limiteBytes / (1024L * 1024L)
        return "O arquivo ultrapassa o limite máximo permitido de $mb MB."
    }

    private fun exigirForaDaMain() {
        check(Looper.myLooper() != Looper.getMainLooper()) {
            "ImportadorAndroid não pode rodar na thread principal."
        }
    }
}
