package br.narrador.nucleo

import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.EntityResolver
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipInputStream
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/** Erro claro durante a importação de um livro TXT ou EPUB. */
class ErroImportacao(
    mensagem: String,
    causa: Throwable? = null,
) : Exception(mensagem, causa)

/** Tipo semântico de um trecho extraído de um capítulo. */
enum class TipoTrecho {
    TITULO,
    PARAGRAFO,
}

/** Trecho textual extraído de um livro antes da divisão em frases. */
data class TrechoExtraido(
    val tipo: TipoTrecho,
    val texto: String,
)

/** Capítulo extraído de um livro antes da divisão em frases. */
data class CapituloExtraido(
    val titulo: String,
    val trechos: List<TrechoExtraido>,
)

/** Resultado da extração de um arquivo TXT ou EPUB. */
data class LivroExtraido(
    val titulo: String,
    val autor: String = "",
    val capitulos: List<CapituloExtraido>,
    val capaBytes: ByteArray? = null,
    val capaMime: String? = null,
)

/**
 * Limites de segurança e parâmetros para importação de livros.
 *
 * @property limiteDescompactadoBytes Limite máximo total de bytes descompactados de um EPUB (protege contra zip bombs).
 * @property limiteEntradasZip Quantidade máxima de entradas em um arquivo EPUB.
 * @property limiteCaracteres Limite máximo de caracteres de texto no livro.
 * @property tamanhoParteSemSumario Tamanho alvo de cada parte quando o livro não possui títulos de capítulos.
 * @property tamanhoMaxFrase Limite de caracteres por frase.
 */
data class ConfigImportacao(
    val limiteDescompactadoBytes: Long = 256L * MIB,
    val limiteEntradasZip: Int = 10_000,
    val limiteCaracteres: Int = 10_000_000,
    val tamanhoParteSemSumario: Int = 15_000,
    val tamanhoMaxFrase: Int = TAMANHO_MAX_FRASE,
)

private val RE_CAPITULO = Regex(
    """^(?:""" +
        """cap[íi]tulo\s+(?:\d+|[IVXLCDM]+|um|uma|dois|duas|tr[êe]s|quatro|cinco|seis|sete|oito|nove|dez)""" +
        """|cap\.\s*(?:\d+|[IVXLCDM]+)""" +
        """|chapter\s+(?:\d+|[IVXLCDM]+)""" +
        """|parte\s+(?:\d+|[IVXLCDM]+|primeira|segunda|terceira|quarta)""" +
        """|livro\s+(?:\d+|[IVXLCDM]+|primeiro|segundo|terceiro)""" +
        """|pr[óo]logo""" +
        """|ep[íi]logo""" +
        """|introdu[çc][ãa]o""" +
        """|pref[áa]cio""" +
        """|posf[áa]cio""" +
        """|ap[êe]ndice(?:\s+[A-Z\d]+)?""" +
        """)\b.*$""",
    RegexOption.IGNORE_CASE,
)

private val RE_HIFEN_QUEBRA = Regex("""([A-Za-zÁÉÍÓÚÀÂÊÔÃÕÇáéíóúàâêôãõç])-\n([a-záéíóúàâêôãõç])""")
private val RE_QUEBRA_PARAGRAFO = Regex("""\n{2,}""")
private val RE_NUMERO_SOLTO = Regex("""^(?:[IVXLCDM]+\.?|\d+\.?)$""")
private val RE_ENTITY_DECL = Regex("""<!ENTITY\b""", RegexOption.IGNORE_CASE)
private val RE_SCHEME = Regex("""^[A-Za-z][A-Za-z0-9+.-]*:""")
private val RE_DRIVE = Regex("""^[A-Za-z]:""")

private val TAGS_IGNORAR = setOf(
    "script", "style", "noscript", "svg", "math", "head", "title", "meta", "link",
)
private val TAGS_TITULO = setOf("h1", "h2", "h3", "h4", "h5", "h6")
private val TAGS_BLOCO = setOf(
    "p", "li", "blockquote", "pre", "dt", "dd", "figcaption", "address",
)
private val TAGS_CONTAINER = setOf(
    "body", "div", "section", "article", "main", "header", "footer", "aside",
    "ul", "ol", "dl", "table", "thead", "tbody", "tfoot", "tr", "td", "th",
    "figure", "form", "fieldset", "nav", "html", "center",
)
private val TAGS_VOID = setOf(
    "area", "base", "br", "col", "embed", "hr", "img", "input",
    "link", "meta", "param", "source", "track", "wbr",
)

/** Importador seguro de livros nos formatos TXT e EPUB. */
object ImportadorLivros {

    /** Importa um arquivo TXT a partir do caminho em disco. */
    fun importarTxt(
        caminho: Path,
        tituloPadrao: String = nomeSemExtensao(caminho),
        cfg: ConfigImportacao = ConfigImportacao(),
    ): LivroExtraido {
        if (!Files.isRegularFile(caminho)) {
            throw ErroImportacao("Arquivo TXT não encontrado: $caminho")
        }
        val bytes = Files.readAllBytes(caminho)
        return importarTxt(bytes, tituloPadrao, cfg)
    }

    /** Importa um livro TXT a partir de bytes em memória. */
    fun importarTxt(
        dados: ByteArray,
        tituloPadrao: String = "Livro",
        cfg: ConfigImportacao = ConfigImportacao(),
    ): LivroExtraido {
        val texto = decodificarBytesTexto(dados)
        if (texto.length > cfg.limiteCaracteres) {
            throw ErroImportacao("O texto ultrapassa o limite máximo de ${cfg.limiteCaracteres} caracteres.")
        }
        val paragrafos = juntarLinhasParagrafo(texto)
        val trechos = paragrafos.map { p ->
            TrechoExtraido(
                tipo = if (ehTituloCapitulo(p)) TipoTrecho.TITULO else TipoTrecho.PARAGRAFO,
                texto = p,
            )
        }
        val tituloLimpo = limparLinha(tituloPadrao).ifEmpty { "Sem título" }
        val capitulos = dividirTrechosEmCapitulos(
            trechos = trechos,
            tituloPadrao = tituloLimpo,
            tamanhoParte = cfg.tamanhoParteSemSumario,
        )
        if (capitulos.isEmpty()) {
            throw ErroImportacao("Nenhum texto legível foi encontrado no arquivo TXT.")
        }
        return LivroExtraido(
            titulo = tituloLimpo,
            autor = "",
            capitulos = capitulos,
        )
    }

