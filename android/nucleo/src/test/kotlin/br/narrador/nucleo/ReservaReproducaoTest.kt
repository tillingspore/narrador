package br.narrador.nucleo

import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReservaReproducaoTest {

    @Test
    fun `funcao pura - sem nada por gerar esta pronto mesmo sem velocidade`() {
        val r1 = calcularReservaReproducao(segundosProntosContiguos = 45.0, segundosRestantesGerar = 0.0, velocidadeAudioPorSeg = null)
        assertTrue(r1.podeTocar)
        assertEquals(0, r1.esperaSeg)

        val r2 = calcularReservaReproducao(segundosProntosContiguos = 10.0, segundosRestantesGerar = 0.0, velocidadeAudioPorSeg = 0.3)
        assertTrue(r2.podeTocar)
        assertEquals(0, r2.esperaSeg)
    }

    @Test
    fun `funcao pura - sem medida de velocidade devolve espera null e pronto false`() {
        val r = calcularReservaReproducao(segundosProntosContiguos = 20.0, segundosRestantesGerar = 60.0, velocidadeAudioPorSeg = null)
        assertFalse(r.podeTocar)
        assertNull(r.esperaSeg)
    }

    @Test
    fun `funcao pura - gerador rapido v maior ou igual a 1 exige reserva fixa de 30s ou tudo se menos`() {
        // Falta atingir 30 s com v = 2.0 (faltam 20 s de áudio -> 10 s de relógio)
        val esperando = calcularReservaReproducao(segundosProntosContiguos = 10.0, segundosRestantesGerar = 100.0, velocidadeAudioPorSeg = 2.0)
        assertFalse(esperando.podeTocar)
        assertEquals(10, esperando.esperaSeg)
        assertEquals(30.0, esperando.alvoSeg, 0.001)

        // Atingiu 30 s -> pronto mesmo com 100 s restantes
        val pronto = calcularReservaReproducao(segundosProntosContiguos = 30.0, segundosRestantesGerar = 100.0, velocidadeAudioPorSeg = 1.0)
        assertTrue(pronto.podeTocar)
        assertEquals(0, pronto.esperaSeg)

        // Total menor que 30 s (A=12, R=8 -> total 20 < 30): exige tudo (20 s)
        val curto = calcularReservaReproducao(segundosProntosContiguos = 12.0, segundosRestantesGerar = 8.0, velocidadeAudioPorSeg = 2.0)
        assertFalse(curto.podeTocar)
        assertEquals(4, curto.esperaSeg)
        assertEquals(20.0, curto.alvoSeg, 0.001)
    }

    @Test
    fun `funcao pura - gerador lento v menor que 1 exige A maior ou igual a R vezes 1 sobre v menos 1`() {
        // v = 0.5 -> (1/v - 1) = 1.0; A=20, R=80 -> alvo=80, espera=60 s
        val r1 = calcularReservaReproducao(segundosProntosContiguos = 20.0, segundosRestantesGerar = 80.0, velocidadeAudioPorSeg = 0.5)
        assertFalse(r1.podeTocar)
        assertEquals(80.0, r1.alvoSeg, 0.001)
        assertEquals(60, r1.esperaSeg)

        // v = 0.5; A=50, R=50 -> alvo=50 <= A -> pronto!
        val r2 = calcularReservaReproducao(segundosProntosContiguos = 50.0, segundosRestantesGerar = 50.0, velocidadeAudioPorSeg = 0.5)
        assertTrue(r2.podeTocar)
        assertEquals(0, r2.esperaSeg)

        // v = 0.25 -> (1/v - 1) = 3.0; A=0, R=100 -> alvo=300, espera=300 s
        val r3 = calcularReservaReproducao(segundosProntosContiguos = 0.0, segundosRestantesGerar = 100.0, velocidadeAudioPorSeg = 0.25)
        assertFalse(r3.podeTocar)
        assertEquals(300, r3.esperaSeg)
    }

    @Test
    fun `gerar enquanto toca fica pronto antes de terminar no gerador e respeita limite da janela em R`() {
        val dir = Files.createTempDirectory("narrador-reserva-")
        try {
            val relogio = RelogioFalso()
            val bib = Biblioteca(dir, relogio)
            // 6 capítulos * 5 frases = 30 frases
            val sb = StringBuilder()
            for (c in 0 until 6) {
                sb.append("Capítulo ${c + 1}\n\n")
                for (f in 1 until 5) {
                    sb.append("Cap ${c + 1} frase $f com texto suficiente para estimativa.\n\n")
                }
            }
            val livro = bib.importarTxtBytes(sb.toString().toByteArray(Charsets.UTF_8), "Livro Streaming")

            // Antes de iniciar, sem medida -> pronto=false, esperaSeg=null
            // Limite de janela pequeno: 5 frases * 100 bytes = 500 bytes/cap; limite=800, teto=1000 -> janela gera só caps 0 e 1!
            val cfg = ConfigJanela(limite = 800, teto = 1000, minimoSegundos = 20.0, capitulosAtras = 2, blocosOuvidosMinimos = 1)
            val pausaNaFrase4 = CountDownLatch(1)
            val chegouNaFrase4 = CountDownLatch(1)
            val contador = AtomicInteger(0)

            // Cada frase gera 10 s de áudio levando 5 s no relógio falso -> v = 2.0 (>= 1)
            val motor = object : MotorVoz {
                override fun sintetizar(vozId: String, texto: String): AudioPcm {
                    val idx = contador.incrementAndGet()
                    if (idx == 4) {
                        // Já gerou 3 frases = 30 s! Pausa aqui para inspecionar status enquanto ainda PREPARANDO!
                        chegouNaFrase4.countDown()
                        pausaNaFrase4.await(5, TimeUnit.SECONDS)
                    }
                    relogio.avancarSeg(5.0)
                    return AudioPcm(FloatArray(10_000), 1_000) // 10 s de áudio
                }
            }
            val sint = SintetizadorPadrao(motor, CodificadorAudioFalso(100))

            Gerador(bib, sint, cfgJanela = cfg, alvoBlocoSeg = 1000.0, relogio = relogio).use { g ->
                val stInicial = g.obterStatus(livro.id)
                assertFalse(stInicial.pronto)
                assertNull(stInicial.esperaSeg)
                // No modo janela, R deve se limitar aos blocos da janela (caps 0 e 1 = 10 frases), não aos 6 capítulos inteiros!
                val totalEstimadoLivro = bib.obterCapitulos(livro.id)!!.flatten().sumOf { estimarFrase(it.texto).first }
                assertTrue(
                    stInicial.segundosRestantesGerar < totalEstimadoLivro * 0.6,
                    "No modo janela, R (${stInicial.segundosRestantesGerar}) deveria se limitar à janela, menor que o livro todo ($totalEstimadoLivro)",
                )

                g.preparar(livro.id)
                assertTrue(chegouNaFrase4.await(5, TimeUnit.SECONDS))

                // Com 3 frases (30 s contíguos) e v = 2.0, já está PRONTO para tocar enquanto ainda PREPARANDO!
                val stMeio = g.obterStatus(livro.id)
                assertEquals(EstadoLivro.PREPARANDO, stMeio.estado)
                assertTrue(stMeio.porcentagem < 100)
                assertEquals(30.0, stMeio.segundosProntosContiguos, 0.1)
                val vel = assertNotNull(stMeio.velocidadeAudioPorSeg)
                assertTrue(vel >= 1.9)
                assertTrue(stMeio.pronto, "Com 30 s prontos e v >= 1, deve estar pronto para tocar enquanto gera")
                assertEquals(0, stMeio.esperaSeg)

                pausaNaFrase4.countDown()
                assertTrue(g.aguardarOcioso())
                val stFim = g.obterStatus(livro.id)
                assertTrue(stFim.pronto)
                assertEquals(0, stFim.esperaSeg)
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun List<Capitulo>.flatten(): List<Frase> = flatMap { it.frases }
}
