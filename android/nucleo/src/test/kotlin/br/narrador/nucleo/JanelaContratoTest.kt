package br.narrador.nucleo

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class JanelaContratoTest {

    @Serializable
    private data class EntradaCaso(
        val blocos: List<BlocoJanela>,
        val posicao: Int,
        val modo: ModoJanela,
        @SerialName("ja_pronto")
        val jaPronto: Boolean,
        val confirmada: Boolean,
        val preservar: Boolean,
    )

    @Serializable
    private data class CasoJson(
        val nome: String,
        val descricao: String,
        val cfg: ConfigJanela,
        val entrada: EntradaCaso,
        val esperado: PlanoJanela,
    )

    private val json = Json { ignoreUnknownKeys = false }

    private fun localizarPastaCasos(): Path {
        var dir: Path? = Path.of("").toAbsolutePath().normalize()
        while (dir != null) {
            val candidato = dir.resolve("contrato").resolve("casos-janela")
            if (Files.isDirectory(candidato)) return candidato
            dir = dir.parent
        }
        error("Não foi possível localizar contrato/casos-janela a partir de ${Path.of("").toAbsolutePath()}")
    }

    private fun aplicarPlano(blocos: List<BlocoJanela>, plano: PlanoJanela): List<BlocoJanela> {
        val apagar = plano.apagar.toSet()
        val gerar = plano.gerar.toSet()
        return blocos.map { b ->
            when {
                b.indice in apagar -> b.copy(pronto = false)
                b.indice in gerar -> b.copy(pronto = true)
                else -> b
            }
        }
    }

    @Test
    fun `todos os JSON de contrato casos-janela passam sem alteracao`() {
        val pasta = localizarPastaCasos()
        val arquivos = Files.list(pasta).use { stream ->
            stream.filter { it.fileName.toString().endsWith(".json") }
                .sorted()
                .toList()
        }
        assertTrue(arquivos.size >= 13, "Esperava ao menos 13 casos em $pasta, encontrados ${arquivos.size}")

        for (arq in arquivos) {
            val caso = json.decodeFromString(CasoJson.serializer(), Files.readString(arq, Charsets.UTF_8))
            val plano = planejarJanela(
                blocos = caso.entrada.blocos,
                posicao = caso.entrada.posicao,
                modo = caso.entrada.modo,
                jaPronto = caso.entrada.jaPronto,
                confirmada = caso.entrada.confirmada,
                cfg = caso.cfg,
                preservar = caso.entrada.preservar,
            )

            assertEquals(
                caso.esperado,
                plano,
                "Falha no caso '${caso.nome}' (${arq.fileName}): obtido=$plano esperado=${caso.esperado}",
            )
            assertTrue(
                plano.apagar.toSet().intersect(plano.gerar.toSet()).isEmpty(),
                "apagar e gerar devem ser disjuntos no caso '${caso.nome}'",
            )

            // Idempotência após aplicar o plano
            val apos = aplicarPlano(caso.entrada.blocos, plano)
            val replano = planejarJanela(
                blocos = apos,
                posicao = caso.entrada.posicao,
                modo = plano.modo,
                jaPronto = plano.pronto,
                confirmada = caso.entrada.confirmada,
                cfg = caso.cfg,
                preservar = caso.entrada.preservar,
            )
            assertEquals(emptyList(), replano.apagar, "Replano não deveria apagar nada no caso '${caso.nome}'")
            assertEquals(emptyList(), replano.gerar, "Replano não deveria gerar nada no caso '${caso.nome}'")
            assertEquals(plano.modo, replano.modo, "Modo mudou no replano do caso '${caso.nome}'")
        }
    }

    @Test
    fun `configuracao padrao segue a secao 6`() {
        val cfg = ConfigJanela()
        assertEquals(100L * MIB, cfg.limite)
        assertEquals(150L * MIB, cfg.teto)
        assertEquals(3600.0, cfg.minimoSegundos)
        assertEquals(2, cfg.capitulosAtras)
        assertEquals(2, cfg.blocosOuvidosMinimos)
    }

    @Test
    fun `convergencia quando tamanho real supera estimado e estoura teto`() {
        val cfg = ConfigJanela()
        val reais = List(12) { 11L * MIB } + listOf(20L * MIB, 11L * MIB)
        var blocos = List(14) { i -> BlocoJanela(i, if (i < 8) 0 else 1, 10L * MIB, 900.0, false) }
        var modo = ModoJanela.INTEIRO
        var jaPronto = false
        var apagou12 = false

        var convergiu = false
        for (passo in 0 until 30) {
            val plano = planejarJanela(blocos, 0, modo = modo, jaPronto = jaPronto, cfg = cfg)
            assertTrue(plano.apagar.toSet().intersect(plano.gerar.toSet()).isEmpty())
            if (plano.apagar.isEmpty() && plano.gerar.isEmpty()) {
                convergiu = true
                break
            }
            val apagar = plano.apagar.toSet()
            if (12 in apagar) apagou12 = true
            blocos = blocos.map { b -> if (b.indice in apagar) b.copy(pronto = false) else b }
            if (plano.gerar.isNotEmpty()) {
                val idx = plano.gerar.first()
                blocos = blocos.map { b -> if (b.indice == idx) b.copy(bytes = reais[idx], pronto = true) else b }
            }
            modo = plano.modo
            jaPronto = jaPronto || plano.pronto
        }
        assertTrue(convergiu, "Janela deveria convergir mantendo tamanho real após apagar")
        assertTrue(apagou12, "Bloco 12 que estourou o teto deveria ser apagado e não regenerado")
    }

    @Test
    fun `validacoes de entrada rejeitam dados invalidos`() {
        assertFailsWith<IllegalArgumentException> {
            planejarJanela(emptyList(), 0)
        }
        assertFailsWith<IllegalArgumentException> {
            planejarJanela(listOf(BlocoJanela(0, 0, 10, 10.0)), 1)
        }
        assertFailsWith<IllegalArgumentException> {
            planejarJanela(
                listOf(BlocoJanela(0, 1, 10, 10.0), BlocoJanela(1, 0, 10, 10.0)),
                0,
            )
        }
    }
}
