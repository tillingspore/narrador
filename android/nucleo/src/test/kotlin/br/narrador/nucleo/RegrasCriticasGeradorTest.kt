package br.narrador.nucleo

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RelogioFalso(
    var monoSeg: Double = 100.0,
    var epochMs: Long = 1_700_000_000_000L,
) : Relogio {
    override fun agoraMonotonicoSeg(): Double = monoSeg
    override fun agoraEpochMs(): Long = epochMs

    fun avancarSeg(seg: Double) {
        monoSeg += seg
        epochMs += (seg * 1000.0).toLong()
    }
}

/** Motor de voz falso para testes JVM determinísticos. */
class MotorVozFalso(
    private val duracaoPorFraseMs: Long = 20_000L,
    private val atrasoMs: Long = 0L,
    private val falhasPorTexto: MutableMap<String, Int> = ConcurrentHashMap(),
    private val aoSintetizar: ((String) -> Unit)? = null,
) : MotorVoz {
    val tentativasPorTexto = ConcurrentHashMap<String, AtomicInteger>()

    override fun sintetizar(vozId: String, texto: String): AudioPcm {
        aoSintetizar?.invoke(texto)
        val n = tentativasPorTexto.computeIfAbsent(texto) { AtomicInteger(0) }.incrementAndGet()
        if (atrasoMs > 0L) Thread.sleep(atrasoMs)
        val maxFalhas = falhasPorTexto[texto] ?: 0
        if (n <= maxFalhas) {
            throw RuntimeException("Falha simulada #$n em '$texto'")
        }
        val taxa = 1000
        val amostras = FloatArray(maxOf(1, (duracaoPorFraseMs * taxa / 1000L).toInt()))
        return AudioPcm(amostras, taxa)
    }
}

/** Codificador de áudio falso que grava arquivos `.ogg` falsos de tamanho controlado. */
class CodificadorAudioFalso(
    private val bytesPorArquivo: Int = 40,
) : CodificadorAudio {
    override fun codificar(pcm: AudioPcm, destino: Path): AudioGerado {
        val conteudo = ByteArray(bytesPorArquivo) { i ->
            when (i) {
                0 -> 'O'.code.toByte()
                1 -> 'g'.code.toByte()
                2 -> 'g'.code.toByte()
                3 -> 'S'.code.toByte()
                else -> (i and 0x7F).toByte()
            }
        }
        Files.write(destino, conteudo)
        return AudioGerado(destino, duracaoMs = maxOf(1L, pcm.duracaoMs), bytes = conteudo.size.toLong())
    }
}

class RegrasCriticasGeradorTest {

    private fun criarLivroMultiCapitulos(
        bib: Biblioteca,
        numCaps: Int,
        frasesPorCap: Int,
        textoExtraPorFrase: String = "Esta é uma frase de teste para a janela.",
    ): LivroMeta {
        val sb = StringBuilder()
        for (c in 0 until numCaps) {
            sb.append("Capítulo ${c + 1}\n\n")
            for (f in 1 until frasesPorCap) {
                sb.append("Cap ${c + 1} frase $f: $textoExtraPorFrase\n\n")
            }
        }
        return bib.importarTxtBytes(sb.toString().toByteArray(Charsets.UTF_8), "Livro Teste")
    }