    /** Importa um arquivo EPUB de forma segura, sem extrair caminhos não confiáveis para o disco. */
    fun importarEpub(
        caminho: Path,
        tituloPadrao: String = nomeSemExtensao(caminho),
        cfg: ConfigImportacao = ConfigImportacao(),
    ): LivroExtraido {
        if (!Files.isRegularFile(caminho)) {
            throw ErroImportacao("Arquivo EPUB não encontrado: $caminho")
        }
        Files.newInputStream(caminho).use { input ->
            return importarEpub(input, tituloPadrao, cfg)
        }
    }

    /** Importa um livro EPUB a partir de um [InputStream]. */
    fun importarEpub(
        input: InputStream,
        tituloPadrao: String = "Livro",
        cfg: ConfigImportacao = ConfigImportacao(),
    ): LivroExtraido {
        val entradas = lerZipSeguro(input, cfg)

        val containerBytes = entradas["META-INF/container.xml"]
            ?: throw ErroImportacao("O arquivo EPUB não contém META-INF/container.xml válido.")
        val docContainer = parsearXmlSeguro(containerBytes, "META-INF/container.xml")

        var opfRel = ""
        for (elem in elementosEmPreOrdem(docContainer.documentElement)) {
            if (nomeLocal(elem) == "rootfile") {
                val fp = elem.getAttribute("full-path").trim()
                if (fp.isNotEmpty()) {
                    opfRel = fp
                    break
                }
            }
        }
        if (opfRel.isEmpty()) {
            throw ErroImportacao("Não foi possível localizar o arquivo OPF no EPUB.")
        }

        val opfNorm = normalizarCaminhoRelativoEpub("", opfRel)
            ?: throw ErroImportacao("O caminho do OPF no EPUB aponta para fora do pacote.")
        val opfBytes = entradas[opfNorm]
            ?: throw ErroImportacao("Arquivo OPF ausente no EPUB: $opfRel")
        val baseOpf = diretorioPosix(opfNorm)

        val docOpf = parsearXmlSeguro(opfBytes, opfNorm)

        val tituloPadraoLimpo = limparLinha(tituloPadrao).ifEmpty { "Sem título" }
        var titulo = tituloPadraoLimpo
        val autores = mutableListOf<String>()
        var coverMetaId = ""

        data class ItemManifesto(
            val id: String,
            val href: String,
            val hrefNorm: String?,
            val media: String,
            val props: Set<String>,
        )

        val manifest = linkedMapOf<String, ItemManifesto>()
        var navItem: ItemManifesto? = null
        var ncxItem: ItemManifesto? = null
        var coverItem: ItemManifesto? = null
        val spineIds = mutableListOf<String>()
        var spineTocId = ""

        for (elem in elementosEmPreOrdem(docOpf.documentElement)) {
            when (nomeLocal(elem)) {
                "title" -> {
                    val t = limparLinha(elem.textContent ?: "")
                    if (t.isNotEmpty() && titulo == tituloPadraoLimpo) {
                        titulo = t
                    }
                }
                "creator" -> {
                    val a = limparLinha(elem.textContent ?: "")
                    if (a.isNotEmpty()) autores.add(a)
                }
                "meta" -> {
                    if (elem.getAttribute("name").trim() == "cover") {
                        coverMetaId = elem.getAttribute("content").trim()
                    }
                }
                "item" -> {
                    val id = elem.getAttribute("id").trim()
                    val href = elem.getAttribute("href").trim()
                    val media = elem.getAttribute("media-type").trim()
                    val props = elem.getAttribute("properties")
                        .trim()
                        .split(Regex("\\s+"))
                        .filter { it.isNotEmpty() }
                        .toSet()
                    val hrefNorm = if (href.isNotEmpty()) normalizarCaminhoRelativoEpub(baseOpf, href) else null
                    val info = ItemManifesto(id, href, hrefNorm, media, props)
                    if (id.isNotEmpty()) manifest[id] = info
                    if ("nav" in props) navItem = info
                    if (media == "application/x-dtbncx+xml") ncxItem = info
                    if ("cover-image" in props) coverItem = info
                }
                "spine" -> {
                    spineTocId = elem.getAttribute("toc").trim()
                }
                "itemref" -> {
                    val idref = elem.getAttribute("idref").trim()
                    if (idref.isNotEmpty()) spineIds.add(idref)
                }
            }
        }

        if (coverItem == null && coverMetaId.isNotEmpty()) {
            coverItem = manifest[coverMetaId]
        }
        if (ncxItem == null && spineTocId.isNotEmpty()) {
            ncxItem = manifest[spineTocId]
        }

        // Sumário: NCX (EPUB 2) e NAV (EPUB 3 tem prioridade)
        val mapaTitulos = linkedMapOf<String, MutableList<Pair<String, String>>>()
        ncxItem?.hrefNorm?.let { ncxPath ->
            entradas[ncxPath]?.let { bytes ->
                lerTocNcx(bytes, diretorioPosix(ncxPath)).forEach { (k, v) ->
                    mapaTitulos[k] = v.toMutableList()
                }
            }
        }
        navItem?.hrefNorm?.let { navPath ->
            entradas[navPath]?.let { bytes ->
                lerTocNav(bytes, diretorioPosix(navPath)).forEach { (k, v) ->
                    mapaTitulos[k] = v.toMutableList()
                }
            }
        }

        // Capa (somente se href válido dentro do pacote)
        var capaBytes: ByteArray? = null
        var capaMime: String? = null
        coverItem?.hrefNorm?.let { capaPath ->
            val bytes = entradas[capaPath]
            if (bytes != null) {
                capaBytes = bytes
                capaMime = coverItem.media.ifEmpty { "image/jpeg" }
            }
        }

        val capitulos = mutableListOf<CapituloExtraido>()
        var totalChars = 0

        for (idref in spineIds) {
            val item = manifest[idref] ?: continue
            val hrefNorm = item.hrefNorm ?: continue
            val mediaLower = item.media.lowercase()
            val extHtml = hrefNorm.lowercase().let {
                it.endsWith(".xhtml") || it.endsWith(".html") || it.endsWith(".htm")
            }
            if ("html" !in mediaLower && "xml" !in mediaLower && !extHtml) continue
            if (navItem != null && item.id == navItem.id && "nav" in item.props) continue

            val arqBytes = entradas[hrefNorm] ?: continue
            val html = decodificarBytesTexto(arqBytes)
            // Bloqueia declarações <!ENTITY mesmo em XHTML de capítulo
            if (RE_ENTITY_DECL.containsMatchIn(html)) {
                throw ErroImportacao("Declaração de entidade XML não permitida no capítulo '$hrefNorm'.")
            }

            val tocEntradas = mapaTitulos[hrefNorm].orEmpty()
            val ancoras = tocEntradas.filter { it.first.isNotEmpty() }.map { it.first }
            val titulosAncora = tocEntradas.filter { it.first.isNotEmpty() }.map { it.second }

            val (trechosHtml, tituloDoc) = htmlParaTrechos(html, ignorarNav = true, ancoras = ancoras)

            val inicio = mutableListOf<TrechoExtraido>()
            val secoes = mutableListOf<Pair<String, MutableList<TrechoExtraido>>>()

            for (t in trechosHtml) {
                val marcador = indiceMarcador(t)
                if (marcador != null) {
                    if (secoes.isNotEmpty() && secoes.last().second.isEmpty()) continue
                    val anteriores = if (secoes.isNotEmpty()) secoes.last().second else inicio
                    val numero = mutableListOf<TrechoExtraido>()
                    if (anteriores.size > 1 &&
                        anteriores.last().tipo == TipoTrecho.TITULO &&
                        RE_NUMERO_SOLTO.matches(anteriores.last().texto)
                    ) {
                        numero.add(anteriores.removeAt(anteriores.lastIndex))
                    }
                    secoes.add(titulosAncora[marcador] to numero)
                } else {
                    totalChars += t.texto.length
                    if (totalChars > cfg.limiteCaracteres) {
                        throw ErroImportacao("O texto do EPUB ultrapassa o limite máximo de ${cfg.limiteCaracteres} caracteres.")
                    }
                    if (secoes.isNotEmpty()) {
                        secoes.last().second.add(t)
                    } else {
                        inicio.add(t)
                    }
                }
            }

            if (inicio.isNotEmpty()) {
                var tituloCap = tocEntradas.firstOrNull { it.first.isEmpty() }?.second.orEmpty()
                if (tituloCap.isEmpty() && tocEntradas.isNotEmpty() && secoes.isEmpty()) {
                    tituloCap = tocEntradas.first().second
                }
                val continua = tituloCap.isEmpty() &&
                    capitulos.isNotEmpty() &&
                    mapaTitulos.isNotEmpty() &&
                    inicio.first().tipo != TipoTrecho.TITULO
                if (continua) {
                    val anterior = capitulos.removeAt(capitulos.lastIndex)
                    capitulos.add(anterior.copy(trechos = anterior.trechos + inicio))
                } else {
                    if (tituloCap.isEmpty()) {
                        tituloCap = inicio.firstOrNull {
                            it.tipo == TipoTrecho.TITULO && it.texto.length <= 120
                        }?.texto.orEmpty()
                    }
                    if (tituloCap.isEmpty() && tituloDoc.isNotEmpty() && !tituloDoc.equals(titulo, ignoreCase = true)) {
                        tituloCap = tituloDoc
                    }
                    capitulos.add(
                        CapituloExtraido(
                            titulo = tituloCap.ifEmpty { "Capítulo ${capitulos.size + 1}" },
                            trechos = inicio,
                        )
                    )
                }
            }
            for ((titSec, trechosSec) in secoes) {
                if (trechosSec.isNotEmpty()) {
                    capitulos.add(CapituloExtraido(titulo = titSec, trechos = trechosSec))
                }
            }
        }

        val capsFinais = if (capitulos.size == 1) {
            val subcaps = dividirTrechosEmCapitulos(
                trechos = capitulos.first().trechos,
                tituloPadrao = titulo,
                tamanhoParte = cfg.tamanhoParteSemSumario,
            )
            if (subcaps.size > 1) subcaps else capitulos
        } else {
            capitulos
        }

        if (capsFinais.isEmpty()) {
            throw ErroImportacao("Nenhum texto legível foi encontrado no arquivo EPUB.")
        }

        return LivroExtraido(
            titulo = titulo,
            autor = autores.joinToString(", "),
            capitulos = capsFinais,
            capaBytes = capaBytes,
            capaMime = capaMime,
        )
    }

