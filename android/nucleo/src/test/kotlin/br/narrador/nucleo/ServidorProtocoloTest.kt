package br.narrador.nucleo

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ServidorProtocoloTest {

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Gera um certificado TLS autoassinado numa pasta temporária usando `keytool`
     * e devolve (sslContextServidor, sslContextClienteConfiandoNoCert).
     */
    private fun gerarTlsComKeytool(pastaTmp: Path): Pair<SSLContext, SSLContext> {
        val ksPath = pastaTmp.resolve("servidor.p12")
        val senha = "changeit"
        val keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString()
        val proc = ProcessBuilder(
            keytool,
            "-genkeypair",
            "-alias", "narrador",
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
        val saida = proc.inputStream.readAllBytes().toString(Charsets.UTF_8)
        assertEquals(0, proc.waitFor(), "keytool falhou: $saida")

        val ks = KeyStore.getInstance("PKCS12")
        Files.newInputStream(ksPath).use { ks.load(it, senha.toCharArray()) }

        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, senha.toCharArray())
        val serverCtx = SSLContext.getInstance("TLS")
        serverCtx.init(kmf.keyManagers, null, null)

        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(ks)
        val clientCtx = SSLContext.getInstance("TLS")
        clientCtx.init(null, tmf.trustManagers, null)

        return serverCtx to clientCtx
    }

    private fun clienteHttp(clientCtx: SSLContext): HttpClient =
        HttpClient.newBuilder().sslContext(clientCtx).build()

    @Test
    fun `protocolo completo - TLS pareamento revogacao 401 manifesto ETag Range 404 posicao e travessia`() {
        val dir = Files.createTempDirectory("narrador-proto-")
        try {
            val (serverCtx, clientCtx) = gerarTlsComKeytool(dir)
            val relogio = RelogioFalso()
            val bib = Biblioteca(dir.resolve("dados"), relogio)
            val livro = bib.importarTxtBytes(
                "Capítulo 1\nPrimeira frase. Segunda frase.\n\nCapítulo 2\nTerceira frase.".toByteArray(Charsets.UTF_8),
                "Livro Rede",
            )
            val sint = SintetizadorPadrao(MotorVozFalso(duracaoPorFraseMs = 4_200L), CodificadorAudioFalso(100))
            val pareamento = GerenciadorPareamento(dir.resolve("dados").resolve("pareamento.json"), relogio)

            var tvTocouLivroId: String? = null
            Gerador(bib, sint, alvoBlocoSeg = 100.0, relogio = relogio).use { gerador ->
                // Gera o livro antes de testar áudio
                gerador.preparar(livro.id)
                assertTrue(gerador.aguardarOcioso())

                ServidorProtocolo(
                    biblioteca = bib,
                    gerador = gerador,
                    pareamento = pareamento,
                    sslContext = serverCtx,
                    host = "127.0.0.1",
                    portaInicial = 0,
                    aoTvTocar = { tvTocouLivroId = it },
                ).use { servidor ->
                    val porta = servidor.iniciar()
                    assertTrue(porta > 0)
                    val base = "https://127.0.0.1:$porta"
                    val http = clienteHttp(clientCtx)

                    // 1) Sem chave -> 401 em rotas protegidas + cabeçalho X-Narrador-Protocolo: 1
                    val rSemChave = http.send(
                        HttpRequest.newBuilder(URI("$base/v1/livros")).GET().build(),
                        HttpResponse.BodyHandlers.ofString(),
                    )
                    assertEquals(401, rSemChave.statusCode())
                    assertEquals("1", rSemChave.headers().firstValue("X-Narrador-Protocolo").orElse(null))
                    val err401 = json.parseToJsonElement(rSemChave.body()).jsonObject
                    assertTrue(err401["erro"]!!.jsonPrimitive.content.isNotEmpty())
                    assertTrue(err401["mensagem"]!!.jsonPrimitive.content.isNotEmpty())

                    // 2) Pareamento completo: POST 202 -> GET 202 -> aprova -> GET 200 (uma vez) -> GET 410
                    val rPedido = http.send(
                        HttpRequest.newBuilder(URI("$base/v1/pareamento"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("""{"nome":"Sala","codigo":"123456"}"""))
                            .build(),
                        HttpResponse.BodyHandlers.ofString(),
                    )
                    assertEquals(202, rPedido.statusCode())
                    assertEquals("1", rPedido.headers().firstValue("X-Narrador-Protocolo").orElse(null))
                    val pedidoId = json.parseToJsonElement(rPedido.body()).jsonObject["pedido"]!!.jsonPrimitive.content
                    assertTrue(pedidoId.isNotEmpty())

                    val rEspera = http.send(
                        HttpRequest.newBuilder(URI("$base/v1/pareamento/$pedidoId")).GET().build(),
                        HttpResponse.BodyHandlers.ofString(),
                    )
                    assertEquals(202, rEspera.statusCode())

                    val aprov = pareamento.aprovarCodigo("123456")
                    assertTrue(aprov is ResultadoAprovacao.Aprovado)
                    val dispId = aprov.dispositivo.id

                    val rChave = http.send(
                        HttpRequest.newBuilder(URI("$base/v1/pareamento/$pedidoId")).GET().build(),
                        HttpResponse.BodyHandlers.ofString(),
                    )
                    assertEquals(200, rChave.statusCode())
                    val chave = json.parseToJsonElement(rChave.body()).jsonObject["chave"]!!.jsonPrimitive.content
                    assertTrue(chave.length >= 40) // 32 bytes base64url = 43 chars

                    // Chave só é entregue uma vez -> próxima consulta recebe 410
                    val rRepetido = http.send(
                        HttpRequest.newBuilder(URI("$base/v1/pareamento/$pedidoId")).GET().build(),
                        HttpResponse.BodyHandlers.ofString(),
                    )
                    assertEquals(410, rRepetido.statusCode())

                    // Garante que o arquivo pareamento.json guarda apenas SHA-256 e nunca a chave em texto claro
                    val textoPareamento = Files.readString(dir.resolve("dados").resolve("pareamento.json"))
                    assertFalse(chave in textoPareamento)
                    assertTrue(sha256Hex(chave) in textoPareamento)

                    fun reqAuth(path: String): HttpRequest.Builder =
                        HttpRequest.newBuilder(URI("$base$path")).header("Authorization", "Bearer $chave")

                    // 3) GET /v1/livros (inclui pronto e espera_seg)
                    val rLivros = http.send(reqAuth("/v1/livros").GET().build(), HttpResponse.BodyHandlers.ofString())
                    assertEquals(200, rLivros.statusCode())
                    val livrosArr = json.parseToJsonElement(rLivros.body()).jsonObject["livros"]!!.jsonArray
                    assertEquals(1, livrosArr.size)
                    val itemLivro = livrosArr[0].jsonObject
                    assertEquals(livro.id, itemLivro["id"]!!.jsonPrimitive.content)
                    assertEquals("pronto", itemLivro["estado"]!!.jsonPrimitive.content)
                    assertEquals(100, itemLivro["porcentagem"]!!.jsonPrimitive.int)
                    assertTrue(itemLivro["pronto"]!!.jsonPrimitive.boolean)
                    assertEquals(0, itemLivro["espera_seg"]!!.jsonPrimitive.int)

                    // 4) GET /v1/livros/{id}/manifesto + indice_capitulos + ETag + 304
                    val rMan = http.send(
                        reqAuth("/v1/livros/${livro.id}/manifesto?capitulo=0").GET().build(),
                        HttpResponse.BodyHandlers.ofString(),
                    )
                    assertEquals(200, rMan.statusCode())
                    val etag = rMan.headers().firstValue("ETag").orElse(null)
                    assertNotNull(etag)
                    val manObj = json.parseToJsonElement(rMan.body()).jsonObject
                    assertEquals(1, manObj["versao"]!!.jsonPrimitive.int)
                    assertEquals(0, manObj["capitulo"]!!.jsonPrimitive.int)
                    val indiceCaps = manObj["indice_capitulos"]!!.jsonArray
                    assertEquals(2, indiceCaps.size)
                    assertEquals(0, indiceCaps[0].jsonObject["i"]!!.jsonPrimitive.int)
                    assertEquals("Capítulo 1", indiceCaps[0].jsonObject["titulo"]!!.jsonPrimitive.content)
                    assertEquals(1, indiceCaps[1].jsonObject["i"]!!.jsonPrimitive.int)
                    assertEquals("Capítulo 2", indiceCaps[1].jsonObject["titulo"]!!.jsonPrimitive.content)
                    val frasesArr = manObj["frases"]!!.jsonArray
                    assertTrue(frasesArr.isNotEmpty())
                    val nomeAudio0 = frasesArr[0].jsonObject["audio"]!!.jsonPrimitive.content
                    assertTrue(validarNomeArquivoAudio(nomeAudio0))
                    assertEquals(4200, frasesArr[0].jsonObject["ms"]!!.jsonPrimitive.int)

                    val r304 = http.send(
                        reqAuth("/v1/livros/${livro.id}/manifesto?capitulo=0")
                            .header("If-None-Match", etag)
                            .GET()
                            .build(),
                        HttpResponse.BodyHandlers.ofString(),
                    )
                    assertEquals(304, r304.statusCode())
                    assertEquals("1", r304.headers().firstValue("X-Narrador-Protocolo").orElse(null))

                    // 5) GET áudio completo (200) e Range (206 / 416)
                    val rAudioFull = http.send(
                        reqAuth("/v1/livros/${livro.id}/audio/$nomeAudio0").GET().build(),
                        HttpResponse.BodyHandlers.ofByteArray(),
                    )
                    assertEquals(200, rAudioFull.statusCode())
                    assertEquals(100, rAudioFull.body().size)
                    assertEquals("bytes", rAudioFull.headers().firstValue("Accept-Ranges").orElse(null))

                    val rRange = http.send(
                        reqAuth("/v1/livros/${livro.id}/audio/$nomeAudio0")
                            .header("Range", "bytes=10-29")
                            .GET()
                            .build(),
                        HttpResponse.BodyHandlers.ofByteArray(),
                    )
                    assertEquals(206, rRange.statusCode())
                    assertEquals("bytes 10-29/100", rRange.headers().firstValue("Content-Range").orElse(null))
                    assertEquals(20, rRange.body().size)
                    assertContentEquals(rAudioFull.body().sliceArray(10..29), rRange.body())

                    val rRangeInvalido = http.send(
                        reqAuth("/v1/livros/${livro.id}/audio/$nomeAudio0")
                            .header("Range", "bytes=500-600")
                            .GET()
                            .build(),
                        HttpResponse.BodyHandlers.ofString(),
                    )
                    assertEquals(416, rRangeInvalido.statusCode())

                    // 6) 404 para áudio inexistente (SHA-256 válido mas não existe) e livro inexistente
                    val shaInexistente = "0".repeat(64) + ".ogg"
                    val rAudio404 = http.send(
                        reqAuth("/v1/livros/${livro.id}/audio/$shaInexistente").GET().build(),
                        HttpResponse.BodyHandlers.ofString(),
                    )
                    assertEquals(404, rAudio404.statusCode())

                    val rLivro404 = http.send(
                        reqAuth("/v1/livros/inexistente123/posicao").GET().build(),
                        HttpResponse.BodyHandlers.ofString(),
                    )
                    assertEquals(404, rLivro404.statusCode())

                    // 7) Travessia de caminho bloqueada (nunca 200, nunca lê arquivo fora da pasta de áudio)
                    val tentativasTravessia = listOf(
                        "/v1/livros/${livro.id}/audio/%2e%2e%2f%2e%2e%2fmeta.json",
                        "/v1/livros/${livro.id}/audio/..%2Fposicao.json",
                        "/v1/livros/${livro.id}/audio/qualquer.ogg",
                        "/v1/livros/%2e%2e/manifesto",
                    )
                    for (rota in tentativasTravessia) {
                        val rTrav = http.send(reqAuth(rota).GET().build(), HttpResponse.BodyHandlers.ofString())
                        assertTrue(
                            rTrav.statusCode() == 400 || rTrav.statusCode() == 404,
                            "Travessia '$rota' deveria retornar 400 ou 404, retornou ${rTrav.statusCode()}",
                        )
                        assertFalse("Livro Rede" in rTrav.body(), "Vazou conteúdo em '$rota'")
                    }

                    // 8) PUT / GET posição + callback aoTvTocar (só quando tocando=true) + 400 para posição inexistente
                    val rPutSemTocar = http.send(
                        reqAuth("/v1/livros/${livro.id}/posicao")
                            .header("Content-Type", "application/json")
                            .PUT(HttpRequest.BodyPublishers.ofString("""{"capitulo":0,"frase":1,"tocando":false}"""))
                            .build(),
                        HttpResponse.BodyHandlers.ofString(),
                    )
                    assertEquals(204, rPutSemTocar.statusCode())
                    assertEquals(null, tvTocouLivroId, "tocando=false não deve acionar aoTvTocar")

                    val rPutPos = http.send(
                        reqAuth("/v1/livros/${livro.id}/posicao")
                            .header("Content-Type", "application/json")
                            .PUT(HttpRequest.BodyPublishers.ofString("""{"capitulo":1,"frase":0,"tocando":true}"""))
                            .build(),
                        HttpResponse.BodyHandlers.ofString(),
                    )
                    assertEquals(204, rPutPos.statusCode())
                    assertEquals(livro.id, tvTocouLivroId)

                    val rGetPos = http.send(
                        reqAuth("/v1/livros/${livro.id}/posicao").GET().build(),
                        HttpResponse.BodyHandlers.ofString(),
                    )
                    assertEquals(200, rGetPos.statusCode())
                    val posObj = json.parseToJsonElement(rGetPos.body()).jsonObject
                    assertEquals(1, posObj["capitulo"]!!.jsonPrimitive.int)
                    assertEquals(0, posObj["frase"]!!.jsonPrimitive.int)

                    val rPutInvalido = http.send(
                        reqAuth("/v1/livros/${livro.id}/posicao")
                            .header("Content-Type", "application/json")
                            .PUT(HttpRequest.BodyPublishers.ofString("""{"capitulo":99,"frase":0,"tocando":false}"""))
                            .build(),
                        HttpResponse.BodyHandlers.ofString(),
                    )
                    assertEquals(400, rPutInvalido.statusCode())

                    // 9) Corpo maior que 64 KiB -> 413
                    val corpoGigante = "{\"nome\":\"" + "A".repeat(70_000) + "\",\"codigo\":\"123456\"}"
                    val r413 = http.send(
                        HttpRequest.newBuilder(URI("$base/v1/pareamento"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(corpoGigante))
                            .build(),
                        HttpResponse.BodyHandlers.ofString(),
                    )
                    assertEquals(413, r413.statusCode())

                    // 10) Revogação: após revogar TV, mesma chave passa a receber 401
                    assertTrue(pareamento.revogarDispositivo(dispId))
                    val rRevogada = http.send(reqAuth("/v1/livros").GET().build(), HttpResponse.BodyHandlers.ofString())
                    assertEquals(401, rRevogada.statusCode())
                }
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `pareamento aplica limite de 3 pendentes expiracao de 2 minutos e 5 codigos errados`() {
        val dir = Files.createTempDirectory("narrador-par-")
        try {
            val (serverCtx, clientCtx) = gerarTlsComKeytool(dir)
            val relogio = RelogioFalso()
            val bib = Biblioteca(dir.resolve("dados"), relogio)
            val sint = SintetizadorPadrao(MotorVozFalso(), CodificadorAudioFalso(40))
            val pareamento = GerenciadorPareamento(dir.resolve("dados").resolve("pareamento.json"), relogio)

            Gerador(bib, sint, relogio = relogio).use { gerador ->
                ServidorProtocolo(
                    biblioteca = bib,
                    gerador = gerador,
                    pareamento = pareamento,
                    sslContext = serverCtx,
                    host = "127.0.0.1",
                    portaInicial = 0,
                ).use { servidor ->
                    val porta = servidor.iniciar()
                    val base = "https://127.0.0.1:$porta"
                    val http = clienteHttp(clientCtx)

                    fun criarPedido(nome: String, codigo: String): HttpResponse<String> = http.send(
                        HttpRequest.newBuilder(URI("$base/v1/pareamento"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("""{"nome":"$nome","codigo":"$codigo"}"""))
                            .build(),
                        HttpResponse.BodyHandlers.ofString(),
                    )

                    // 3 pedidos pendentes -> 202
                    val p1 = criarPedido("TV1", "111111")
                    val p2 = criarPedido("TV2", "222222")
                    val p3 = criarPedido("TV3", "333333")
                    assertEquals(202, p1.statusCode())
                    assertEquals(202, p2.statusCode())
                    assertEquals(202, p3.statusCode())

                    // 4º pedido pendente -> 429 Too Many Requests
                    val p4 = criarPedido("TV4", "444444")
                    assertEquals(429, p4.statusCode())

                    val id1 = json.parseToJsonElement(p1.body()).jsonObject["pedido"]!!.jsonPrimitive.content

                    // 5 códigos errados digitados no telefone cancelam TODOS os pendentes!
                    repeat(4) {
                        val r = pareamento.aprovarCodigo("999999")
                        assertTrue(r is ResultadoAprovacao.CodigoIncorreto && !r.pendentesCancelados)
                    }
                    val r5 = pareamento.aprovarCodigo("999999")
                    assertTrue(r5 is ResultadoAprovacao.CodigoIncorreto && r5.pendentesCancelados)

                    val rCancelado = http.send(
                        HttpRequest.newBuilder(URI("$base/v1/pareamento/$id1")).GET().build(),
                        HttpResponse.BodyHandlers.ofString(),
                    )
                    assertEquals(410, rCancelado.statusCode())

                    // Novo pedido agora é aceito e expira após 2 minutos (120 s)
                    val pExp = criarPedido("TV5", "555555")
                    assertEquals(202, pExp.statusCode())
                    val idExp = json.parseToJsonElement(pExp.body()).jsonObject["pedido"]!!.jsonPrimitive.content

                    relogio.avancarSeg(121.0)
                    val rExpirado = http.send(
                        HttpRequest.newBuilder(URI("$base/v1/pareamento/$idExp")).GET().build(),
                        HttpResponse.BodyHandlers.ofString(),
                    )
                    assertEquals(410, rExpirado.statusCode())
                }
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `servidor escolhe proxima porta livre se a inicial estiver ocupada`() {
        val dir = Files.createTempDirectory("narrador-porta-")
        try {
            val (serverCtx, _) = gerarTlsComKeytool(dir)
            val bib = Biblioteca(dir.resolve("dados"))
            val sint = SintetizadorPadrao(MotorVozFalso(), CodificadorAudioFalso(40))
            val pareamento = GerenciadorPareamento(dir.resolve("dados").resolve("pareamento.json"))

            ServerSocket().use { ocupado ->
                ocupado.bind(InetSocketAddress("127.0.0.1", 0))
                val portaOcupada = ocupado.localPort

                Gerador(bib, sint).use { gerador ->
                    ServidorProtocolo(
                        biblioteca = bib,
                        gerador = gerador,
                        pareamento = pareamento,
                        sslContext = serverCtx,
                        host = "127.0.0.1",
                        portaInicial = portaOcupada,
                    ).use { srv ->
                        assertEquals("127.0.0.1", srv.hostEscuta)
                        val escolhida = srv.iniciar()
                        assertTrue(escolhida > portaOcupada, "Deveria escolher porta seguinte livre (escolhida=$escolhida, ocupada=$portaOcupada)")
                    }
                }
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `sintese nao segura trava que registrarPosicao pausar ou servidor precisem e protocolo reflete espera_seg`() {
        val dir = Files.createTempDirectory("narrador-locks-")
        try {
            val (serverCtx, clientCtx) = gerarTlsComKeytool(dir)
            val relogio = RelogioFalso()
            val bib = Biblioteca(dir.resolve("dados"), relogio)
            val livro = bib.importarTxtBytes(
                "Capítulo 1\nFrase um longa de teste. Frase dois longa de teste. Frase tres longa de teste.\n\nCapítulo 2\nFrase quatro longa de teste.".toByteArray(Charsets.UTF_8),
                "Livro Concorrencia",
            )
            val entrouNaSintese = CountDownLatch(1)
            val liberarSintese = CountDownLatch(1)
            val chamadas = AtomicInteger(0)
            val motor = object : MotorVoz {
                override fun sintetizar(vozId: String, texto: String): AudioPcm {
                    if (chamadas.incrementAndGet() == 1) {
                        entrouNaSintese.countDown()
                        liberarSintese.await(5, TimeUnit.SECONDS)
                    }
                    relogio.avancarSeg(1.0)
                    return AudioPcm(FloatArray(5_000), 1_000)
                }
            }
            val sint = SintetizadorPadrao(motor, CodificadorAudioFalso(100))
            val pareamento = GerenciadorPareamento(dir.resolve("dados").resolve("pareamento.json"), relogio)
            val ped = (pareamento.criarPedido("Sala", "654321") as ResultadoPedido.Criado).pedido
            assertTrue(pareamento.aprovarCodigo("654321") is ResultadoAprovacao.Aprovado)
            val chave = (pareamento.consultarPedido(ped) as EstadoPedido.Aprovado).chave

            Gerador(bib, sint, alvoBlocoSeg = 100.0, relogio = relogio).use { gerador ->
                ServidorProtocolo(
                    biblioteca = bib,
                    gerador = gerador,
                    pareamento = pareamento,
                    sslContext = serverCtx,
                    host = "127.0.0.1",
                    portaInicial = 0,
                ).use { srv ->
                    val porta = srv.iniciar()
                    val base = "https://127.0.0.1:$porta"
                    val http = clienteHttp(clientCtx)
                    fun reqAuth(path: String) =
                        HttpRequest.newBuilder(URI("$base$path")).header("Authorization", "Bearer $chave")

                    gerador.preparar(livro.id)
                    assertTrue(entrouNaSintese.await(3, TimeUnit.SECONDS))

                    // Enquanto a síntese está bloqueada, TODAS estas operações devem completar sem bloquear!
                    val rLivros = http.send(reqAuth("/v1/livros").GET().build(), HttpResponse.BodyHandlers.ofString())
                    assertEquals(200, rLivros.statusCode())
                    val item = json.parseToJsonElement(rLivros.body()).jsonObject["livros"]!!.jsonArray[0].jsonObject
                    assertFalse(item["pronto"]!!.jsonPrimitive.boolean)
                    assertEquals(JsonNull, item["espera_seg"])

                    val rMan = http.send(reqAuth("/v1/livros/${livro.id}/manifesto").GET().build(), HttpResponse.BodyHandlers.ofString())
                    assertEquals(200, rMan.statusCode())

                    val rPut = http.send(
                        reqAuth("/v1/livros/${livro.id}/posicao")
                            .header("Content-Type", "application/json")
                            .PUT(HttpRequest.BodyPublishers.ofString("""{"capitulo":0,"frase":1,"tocando":false}"""))
                            .build(),
                        HttpResponse.BodyHandlers.ofString(),
                    )
                    assertEquals(204, rPut.statusCode())

                    gerador.registrarPosicao(livro.id, 0, 2)
                    val stPausado = gerador.pausar(livro.id)
                    assertEquals(EstadoLivro.PAUSADO, stPausado.estado)

                    liberarSintese.countDown()
                    assertTrue(gerador.aguardarOcioso())
                }
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `posicoes da TV alimentam o mesmo contador de 5 minutos ouvidos`() {
        val dir = Files.createTempDirectory("narrador-tv-salto-")
        try {
            val (serverCtx, clientCtx) = gerarTlsComKeytool(dir)
            val relogio = RelogioFalso()
            val bib = Biblioteca(dir.resolve("dados"), relogio)
            val sb = StringBuilder()
            for (c in 0 until 6) {
                sb.append("Capítulo ${c + 1}\n\n")
                for (f in 1 until 20) {
                    sb.append("Cap ${c + 1} frase $f de teste.\n\n")
                }
            }
            val livro = bib.importarTxtBytes(sb.toString().toByteArray(Charsets.UTF_8), "Livro TV Salto")
            val cfg = ConfigJanela(limite = 2500, teto = 3500, minimoSegundos = 200.0, capitulosAtras = 2, blocosOuvidosMinimos = 1)
            val sint = SintetizadorPadrao(MotorVozFalso(duracaoPorFraseMs = 20_000L), CodificadorAudioFalso(50))
            val pareamento = GerenciadorPareamento(dir.resolve("dados").resolve("pareamento.json"), relogio)
            val ped = (pareamento.criarPedido("Sala", "112233") as ResultadoPedido.Criado).pedido
            pareamento.aprovarCodigo("112233")
            val chave = (pareamento.consultarPedido(ped) as EstadoPedido.Aprovado).chave

            val caps = bib.obterCapitulos(livro.id)!!
            val arqCap0 = bib.caminhoAudioFrase(livro.id, livro.vozAtiva, caps[0].frases[1].texto)

            Gerador(bib, sint, cfgJanela = cfg, alvoBlocoSeg = 10_000.0, tempoConfirmacaoSaltoSeg = 300.0, relogio = relogio).use { gerador ->
                gerador.preparar(livro.id)
                assertTrue(gerador.aguardarOcioso())
                assertTrue(Files.exists(arqCap0))

                ServidorProtocolo(
                    biblioteca = bib,
                    gerador = gerador,
                    pareamento = pareamento,
                    sslContext = serverCtx,
                    host = "127.0.0.1",
                    portaInicial = 0,
                ).use { srv ->
                    val porta = srv.iniciar()
                    val base = "https://127.0.0.1:$porta"
                    val http = clienteHttp(clientCtx)
                    fun putPos(cap: Int, frase: Int) {
                        val r = http.send(
                            HttpRequest.newBuilder(URI("$base/v1/livros/${livro.id}/posicao"))
                                .header("Authorization", "Bearer $chave")
                                .header("Content-Type", "application/json")
                                .PUT(HttpRequest.BodyPublishers.ofString("""{"capitulo":$cap,"frase":$frase,"tocando":true}"""))
                                .build(),
                            HttpResponse.BodyHandlers.ofString(),
                        )
                        assertEquals(204, r.statusCode())
                    }

                    // TV salta para cap 5: não apaga cap 0!
                    putPos(5, 0)
                    assertTrue(bib.obterPosicao(livro.id)!!.saltoAtivo)
                    assertTrue(gerador.aguardarOcioso())
                    assertTrue(Files.exists(arqCap0))

                    // TV envia 14 avanços contíguos (280 s < 300 s): ainda não confirma!
                    for (f in 1..14) {
                        relogio.avancarSeg(20.0)
                        putPos(5, f)
                    }
                    assertTrue(bib.obterPosicao(livro.id)!!.saltoAtivo)
                    assertEquals(280.0, bib.obterPosicao(livro.id)!!.saltoOuvidoSeg, 0.01)
                    assertTrue(Files.exists(arqCap0))

                    // 15º avanço contíguo completa 300 s (5 min) -> confirma salto e apaga cap 0!
                    relogio.avancarSeg(20.0)
                    putPos(5, 15)
                    assertFalse(bib.obterPosicao(livro.id)!!.saltoAtivo)
                    assertTrue(gerador.aguardarOcioso())
                    assertFalse(Files.exists(arqCap0))
                }
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `rota de audio mantem protegerAudio ativo ate o stream da resposta fechar`() {
        val dir = Files.createTempDirectory("narrador-stream-pin-")
        try {
            val (serverCtx, clientCtx) = gerarTlsComKeytool(dir)
            val bib = Biblioteca(dir.resolve("dados"))
            val livro = bib.importarTxtBytes("Capítulo 1\nFrase grande para streaming.".toByteArray(Charsets.UTF_8), "Livro Stream")
            // Arquivo grande (~4 MiB) para garantir que NanoHTTPD continue transmitindo enquanto o cliente lê parcialmente
            val sint = SintetizadorPadrao(MotorVozFalso(duracaoPorFraseMs = 5_000L), CodificadorAudioFalso(4 * 1024 * 1024))
            val pareamento = GerenciadorPareamento(dir.resolve("dados").resolve("pareamento.json"))
            val ped = (pareamento.criarPedido("Sala", "778899") as ResultadoPedido.Criado).pedido
            pareamento.aprovarCodigo("778899")
            val chave = (pareamento.consultarPedido(ped) as EstadoPedido.Aprovado).chave

            Gerador(bib, sint, alvoBlocoSeg = 100.0).use { gerador ->
                gerador.preparar(livro.id)
                assertTrue(gerador.aguardarOcioso())

                val caps = bib.obterCapitulos(livro.id)!!
                val nomeAudio = nomeArquivoAudio(livro.vozAtiva, caps[0].frases[0].texto)
                val arqAudio = bib.caminhoAudio(livro.id, livro.vozAtiva, nomeAudio)
                assertTrue(Files.exists(arqAudio))

                ServidorProtocolo(
                    biblioteca = bib,
                    gerador = gerador,
                    pareamento = pareamento,
                    sslContext = serverCtx,
                    host = "127.0.0.1",
                    portaInicial = 0,
                ).use { srv ->
                    val porta = srv.iniciar()
                    val base = "https://127.0.0.1:$porta"
                    val http = clienteHttp(clientCtx)

                    val resp = http.send(
                        HttpRequest.newBuilder(URI("$base/v1/livros/${livro.id}/audio/$nomeAudio"))
                            .header("Authorization", "Bearer $chave")
                            .GET()
                            .build(),
                        HttpResponse.BodyHandlers.ofInputStream(),
                    )
                    assertEquals(200, resp.statusCode())

                    resp.body().use { stream ->
                        // Lê apenas o cabeçalho inicial sem consumir o restante dos 4 MiB
                        val inicio = ByteArray(16)
                        assertTrue(stream.read(inicio) > 0)
                        assertTrue(
                            gerador.protetor.estaProtegido(arqAudio),
                            "Arquivo deve permanecer protegido enquanto o stream HTTP estiver aberto",
                        )

                        // Tentar apagar áudio enquanto a TV baixa NÃO pode remover o arquivo!
                        gerador.apagarAudio(livro.id)
                        assertTrue(Files.exists(arqAudio), "Arquivo em envio à TV não pode ser apagado")

                        // Consome o restante do stream normalmente até o fim
                        val buf = ByteArray(64 * 1024)
                        var total = inicio.size
                        while (true) {
                            val n = stream.read(buf)
                            if (n <= 0) break
                            total += n
                        }
                        assertTrue(total >= 4 * 1024 * 1024)
                    }

                    // Aguarda NanoHTTPD fechar o stream da resposta e liberar a trava
                    val limite = System.nanoTime() + 3_000_000_000L
                    while (System.nanoTime() < limite && (gerador.protetor.estaProtegido(arqAudio) || Files.exists(arqAudio))) {
                        Thread.sleep(20)
                    }
                    assertFalse(gerador.protetor.estaProtegido(arqAudio), "Trava deve ser liberada após fechar o stream")
                    assertFalse(Files.exists(arqAudio), "Remoção adiada deve concluir após liberar a trava")
                }
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
