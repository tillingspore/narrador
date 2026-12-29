package br.narrador.nucleo

import kotlinx.serialization.builtins.ListSerializer
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.round

/** Máximo de frases avançadas por passo que ainda conta como avanço contíguo. */
const val MAX_PASSO_CONTIGUO_FRASES: Int = 3

/** Tempo mínimo efetivamente ouvido (em segundos) no destino para confirmar um salto (5 min). */
const val SALTO_CONFIRMACAO_SEG_PADRAO: Double = 300.0

/**
 * Armazenamento em arquivos da biblioteca de livros, capítulos, posições e estado de geração.
 *
 * Toda gravação de JSON é feita de forma atômica (arquivo temporário, `fsync`, rename atômico).
 * Nomes vindos de fora são validados antes de formar qualquer caminho em disco.
 *
 * @property dirDados Diretório raiz onde a biblioteca grava livros, metadados e cache de áudio.
 */
class Biblioteca(
    val dirDados: Path,
    private val relogio: Relogio = RelogioSistema,
    private val cfgImportacao: ConfigImportacao = ConfigImportacao(),
) {
    private val dirLivros: Path = dirDados.toAbsolutePath().normalize().resolve("livros")
    private val lock = Any()
    private val ultimoProgressoMonotonicoSeg = ConcurrentHashMap<String, Double>()

    init {
        Files.createDirectories(dirLivros)
    }

    /** Importa um arquivo TXT para a biblioteca e grava metadados, capítulos e posição inicial. */
    fun importarTxt(
        arquivo: Path,
        tituloPadrao: String? = null,
        vozPadrao: String = VOZ_PADRAO,
    ): LivroMeta {
        val extraido = if (tituloPadrao != null) {
            ImportadorLivros.importarTxt(arquivo, tituloPadrao, cfgImportacao)
        } else {
            ImportadorLivros.importarTxt(arquivo, cfg = cfgImportacao)
        }
        return salvarLivroExtraido(extraido, vozPadrao)
    }

    /** Importa um texto em memória (TXT) para a biblioteca. */
    fun importarTxtBytes(
        dados: ByteArray,
        tituloPadrao: String,
        vozPadrao: String = VOZ_PADRAO,
    ): LivroMeta {
        val extraido = ImportadorLivros.importarTxt(dados, tituloPadrao, cfgImportacao)
        return salvarLivroExtraido(extraido, vozPadrao)
    }

    /** Importa um arquivo EPUB para a biblioteca com validações de segurança. */
    fun importarEpub(
        arquivo: Path,
        tituloPadrao: String? = null,
        vozPadrao: String = VOZ_PADRAO,
    ): LivroMeta {
        val extraido = if (tituloPadrao != null) {
            ImportadorLivros.importarEpub(arquivo, tituloPadrao, cfgImportacao)
        } else {
            ImportadorLivros.importarEpub(arquivo, cfg = cfgImportacao)
        }
        return salvarLivroExtraido(extraido, vozPadrao)
    }

    private fun salvarLivroExtraido(extraido: LivroExtraido, vozPadrao: String): LivroMeta {
        val capitulos = ImportadorLivros.construirCapitulosComFrases(extraido, cfgImportacao.tamanhoMaxFrase)
        if (capitulos.isEmpty()) {
            throw ErroImportacao("Nenhum texto legível foi encontrado neste arquivo.")
        }
        val livroId = UUID.randomUUID().toString().replace("-", "").take(16)
        val totalFrases = capitulos.sumOf { it.frases.size }
        val totalChars = capitulos.sumOf { cap -> cap.frases.sumOf { it.texto.length } }
        val agora = relogio.agoraEpochMs()

        val pasta = pastaLivro(livroId)
        Files.createDirectories(pasta)

        var temCapa = false
        val capa = extraido.capaBytes
        if (capa != null && capa.isNotEmpty()) {
            val ext = extensaoCapa(extraido.capaMime, capa)
            gravarAtomico(pasta.resolve("capa.$ext"), capa)
            temCapa = true
        }

        val meta = LivroMeta(
            id = livroId,
            titulo = limparLinha(extraido.titulo).ifEmpty { "Sem título" },
            autor = limparLinha(extraido.autor),
            vozAtiva = vozPadrao.trim().ifEmpty { VOZ_PADRAO },
            capitulosCount = capitulos.size,
            totalFrases = totalFrases,
            totalCaracteres = totalChars,
            temCapa = temCapa,
            criadoEmMs = agora,
            abertoEmMs = null,
        )
        val posicaoInicial = PosicaoLeitura(
            capitulo = 0,
            frase = 0,
            atualizadoMs = agora,
            saltoAtivo = false,
            saltoCapConfirmado = 0,
            saltoOuvidoSeg = 0.0,
        )

        synchronized(lock) {
            gravarJsonAtomico(pasta.resolve("capitulos.json"), capitulos, ListSerializer(Capitulo.serializer()))
            gravarJsonAtomico(pasta.resolve("posicao.json"), posicaoInicial, PosicaoLeitura.serializer())
            gravarJsonAtomico(pasta.resolve("meta.json"), meta, LivroMeta.serializer())
        }
        return meta
    }

    /** Lista todos os livros da biblioteca ordenados por abertura recente e criação. */
    fun listarLivros(): List<LivroMeta> = synchronized(lock) {
        if (!Files.isDirectory(dirLivros)) return emptyList()
        val lista = mutableListOf<LivroMeta>()
        Files.list(dirLivros).use { stream ->
            stream.forEach { dir ->
                if (!Files.isDirectory(dir)) return@forEach
                val meta = runCatching {
                    lerJson(dir.resolve("meta.json"), LivroMeta.serializer())
                }.onFailure { System.err.println("Narrador: meta.json ilegível em $dir: $it") }.getOrNull()
                if (meta != null) lista.add(meta)
            }
        }
        lista.sortedWith(
            compareByDescending<LivroMeta> { it.abertoEmMs ?: Long.MIN_VALUE }
                .thenByDescending { it.criadoEmMs }
        )
    }

    /** Obtém os metadados de um livro ou `null` se não existir. */
    fun obterLivro(livroId: String): LivroMeta? {
        if (runCatching { validarIdSeguro(livroId) }.isFailure) return null
        return synchronized(lock) {
            lerJson(pastaLivro(livroId).resolve("meta.json"), LivroMeta.serializer())
        }
    }

    /** Obtém todos os capítulos de um livro ou `null` se não existir. */
    fun obterCapitulos(livroId: String): List<Capitulo>? {
        if (runCatching { validarIdSeguro(livroId) }.isFailure) return null
        return synchronized(lock) {
            lerJson(pastaLivro(livroId).resolve("capitulos.json"), ListSerializer(Capitulo.serializer()))
        }
    }

    /** Obtém um capítulo específico pelo índice (0-based) ou `null` se não existir. */
    fun obterCapitulo(livroId: String, indice: Int): Capitulo? {
        if (indice < 0) return null
        val caps = obterCapitulos(livroId) ?: return null
        return caps.getOrNull(indice)
    }

    /** Obtém a posição atual de leitura (incluindo estado de salto) do livro. */
    fun obterPosicao(livroId: String): PosicaoLeitura? {
        if (runCatching { validarIdSeguro(livroId) }.isFailure) return null
        return synchronized(lock) {
            lerJson(pastaLivro(livroId).resolve("posicao.json"), PosicaoLeitura.serializer())
        }
    }

    /** Altera a voz ativa padrão do livro. */
    fun alterarVozAtiva(livroId: String, vozId: String): LivroMeta {
        validarIdSeguro(livroId)
        val vozLimpa = vozId.trim()
        require(vozLimpa.isNotEmpty()) { "Voz não pode ser vazia." }
        return synchronized(lock) {
            val pasta = pastaLivro(livroId)
            val atual = lerJson(pasta.resolve("meta.json"), LivroMeta.serializer())
                ?: throw NoSuchElementException("Livro não encontrado: $livroId")
            val novo = atual.copy(vozAtiva = vozLimpa)
            gravarJsonAtomico(pasta.resolve("meta.json"), novo, LivroMeta.serializer())
            novo
        }
    }

    /**
     * Atualiza a posição de leitura e calcula a máquina de estados de salto na mesma gravação atômica.
     *
     * Regras:
     * - Avanço de 1 a 3 frases seguidas na ordem linear do livro é contíguo, inclusive cruzando
     *   do fim de um capítulo para o início do próximo.
     * - Ir do começo de um capítulo (com mais de 1 frase) diretamente para o capítulo seguinte é salto.
     * - Durante salto não confirmado, somente avanços contíguos somam tempo ao contador, limitados
     *   ao menor valor entre o tempo decorrido e a duração do áudio das frases percorridas.
     * - Tempo de relógio parado não conta; voltar ao capítulo confirmado cancela o salto.
     * - Tudo é salvo em `posicao.json`, sobrevivendo a reinícios.
     */
    internal fun atualizarPosicao(
        livroId: String,
        capitulo: Int,
        frase: Int,
        tempoConfirmacaoSaltoSeg: Double = SALTO_CONFIRMACAO_SEG_PADRAO,
        duracaoFraseSeg: ((capIdx: Int, fraseIdx: Int, texto: String) -> Double)? = null,
    ): PosicaoLeitura {
        validarIdSeguro(livroId)
        require(capitulo >= 0 && frase >= 0) { "Capítulo e frase devem ser >= 0." }

        val tsMono = relogio.agoraMonotonicoSeg()
        val tsEpoch = relogio.agoraEpochMs()

        return synchronized(lock) {
            val pasta = pastaLivro(livroId)
            val meta = lerJson(pasta.resolve("meta.json"), LivroMeta.serializer())
                ?: throw NoSuchElementException("Livro não encontrado: $livroId")
            val capitulos = lerJson(pasta.resolve("capitulos.json"), ListSerializer(Capitulo.serializer()))
                ?: throw NoSuchElementException("Capítulos não encontrados para o livro: $livroId")
            val atual = lerJson(pasta.resolve("posicao.json"), PosicaoLeitura.serializer())
                ?: PosicaoLeitura(atualizadoMs = tsEpoch)

            if (capitulo >= capitulos.size) {
                throw IllegalArgumentException("Capítulo $capitulo não existe neste livro.")
            }
            val capDest = capitulos[capitulo]
            if (frase >= capDest.frases.size) {
                throw IllegalArgumentException("Frase $frase não existe no capítulo $capitulo.")
            }

            val capAnt = atual.capitulo
            val fraseAnt = atual.frase
            val saltoAtivo = atual.saltoAtivo
            val capConf = atual.saltoCapConfirmado
            val ouvidoSeg = atual.saltoOuvidoSeg

            fun indiceLinear(cIdx: Int, fIdx: Int): Int {
                if (cIdx !in capitulos.indices) return -1
                var acc = 0
                for (i in 0 until cIdx) acc += capitulos[i].frases.size
                val maxF = maxOf(0, capitulos[cIdx].frases.size - 1)
                return acc + fIdx.coerceIn(0, maxF)
            }

            val linAnt = indiceLinear(capAnt, fraseAnt)
            val linNovo = indiceLinear(capitulo, frase)
            val delta = if (linAnt >= 0) linNovo - linAnt else 0

            var ehAvancoContiguo = false
            if (delta in 1..MAX_PASSO_CONTIGUO_FRASES) {
                if (capitulo == capAnt) {
                    ehAvancoContiguo = true
                } else if (capitulo == capAnt + 1) {
                    val frasesAnt = capitulos.getOrNull(capAnt)?.frases?.size ?: 0
                    // Pular do começo de um capítulo (com mais de 1 frase) para o seguinte é salto.
                    if (!(fraseAnt == 0 && frasesAnt > 1)) {
                        ehAvancoContiguo = true
                    }
                }
            }

            val ultimoEm = ultimoProgressoMonotonicoSeg[livroId]

            val novoSalto: Boolean
            val novoCapConf: Int
            val novoOuvido: Double

            if (capitulo == capAnt && frase == fraseAnt) {
                novoSalto = saltoAtivo
                novoCapConf = capConf
                novoOuvido = ouvidoSeg
            } else if (!saltoAtivo) {
                if (capitulo == capAnt || ehAvancoContiguo) {
                    novoSalto = false
                    novoCapConf = capitulo
                    novoOuvido = 0.0
                } else if (tempoConfirmacaoSaltoSeg <= 0.0) {
                    novoSalto = false
                    novoCapConf = capitulo
                    novoOuvido = 0.0
                } else {
                    novoSalto = true
                    novoCapConf = capAnt
                    novoOuvido = 0.0
                }
            } else {
                if (capitulo == capConf) {
                    novoSalto = false
                    novoCapConf = capitulo
                    novoOuvido = 0.0
                } else if (ehAvancoContiguo) {
                    val incremento = if (ultimoEm != null) {
                        val dt = maxOf(0.0, tsMono - ultimoEm)
                        val durPercorrida = duracaoTrechoPercorrido(capitulos, linAnt, delta, duracaoFraseSeg)
                        minOf(dt, durPercorrida)
                    } else {
                        0.0
                    }
                    val acumulado = ouvidoSeg + incremento
                    if (acumulado >= tempoConfirmacaoSaltoSeg) {
                        novoSalto = false
                        novoCapConf = capitulo
                        novoOuvido = 0.0
                    } else {
                        novoSalto = true
                        novoCapConf = capConf
                        novoOuvido = acumulado
                    }
                } else if (capitulo == capAnt) {
                    novoSalto = true
                    novoCapConf = capConf
                    novoOuvido = ouvidoSeg
                } else {
                    novoSalto = true
                    novoCapConf = capConf
                    novoOuvido = 0.0
                }
            }

            val novaPosicao = PosicaoLeitura(
                capitulo = capitulo,
                frase = frase,
                atualizadoMs = tsEpoch,
                saltoAtivo = novoSalto,
                saltoCapConfirmado = novoCapConf,
                saltoOuvidoSeg = round(novoOuvido * 1_000_000.0) / 1_000_000.0,
            )
            gravarJsonAtomico(pasta.resolve("posicao.json"), novaPosicao, PosicaoLeitura.serializer())
            gravarJsonAtomico(pasta.resolve("meta.json"), meta.copy(abertoEmMs = tsEpoch), LivroMeta.serializer())
            ultimoProgressoMonotonicoSeg[livroId] = tsMono
            novaPosicao
        }
    }

    private fun duracaoTrechoPercorrido(
        capitulos: List<Capitulo>,
        linInicio: Int,
        quantidade: Int,
        duracaoFraseSeg: ((capIdx: Int, fraseIdx: Int, texto: String) -> Double)?,
    ): Double {
        val alvoFim = linInicio + quantidade
        var posAtual = 0
        var totalSeg = 0.0
        for (cap in capitulos) {
            val nCap = cap.frases.size
            val capFim = posAtual + nCap
            if (capFim <= linInicio) {
                posAtual = capFim
                continue
            }
            if (posAtual >= alvoFim) break
            val iniLocal = maxOf(0, linInicio - posAtual)
            val fimLocal = minOf(nCap, alvoFim - posAtual)
            for (k in iniLocal until fimLocal) {
                val f = cap.frases[k]
                val dur = duracaoFraseSeg?.invoke(cap.indice, f.indice, f.texto)
                    ?: estimarFrase(f.texto).first
                totalSeg += maxOf(0.0, dur)
            }
            posAtual = capFim
        }
        return totalSeg
    }

    /** Exclui completamente um livro e seus arquivos da biblioteca. */
    fun excluirLivro(livroId: String) {
        validarIdSeguro(livroId)
        synchronized(lock) {
            ultimoProgressoMonotonicoSeg.remove(livroId)
            val pasta = pastaLivro(livroId)
            if (Files.exists(pasta)) {
                apagarRecursivo(pasta)
            }
        }
    }

    /** Caminho validado da pasta do livro. */
    internal fun pastaLivro(livroId: String): Path {
        validarIdSeguro(livroId)
        return resolverDentroDe(dirLivros, livroId)
    }

    /** Caminho validado da pasta de uma voz dentro do livro. */
    internal fun pastaVoz(livroId: String, vozId: String): Path {
        val vozesDir = pastaLivro(livroId).resolve("vozes")
        return resolverDentroDe(vozesDir, sanitizarParaPasta(vozId))
    }

    /** Caminho validado da pasta de arquivos `.ogg` de um livro e voz. */
    fun pastaAudio(livroId: String, vozId: String): Path =
        pastaVoz(livroId, vozId).resolve("audio")

    /**
     * Caminho validado de um arquivo de áudio `.ogg` dentro do livro e voz.
     * Rejeita qualquer nome que não seja `<sha256-hex>.ogg` ou que escape da pasta.
     */
    fun caminhoAudio(livroId: String, vozId: String, nomeArquivo: String): Path {
        require(validarNomeArquivoAudio(nomeArquivo)) { "Nome de arquivo de áudio inválido: $nomeArquivo" }
        return resolverDentroDe(pastaAudio(livroId, vozId), nomeArquivo)
    }

    /** Caminho validado do arquivo `.ogg` correspondente a [texto] na voz [vozId]. */
    fun caminhoAudioFrase(livroId: String, vozId: String, texto: String): Path =
        caminhoAudio(livroId, vozId, nomeArquivoAudio(vozId, texto))

    internal fun lerEstadoGeracao(livroId: String, vozId: String): EstadoGeracaoPersistido? =
        synchronized(lock) {
            lerJson(pastaVoz(livroId, vozId).resolve("geracao.json"), EstadoGeracaoPersistido.serializer())
        }

    internal fun salvarEstadoGeracao(estado: EstadoGeracaoPersistido) {
        synchronized(lock) {
            val destino = pastaVoz(estado.livroId, estado.vozId).resolve("geracao.json")
            gravarJsonAtomico(destino, estado, EstadoGeracaoPersistido.serializer())
        }
    }

    /**
     * Registra atomicamente a duração real de uma frase recém-gerada sem sobrescrever
     * alterações concorrentes de estado (como pausa ou mudança de posição).
     */
    internal fun mesclarDuracaoGeracao(
        livroId: String,
        vozId: String,
        nomeArquivo: String,
        duracaoMs: Long,
        atualizadoEmMs: Long,
    ) {
        synchronized(lock) {
            val destino = pastaVoz(livroId, vozId).resolve("geracao.json")
            val atual = lerJson(destino, EstadoGeracaoPersistido.serializer()) ?: return
            if (atual.duracoesMs[nomeArquivo] == duracaoMs) return
            val atualizado = atual.copy(
                duracoesMs = atual.duracoesMs + (nomeArquivo to duracaoMs),
                atualizadoEmMs = atualizadoEmMs,
            )
            gravarJsonAtomico(destino, atualizado, EstadoGeracaoPersistido.serializer())
        }
    }

    internal fun listarGeracoes(livroId: String? = null): List<EstadoGeracaoPersistido> = synchronized(lock) {
        val ids = if (livroId != null) {
            listOf(validarIdSeguro(livroId))
        } else {
            listarLivros().map { it.id }
        }
        val resultado = mutableListOf<EstadoGeracaoPersistido>()
        for (id in ids) {
            val pastaVozes = pastaLivro(id).resolve("vozes")
            if (!Files.isDirectory(pastaVozes)) continue
            Files.list(pastaVozes).use { stream ->
                stream.forEach { dirVoz ->
                    if (!Files.isDirectory(dirVoz)) return@forEach
                    val reg = runCatching {
                        lerJson(dirVoz.resolve("geracao.json"), EstadoGeracaoPersistido.serializer())
                    }.getOrNull()
                    if (reg != null) resultado.add(reg)
                }
            }
        }
        resultado.sortedWith(compareBy<EstadoGeracaoPersistido> { it.criadoEmMs }.thenBy { it.atualizadoEmMs })
    }

    internal fun excluirEstadoGeracao(livroId: String, vozId: String) {
        synchronized(lock) {
            val arq = pastaVoz(livroId, vozId).resolve("geracao.json")
            ignorarErro { Files.deleteIfExists(arq) }
        }
    }

    private fun extensaoCapa(mime: String?, bytes: ByteArray): String {
        val m = mime?.lowercase().orEmpty()
        return when {
            "png" in m -> "png"
            "webp" in m -> "webp"
            "gif" in m -> "gif"
            bytes.size >= 4 && bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() -> "png"
            else -> "jpg"
        }
    }

    private fun apagarRecursivo(raiz: Path) {
        Files.walk(raiz).use { walk ->
            val caminhos = walk.sorted(Comparator.reverseOrder()).collect(java.util.stream.Collectors.toList())
            for (p in caminhos) {
                ignorarErro { Files.deleteIfExists(p) }
            }
        }
    }
}