    /**
     * Converte um [LivroExtraido] em lista de [Capitulo] com frases numeradas e pausas calculadas.
     */
    fun construirCapitulosComFrases(
        extraido: LivroExtraido,
        maxCharsFrase: Int = TAMANHO_MAX_FRASE,
    ): List<Capitulo> {
        val resultado = mutableListOf<Capitulo>()
        for (cap in extraido.capitulos) {
            val frases = mutableListOf<Frase>()
            var idx = 0
            for (trecho in cap.trechos) {
                val textoLimpo = limparLinha(trecho.texto)
                if (textoLimpo.isEmpty()) continue
                val ehTitulo = trecho.tipo == TipoTrecho.TITULO
                for (f in dividirEmFrases(textoLimpo, maxCharsFrase)) {
                    frases.add(
                        Frase(
                            indice = idx,
                            texto = f,
                            pausaMs = calcularPausaMs(f, ehTitulo = ehTitulo),
                            ehTitulo = ehTitulo,
                        )
                    )
                    idx += 1
                }
            }
            if (frases.isEmpty()) continue
            val tituloCap = limparLinha(cap.titulo).ifEmpty { "Capítulo ${resultado.size + 1}" }
            resultado.add(
                Capitulo(
                    indice = resultado.size,
                    titulo = tituloCap,
                    frases = frases,
                )
            )
        }
        return resultado
    }
}

