package br.narrador.nucleo

import java.text.Normalizer
import kotlin.math.roundToLong

/** Limite padrão de caracteres por frase para síntese. */
const val TAMANHO_MAX_FRASE: Int = 350

/** Estimativa de segundos de fala por caractere para cálculo inicial de blocos. */
const val SEG_POR_CARACTERE: Double = 0.07

/** Taxa média estimada de áudio Opus (bytes por hora) para Kokoro. */
const val BYTES_POR_HORA_KOKORO: Long = 12L * MIB

private val ABREVIACOES_SIMPLES: Set<String> = setOf(
    "sr", "sra", "srta", "srs", "sras",
    "dr", "dra", "drs", "dras",
    "prof", "profa", "profs", "profas",
    "eng", "enga", "arq", "adv", "med",
    "exmo", "exma", "ilmo", "ilma", "v", "exa",
    "av", "r", "al", "tr", "tv", "rod", "est", "esq",
    "st", "sto", "sta",
    "ex", "etc", "cf", "ed", "vol", "vols",
    "p", "pp", "pág", "págs", "pag", "pags",
    "cap", "caps", "sec", "seç", "par",
    "n", "no", "num", "núm",
    "art", "arts", "inc", "alín", "alin",
    "tel", "cel", "obs", "fig", "tab", "ref", "rev",
    "vs", "aprox", "máx", "max", "mín", "min",
    "org", "orgs", "trad", "coord", "ilust", "il",
    "op", "cit", "ib", "ibid", "id", "apud",
    "et", "s", "ss", "f", "fl", "fls",
    "jan", "fev", "mar", "abr", "mai", "jun",
    "jul", "ago", "set", "out", "nov", "dez",
    "seg", "ter", "qua", "qui", "sex", "sáb", "sab", "dom",
    "ltda", "cia", "me", "epp", "sa",
)

private val ABREVIACOES_AMBIGUAS: Set<String> = setOf(
    "etc", "me", "no", "par", "al", "ter", "set", "dom", "est", "mar", "sa", "s",
    "tab", "med", "cap", "caps", "ago", "sec", "ex", "max", "min", "ref", "id",
    "qua", "qui", "seg", "sex", "sab", "sáb", "org", "cel", "tel", "inc", "ed",
    "jan", "fev", "abr", "mai", "jun", "jul", "out", "nov", "dez", "cia", "ltda",
    "epp", "aprox", "arts", "vols", "pags", "págs", "cit", "tv", "ib", "il", "rev",
)

private val RE_ABREV_COMPOSTA = Regex(
    """(?:\bp\.\s*ex|\bi\.\s*e|\be\.\s*g|\ba\.\s*C|\bd\.\s*C|\ba\.\s*m|\bp\.\s*m|\bv\.\s*exa|\bop\.\s*cit|\bet\s+al|\bdr\.\s*h\.\s*c)\.$""",
    RegexOption.IGNORE_CASE,
)

private val RE_ESPACOS_HORIZ = Regex("""[^\S\n]+""")
private val RE_MUITAS_LINHAS = Regex("""\n{3,}""")
private val RE_ESPACOS_GERAL = Regex("""\s+""")
private val RE_CANDIDATO_FIM = Regex("""(\.{2,}|…|[.!?]+(?:[”"'»)\]]*))\s+""")
private val RE_SO_INICIAL = Regex("""(?:^|[\s(\[—–\-])([A-ZÁÉÍÓÚÀÂÊÔÃÕÇ])$""")
private val RE_NUMERO_ANTES_PONTO = Regex("""\d$""")
private val RE_PALAVRA_ANTES_PONTO = Regex("""([A-Za-zÁÉÍÓÚÀÂÊÔÃÕÇáéíóúàâêôãõç]+)$""")
private val RE_PONTO_ORDINAL = Regex("""^[ºª°]""")
private val RE_FALA_INTERROMPIDA = Regex("""^[—–-]\s?[a-záéíóúàâêôãõç]""")
private val RE_EX_PONTO = Regex("""^ex\.""", RegexOption.IGNORE_CASE)

