package br.narrador.nucleo

import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ImportadorETextoTest {

    private fun criarEpubBytes(entradas: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((nome, dados) in entradas) {
                zos.putNextEntry(ZipEntry(nome))
                zos.write(dados)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun criarEpubArquivo(pasta: Path, nome: String, entradas: Map<String, ByteArray>): Path {
        val arq = pasta.resolve(nome)
        Files.write(arq, criarEpubBytes(entradas))
        return arq
    }

    private val containerPadrao = """
        <?xml version="1.0" encoding="UTF-8"?>
        <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
          <rootfiles>
            <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
          </rootfiles>
        </container>
    """.trimIndent().toByteArray(Charsets.UTF_8)

    @Test
    fun `divisao de frases em portugues preserva abreviacoes iniciais numeros e reticencias`() {
        val texto =
            "O Sr. João e a Dra. Maria discutiram, p. ex. o caso de M. Assis, etc. " +
                "O valor ficou em 3.14 e não 1.500 reais. Ele hesitou... e depois sorriu. " +
                "Tudo terminou bem! — Vamos embora? — perguntou ela."
        val frases = dividirEmFrases(texto)

        assertTrue(frases.any { "Sr. João" in it && "Dra. Maria" in it })
        assertTrue(frases.any { "p. ex." in it && "M. Assis" in it })
        assertTrue(frases.any { "3.14" in it && "1.500" in it })
        assertTrue(frases.any { "hesitou... e depois sorriu." in it })
        assertTrue(frases.any { "— Vamos embora?" in it })
        assertEquals(texto, frases.joinToString(" "))

        assertEquals(
            listOf("Ela olhou o mar.", "Depois foi embora."),
            dividirEmFrases("Ela olhou o mar. Depois foi embora."),
        )
        assertEquals(
            listOf("Disse-me.", "Eu ouvi, etc.", "Fim."),
            dividirEmFrases("Disse-me. Eu ouvi, etc. Fim."),
        )
        assertEquals(
            listOf("— Vamos! — disse ele.", "— Já."),
            dividirEmFrases("— Vamos! — disse ele. — Já."),
        )
    }

    @Test
    fun `frase longa e dividida sem perder texto e respeita limite`() {
        val parte = "uma frase muito longa com acentuação e vírgulas bem distribuídas, "
        val texto = parte.repeat(8).removeSuffix(", ") + "."
        assertTrue(texto.length > 450)

        val frases = dividirEmFrases(texto, maxChars = 350)
        assertTrue(frases.size >= 2)
        assertTrue(frases.all { it.length <= 350 })
        assertEquals(texto, frases.joinToString(" "))
    }

    @Test
    fun `conteudo pronunciavel identifica texto real`() {
        assertTrue(temConteudoPronunciavel("Olá!"))
        assertTrue(temConteudoPronunciavel("123"))
        assertFalse(temConteudoPronunciavel("..."))
        assertFalse(temConteudoPronunciavel("— * * * —"))
        assertFalse(temConteudoPronunciavel("   "))
    }

    @Test
    fun `importacao de TXT detecta capitulos codificacao cp1252 e divide em frases e blocos`() {
        val conteudo = """
            Capítulo 1
            Primeira frase do primeiro capí-
            tulo com ação. Segunda frase longa para testar a divisão.

            Capítulo 2
            O Sr. Silva entrou na sala. Tudo estava calmo!
        """.trimIndent()

        val bytesCp1252 = conteudo.toByteArray(Charset.forName("windows-1252"))
        val extraido = ImportadorLivros.importarTxt(bytesCp1252, tituloPadrao = "Meu Livro")
        assertEquals("Meu Livro", extraido.titulo)
        assertEquals(2, extraido.capitulos.size)
        assertEquals("Capítulo 1", extraido.capitulos[0].titulo)
        assertEquals("Capítulo 2", extraido.capitulos[1].titulo)

        val caps = ImportadorLivros.construirCapitulosComFrases(extraido)
        assertEquals(2, caps.size)
        assertTrue(caps[0].frases.any { "capítulo com ação." in it.texto })
        assertTrue(caps[1].frases.any { "O Sr. Silva entrou na sala." in it.texto })

        // Força vários blocos com alvo pequeno (2 segundos)
        val blocos = dividirCapitulosEmBlocos(caps, alvoBlocoSeg = 2.0)
        assertTrue(blocos.size >= 3)
        assertEquals((0 until blocos.size).toList(), blocos.map { it.indice })
    }

    @Test
    fun `importacao de EPUB le titulo autor capitulos capitulares e capa valida`() {
        val tmp = Files.createTempDirectory("narrador-epub-ok-")
        try {
            val opf = """
                <?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>Dom Casmurro</dc:title>
                    <dc:creator>Machado de Assis</dc:creator>
                  </metadata>
                  <manifest>
                    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                    <item id="c1" href="cap1.xhtml" media-type="application/xhtml+xml"/>
                    <item id="c2" href="cap2.xhtml" media-type="application/xhtml+xml"/>
                    <item id="capa" href="img/capa.png" media-type="image/png" properties="cover-image"/>
                  </manifest>
                  <spine>
                    <itemref idref="nav"/>
                    <itemref idref="c1"/>
                    <itemref idref="c2"/>
                  </spine>
                </package>
            """.trimIndent()
            val nav = """
                <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
                <body><nav epub:type="toc"><ol>
                  <li><a href="cap1.xhtml">Do Título</a></li>
                  <li><a href="cap2.xhtml">Do Livro</a></li>
                </ol></nav></body></html>
            """.trimIndent()
            val cap1 = """
                <html><head><title>Cap 1</title><style>.x{color:red}</style></head>
                <body><p><b>U</b>ma noite destas, vindo da cidade para o Engenho Novo.</p></body></html>
            """.trimIndent()
            val cap2 = """
                <html><body><h2>Do Livro</h2><p>Agora que expliquei o título, passo a escrever o livro.</p></body></html>
            """.trimIndent()
            val pngFake = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4)

            val epub = criarEpubArquivo(
                tmp,
                "livro.epub",
                mapOf(
                    "mimetype" to "application/epub+zip".toByteArray(),
                    "META-INF/container.xml" to containerPadrao,
                    "OEBPS/content.opf" to opf.toByteArray(),
                    "OEBPS/nav.xhtml" to nav.toByteArray(),
                    "OEBPS/cap1.xhtml" to cap1.toByteArray(),
                    "OEBPS/cap2.xhtml" to cap2.toByteArray(),
                    "OEBPS/img/capa.png" to pngFake,
                ),
            )

            val livro = ImportadorLivros.importarEpub(epub)
            assertEquals("Dom Casmurro", livro.titulo)
            assertEquals("Machado de Assis", livro.autor)
            assertEquals(2, livro.capitulos.size)
            assertEquals("Do Título", livro.capitulos[0].titulo)
            assertEquals("Do Livro", livro.capitulos[1].titulo)
            assertTrue(livro.capitulos[0].trechos.any { it.texto.startsWith("Uma noite destas") })
            assertNotNull(livro.capaBytes)
            assertEquals("image/png", livro.capaMime)
        } finally {
            tmp.toFile().deleteRecursively()
        }
    }

    @Test
    fun `epub com travessia de caminho no zip e rejeitado`() {
        val bytes = criarEpubBytes(
            mapOf(
                "META-INF/container.xml" to containerPadrao,
                "../../fora.txt" to "perigo".toByteArray(),
            )
        )
        assertFailsWith<ErroImportacao> {
            ImportadorLivros.importarEpub(bytes.inputStream())
        }
    }

    @Test
    fun `epub com capa ou href apontando fora do pacote ignora arquivo externo`() {
        val tmp = Files.createTempDirectory("narrador-epub-fora-")
        try {
            val segredo = tmp.resolve("segredo.txt")
            Files.writeString(segredo, "SEGREDO_EXTERNO")

            val opf = """
                <?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Teste</dc:title></metadata>
                  <manifest>
                    <item id="a" href="a.xhtml" media-type="application/xhtml+xml"/>
                    <item id="c" href="../../segredo.txt" media-type="image/png" properties="cover-image"/>
                  </manifest>
                  <spine><itemref idref="a"/></spine>
                </package>
            """.trimIndent()
            val epub = criarEpubArquivo(
                tmp,
                "fora.epub",
                mapOf(
                    "META-INF/container.xml" to containerPadrao,
                    "OEBPS/content.opf" to opf.toByteArray(),
                    "OEBPS/a.xhtml" to "<html><body><p>Texto interno.</p></body></html>".toByteArray(),
                ),
            )
            val livro = ImportadorLivros.importarEpub(epub)
            assertNull(livro.capaBytes)
            assertEquals(listOf("Texto interno."), livro.capitulos.flatMap { it.trechos }.map { it.texto })
        } finally {
            tmp.toFile().deleteRecursively()
        }
    }

    @Test
    fun `epub bomba de descompressao e recusado pelo limite de tamanho`() {
        val grande = ByteArray(200_000) { 'A'.code.toByte() } // comprime muito bem no ZIP
        val opf = """
            <?xml version="1.0" encoding="UTF-8"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Bomba</dc:title></metadata>
              <manifest><item id="a" href="a.xhtml" media-type="application/xhtml+xml"/></manifest>
              <spine><itemref idref="a"/></spine>
            </package>
        """.trimIndent()
        val bytes = criarEpubBytes(
            mapOf(
                "META-INF/container.xml" to containerPadrao,
                "OEBPS/content.opf" to opf.toByteArray(),
                "OEBPS/a.xhtml" to grande,
            )
        )
        assertFailsWith<ErroImportacao> {
            ImportadorLivros.importarEpub(
                bytes.inputStream(),
                cfg = ConfigImportacao(limiteDescompactadoBytes = 50_000L),
            )
        }
    }

    @Test
    fun `epub com entidade externa XXE no XML e bloqueado`() {
        val tmp = Files.createTempDirectory("narrador-epub-xxe-")
        try {
            val segredo = tmp.resolve("segredo.txt")
            Files.writeString(segredo, "CONTEUDO_CONFIDENCIAL")
            val opfXxe = """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE package [<!ENTITY xxe SYSTEM "${segredo.toUri()}">]>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>&xxe;</dc:title></metadata>
                  <manifest><item id="a" href="a.xhtml" media-type="application/xhtml+xml"/></manifest>
                  <spine><itemref idref="a"/></spine>
                </package>
            """.trimIndent()
            val bytes = criarEpubBytes(
                mapOf(
                    "META-INF/container.xml" to containerPadrao,
                    "OEBPS/content.opf" to opfXxe.toByteArray(),
                    "OEBPS/a.xhtml" to "<html><body><p>Oi.</p></body></html>".toByteArray(),
                )
            )
            assertFailsWith<ErroImportacao> {
                ImportadorLivros.importarEpub(bytes.inputStream())
            }
        } finally {
            tmp.toFile().deleteRecursively()
        }
    }
}