/**
 * Divide capítulos em blocos de aproximadamente [alvoBlocoSeg] segundos (padrão: 15 min),
 * sempre em fronteira de frase.
 */
fun dividirCapitulosEmBlocos(
    capitulos: List<Capitulo>,
    alvoBlocoSeg: Double = 900.0,
    bytesPorHora: Long = BYTES_POR_HORA_KOKORO,
): List<BlocoEstado> {
    val alvo = maxOf(1.0, alvoBlocoSeg)
    val blocos = mutableListOf<BlocoEstado>()
    var indice = 0

    for (cap in capitulos) {
        if (cap.frases.isEmpty()) continue
        var inicio = cap.frases.first().indice
        var fim = inicio
        var segAcc = 0.0
        var bytesAcc = 0L
        var qtd = 0

        for (frase in cap.frases) {
            val (fSeg, fBytes) = estimarFrase(frase.texto, bytesPorHora)
            if (qtd > 0 && segAcc + fSeg > alvo) {
                blocos.add(
                    BlocoEstado(
                        indice = indice,
                        capitulo = cap.indice,
                        fraseInicio = inicio,
                        fraseFim = fim,
                        estado = EstadoBloco.PENDENTE,
                        bytesEstimado = maxOf(1L, bytesAcc),
                        segundosEstimado = arredondar3(segAcc),
                    )
                )
                indice += 1
                inicio = frase.indice
                fim = frase.indice
                segAcc = fSeg
                bytesAcc = fBytes
                qtd = 1
            } else {
                fim = frase.indice
                segAcc += fSeg
                bytesAcc += fBytes
                qtd += 1
            }
        }

        if (qtd > 0) {
            blocos.add(
                BlocoEstado(
                    indice = indice,
                    capitulo = cap.indice,
                    fraseInicio = inicio,
                    fraseFim = fim,
                    estado = EstadoBloco.PENDENTE,
                    bytesEstimado = maxOf(1L, bytesAcc),
                    segundosEstimado = arredondar3(segAcc),
                )
            )
            indice += 1
        }
    }
    return blocos
}

internal fun arredondar3(valor: Double): Double = kotlin.math.round(valor * 1000.0) / 1000.0

private fun nomeSemExtensao(caminho: Path): String {
    val nome = caminho.fileName?.toString().orEmpty()
    val ponto = nome.lastIndexOf('.')
    return if (ponto > 0) nome.substring(0, ponto) else nome.ifEmpty { "Livro" }
}

/** Detecta UTF-8 (com/sem BOM), UTF-16 (LE/BE) ou Windows-1252 / Latin-1. */
fun decodificarBytesTexto(dados: ByteArray): String {
    if (dados.isEmpty()) return ""
    if (dados.size >= 3 &&
        dados[0] == 0xEF.toByte() &&
        dados[1] == 0xBB.toByte() &&
        dados[2] == 0xBF.toByte()
    ) {
        return String(dados, 3, dados.size - 3, Charsets.UTF_8)
    }
    if (dados.size >= 2) {
        val b0 = dados[0].toInt() and 0xFF
        val b1 = dados[1].toInt() and 0xFF
        if (b0 == 0xFF && b1 == 0xFE) {
            return String(dados, 2, dados.size - 2, Charsets.UTF_16LE)
        }
        if (b0 == 0xFE && b1 == 0xFF) {
            return String(dados, 2, dados.size - 2, Charsets.UTF_16BE)
        }
    }
    val amostraLen = minOf(dados.size, 2000)
    if (amostraLen >= 4) {
        var nulosPares = 0
        var nulosImpares = 0
        for (i in 0 until amostraLen) {
            if (dados[i].toInt() == 0) {
                if (i % 2 == 0) nulosPares++ else nulosImpares++
            }
        }
        val metade = amostraLen / 2.0
        if (nulosImpares > metade * 0.4 && nulosPares < metade * 0.05) {
            return String(dados, Charsets.UTF_16LE)
        }
        if (nulosPares > metade * 0.4 && nulosImpares < metade * 0.05) {
            return String(dados, Charsets.UTF_16BE)
        }
    }
    try {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return decoder.decode(ByteBuffer.wrap(dados)).toString()
    } catch (_: Exception) {
        // Fallback para cp1252 / ISO-8859-1
    }
    return runCatching { String(dados, Charset.forName("windows-1252")) }
        .getOrElse { String(dados, Charsets.ISO_8859_1) }
}

private fun ehTituloCapitulo(texto: String): Boolean {
    val t = limparLinha(texto)
    if (t.isEmpty() || t.length > 140) return false
    if (t.endsWith(".") && t.length > 60) return false
    return RE_CAPITULO.matches(t)
}

private fun juntarLinhasParagrafo(texto: String): List<String> {
    val t = limparTexto(texto)
    if (t.isEmpty()) return emptyList()
    val paragrafos = mutableListOf<String>()
    for (bruto in RE_QUEBRA_PARAGRAFO.split(t)) {
        var p = bruto.trim()
        if (p.isEmpty()) continue
        p = RE_HIFEN_QUEBRA.replace(p, "$1$2")
        val linhas = p.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        val buf = mutableListOf<String>()
        for (ln in linhas) {
            if (buf.isNotEmpty() && (ln.startsWith("—") || ln.startsWith("–") || ehTituloCapitulo(ln))) {
                paragrafos.add(limparLinha(buf.joinToString(" ")))
                buf.clear()
                buf.add(ln)
            } else if (buf.size == 1 && ehTituloCapitulo(buf.last())) {
                paragrafos.add(limparLinha(buf.joinToString(" ")))
                buf.clear()
                buf.add(ln)
            } else {
                buf.add(ln)
            }
        }
        if (buf.isNotEmpty()) {
            paragrafos.add(limparLinha(buf.joinToString(" ")))
        }
    }
    return paragrafos.filter { it.isNotEmpty() }
}