    @Test
    fun `regra 1 - bloco marcado pronto e conferido no disco ao abrir e ao retomar`() {
        val dir = Files.createTempDirectory("narrador-r1-")
        try {
            val bib = Biblioteca(dir)
            val livro = criarLivroMultiCapitulos(bib, numCaps = 2, frasesPorCap = 3)
            val sint = SintetizadorPadrao(MotorVozFalso(duracaoPorFraseMs = 5_000L), CodificadorAudioFalso(50))

            // 1) Gera livro inteiro até ficar PRONTO
            Gerador(bib, sint, alvoBlocoSeg = 100.0).use { g ->
                g.preparar(livro.id)
                assertTrue(g.aguardarOcioso())
                val st = g.obterStatus(livro.id)
                assertEquals(EstadoLivro.PRONTO, st.estado)
                assertTrue(st.pronto)
            }

            // 2) Apaga o arquivo da frase do cap 0 e esvazia (0 bytes) o arquivo do cap 1
            val caps = bib.obterCapitulos(livro.id)!!
            val arqCap0 = bib.caminhoAudioFrase(livro.id, livro.vozAtiva, caps[0].frases[0].texto)
            val arqCap1 = bib.caminhoAudioFrase(livro.id, livro.vozAtiva, caps[1].frases[0].texto)
            Files.delete(arqCap0)
            Files.write(arqCap1, ByteArray(0))

            // 3) Ao abrir novo Gerador, ambos os blocos devem voltar a PENDENTE e pronto=false
            Gerador(bib, sint, alvoBlocoSeg = 100.0).use { g2 ->
                val stAbrir = g2.obterStatus(livro.id)
                assertFalse(stAbrir.pronto, "Bloco sem arquivo em disco não pode continuar pronto ao abrir")

                // Ao retomar, regenera os arquivos ausentes/vazios e fica PRONTO novamente
                g2.retomar(livro.id)
                assertTrue(g2.aguardarOcioso())
                assertTrue(Files.exists(arqCap0) && Files.size(arqCap0) > 0L)
                assertTrue(Files.exists(arqCap1) && Files.size(arqCap1) > 0L)
                assertTrue(g2.obterStatus(livro.id).pronto)

                // 4) Remove novamente enquanto aberto e chama retomar(): deve detectar e regenerar
                Files.delete(arqCap0)
                g2.retomar(livro.id)
                assertTrue(g2.aguardarOcioso())
                assertTrue(Files.exists(arqCap0) && Files.size(arqCap0) > 0L)
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `regra 2 - bloco e marcado apagado em disco antes de remover os arquivos e preserva frases compartilhadas`() {
        val dir = Files.createTempDirectory("narrador-r2-")
        try {
            val relogio = RelogioFalso()
            val bib = Biblioteca(dir, relogio)
            // Frase compartilhada entre cap 0 e cap 4
            val texto = """
                Capítulo 1
                Frase exclusiva do cap 1. Frase repetida compartilhada.

                Capítulo 2
                Frase do cap 2. Outra frase do cap 2.

                Capítulo 3
                Frase do cap 3. Outra frase do cap 3.

                Capítulo 4
                Frase do cap 4. Outra frase do cap 4.

                Capítulo 5
                Frase exclusiva do cap 5. Frase repetida compartilhada.
            """.trimIndent()
            val livro = bib.importarTxtBytes(texto.toByteArray(Charsets.UTF_8), "Ordem Apagar")

            // Cada frase ~100 bytes; 3 frases/cap = 300 bytes/cap. Limite=700, teto=1000 -> modo janela!
            val cfg = ConfigJanela(limite = 700, teto = 1000, minimoSegundos = 20.0, capitulosAtras = 2, blocosOuvidosMinimos = 1)
            val sint = SintetizadorPadrao(MotorVozFalso(duracaoPorFraseMs = 15_000L), CodificadorAudioFalso(100))

            val estadoBloco0NoMomentoDaRemocao = AtomicReference<EstadoBloco?>(null)
            val caps = bib.obterCapitulos(livro.id)!!
            val arqExclusivaCap0 = bib.caminhoAudioFrase(livro.id, livro.vozAtiva, "Frase exclusiva do cap 1.")
            val arqCompartilhada = bib.caminhoAudioFrase(livro.id, livro.vozAtiva, "Frase repetida compartilhada.")

            Gerador(
                biblioteca = bib,
                sintetizador = sint,
                cfgJanela = cfg,
                alvoBlocoSeg = 1000.0, // 1 bloco por capítulo
                tempoConfirmacaoSaltoSeg = 0.0, // confirma imediato para focar na ordem de remoção
                relogio = relogio,
                aoAntesDeRemoverArquivo = { path ->
                    if (path == arqExclusivaCap0.toAbsolutePath().normalize()) {
                        val regNoDisco = bib.lerEstadoGeracao(livro.id, livro.vozAtiva)
                        estadoBloco0NoMomentoDaRemocao.set(regNoDisco?.blocos?.get(0)?.estado)
                    }
                },
            ).use { g ->
                g.preparar(livro.id)
                assertTrue(g.aguardarOcioso())
                assertTrue(Files.exists(arqExclusivaCap0))
                assertTrue(Files.exists(arqCompartilhada))

                // Avança para o capítulo 4 (índice 4, "Capítulo 5") -> cap 0 sai da janela (< 4-2)
                g.registrarPosicao(livro.id, 4, 0)
                assertTrue(g.aguardarOcioso())

                assertEquals(
                    EstadoBloco.APAGADO,
                    estadoBloco0NoMomentoDaRemocao.get(),
                    "Bloco 0 deveria já estar marcado APAGADO em geracao.json ANTES do unlink!",
                )
                assertFalse(Files.exists(arqExclusivaCap0), "Arquivo exclusivo do bloco 0 deveria ter sido removido")
                assertTrue(Files.exists(arqCompartilhada), "Arquivo compartilhado com bloco mantido NÃO pode ser removido")
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `regra 3 - apagar audio e preparar do mesmo livro nao se atravessam`() {
        val dir = Files.createTempDirectory("narrador-r3-")
        try {
            val bib = Biblioteca(dir)
            val livro = criarLivroMultiCapitulos(bib, numCaps = 2, frasesPorCap = 4)
            val iniciouSintese = CountDownLatch(1)
            val motor = MotorVozFalso(duracaoPorFraseMs = 5_000L, atrasoMs = 25L) {
                iniciouSintese.countDown()
            }
            val sint = SintetizadorPadrao(motor, CodificadorAudioFalso(40))

            Gerador(bib, sint, alvoBlocoSeg = 100.0).use { g ->
                val pool = Executors.newFixedThreadPool(2)
                try {
                    g.preparar(livro.id)
                    assertTrue(iniciouSintese.await(3, TimeUnit.SECONDS))

                    // Dispara apagarAudio e preparar concorrentemente
                    val fApagar = pool.submit { g.apagarAudio(livro.id) }
                    val fPreparar = pool.submit {
                        Thread.sleep(10)
                        g.preparar(livro.id)
                    }
                    fApagar.get(10, TimeUnit.SECONDS)
                    fPreparar.get(10, TimeUnit.SECONDS)
                    assertTrue(g.aguardarOcioso())

                    // Estado final deve ser íntegro: se terminou após preparar, está PRONTO e todos arquivos existem;
                    // se apagar rodou por último, não há estado inconsistente nem arquivos órfãos corrompidos.
                    val st = g.obterStatus(livro.id)
                    if (st.estado == EstadoLivro.PRONTO) {
                        assertTrue(st.pronto)
                        assertEquals(st.totalFrases, st.frasesProntas)
                    } else {
                        assertFalse(st.pronto)
                        assertEquals(0, st.frasesProntas)
                    }
                } finally {
                    pool.shutdownNow()
                }
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `regra 4 - salto exige 5 minutos ouvidos sobrevive a reinicio e inicio de capitulo para proximo e salto`() {
        val dir = Files.createTempDirectory("narrador-r4-")
        try {
            val relogio = RelogioFalso()
            val bib1 = Biblioteca(dir, relogio)
            // 6 capítulos, 20 frases cada; cada frase 20 s -> 15 frases = 300 s (5 min)
            val livro = criarLivroMultiCapitulos(bib1, numCaps = 6, frasesPorCap = 20)
            val cfg = ConfigJanela(limite = 2500, teto = 3500, minimoSegundos = 200.0, capitulosAtras = 2, blocosOuvidosMinimos = 1)
            val sint = SintetizadorPadrao(MotorVozFalso(duracaoPorFraseMs = 20_000L), CodificadorAudioFalso(50))
            val caps = bib1.obterCapitulos(livro.id)!!
            val arqCap0 = bib1.caminhoAudioFrase(livro.id, livro.vozAtiva, caps[0].frases[1].texto)

            Gerador(bib1, sint, cfgJanela = cfg, alvoBlocoSeg = 10_000.0, tempoConfirmacaoSaltoSeg = 300.0, relogio = relogio).use { g1 ->
                g1.preparar(livro.id)
                assertTrue(g1.aguardarOcioso())
                assertTrue(Files.exists(arqCap0))

                // Avanço contíguo de 1 a 3 frases dentro do cap 0 não é salto
                relogio.avancarSeg(20.0)
                assertFalse(g1.registrarPosicao(livro.id, 0, 1).saltoAtivo)
                relogio.avancarSeg(40.0)
                assertFalse(g1.registrarPosicao(livro.id, 0, 4).saltoAtivo) // delta=3

                // Volta ao início do cap 0 e pula do começo do cap 0 (frase 0) para cap 1 (frase 0) -> É SALTO!
                g1.registrarPosicao(livro.id, 0, 0)
                val posSaltoCap1 = g1.registrarPosicao(livro.id, 1, 0)
                assertTrue(posSaltoCap1.saltoAtivo, "Ir do começo de um capítulo ao seguinte deve ser salto")
                assertEquals(0, posSaltoCap1.saltoCapConfirmado)

                // Voltar ao capítulo confirmado cancela o salto
                val posVoltou = g1.registrarPosicao(livro.id, 0, 18)
                assertFalse(posVoltou.saltoAtivo)

                // Atravessar do fim do cap 0 (frase 19) para início do cap 1 (frase 0) É contíguo!
                g1.registrarPosicao(livro.id, 0, 19)
                val posCruzou = g1.registrarPosicao(livro.id, 1, 0)
                assertFalse(posCruzou.saltoAtivo, "Cruzar do fim do cap 0 para início do cap 1 é avanço contíguo")

                // Agora volta para cap 0 confirmado e salta para cap 5!
                g1.registrarPosicao(livro.id, 0, 0) // salto para trás
                // Reconfirma cap 0 via voltar: como cap confirmado era 1, vamos confirmar cap 0 ou partir de cap 0:
                // Melhor: usar um salto a partir do cap 1 (confirmado) -> cap 5!
                val posConfirmCap1 = g1.registrarPosicao(livro.id, 1, 0)
                assertFalse(posConfirmCap1.saltoAtivo)
                assertEquals(1, posConfirmCap1.saltoCapConfirmado)

                // Salta para cap 5: nada de cap 0/1 pode ser apagado!
                val posSalto5 = g1.registrarPosicao(livro.id, 5, 0)
                assertTrue(posSalto5.saltoAtivo)
                assertEquals(1, posSalto5.saltoCapConfirmado)
                assertTrue(g1.aguardarOcioso())
                assertTrue(Files.exists(arqCap0), "Salto não confirmado não pode apagar cap 0")

                // Tempo de relógio parado (10 min sem avançar) NÃO conta!
                relogio.avancarSeg(600.0)
                val posParado = g1.registrarPosicao(livro.id, 5, 0)
                assertTrue(posParado.saltoAtivo)
                assertEquals(0.0, posParado.saltoOuvidoSeg)

                // Avança 1 frase após 10 min parado: só soma min(600, 20) = 20 s!
                relogio.avancarSeg(600.0)
                val posUmaFrase = g1.registrarPosicao(livro.id, 5, 1)
                assertTrue(posUmaFrase.saltoAtivo)
                assertEquals(20.0, posUmaFrase.saltoOuvidoSeg, 0.01)

                // Ouve mais 8 frases (8 * 20 s = 160 s -> total 180 s = 3 min)
                for (f in 2..9) {
                    relogio.avancarSeg(20.0)
                    val p = g1.registrarPosicao(livro.id, 5, f)
                    assertTrue(p.saltoAtivo)
                }
                assertEquals(180.0, bib1.obterPosicao(livro.id)!!.saltoOuvidoSeg, 0.01)
                assertTrue(Files.exists(arqCap0), "Com 3 min ouvidos ainda não pode apagar cap 0")
            }

            // SIMULA REINÍCIO: novas instâncias de Biblioteca e Gerador no mesmo diretório!
            relogio.avancarSeg(3600.0) // 1 hora desligado não conta!
            val bib2 = Biblioteca(dir, relogio)
            val posPosReinicio = bib2.obterPosicao(livro.id)!!
            assertTrue(posPosReinicio.saltoAtivo, "Salto não confirmado deve sobreviver a reinício")
            assertEquals(1, posPosReinicio.saltoCapConfirmado)
            assertEquals(180.0, posPosReinicio.saltoOuvidoSeg, 0.01)

            Gerador(bib2, sint, cfgJanela = cfg, alvoBlocoSeg = 10_000.0, tempoConfirmacaoSaltoSeg = 300.0, relogio = relogio).use { g2 ->
                assertTrue(Files.exists(arqCap0))
                // Primeiro passo após reinício re-ancora o relógio (soma 0s); depois mais 6 frases * 20s = 120s -> 300s!
                g2.registrarPosicao(livro.id, 5, 10)
                assertTrue(bib2.obterPosicao(livro.id)!!.saltoAtivo)

                for (f in 11..15) {
                    relogio.avancarSeg(20.0)
                    assertTrue(g2.registrarPosicao(livro.id, 5, f).saltoAtivo)
                }
                // 6ª frase após re-âncora completa 300 s -> confirma salto!
                relogio.avancarSeg(20.0)
                val posConfirmada = g2.registrarPosicao(livro.id, 5, 16)
                assertFalse(posConfirmada.saltoAtivo, "Após 5 min efetivamente ouvidos o salto deve confirmar")
                assertEquals(5, posConfirmada.saltoCapConfirmado)

                assertTrue(g2.aguardarOcioso())
                assertFalse(Files.exists(arqCap0), "Após confirmação do salto, cap 0 antigo deve ser apagado")
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `regra 5 - frase que falha duas vezes e informada gerador nao morre e janela continua`() {
        val dir = Files.createTempDirectory("narrador-r5-")
        try {
            val bib = Biblioteca(dir)
            val livro1 = criarLivroMultiCapitulos(bib, numCaps = 3, frasesPorCap = 3, textoExtraPorFrase = "Texto exclusivo do primeiro livro.")
            val livro2 = criarLivroMultiCapitulos(bib, numCaps = 1, frasesPorCap = 2, textoExtraPorFrase = "Texto exclusivo do segundo livro.")
            val caps1 = bib.obterCapitulos(livro1.id)!!
            val fraseQueFalhaSempre = caps1[0].frases[1].texto
            val fraseQueFalhaUmaVez = caps1[1].frases[1].texto

            val motor = MotorVozFalso(
                duracaoPorFraseMs = 5_000L,
                falhasPorTexto = ConcurrentHashMap(
                    mapOf(
                        fraseQueFalhaSempre to 10, // falha nas 2 tentativas
                        fraseQueFalhaUmaVez to 1,  // falha 1ª, passa na 2ª
                    )
                ),
            )
            val sint = SintetizadorPadrao(motor, CodificadorAudioFalso(40))

            Gerador(bib, sint, alvoBlocoSeg = 100.0).use { g ->
                g.preparar(livro1.id)
                g.preparar(livro2.id)
                assertTrue(g.aguardarOcioso())

                val st1 = g.obterStatus(livro1.id)
                assertEquals(EstadoLivro.FALHOU, st1.estado)
                assertEquals(1, st1.frasesFalhas.size)
                assertEquals(fraseQueFalhaSempre, st1.frasesFalhas.first().texto)
                assertTrue(st1.mensagem.isNotEmpty())
                // Tentou exatamente 2 vezes a frase defeituosa
                assertEquals(2, motor.tentativasPorTexto[fraseQueFalhaSempre]?.get())
                // A frase que falhou só 1 vez teve sucesso na 2ª tentativa!
                assertEquals(2, motor.tentativasPorTexto[fraseQueFalhaUmaVez]?.get())

                // A janela continuou: capítulos 1 e 2 foram gerados normalmente!
                val arqCap2 = bib.caminhoAudioFrase(livro1.id, livro1.vozAtiva, caps1[2].frases[1].texto)
                assertTrue(Files.exists(arqCap2), "A janela deve continuar gerando os blocos seguintes")

                // E o gerador não morreu: o segundo livro na fila terminou PRONTO!
                val st2 = g.obterStatus(livro2.id)
                assertEquals(EstadoLivro.PRONTO, st2.estado)
                assertTrue(st2.pronto)
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `regra 6 - posicao gravada muda plano na mesma operacao e pronto e decidido sobre posicao atual`() {
        val dir = Files.createTempDirectory("narrador-r6-")
        try {
            val relogio = RelogioFalso()
            val bib = Biblioteca(dir, relogio)
            val livro = criarLivroMultiCapitulos(bib, numCaps = 5, frasesPorCap = 4)
            // 4 frases * 100 bytes = 400 bytes/cap; limite 700 -> janela gera cap 0 e cap 1, não gera cap 4
            val cfg = ConfigJanela(limite = 700, teto = 900, minimoSegundos = 20.0, capitulosAtras = 2, blocosOuvidosMinimos = 1)
            val bloqueio = CountDownLatch(1)
            val caps = bib.obterCapitulos(livro.id)!!
            val fraseCap4 = caps[4].frases[0].texto
            val motor = MotorVozFalso(duracaoPorFraseMs = 10_000L) { texto ->
                if (texto == fraseCap4) {
                    bloqueio.await(3, TimeUnit.SECONDS)
                }
            }
            val sint = SintetizadorPadrao(motor, CodificadorAudioFalso(100))

            Gerador(bib, sint, cfgJanela = cfg, alvoBlocoSeg = 1000.0, relogio = relogio).use { g ->
                g.preparar(livro.id)
                assertTrue(g.aguardarOcioso())
                val stCap0 = g.obterStatus(livro.id)
                assertEquals(ModoJanela.JANELA, stCap0.modo)
                assertTrue(stCap0.pronto, "Deveria estar pronto no cap 0")

                // Move posição para cap 4 (ainda não gerado): na MESMA operação pronto vira false e enfileira geração!
                g.registrarPosicao(livro.id, 4, 0)
                val stImediato = g.obterStatus(livro.id)
                assertFalse(stImediato.pronto, "'pronto' deve ser decidido sobre a posição atual (cap 4)")
                assertTrue(
                    stImediato.estado == EstadoLivro.NA_FILA || stImediato.estado == EstadoLivro.PREPARANDO,
                    "Posição gravada deve replanejar e acordar geração na mesma operação (estado=${stImediato.estado})",
                )

                // Libera síntese do cap 4 -> volta a ficar pronto na posição atual!
                bloqueio.countDown()
                assertTrue(g.aguardarOcioso())
                assertTrue(g.obterStatus(livro.id).pronto)
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `regra 7 - nada apaga arquivo que esta sendo tocado ou enviado a TV`() {
        val dir = Files.createTempDirectory("narrador-r7-")
        try {
            val relogio = RelogioFalso()
            val bib = Biblioteca(dir, relogio)
            val livro = criarLivroMultiCapitulos(bib, numCaps = 5, frasesPorCap = 3)
            val cfg = ConfigJanela(limite = 600, teto = 900, minimoSegundos = 20.0, capitulosAtras = 2, blocosOuvidosMinimos = 1)
            val sint = SintetizadorPadrao(MotorVozFalso(duracaoPorFraseMs = 15_000L), CodificadorAudioFalso(100))
            val caps = bib.obterCapitulos(livro.id)!!
            val nomeArqCap0 = nomeArquivoAudio(livro.vozAtiva, caps[0].frases[1].texto)
            val arqCap0 = bib.caminhoAudio(livro.id, livro.vozAtiva, nomeArqCap0)

            Gerador(bib, sint, cfgJanela = cfg, alvoBlocoSeg = 1000.0, tempoConfirmacaoSaltoSeg = 0.0, relogio = relogio).use { g ->
                g.preparar(livro.id)
                assertTrue(g.aguardarOcioso())
                assertTrue(Files.exists(arqCap0))

                // Protege arquivo como se estivesse tocando ou sendo enviado à TV
                val trava = g.protegerAudio(livro.id, livro.vozAtiva, nomeArqCap0)
                g.registrarPosicao(livro.id, 4, 0)
                assertTrue(g.aguardarOcioso())
                assertTrue(Files.exists(arqCap0), "Arquivo protegido em reprodução/envio NÃO pode ser apagado pela janela")

                // Ao encerrar a reprodução/envio, o replanejamento remove o arquivo antigo
                trava.close()
                assertTrue(g.aguardarOcioso())
                assertFalse(Files.exists(arqCap0), "Após liberar a trava, o arquivo antigo deve ser apagado")

                // Também testa proteção durante apagarAudio explícito
                val nomeArqCap4 = nomeArquivoAudio(livro.vozAtiva, caps[4].frases[1].texto)
                val arqCap4 = bib.caminhoAudio(livro.id, livro.vozAtiva, nomeArqCap4)
                assertTrue(Files.exists(arqCap4))
                val trava4 = g.protegerAudio(livro.id, livro.vozAtiva, nomeArqCap4)
                g.apagarAudio(livro.id)
                assertTrue(Files.exists(arqCap4), "apagarAudio não pode remover arquivo enquanto protegido")
                trava4.close()
                assertFalse(Files.exists(arqCap4), "Após liberar trava, remoção adiada deve ocorrer")
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `fila de geracao suporta pausa e retomada`() {
        val dir = Files.createTempDirectory("narrador-pausa-")
        try {
            val bib = Biblioteca(dir)
            val livro = criarLivroMultiCapitulos(bib, numCaps = 2, frasesPorCap = 6)
            val primeiraFrase = CountDownLatch(1)
            val motor = MotorVozFalso(duracaoPorFraseMs = 5_000L, atrasoMs = 30L) {
                primeiraFrase.countDown()
            }
            val sint = SintetizadorPadrao(motor, CodificadorAudioFalso(40))

            Gerador(bib, sint, alvoBlocoSeg = 100.0).use { g ->
                g.preparar(livro.id)
                assertTrue(primeiraFrase.await(3, TimeUnit.SECONDS))
                val stPausado = g.pausar(livro.id)
                assertEquals(EstadoLivro.PAUSADO, stPausado.estado)
                assertTrue(g.aguardarOcioso())

                // Retoma e conclui
                g.retomar(livro.id)
                assertTrue(g.aguardarOcioso())
                val stFinal = g.obterStatus(livro.id)
                assertEquals(EstadoLivro.PRONTO, stFinal.estado)
                assertTrue(stFinal.pronto)
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `livro sendo ouvido passa na frente do que esta gerando`() {
        val bib = Biblioteca(Files.createTempDirectory("prioridade"))
        fun livro(nome: String) = bib.importarTxtBytes(
            (1..8).joinToString("\n\n") { "Capítulo $it\n\n$nome frase um do $it. $nome frase dois do $it." }
                .toByteArray(Charsets.UTF_8),
            nome,
        )
        val longo = livro("Longo")
        val ouvido = livro("Ouvido")
        val ordem = java.util.Collections.synchronizedList(mutableListOf<String>())
        val sint = SintetizadorPadrao(
            MotorVozFalso(atrasoMs = 20L, aoSintetizar = { if ("Longo" in it || "Ouvido" in it) ordem.add(it) }),
            CodificadorAudioFalso(),
        )

        Gerador(biblioteca = bib, sintetizador = sint).use { g ->
            g.preparar(longo.id)
            while (ordem.size < 2) Thread.sleep(5)
            g.preparar(ouvido.id)
            g.registrarPosicao(ouvido.id, 0, 0, tocando = true)
            assertTrue(g.aguardarOcioso(20_000L))
            assertEquals(EstadoLivro.PRONTO, g.obterStatus(longo.id).estado)
            assertEquals(EstadoLivro.PRONTO, g.obterStatus(ouvido.id).estado)
        }

        val primeiroOuvido = ordem.indexOfFirst { it.contains("Ouvido") }
        val ultimoOuvido = ordem.indexOfLast { it.contains("Ouvido") }
        assertTrue(ordem.drop(primeiroOuvido).take(ultimoOuvido - primeiroOuvido + 1).all { it.contains("Ouvido") })
        assertTrue(ordem.indexOfLast { it.contains("Longo") } > ultimoOuvido, "o ouvido deveria terminar antes do longo")
    }
}
