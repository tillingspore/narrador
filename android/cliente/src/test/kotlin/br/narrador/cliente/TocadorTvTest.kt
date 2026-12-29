package br.narrador.cliente

import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsParameters
import com.sun.net.httpserver.HttpsServer
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.security.KeyStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private fun criarSslServer(pastaTmp: Path, alias: String = "srv"): SSLContext {
    val ksPath = pastaTmp.resolve("$alias.p12")
    val senha = "changeit"
    val keytool = Paths.get(System.getProperty("java.home"), "bin", "keytool").toString()
    val proc = ProcessBuilder(
        keytool,
        "-genkeypair",
        "-alias", alias,
        "-keyalg", "RSA",
        "-keysize", "2048",
        "-validity", "1",
        "-storetype", "PKCS12",
        "-keystore", ksPath.toString(),
        "-storepass", senha,
        "-keypass", senha,
        "-dname", "CN=127.0.0.1",
        "-ext", "SAN=IP:127.0.0.1,DNS:localhost",
    ).redirectErrorStream(true).start()
    val saida = String(proc.inputStream.readBytes(), Charsets.UTF_8)
    assertEquals(0, proc.waitFor(), "keytool falhou: $saida")

    val ks = KeyStore.getInstance("PKCS12")
    Files.newInputStream(ksPath).use { ks.load(it, senha.toCharArray()) }
    val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
    kmf.init(ks, senha.toCharArray())
    return SSLContext.getInstance("TLS").apply {
        init(kmf.keyManagers, null, null)
    }
}