private fun dividirTrechosEmCapitulos(
    trechos: List<TrechoExtraido>,
    tituloPadrao: String,
    tamanhoParte: Int,
): List<CapituloExtraido> {
    val limpos = trechos.mapNotNull { t ->
        val txt = limparLinha(t.texto)
        if (txt.isEmpty()) null else TrechoExtraido(t.tipo, txt)
    }
    if (limpos.isEmpty()) return emptyList()

    val indicesInicio = mutableListOf<Int>()
    for ((idx, b) in limpos.withIndex()) {
        if (b.tipo == TipoTrecho.TITULO && b.texto.length <= 140) {
            indicesInicio.add(idx)
        } else if (b.tipo == TipoTrecho.PARAGRAFO && ehTituloCapitulo(b.texto)) {
            indicesInicio.add(idx)
        }
    }

    if (indicesInicio.size >= 2) {
        val caps = mutableListOf<CapituloExtraido>()
        if (indicesInicio.first() > 0) {
            val antes = limpos.subList(0, indicesInicio.first())
            if (antes.any { it.texto.isNotEmpty() }) {
                caps.add(CapituloExtraido(titulo = "Início", trechos = antes.toList()))
            }
        }
        for (pos in indicesInicio.indices) {
            val start = indicesInicio[pos]
            val end = if (pos + 1 < indicesInicio.size) indicesInicio[pos + 1] else limpos.size
            val titulo = limpos[start].texto
            val trecho = limpos.subList(start, end).toMutableList()
            trecho[0] = TrechoExtraido(TipoTrecho.TITULO, titulo)
            caps.add(CapituloExtraido(titulo = titulo, trechos = trecho))
        }
        return caps
    }

    val totalChars = limpos.sumOf { it.texto.length }
    if (totalChars <= (tamanhoParte * 1.2).toInt()) {
        val titulo = if (limpos.first().tipo == TipoTrecho.TITULO) limpos.first().texto else tituloPadrao
        return listOf(CapituloExtraido(titulo = titulo, trechos = limpos))
    }

    val caps = mutableListOf<CapituloExtraido>()
    val atual = mutableListOf<TrechoExtraido>()
    var charsAtual = 0
    for (b in limpos) {
        if (atual.isNotEmpty() && charsAtual + b.texto.length > tamanhoParte) {
            caps.add(CapituloExtraido(titulo = "Parte ${caps.size + 1}", trechos = atual.toList()))
            atual.clear()
            charsAtual = 0
        }
        atual.add(b)
        charsAtual += b.texto.length
    }
    if (atual.isNotEmpty()) {
        caps.add(CapituloExtraido(titulo = "Parte ${caps.size + 1}", trechos = atual.toList()))
    }
    return caps
}

private fun lerZipSeguro(input: InputStream, cfg: ConfigImportacao): Map<String, ByteArray> {
    val mapa = linkedMapOf<String, ByteArray>()
    var totalBytes = 0L
    var totalEntradas = 0
    val buffer = ByteArray(16 * 1024)

    try {
        ZipInputStream(BufferedInputStream(input)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                totalEntradas += 1
                if (totalEntradas > cfg.limiteEntradasZip) {
                    throw ErroImportacao("O arquivo EPUB possui entradas demais e foi recusado por segurança.")
                }

                val nomeBruto = entry.name
                val nomeNorm = validarEntradaZip(nomeBruto)
                    ?: throw ErroImportacao("Arquivo EPUB contém caminho inválido e foi bloqueado por segurança: $nomeBruto")

                if (entry.isDirectory) {
                    zis.closeEntry()
                    continue
                }

                val out = ByteArrayOutputStream()
                while (true) {
                    val lido = zis.read(buffer)
                    if (lido <= 0) break
                    totalBytes += lido
                    if (totalBytes > cfg.limiteDescompactadoBytes) {
                        throw ErroImportacao(
                            "O conteúdo descompactado do EPUB ultrapassa o limite de ${cfg.limiteDescompactadoBytes} bytes e foi recusado."
                        )
                    }
                    out.write(buffer, 0, lido)
                }
                zis.closeEntry()
                mapa[nomeNorm] = out.toByteArray()
            }
        }
    } catch (e: ErroImportacao) {
        throw e
    } catch (e: Exception) {
        throw ErroImportacao("O arquivo está corrompido ou não é um pacote EPUB/ZIP válido.", e)
    }

    if (mapa.isEmpty()) {
        throw ErroImportacao("O arquivo EPUB está vazio ou não é um pacote ZIP válido.")
    }
    return mapa
}

private fun validarEntradaZip(nome: String): String? {
    if (nome.isEmpty() || nome.contains('\u0000') || nome.contains('\\')) return null
    if (nome.startsWith("/") || RE_DRIVE.containsMatchIn(nome)) return null
    val partes = nome.split('/')
    val pilha = mutableListOf<String>()
    for (p in partes) {
        if (p.isEmpty() || p == ".") continue
        if (p == "..") return null
        if (p.any { it.code < 32 }) return null
        pilha.add(p)
    }
    if (pilha.isEmpty()) return ""
    return pilha.joinToString("/")
}

internal fun normalizarCaminhoRelativoEpub(baseDir: String, href: String): String? {
    val semFrag = href.substringBefore('#').trim()
    if (semFrag.isEmpty()) return null
    val decodificado = runCatching { URLDecoder.decode(semFrag, "UTF-8") }.getOrNull() ?: return null
    if (decodificado.isEmpty() || decodificado.contains('\u0000') || decodificado.contains('\\')) return null
    if (decodificado.startsWith("/") || RE_SCHEME.containsMatchIn(decodificado) || RE_DRIVE.containsMatchIn(decodificado)) {
        return null
    }
    val combinado = if (baseDir.isEmpty()) decodificado else "$baseDir/$decodificado"
    val pilha = mutableListOf<String>()
    for (seg in combinado.split('/')) {
        if (seg.isEmpty() || seg == ".") continue
        if (seg == "..") {
            if (pilha.isEmpty()) return null // escapou da raiz do pacote
            pilha.removeAt(pilha.lastIndex)
        } else {
            if (seg.any { it.code < 32 }) return null
            pilha.add(seg)
        }
    }
    return if (pilha.isEmpty()) null else pilha.joinToString("/")
}