/** Normaliza Unicode (NFC), quebras de linha e remove caracteres de controle invisíveis. */
fun limparTexto(texto: String): String {
    if (texto.isEmpty()) return ""
    var t = Normalizer.normalize(texto, Normalizer.Form.NFC)
    t = t.replace("\r\n", "\n").replace("\r", "\n")
    val filtrado = StringBuilder(t.length)
    for (ch in t) {
        if (ch == '\n' || ch == '\t' || (ch.code >= 32 && ch.code != 0x7f)) {
            filtrado.append(ch)
        }
    }
    t = filtrado.toString()
        .replace('\u00a0', ' ')
        .replace("\u200b", "")
        .replace("\ufeff", "")
        .replace('\t', ' ')
    t = RE_ESPACOS_HORIZ.replace(t, " ")
    t = RE_MUITAS_LINHAS.replace(t, "\n\n")
    return t.split('\n').joinToString("\n") { it.trim() }.trim()
}

/** Limpa um parágrafo ou título em uma única linha normalizada. */
fun limparLinha(texto: String): String {
    val t = limparTexto(texto)
    return RE_ESPACOS_GERAL.replace(t, " ").trim()
}

/** Retorna `true` se houver ao menos uma letra ou dígito pronunciável. */
fun temConteudoPronunciavel(texto: String): Boolean =
    texto.any { Character.isLetterOrDigit(it) }

private fun ehNaoQuebra(
    texto: String,
    posFimPont: Int,
    punct: String,
    posDepoisEspaco: Int,
): Boolean {
    val seguinte = texto.substring(posDepoisEspaco, minOf(texto.length, posDepoisEspaco + 3))
    if (RE_FALA_INTERROMPIDA.containsMatchIn(seguinte)) {
        return true
    }
    if (punct.startsWith("..") || '…' in punct || punct[0] == '!' || punct[0] == '?') {
        return seguinte.isNotEmpty() && seguinte[0].isLowerCase()
    }

    val basePunct = punct.trimEnd('”', '"', '\'', '»', ')', ']')
    if (basePunct != ".") return false

    val posPonto = posFimPont - punct.length
    val antes = texto.substring(0, posPonto)
    val depois = texto.substring(posDepoisEspaco)
    if (depois.isEmpty()) return false

    if (RE_NUMERO_ANTES_PONTO.containsMatchIn(antes)) {
        if (depois[0].isDigit() || RE_PONTO_ORDINAL.containsMatchIn(depois)) {
            return true
        }
    }

    val inicioJanela = maxOf(0, posPonto - 16)
    val trechoComPonto = texto.substring(inicioJanela, posPonto + 1)
    if (RE_ABREV_COMPOSTA.containsMatchIn(trechoComPonto)) {
        return true
    }

    if (antes.endsWith("p") && (antes.length == 1 || !antes[antes.length - 2].isLetter())) {
        if (RE_EX_PONTO.containsMatchIn(depois)) {
            return true
        }
    }

    if (RE_SO_INICIAL.containsMatchIn(antes)) {
        return true
    }

    val mPal = RE_PALAVRA_ANTES_PONTO.find(antes)
    if (mPal != null) {
        val palavra = mPal.groupValues[1].lowercase()
        if (palavra in ABREVIACOES_SIMPLES) {
            if (depois[0] == '—' || depois[0] == '–') return false
            if (palavra in ABREVIACOES_AMBIGUAS) {
                return depois[0].isLowerCase() || depois[0].isDigit()
            }
            return true
        }
    }

    return false
}