private class ServidorFalsoProtocolo(
    sslContext: SSLContext,
    val capitulos: Map<Int, List<String>>,
) : AutoCloseable {
    val posicoesRecebidas = CopyOnWriteArrayList<Triple<Int, Int, Boolean>>()
    val server: HttpsServer = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val porta: Int
        get() = server.address.port

    init {
        server.httpsConfigurator = object : HttpsConfigurator(sslContext) {
            override fun configure(params: HttpsParameters) {
                params.setSSLParameters(sslContext.defaultSSLParameters)
            }
        }
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            val query = ex.requestURI.query.orEmpty()
            ex.responseHeaders.add(CABECALHO_PROTOCOLO, VERSAO_PROTOCOLO)
            when {
                path == "/v1/livros" -> {
                    val body = """{"livros":[{"id":"l1","titulo":"Teste","autor":"Autor","voz":"kokoro:pf_dora","estado":"pronto","porcentagem":100,"pronto":true,"espera_seg":0}]}"""
                    responder(ex, 200, "application/json", body.toByteArray(Charsets.UTF_8))
                }
                path == "/v1/livros/l1/posicao" && ex.requestMethod == "GET" -> {
                    val body = """{"capitulo":0,"frase":0,"atualizado_ms":100}"""
                    responder(ex, 200, "application/json", body.toByteArray(Charsets.UTF_8))
                }
                path == "/v1/livros/l1/posicao" && ex.requestMethod == "PUT" -> {
                    val body = String(ex.requestBody.readBytes(), Charsets.UTF_8)
                    val cap = Regex("\"capitulo\"\\s*:\\s*(\\d+)").find(body)?.groupValues?.get(1)?.toInt() ?: 0
                    val fra = Regex("\"frase\"\\s*:\\s*(\\d+)").find(body)?.groupValues?.get(1)?.toInt() ?: 0
                    val toc = body.contains("\"tocando\":true")
                    posicoesRecebidas.add(Triple(cap, fra, toc))
                    ex.sendResponseHeaders(204, -1)
                    ex.close()
                }
                path == "/v1/livros/l1/manifesto" -> {
                    val cap = Regex("capitulo=(\\d+)").find(query)?.groupValues?.get(1)?.toInt() ?: 0
                    val frases = capitulos[cap].orEmpty()
                    val frasesJson = frases.mapIndexed { idx, txt ->
                        """{"i":$idx,"texto":"$txt","audio":"c${cap}f${idx}.ogg","ms":1000,"pausa_ms":100}"""
                    }.joinToString(",")
                    val indiceJson = capitulos.keys.sorted().joinToString(",") { i ->
                        """{"i":$i,"titulo":"Capítulo ${i + 1}"}"""
                    }
                    val body = """{"versao":1,"livro":{"id":"l1","titulo":"Teste","autor":"Autor","capitulos":${capitulos.size}},"voz":"kokoro:pf_dora","modo":"inteiro","capitulo":$cap,"titulo_capitulo":"Capítulo ${cap + 1}","indice_capitulos":[$indiceJson],"frases":[$frasesJson]}"""
                    ex.responseHeaders.add("ETag", "\"cap-$cap\"")
                    responder(ex, 200, "application/json", body.toByteArray(Charsets.UTF_8))
                }
                path.startsWith("/v1/livros/l1/audio/") -> {
                    responder(ex, 200, "audio/ogg", byteArrayOf('O'.code.toByte(), 'g'.code.toByte(), 'g'.code.toByte(), 'S'.code.toByte(), 1, 2, 3))
                }
                else -> {
                    responder(ex, 404, "application/json", """{"erro":"nao_encontrado","mensagem":"nao"}""".toByteArray(Charsets.UTF_8))
                }
            }
        }
        server.start()
    }

    private fun responder(ex: com.sun.net.httpserver.HttpExchange, status: Int, tipo: String, bytes: ByteArray) {
        ex.responseHeaders.add("Content-Type", tipo)
        ex.sendResponseHeaders(status, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    override fun close() {
        server.stop(0)
    }
}

class TocadorTvTest {

    @Test
    fun `estado tv salva e carrega corretamente`() {
        val dir = Files.createTempDirectory("cliente-estado-")
        try {
            val arq = dir.resolve("estado.json")
            val original = EstadoTv(
                host = "192.168.0.10",
                porta = 8757,
                nome = "Sala",
                chave = "abc123",
                impressaoCertSha256 = "0".repeat(64),
                ultimaPosicaoConfirmada = PosicaoConfirmada("l1", 1, 2),
            )
            original.salvar(arq)
            val lido = EstadoTv.carregar(arq)
            assertNotNull(lido)
            assertEquals(original, lido)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `https url connection fixa impressao sha256 e recusa certificado diferente`() {
        val dir = Files.createTempDirectory("cliente-tls-")
        try {
            val ssl1 = criarSslServer(dir, "srv1")
            val ssl2 = criarSslServer(dir, "srv2")
            var impressao: String? = null
            ServidorFalsoProtocolo(ssl1, mapOf(0 to listOf("Oi"))).use { srv1 ->
                ClienteProtocoloTv("127.0.0.1", srv1.porta, chave = "k").use { cli ->
                    val livros = cli.listarLivros()
                    assertEquals(1, livros.size)
                    impressao = cli.impressaoCertCapturada
                    assertNotNull(impressao)
                    assertEquals(64, impressao!!.length)
                }
                // Mesma impressão deve funcionar
                ClienteProtocoloTv("127.0.0.1", srv1.porta, chave = "k", impressaoCertEsperada = impressao).use { cli ->
                    assertEquals(1, cli.listarLivros().size)
                }
            }
            // Outro certificado deve falhar com CertificadoDivergenteException
            ServidorFalsoProtocolo(ssl2, mapOf(0 to listOf("Oi"))).use { srv2 ->
                ClienteProtocoloTv("127.0.0.1", srv2.porta, chave = "k", impressaoCertEsperada = impressao).use { cli ->
                    assertFailsWith<CertificadoDivergenteException> {
                        cli.listarLivros()
                    }
                }
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `pausar e continuar preserva frase atual e envia tocando false`() {
        val dir = Files.createTempDirectory("cliente-pausa-")
        try {
            val ssl = criarSslServer(dir)
            val caps = mapOf(0 to listOf("Frase zero", "Frase um"))
            ServidorFalsoProtocolo(ssl, caps).use { srv ->
                val iniciouPrimeira = CountDownLatch(1)
                val liberouSegundaVez = CountDownLatch(1)
                val pausas = CopyOnWriteArrayList<Boolean>()
                val tentativas = AtomicInteger(0)

                val reprodutor = object : ReprodutorAudio {
                    @Volatile var interrompido = false
                    override fun tocar(frase: FraseTocada, caminho: Path, estaInterrompido: () -> Boolean): ResultadoAudio {
                        interrompido = false
                        val n = tentativas.incrementAndGet()
                        if (n == 1) {
                            iniciouPrimeira.countDown()
                            val limite = System.currentTimeMillis() + 3_000L
                            while (!interrompido && !estaInterrompido() && System.currentTimeMillis() < limite) {
                                Thread.sleep(10L)
                            }
                            return if (interrompido || estaInterrompido()) ResultadoAudio.INTERROMPIDO else ResultadoAudio.CONCLUIDO
                        }
                        if (n == 2) liberouSegundaVez.countDown()
                        return ResultadoAudio.CONCLUIDO
                    }
                    override fun interromper() { interrompido = true }
                }

                val tocador = TocadorTv(
                    clienteProvider = { ClienteProtocoloTv("127.0.0.1", srv.porta, chave = "k") },
                    livroId = "l1",
                    pastaCache = dir.resolve("cache"),
                    config = ConfigTocadorTv(intervaloMinPosicaoMs = 0L),
                    ouvinte = object : OuvinteTocadorTv {
                        override fun aoMudarPausa(pausado: Boolean) { pausas.add(pausado) }
                    },
                    reprodutor = reprodutor,
                )
                val exec = Executors.newSingleThreadExecutor()
                try {
                    val futuro = exec.submit<ResultadoReproducao> { tocador.tocar() }
                    assertTrue(iniciouPrimeira.await(5, TimeUnit.SECONDS))
                    tocador.pausar()
                    Thread.sleep(120L)
                    assertTrue(tocador.estaPausado)
                    assertTrue(srv.posicoesRecebidas.any { !it.third }, "Deveria enviar tocando=false ao pausar")
                    tocador.continuar()
                    assertTrue(liberouSegundaVez.await(5, TimeUnit.SECONDS))
                    val res = futuro.get(5, TimeUnit.SECONDS)
                    assertEquals(listOf(true, false), pausas)
                    assertEquals(2, res.frasesTocadas.size)
                    assertEquals(0, res.frasesTocadas[0].frase)
                    assertEquals(1, res.frasesTocadas[1].frase)
                } finally {
                    tocador.parar()
                    tocador.fechar()
                    exec.shutdownNow()
                }
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `proxima frase anterior e saltar capitulo navegam corretamente`() {
        val dir = Files.createTempDirectory("cliente-nav-")
        try {
            val ssl = criarSslServer(dir)
            val caps = mapOf(
                0 to listOf("C0F0", "C0F1"),
                1 to listOf("C1F0", "C1F1"),
            )
            ServidorFalsoProtocolo(ssl, caps).use { srv ->
                val iniciouC0F0 = CountDownLatch(1)
                val iniciouC1F0 = CountDownLatch(1)
                val iniciouC0F1 = CountDownLatch(1)
                val navegacoes = CopyOnWriteArrayList<Pair<Int, Int>>()

                val reprodutor = object : ReprodutorAudio {
                    @Volatile var interrompido = false
                    override fun tocar(frase: FraseTocada, caminho: Path, estaInterrompido: () -> Boolean): ResultadoAudio {
                        interrompido = false
                        if (frase.capitulo == 0 && frase.frase == 0) iniciouC0F0.countDown()
                        if (frase.capitulo == 1 && frase.frase == 0) iniciouC1F0.countDown()
                        if (frase.capitulo == 0 && frase.frase == 1) iniciouC0F1.countDown()
                        val limite = System.currentTimeMillis() + 3_000L
                        while (!interrompido && !estaInterrompido() && System.currentTimeMillis() < limite) {
                            Thread.sleep(10L)
                        }
                        return if (interrompido || estaInterrompido()) ResultadoAudio.INTERROMPIDO else ResultadoAudio.CONCLUIDO
                    }
                    override fun interromper() { interrompido = true }
                }

                val tocador = TocadorTv(
                    clienteProvider = { ClienteProtocoloTv("127.0.0.1", srv.porta, chave = "k") },
                    livroId = "l1",
                    pastaCache = dir.resolve("cache"),
                    config = ConfigTocadorTv(intervaloMinPosicaoMs = 0L),
                    ouvinte = object : OuvinteTocadorTv {
                        override fun aoNavegar(capitulo: Int, frase: Int) { navegacoes.add(capitulo to frase) }
                    },
                    reprodutor = reprodutor,
                )
                val exec = Executors.newSingleThreadExecutor()
                try {
                    val futuro = exec.submit<ResultadoReproducao> { tocador.tocar() }
                    assertTrue(iniciouC0F0.await(5, TimeUnit.SECONDS))

                    // Salta direto para o capítulo 1
                    tocador.saltarCapitulo(1)
                    assertTrue(iniciouC1F0.await(5, TimeUnit.SECONDS))

                    // Volta da primeira frase do capítulo 1 para a última do capítulo 0 (C0F1)
                    tocador.fraseAnterior()
                    assertTrue(iniciouC0F1.await(5, TimeUnit.SECONDS))

                    // Avança uma frase (deve ir para C1F0 novamente) e para
                    tocador.proximaFrase()
                    Thread.sleep(150L)
                    tocador.parar()
                    futuro.get(5, TimeUnit.SECONDS)

                    assertEquals(listOf(1 to 0, 0 to 1, 1 to 0), navegacoes)
                } finally {
                    tocador.parar()
                    tocador.fechar()
                    exec.shutdownNow()
                }
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `comeca a tocar sem baixar a janela inteira`() {
        val dir = Files.createTempDirectory("cliente-inicio-")
        try {
            val ssl = criarSslServer(dir)
            val caps = mapOf(0 to (1..40).map { "Frase $it" })
            ServidorFalsoProtocolo(ssl, caps).use { srv ->
                val cache = dir.resolve("cache")
                val arquivosPorFrase = CopyOnWriteArrayList<Long>()
                val tocador = TocadorTv(
                    clienteProvider = { ClienteProtocoloTv("127.0.0.1", srv.porta, chave = "k") },
                    livroId = "l1",
                    pastaCache = cache,
                    config = ConfigTocadorTv(intervaloMinPosicaoMs = 0L),
                    reprodutor = object : ReprodutorAudio {
                        override fun tocar(frase: FraseTocada, caminho: Path, estaInterrompido: () -> Boolean): ResultadoAudio {
                            Thread.sleep(40L) // dá tempo à busca que roda durante a frase
                            arquivosPorFrase.add(Files.list(cache).use { it.count() })
                            return ResultadoAudio.CONCLUIDO
                        }
                    },
                )
                try {
                    val resultado = tocador.tocar()
                    assertEquals(40, resultado.frasesTocadas.size)
                } finally {
                    tocador.fechar()
                }
                assertTrue(arquivosPorFrase.first() <= 4L, "a primeira frase não espera a janela inteira")
                assertTrue(arquivosPorFrase[5] > 1L, "o cache precisa crescer enquanto toca")
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