private fun fragmentoHref(href: String): String {
    val idx = href.indexOf('#')
    if (idx < 0) return ""
    val frag = href.substring(idx + 1)
    return runCatching { URLDecoder.decode(frag, "UTF-8") }.getOrDefault(frag).trim()
}

private fun diretorioPosix(caminho: String): String {
    val idx = caminho.lastIndexOf('/')
    return if (idx <= 0) "" else caminho.substring(0, idx)
}

private fun parsearXmlSeguro(bytes: ByteArray, origem: String): Document {
    val texto = decodificarBytesTexto(bytes)
    if (RE_ENTITY_DECL.containsMatchIn(texto)) {
        throw ErroImportacao("Declaração de entidade XML não permitida em '$origem'.")
    }
    val factory = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        // O parser do Android lança exceção nestes dois ajustes; o bloqueio de entidades
        // acima e o EntityResolver abaixo continuam valendo lá.
        ignorarErro { isXIncludeAware = false }
        isExpandEntityReferences = false
        ignorarErro { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
        ignorarErro { setFeature("http://xml.org/sax/features/external-general-entities", false) }
        ignorarErro { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        ignorarErro { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
        ignorarErro { setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "") }
        ignorarErro { setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "") }
    }
    return try {
        val builder = factory.newDocumentBuilder()
        builder.setEntityResolver(EntityResolver { _, _ ->
            throw ErroImportacao("Referência a entidade externa bloqueada em '$origem'.")
        })
        builder.parse(ByteArrayInputStream(bytes))
    } catch (e: ErroImportacao) {
        throw e
    } catch (e: Exception) {
        throw ErroImportacao("XML inválido em '$origem': ${e.message}", e)
    }
}

private fun nomeLocal(elem: Element): String {
    val local = elem.localName ?: elem.tagName
    val idx = local.lastIndexOf(':')
    return (if (idx >= 0) local.substring(idx + 1) else local).lowercase()
}

private fun elementosEmPreOrdem(raiz: Element): List<Element> {
    val lista = mutableListOf<Element>()
    fun visitar(no: Node) {
        if (no.nodeType == Node.ELEMENT_NODE) {
            lista.add(no as Element)
        }
        var filho = no.firstChild
        while (filho != null) {
            visitar(filho)
            filho = filho.nextSibling
        }
    }
    visitar(raiz)
    return lista
}

private fun lerTocNcx(bytes: ByteArray, baseNcx: String): Map<String, List<Pair<String, String>>> {
    val mapa = linkedMapOf<String, MutableList<Pair<String, String>>>()
    val doc = runCatching { parsearXmlSeguro(bytes, "toc.ncx") }.getOrNull() ?: return mapa
    for (elem in elementosEmPreOrdem(doc.documentElement)) {
        if (nomeLocal(elem) != "navpoint") continue
        var titulo = ""
        var src = ""
        var filho = elem.firstChild
        while (filho != null) {
            if (filho is Element) {
                when (nomeLocal(filho)) {
                    "navlabel" -> {
                        for (sub in elementosEmPreOrdem(filho)) {
                            if (nomeLocal(sub) == "text") {
                                val t = limparLinha(sub.textContent ?: "")
                                if (t.isNotEmpty()) {
                                    titulo = t
                                    break
                                }
                            }
                        }
                    }
                    "content" -> {
                        src = filho.getAttribute("src").trim()
                    }
                }
            }
            filho = filho.nextSibling
        }
        val hrefNorm = normalizarCaminhoRelativoEpub(baseNcx, src)
        if (hrefNorm != null && titulo.isNotEmpty()) {
            mapa.getOrPut(hrefNorm) { mutableListOf() }.add(fragmentoHref(src) to titulo)
        }
    }
    return mapa
}

private fun lerTocNav(bytes: ByteArray, baseNav: String): Map<String, List<Pair<String, String>>> {
    val mapa = linkedMapOf<String, MutableList<Pair<String, String>>>()
    val html = decodificarBytesTexto(bytes)
    if (RE_ENTITY_DECL.containsMatchIn(html)) return mapa
    val raiz = parsearHtmlLeve(html)
    val navs = buscarElementosHtml(raiz, "nav")
    val navToc = navs.firstOrNull { n ->
        val tipos = (n.atributos["epub:type"].orEmpty() + " " + n.atributos["type"].orEmpty()).lowercase()
        "toc" in tipos
    } ?: navs.firstOrNull() ?: return mapa

    for (a in buscarElementosHtml(navToc, "a")) {
        val href = a.atributos["href"] ?: continue
        val titulo = limparLinha(textoInlineHtml(a))
        val hrefNorm = normalizarCaminhoRelativoEpub(baseNav, href)
        if (hrefNorm != null && titulo.isNotEmpty()) {
            mapa.getOrPut(hrefNorm) { mutableListOf() }.add(fragmentoHref(href) to titulo)
        }
    }
    return mapa
}

// --- Parser HTML/XHTML leve em Kotlin puro (sem DTD/entidades externas) ---

private sealed interface NoHtml
private data class TextoHtml(val texto: String) : NoHtml
private data class ElemHtml(
    val tag: String,
    val atributos: Map<String, String> = emptyMap(),
    val filhos: MutableList<NoHtml> = mutableListOf(),
) : NoHtml