private fun dividirFraseLonga(frase: String, maxChars: Int): List<String> {
    val inicial = frase.trim()
    if (inicial.isEmpty()) return emptyList()
    if (inicial.length <= maxChars) return listOf(inicial)

    val partes = mutableListOf<String>()
    var restante = inicial

    while (restante.length > maxChars) {
        val janela = restante.substring(0, maxChars)
        var corte = -1
        val minPos = maxChars / 3

        // Prioridade 1: ponto e vírgula ou dois-pontos na segunda parte
        for (sep in listOf("; ", ": ")) {
            val idx = janela.lastIndexOf(sep)
            if (idx >= minPos) {
                corte = idx + 1
                break
            }
        }

        // Prioridade 2: vírgula ou travessão com espaço
        if (corte == -1) {
            for (sep in listOf(", ", " — ", " – ")) {
                val idx = janela.lastIndexOf(sep)
                if (idx >= minPos) {
                    corte = if (sep == ", ") idx + 1 else idx + sep.length
                    break
                }
            }
        }

        // Prioridade 3: qualquer ponto e vírgula ou vírgula antes
        if (corte == -1) {
            for (sep in listOf("; ", ", ")) {
                val idx = janela.lastIndexOf(sep)
                if (idx > 0) {
                    corte = idx + 1
                    break
                }
            }
        }

        // Prioridade 4: espaço ou corte direto
        if (corte == -1) {
            val idx = janela.lastIndexOf(' ')
            corte = if (idx > 0) idx else maxChars
        }

        val pedaco = restante.substring(0, corte).trim()
        if (pedaco.isNotEmpty()) {
            partes.add(pedaco)
        }
        restante = restante.substring(corte).trim()
    }

    if (restante.isNotEmpty()) {
        partes.add(restante)
    }
    return partes
}

/**
 * Divide um bloco de texto em frases em português do Brasil sem perder conteúdo.
 *
 * Trata abreviações comuns (`Sr.`, `Dra.`, `p. ex.`, `etc.`), iniciais (`M. Assis`),
 * números (`3.14`, `1.500`), falas interrompidas e reticências. Frases maiores que
 * [maxChars] são subdivididas preferencialmente em sinais de pontuação internos.
 */
fun dividirEmFrases(texto: String, maxChars: Int = TAMANHO_MAX_FRASE): List<String> {
    require(maxChars > 0) { "maxChars deve ser > 0" }
    val limpo = limparLinha(texto)
    if (limpo.isEmpty()) return emptyList()

    val brutas = mutableListOf<String>()
    var inicio = 0

    for (m in RE_CANDIDATO_FIM.findAll(limpo)) {
        val g1 = m.groups[1] ?: continue
        val punct = g1.value
        val posFimPont = g1.range.last + 1
        val posDepoisEspaco = m.range.last + 1

        if (ehNaoQuebra(limpo, posFimPont, punct, posDepoisEspaco)) {
            continue
        }

        val frase = limpo.substring(inicio, posFimPont).trim()
        if (frase.isNotEmpty()) {
            brutas.add(frase)
        }
        inicio = posDepoisEspaco
    }

    val resto = limpo.substring(inicio).trim()
    if (resto.isNotEmpty()) {
        brutas.add(resto)
    }

    return brutas.flatMap { dividirFraseLonga(it, maxChars) }
}

/**
 * Calcula a pausa em milissegundos que o tocador deve aplicar após a frase.
 * A pausa não é inserida no arquivo de áudio; vai informada no manifesto.
 */
fun calcularPausaMs(texto: String, ehTitulo: Boolean = false): Int {
    if (ehTitulo) return 600
    val t = texto.trim().trimEnd('"', '”', '»', '\'', '’', ')')
    return when {
        t.endsWith("...") || t.endsWith("…") -> 550
        t.endsWith("!") || t.endsWith("?") -> 320
        t.endsWith(",") || t.endsWith(";") || t.endsWith(":") -> 100
        else -> 250
    }
}

/**
 * Estima `(segundos, bytes)` de uma frase antes da síntese para planejar blocos e janela.
 */
fun estimarFrase(
    texto: String,
    bytesPorHora: Long = BYTES_POR_HORA_KOKORO,
): Pair<Double, Long> {
    val chars = texto.trim().length
    val seg = if (chars == 0 || !temConteudoPronunciavel(texto)) {
        0.25
    } else {
        maxOf(0.25, chars * SEG_POR_CARACTERE)
    }
    val bytes = maxOf(1L, (seg * bytesPorHora / 3600.0).roundToLong())
    return seg to bytes
}