private fun parsearHtmlLeve(html: String): ElemHtml {
    val raiz = ElemHtml("#root")
    val pilha = mutableListOf(raiz)
    val n = html.length
    var i = 0

    fun atual(): ElemHtml = pilha.last()

    while (i < n) {
        val lt = html.indexOf('<', i)
        if (lt < 0) {
            val txt = decodificarEntidadesHtml(html.substring(i))
            if (txt.isNotEmpty()) atual().filhos.add(TextoHtml(txt))
            break
        }
        if (lt > i) {
            val txt = decodificarEntidadesHtml(html.substring(i, lt))
            if (txt.isNotEmpty()) atual().filhos.add(TextoHtml(txt))
        }

        // Comentário <!-- ... -->
        if (html.startsWith("<!--", lt)) {
            val fim = html.indexOf("-->", lt + 4)
            i = if (fim < 0) n else fim + 3
            continue
        }
        // CDATA <![CDATA[ ... ]]>
        if (html.startsWith("<![CDATA[", lt)) {
            val fim = html.indexOf("]]>", lt + 9)
            val fimTexto = if (fim < 0) n else fim
            val txt = html.substring(lt + 9, fimTexto)
            if (txt.isNotEmpty()) atual().filhos.add(TextoHtml(txt))
            i = if (fim < 0) n else fim + 3
            continue
        }
        // DOCTYPE ou Processing Instruction
        if (lt + 1 < n && (html[lt + 1] == '!' || html[lt + 1] == '?')) {
            val fim = html.indexOf('>', lt + 2)
            i = if (fim < 0) n else fim + 1
            continue
        }
        // Tag de fechamento </tag>
        if (lt + 1 < n && html[lt + 1] == '/') {
            val fim = html.indexOf('>', lt + 2)
            val nome = if (fim < 0) html.substring(lt + 2) else html.substring(lt + 2, fim)
            val tagNorm = nome.trim().lowercase()
            val idx = pilha.indexOfLast { it.tag == tagNorm }
            if (idx > 0) {
                while (pilha.size > idx) {
                    pilha.removeAt(pilha.lastIndex)
                }
            }
            i = if (fim < 0) n else fim + 1
            continue
        }

        // Tag de abertura <tag attr="val">
        var p = lt + 1
        while (p < n && html[p].isWhitespace()) p++
        val inicioTag = p
        while (p < n && !html[p].isWhitespace() && html[p] != '>' && html[p] != '/') p++
        val tagNome = html.substring(inicioTag, p).lowercase()
        if (tagNome.isEmpty()) {
            atual().filhos.add(TextoHtml("<"))
            i = lt + 1
            continue
        }

        val attrs = linkedMapOf<String, String>()
        var autoFecha = false
        while (p < n) {
            while (p < n && html[p].isWhitespace()) p++
            if (p >= n) break
            if (html[p] == '>') {
                p++
                break
            }
            if (html[p] == '/' && p + 1 < n && html[p + 1] == '>') {
                autoFecha = true
                p += 2
                break
            }
            val aIni = p
            while (p < n && !html[p].isWhitespace() && html[p] != '=' && html[p] != '>' && html[p] != '/') p++
            val aNome = html.substring(aIni, p).lowercase()
            while (p < n && html[p].isWhitespace()) p++
            var aVal = ""
            if (p < n && html[p] == '=') {
                p++
                while (p < n && html[p].isWhitespace()) p++
                if (p < n && (html[p] == '"' || html[p] == '\'')) {
                    val aspa = html[p]
                    p++
                    val vIni = p
                    while (p < n && html[p] != aspa) p++
                    aVal = decodificarEntidadesHtml(html.substring(vIni, p))
                    if (p < n) p++
                } else {
                    val vIni = p
                    while (p < n && !html[p].isWhitespace() && html[p] != '>') p++
                    aVal = decodificarEntidadesHtml(html.substring(vIni, p))
                }
            }
            if (aNome.isNotEmpty()) attrs[aNome] = aVal
        }

        val elem = ElemHtml(tagNome, attrs)
        atual().filhos.add(elem)
        i = p

        // Para <script> e <style>, pula até a tag de fechamento correspondente.
        if (!autoFecha && (tagNome == "script" || tagNome == "style")) {
            val fechamento = Regex("</$tagNome\\s*>", RegexOption.IGNORE_CASE).find(html, i)
            i = if (fechamento != null) fechamento.range.last + 1 else n
            continue
        }

        if (!autoFecha && tagNome !in TAGS_VOID) {
            pilha.add(elem)
        }
    }

    return raiz
}

private fun buscarElementosHtml(raiz: ElemHtml, tag: String): List<ElemHtml> {
    val lista = mutableListOf<ElemHtml>()
    fun visitar(no: ElemHtml) {
        if (no.tag == tag) lista.add(no)
        for (f in no.filhos) {
            if (f is ElemHtml) visitar(f)
        }
    }
    visitar(raiz)
    return lista
}

private fun textoInlineHtml(no: ElemHtml): String {
    val sb = StringBuilder()
    fun coletar(n: NoHtml) {
        when (n) {
            is TextoHtml -> sb.append(n.texto)
            is ElemHtml -> {
                if (n.tag == "br" || n.tag == "td" || n.tag == "th") sb.append(' ')
                for (f in n.filhos) coletar(f)
            }
        }
    }
    for (f in no.filhos) coletar(f)
    return sb.toString()
}

private fun contemBlocoInterno(no: ElemHtml): Boolean {
    for (f in no.filhos) {
        if (f is ElemHtml) {
            if (f.tag in TAGS_TITULO || f.tag in TAGS_BLOCO || contemBlocoInterno(f)) {
                return true
            }
        }
    }
    return false
}

private fun indiceMarcador(trecho: TrechoExtraido): Int? {
    val t = trecho.texto
    if (t.length > 2 && t.first() == '\uE000' && t.last() == '\uE000') {
        return t.substring(1, t.length - 1).toIntOrNull()
    }
    return null
}

private fun htmlParaTrechos(
    html: String,
    ignorarNav: Boolean = true,
    ancoras: List<String> = emptyList(),
): Pair<List<TrechoExtraido>, String> {
    val limpo = html.replace("\uE000", "")
    val raiz = parsearHtmlLeve(limpo)

    val tituloDoc = buscarElementosHtml(raiz, "title").firstOrNull()
        ?.let { limparLinha(textoInlineHtml(it)) }
        .orEmpty()

    val tagsRemover = TAGS_IGNORAR.toMutableSet()
    if (ignorarNav) tagsRemover.add("nav")

    val ancoraPorId = mutableMapOf<String, Int>()
    for ((idx, anc) in ancoras.withIndex()) {
        ancoraPorId.putIfAbsent(anc, idx)
    }

    val body = buscarElementosHtml(raiz, "body").firstOrNull() ?: raiz
    val trechos = mutableListOf<TrechoExtraido>()
    val marcadoresEmitidos = mutableSetOf<Int>()

    fun emitirMarcadorSeHouver(elem: ElemHtml) {
        if (ancoraPorId.isEmpty()) return
        for (chave in listOfNotNull(elem.atributos["id"], elem.atributos["name"])) {
            val idx = ancoraPorId[chave]
            if (idx != null && marcadoresEmitidos.add(idx)) {
                trechos.add(TrechoExtraido(TipoTrecho.TITULO, "\uE000$idx\uE000"))
            }
        }
    }

    fun coletar(no: ElemHtml) {
        val bufInline = StringBuilder()

        fun flushInline() {
            if (bufInline.isEmpty()) return
            val t = limparLinha(bufInline.toString())
            bufInline.setLength(0)
            if (t.isNotEmpty()) {
                trechos.add(TrechoExtraido(TipoTrecho.PARAGRAFO, t))
            }
        }

        for (filho in no.filhos) {
            when (filho) {
                is TextoHtml -> {
                    if (filho.texto.isNotBlank() || bufInline.isNotEmpty()) {
                        bufInline.append(filho.texto)
                    }
                }
                is ElemHtml -> {
                    val nome = filho.tag
                    if (nome in tagsRemover) continue
                    if (nome in TAGS_TITULO) {
                        flushInline()
                        emitirMarcadorSeHouver(filho)
                        val t = limparLinha(textoInlineHtml(filho))
                        if (t.isNotEmpty()) {
                            trechos.add(TrechoExtraido(TipoTrecho.TITULO, t))
                        }
                    } else if (nome in TAGS_BLOCO) {
                        flushInline()
                        emitirMarcadorSeHouver(filho)
                        if (contemBlocoInterno(filho)) {
                            coletar(filho)
                        } else {
                            // Também verifica âncoras em elementos filhos diretos (ex.: <p><a id="c1"/>Texto</p>)
                            for (sub in filho.filhos) {
                                if (sub is ElemHtml) emitirMarcadorSeHouver(sub)
                            }
                            val t = limparLinha(textoInlineHtml(filho))
                            if (t.isNotEmpty()) {
                                trechos.add(TrechoExtraido(TipoTrecho.PARAGRAFO, t))
                            }
                        }
                    } else if (nome == "br") {
                        flushInline()
                    } else if (nome in TAGS_CONTAINER) {
                        flushInline()
                        emitirMarcadorSeHouver(filho)
                        coletar(filho)
                    } else {
                        val temAncora = listOfNotNull(filho.atributos["id"], filho.atributos["name"])
                            .any { it in ancoraPorId && it !in emptySet<String>() }
                        if (temAncora) {
                            flushInline()
                            emitirMarcadorSeHouver(filho)
                        }
                        val txt = textoInlineHtml(filho)
                        if (txt.isNotEmpty()) {
                            bufInline.append(txt)
                        }
                    }
                }
            }
        }
        flushInline()
    }

    coletar(body)
    return trechos to tituloDoc
}

private val ENTIDADES_HTML: Map<String, String> = mapOf(
    "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'",
    "nbsp" to "\u00A0", "mdash" to "—", "ndash" to "–", "hellip" to "…",
    "laquo" to "«", "raquo" to "»", "ldquo" to "“", "rdquo" to "”",
    "lsquo" to "‘", "rsquo" to "’", "ordm" to "º", "ordf" to "ª",
    "copy" to "©", "reg" to "®", "deg" to "°", "sect" to "§",
    "aacute" to "á", "agrave" to "à", "acirc" to "â", "atilde" to "ã", "auml" to "ä",
    "Aacute" to "Á", "Agrave" to "À", "Acirc" to "Â", "Atilde" to "Ã", "Auml" to "Ä",
    "eacute" to "é", "egrave" to "è", "ecirc" to "ê", "euml" to "ë",
    "Eacute" to "É", "Egrave" to "È", "Ecirc" to "Ê", "Euml" to "Ë",
    "iacute" to "í", "igrave" to "ì", "icirc" to "î", "iuml" to "ï",
    "Iacute" to "Í", "Igrave" to "Ì", "Icirc" to "Î", "Iuml" to "Ï",
    "oacute" to "ó", "ograve" to "ò", "ocirc" to "ô", "otilde" to "õ", "ouml" to "ö",
    "Oacute" to "Ó", "Ograve" to "Ò", "Ocirc" to "Ô", "Otilde" to "Õ", "Ouml" to "Ö",
    "uacute" to "ú", "ugrave" to "ù", "ucirc" to "û", "uuml" to "ü",
    "Uacute" to "Ú", "Ugrave" to "Ù", "Ucirc" to "Û", "Uuml" to "Ü",
    "ccedil" to "ç", "Ccedil" to "Ç", "ntilde" to "ñ", "Ntilde" to "Ñ",
)

private val RE_ENTIDADE = Regex("""&(?:#x([0-9a-fA-F]+)|#(\d+)|([A-Za-z]+));""")

private fun decodificarEntidadesHtml(texto: String): String {
    if ('&' !in texto) return texto
    return RE_ENTIDADE.replace(texto) { m ->
        val hex = m.groupValues[1]
        val dec = m.groupValues[2]
        val nome = m.groupValues[3]
        when {
            hex.isNotEmpty() -> hex.toIntOrNull(16)?.let { cp ->
                if (Character.isValidCodePoint(cp)) String(Character.toChars(cp)) else null
            } ?: m.value
            dec.isNotEmpty() -> dec.toIntOrNull(10)?.let { cp ->
                if (Character.isValidCodePoint(cp)) String(Character.toChars(cp)) else null
            } ?: m.value
            nome.isNotEmpty() -> ENTIDADES_HTML[nome] ?: m.value
            else -> m.value
        }
    }
}
