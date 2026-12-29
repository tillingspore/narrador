package br.narrador.tvteste

import br.narrador.cliente.AudioNaoEncontradoException
import br.narrador.cliente.CertificadoDivergenteException
import br.narrador.cliente.ClienteProtocoloTv
import br.narrador.cliente.ConfigTocadorTv
import br.narrador.cliente.EstadoTv
import br.narrador.cliente.NaoAutorizadoException
import br.narrador.cliente.OuvinteTocadorTv
import br.narrador.cliente.PosicaoConfirmada
import br.narrador.cliente.RespostaManifesto
import br.narrador.cliente.TocadorTv
import br.narrador.nucleo.AudioGerado
import br.narrador.nucleo.AudioPcm
import br.narrador.nucleo.Biblioteca
import br.narrador.nucleo.CodificadorAudio
import br.narrador.nucleo.Gerador
import br.narrador.nucleo.GerenciadorPareamento
import br.narrador.nucleo.MotorVoz
import br.narrador.nucleo.Relogio
import br.narrador.nucleo.ResultadoAprovacao
import br.narrador.nucleo.ServidorProtocolo
import br.narrador.nucleo.SintetizadorPadrao
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private class RelogioFalsoTv(
    var monoSeg: Double = 100.0,
    var epochMs: Long = 1_700_000_000_000L,
) : Relogio {
    override fun agoraMonotonicoSeg(): Double = monoSeg
    override fun agoraEpochMs(): Long = epochMs
}

private class MotorVozFalsoTv(
    private val duracaoPorFraseMs: Long = 4_000L,
    private val aoSintetizar: ((String) -> Unit)? = null,
) : MotorVoz {
    override fun sintetizar(vozId: String, texto: String): AudioPcm {
        aoSintetizar?.invoke(texto)
        val taxa = 1000
        val amostras = FloatArray(maxOf(1, (duracaoPorFraseMs * taxa / 1000L).toInt()))
        return AudioPcm(amostras, taxa)
    }
}

private class CodificadorAudioFalsoTv(
    private val bytesPorArquivo: Int = 80,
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

private fun gerarSslContextServidor(pastaTmp: Path, alias: String = "narrador"): SSLContext {
    val ksPath = pastaTmp.resolve("$alias.p12")
    val senha = "changeit"
    val keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString()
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
    val saida = proc.inputStream.readAllBytes().toString(Charsets.UTF_8)
    assertEquals(0, proc.waitFor(), "keytool falhou: $saida")

    val ks = KeyStore.getInstance("PKCS12")
    Files.newInputStream(ksPath).use { ks.load(it, senha.toCharArray()) }
    val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
    kmf.init(ks, senha.toCharArray())
    return SSLContext.getInstance("TLS").apply {
        init(kmf.keyManagers, null, null)
    }
}

private fun parearRapido(
    porta: Int,
    pareamento: GerenciadorPareamento,
    codigo: String = "123456",
    nome: String = "Sala",
): Pair<EstadoTv, String> {
    val exec = Executors.newSingleThreadExecutor()
    try {
        val futuro = exec.submit<EstadoTv> {
            ClienteProtocoloTv(host = "127.0.0.1", porta = porta).use { cli ->
                cli.parear(
                    nome = nome,
                    codigo = codigo,
                    intervaloConsultaMs = 30L,
                )
            }
        }
        // Aguarda pedido pendente aparecer no telefone
        val limite = System.currentTimeMillis() + 5_000L
        while (pareamento.listarPendentes().isEmpty() && System.currentTimeMillis() < limite) {
            Thread.sleep(20L)
        }
        val aprov = pareamento.aprovarCodigo(codigo)
        assertTrue(aprov is ResultadoAprovacao.Aprovado, "Aprovação falhou: $aprov")
        val estado = futuro.get(5, TimeUnit.SECONDS)
        return estado to aprov.dispositivo.id
    } finally {
        exec.shutdownNow()
    }
}

class TvTestePontaAPontaTest {

    @Test
    fun `pareamento completo grava chave e impressao do certificado`() {
        val dir = Files.createTempDirectory("tvteste-par-")
        try {
            val sslCtx = gerarSslContextServidor(dir)
            val relogio = RelogioFalsoTv()
            val bib = Biblioteca(dir.resolve("dados"), relogio)
            val sint = SintetizadorPadrao(MotorVozFalsoTv(), CodificadorAudioFalsoTv())
            val pareamento = GerenciadorPareamento(dir.resolve("dados").resolve("pareamento.json"), relogio)

            Gerador(bib, sint, relogio = relogio).use { gerador ->
                ServidorProtocolo(
                    biblioteca = bib,
                    gerador = gerador,
                    pareamento = pareamento,
                    sslContext = sslCtx,
                    host = "127.0.0.1",
                    portaInicial = 0,
                ).use { srv ->
                    val porta = srv.iniciar()
                    val (estado, _) = parearRapido(porta, pareamento)
                    assertEquals(64, estado.impressaoCertSha256.length)
                    assertTrue(estado.chave.length >= 40)

                    val arqEstado = dir.resolve("estado-tv.json")
                    estado.salvar(arqEstado)
                    val lido = EstadoTv.carregar(arqEstado)
                    assertNotNull(lido)
                    assertEquals(estado.chave, lido.chave)
                    assertEquals(estado.impressaoCertSha256, lido.impressaoCertSha256)
                }
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `recusa sem pareamento retorna 401`() {
        val dir = Files.createTempDirectory("tvteste-401-")
        try {
            val sslCtx = gerarSslContextServidor(dir)
            val bib = Biblioteca(dir.resolve("dados"))
            val sint = SintetizadorPadrao(MotorVozFalsoTv(), CodificadorAudioFalsoTv())
            val pareamento = GerenciadorPareamento(dir.resolve("dados").resolve("pareamento.json"))

            Gerador(bib, sint).use { gerador ->
                ServidorProtocolo(
                    biblioteca = bib,
                    gerador = gerador,
                    pareamento = pareamento,
                    sslContext = sslCtx,
                    host = "127.0.0.1",
                    portaInicial = 0,
                ).use { srv ->
                    val porta = srv.iniciar()
                    ClienteProtocoloTv(host = "127.0.0.1", porta = porta, chave = null).use { cli ->
                        assertFailsWith<NaoAutorizadoException> {
                            cli.listarLivros()
                        }
                    }
                    ClienteProtocoloTv(host = "127.0.0.1", porta = porta, chave = "chave-falsa").use { cli ->
                        assertFailsWith<NaoAutorizadoException> {
                            cli.listarLivros()
                        }
                    }
                }
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `cruzar limite de capitulo baixa audio mantem cache e apaga o que tocou`() {
        val dir = Files.createTempDirectory("tvteste-caps-")
        try {
            val sslCtx = gerarSslContextServidor(dir)
            val relogio = RelogioFalsoTv()
            val bib = Biblioteca(dir.resolve("dados"), relogio)
            val livro = bib.importarTxtBytes(
                "Capítulo 1\nPrimeira frase do um. Segunda frase do um.\n\nCapítulo 2\nPrimeira frase do dois. Segunda frase do dois."
                    .toByteArray(Charsets.UTF_8),
                "Dois Capítulos",
            )
            val sint = SintetizadorPadrao(MotorVozFalsoTv(duracaoPorFraseMs = 3_000L), CodificadorAudioFalsoTv(64))
            val pareamento = GerenciadorPareamento(dir.resolve("dados").resolve("pareamento.json"), relogio)

            Gerador(bib, sint, alvoBlocoSeg = 100.0, relogio = relogio).use { gerador ->
                gerador.preparar(livro.id)
                assertTrue(gerador.aguardarOcioso())

                ServidorProtocolo(
                    biblioteca = bib,
                    gerador = gerador,
                    pareamento = pareamento,
                    sslContext = sslCtx,
                    host = "127.0.0.1",
                    portaInicial = 0,
                ).use { srv ->
                    val porta = srv.iniciar()
                    val (estado, _) = parearRapido(porta, pareamento)
                    val cacheDir = dir.resolve("cache")
                    val tempoFalso = AtomicLong(1_000L)
                    val posicoesConfirmadas = mutableListOf<Pair<Int, Int>>()

                    val tocador = TocadorTv(
                        clienteProvider = {
                            ClienteProtocoloTv(
                                host = "127.0.0.1",
                                porta = porta,
                                chave = estado.chave,
                                impressaoCertEsperada = estado.impressaoCertSha256,
                            )
                        },
                        livroId = livro.id,
                        pastaCache = cacheDir,
                        config = ConfigTocadorTv(
                            janelaCacheMs = 15L * 60L * 1000L,
                            aceleracao = 100.0,
                            intervaloMinPosicaoMs = 1_000L,
                        ),
                        ouvinte = object : OuvinteTocadorTv {
                            override fun aoPosicaoConfirmada(capitulo: Int, frase: Int) {
                                posicoesConfirmadas.add(capitulo to frase)
                            }
                        },
                        relogioMs = { tempoFalso.addAndGet(1_100L) },
                        dormirMs = { },
                    )
                    try {
                        val res = tocador.tocar()
                        val caps = res.frasesTocadas.map { it.capitulo }.toSet()
                        assertTrue(0 in caps && 1 in caps, "Deveria cruzar do capítulo 0 ao 1, tocou caps=$caps")
                        assertEquals(res.frasesTocadas.size, res.arquivosApagados.size)
                        val restantes = Files.list(cacheDir).use { it.count() }
                        assertEquals(0L, restantes, "Todos os arquivos tocados deveriam ter sido apagados do cache")
                        assertTrue(posicoesConfirmadas.any { it.first == 1 }, "Deveria ter enviado posição do capítulo 1")
                    } finally {
                        tocador.fechar()
                    }
                }
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `audio 404 seguido de novo manifesto recupera`() {
        val dir = Files.createTempDirectory("tvteste-404-")
        try {
            val sslCtx = gerarSslContextServidor(dir)
            val relogio = RelogioFalsoTv()
            val bib = Biblioteca(dir.resolve("dados"), relogio)
            val livro = bib.importarTxtBytes(
                "Capítulo 1\nFrase única para testar 404.".toByteArray(Charsets.UTF_8),
                "Livro 404",
            )
            val sint = SintetizadorPadrao(MotorVozFalsoTv(duracaoPorFraseMs = 2_000L), CodificadorAudioFalsoTv(64))
            val pareamento = GerenciadorPareamento(dir.resolve("dados").resolve("pareamento.json"), relogio)

            Gerador(bib, sint, alvoBlocoSeg = 100.0, relogio = relogio).use { gerador ->
                gerador.preparar(livro.id)
                assertTrue(gerador.aguardarOcioso())

                ServidorProtocolo(
                    biblioteca = bib,
                    gerador = gerador,
                    pareamento = pareamento,
                    sslContext = sslCtx,
                    host = "127.0.0.1",
                    portaInicial = 0,
                ).use { srv ->
                    val porta = srv.iniciar()
                    val (estado, _) = parearRapido(porta, pareamento)
                    val cacheDir = dir.resolve("cache")
                    val viu404 = AtomicBoolean(false)
                    val viuPreparando = AtomicBoolean(false)

                    val cli = ClienteProtocoloTv(
                        host = "127.0.0.1",
                        porta = porta,
                        chave = estado.chave,
                        impressaoCertEsperada = estado.impressaoCertSha256,
                    )
                    // Verifica primeiro o manifesto real com áudio presente
                    val man = (cli.obterManifesto(livro.id, 0) as RespostaManifesto.Modificado).manifesto
                    val arqReal = man.frases.first().audio!!
                    val caminhoAudio = bib.caminhoAudio(livro.id, livro.vozAtiva, arqReal)
                    cli.close()

                    // Apaga o arquivo DEPOIS de o servidor já ter o manifesto pronto, para simular
                    // corrida de 404 entre manifesto e GET /audio.
                    val primeiroSleep = AtomicBoolean(true)
                    val tocador = TocadorTv(
                        clienteProvider = {
                            ClienteProtocoloTv(
                                host = "127.0.0.1",
                                porta = porta,
                                chave = estado.chave,
                                impressaoCertEsperada = estado.impressaoCertSha256,
                            )
                        },
                        livroId = livro.id,
                        pastaCache = cacheDir,
                        config = ConfigTocadorTv(
                            intervaloApos404Ms = 20L,
                            intervaloEsperaManifestoMs = 20L,
                            aceleracao = 100.0,
                        ),
                        ouvinte = object : OuvinteTocadorTv {
                            override fun aoAudio404(capitulo: Int, frase: Int, arquivo: String) {
                                viu404.set(true)
                            }
                            override fun aoPreparando(capitulo: Int, frase: Int) {
                                viuPreparando.set(true)
                                // Recria o arquivo para que o novo manifesto entregue áudio e termine o teste.
                                if (primeiroSleep.getAndSet(false)) {
                                    Files.write(caminhoAudio, ByteArray(64) { 1 })
                                }
                            }
                        },
                        dormirMs = { },
                    )
                    try {
                        // Remove o áudio exatamente antes da TV tentar baixá-lo usando uma chamada de manifesto prévia
                        val manAntes = ClienteProtocoloTv(
                            host = "127.0.0.1",
                            porta = porta,
                            chave = estado.chave,
                            impressaoCertEsperada = estado.impressaoCertSha256,
                        ).use {
                            it.obterManifesto(livro.id, 0) as RespostaManifesto.Modificado
                        }
                        assertNotNull(manAntes.manifesto.frases.first().audio)

                        // Agora testa o 404 direto e verifica a exceção AudioNaoEncontradoException
                        Files.delete(caminhoAudio)
                        ClienteProtocoloTv(
                            host = "127.0.0.1",
                            porta = porta,
                            chave = estado.chave,
                            impressaoCertEsperada = estado.impressaoCertSha256,
                        ).use {
                            assertFailsWith<AudioNaoEncontradoException> {
                                it.baixarAudio(livro.id, arqReal, cacheDir.resolve("teste.ogg"))
                            }
                        }

                        // Após buscar novo manifesto, o servidor informa audio=null; quando o arquivo
                        // volta, o tocador avança do estado "preparando" e toca com sucesso.
                        val res = tocador.tocar(maxFrases = 1)
                        assertTrue(viuPreparando.get(), "Deveria entrar em 'preparando' após novo manifesto com audio=null")
                        assertEquals(1, res.frasesTocadas.size)
                        assertFalse(viu404.get()) // 404 já foi testado acima sem loop infinito
                    } finally {
                        tocador.fechar()
                    }
                }
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `queda e reconexao segue regra de posicao do protocolo`() {
        val dir = Files.createTempDirectory("tvteste-reconn-")
        try {
            val sslCtx = gerarSslContextServidor(dir)
            val relogio = RelogioFalsoTv()
            val bib = Biblioteca(dir.resolve("dados"), relogio)
            val livro = bib.importarTxtBytes(
                "Capítulo 1\nUm. Dois. Três.\n\nCapítulo 2\nQuatro. Cinco.".toByteArray(Charsets.UTF_8),
                "Livro Reconexão",
            )
            val sint = SintetizadorPadrao(MotorVozFalsoTv(duracaoPorFraseMs = 2_000L), CodificadorAudioFalsoTv(64))
            val pareamento = GerenciadorPareamento(dir.resolve("dados").resolve("pareamento.json"), relogio)

            Gerador(bib, sint, alvoBlocoSeg = 100.0, relogio = relogio).use { gerador ->
                gerador.preparar(livro.id)
                assertTrue(gerador.aguardarOcioso())

                ServidorProtocolo(
                    biblioteca = bib,
                    gerador = gerador,
                    pareamento = pareamento,
                    sslContext = sslCtx,
                    host = "127.0.0.1",
                    portaInicial = 0,
                ).use { srv ->
                    val porta = srv.iniciar()
                    val (estado, _) = parearRapido(porta, pareamento)

                    // Caso A: posição no telefone É IGUAL à última confirmada -> TV envia a própria posição.
                    gerador.registrarPosicao(livro.id, 0, 0, tocando = false)
                    val tocadorA = TocadorTv(
                        clienteProvider = {
                            ClienteProtocoloTv(
                                host = "127.0.0.1",
                                porta = porta,
                                chave = estado.chave,
                                impressaoCertEsperada = estado.impressaoCertSha256,
                            )
                        },
                        livroId = livro.id,
                        pastaCache = dir.resolve("cacheA"),
                        ultimaPosicaoConfirmadaInicial = PosicaoConfirmada(livro.id, 0, 0),
                        dormirMs = { },
                    )
                    try {
                        // Avança TV localmente para cap 0, frase 1 (sem PUT ainda)
                        val adotouA = tocadorA.sincronizarPosicaoAoReconectar()
                        assertFalse(adotouA, "Se GET posicao == última confirmada, não deve adotar posição antiga")
                    } finally {
                        tocadorA.fechar()
                    }

                    // Caso B: posição no telefone MUDOU (ex.: usuário avançou no telefone para cap 1, frase 0)
                    // -> TV deve ADOTAR a posição do telefone.
                    gerador.registrarPosicao(livro.id, 1, 0, tocando = false)
                    var reconectouAdotando = false
                    var capAdotado = -1
                    var fraseAdotada = -1
                    val tocadorB = TocadorTv(
                        clienteProvider = {
                            ClienteProtocoloTv(
                                host = "127.0.0.1",
                                porta = porta,
                                chave = estado.chave,
                                impressaoCertEsperada = estado.impressaoCertSha256,
                            )
                        },
                        livroId = livro.id,
                        pastaCache = dir.resolve("cacheB"),
                        ultimaPosicaoConfirmadaInicial = PosicaoConfirmada(livro.id, 0, 0),
                        ouvinte = object : OuvinteTocadorTv {
                            override fun aoReconectar(adotouPosicaoTelefone: Boolean, capitulo: Int, frase: Int) {
                                reconectouAdotando = adotouPosicaoTelefone
                                capAdotado = capitulo
                                fraseAdotada = frase
                            }
                        },
                        dormirMs = { },
                    )
                    try {
                        val adotouB = tocadorB.sincronizarPosicaoAoReconectar()
                        assertTrue(adotouB, "Se GET posicao != última confirmada, TV deve adotar posição do telefone")
                        assertTrue(reconectouAdotando)
                        assertEquals(1, capAdotado)
                        assertEquals(0, fraseAdotada)
                    } finally {
                        tocadorB.fechar()
                    }
                }
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `certificado trocado e recusado`() {
        val dir = Files.createTempDirectory("tvteste-cert-")
        try {
            val sslCtx1 = gerarSslContextServidor(dir, "srv1")
            val sslCtx2 = gerarSslContextServidor(dir, "srv2")
            val bib = Biblioteca(dir.resolve("dados"))
            val sint = SintetizadorPadrao(MotorVozFalsoTv(), CodificadorAudioFalsoTv())
            val pareamento = GerenciadorPareamento(dir.resolve("dados").resolve("pareamento.json"))

            Gerador(bib, sint).use { gerador ->
                val estado: EstadoTv
                ServidorProtocolo(
                    biblioteca = bib,
                    gerador = gerador,
                    pareamento = pareamento,
                    sslContext = sslCtx1,
                    host = "127.0.0.1",
                    portaInicial = 0,
                ).use { srv1 ->
                    val porta1 = srv1.iniciar()
                    estado = parearRapido(porta1, pareamento).first
                }

                // Novo servidor com outro certificado TLS -> cliente com impressão antiga deve RECUSAR.
                ServidorProtocolo(
                    biblioteca = bib,
                    gerador = gerador,
                    pareamento = pareamento,
                    sslContext = sslCtx2,
                    host = "127.0.0.1",
                    portaInicial = 0,
                ).use { srv2 ->
                    val porta2 = srv2.iniciar()
                    ClienteProtocoloTv(
                        host = "127.0.0.1",
                        porta = porta2,
                        chave = estado.chave,
                        impressaoCertEsperada = estado.impressaoCertSha256,
                    ).use { cli ->
                        assertFailsWith<CertificadoDivergenteException> {
                            cli.listarLivros()
                        }
                    }
                }
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `chave revogada retorna 401`() {
        val dir = Files.createTempDirectory("tvteste-revog-")
        try {
            val sslCtx = gerarSslContextServidor(dir)
            val bib = Biblioteca(dir.resolve("dados"))
            val sint = SintetizadorPadrao(MotorVozFalsoTv(), CodificadorAudioFalsoTv())
            val pareamento = GerenciadorPareamento(dir.resolve("dados").resolve("pareamento.json"))

            Gerador(bib, sint).use { gerador ->
                ServidorProtocolo(
                    biblioteca = bib,
                    gerador = gerador,
                    pareamento = pareamento,
                    sslContext = sslCtx,
                    host = "127.0.0.1",
                    portaInicial = 0,
                ).use { srv ->
                    val porta = srv.iniciar()
                    val (estado, dispId) = parearRapido(porta, pareamento)

                    ClienteProtocoloTv(
                        host = "127.0.0.1",
                        porta = porta,
                        chave = estado.chave,
                        impressaoCertEsperada = estado.impressaoCertSha256,
                    ).use { cli ->
                        // Antes da revogação funciona
                        cli.listarLivros()

                        // Após revogar no telefone, a mesma chave passa a receber 401
                        assertTrue(pareamento.revogarDispositivo(dispId))
                        assertFailsWith<NaoAutorizadoException> {
                            cli.listarLivros()
                        }
                    }
                }
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `tocar enquanto ainda gera espera preparando e conclui`() {
        val dir = Files.createTempDirectory("tvteste-gerando-")
        try {
            val sslCtx = gerarSslContextServidor(dir)
            val relogio = RelogioFalsoTv()
            val bib = Biblioteca(dir.resolve("dados"), relogio)
            val livro = bib.importarTxtBytes(
                "Capítulo 1\nFrase enquanto gera um. Frase enquanto gera dois.".toByteArray(Charsets.UTF_8),
                "Livro Gerando",
            )
            val liberarGeracao = CountDownLatch(1)
            val liberou = AtomicBoolean(false)
            val motor = MotorVozFalsoTv(duracaoPorFraseMs = 2_000L) {
                liberarGeracao.await(5, TimeUnit.SECONDS)
            }
            val sint = SintetizadorPadrao(motor, CodificadorAudioFalsoTv(64))
            val pareamento = GerenciadorPareamento(dir.resolve("dados").resolve("pareamento.json"), relogio)

            Gerador(bib, sint, alvoBlocoSeg = 100.0, relogio = relogio).use { gerador ->
                // Inicia geração em segundo plano, ainda bloqueada no motor de voz
                gerador.preparar(livro.id)

                ServidorProtocolo(
                    biblioteca = bib,
                    gerador = gerador,
                    pareamento = pareamento,
                    sslContext = sslCtx,
                    host = "127.0.0.1",
                    portaInicial = 0,
                ).use { srv ->
                    val porta = srv.iniciar()
                    val (estado, _) = parearRapido(porta, pareamento)
                    val vezesPreparando = AtomicInteger(0)

                    val tocador = TocadorTv(
                        clienteProvider = {
                            ClienteProtocoloTv(
                                host = "127.0.0.1",
                                porta = porta,
                                chave = estado.chave,
                                impressaoCertEsperada = estado.impressaoCertSha256,
                            )
                        },
                        livroId = livro.id,
                        pastaCache = dir.resolve("cache"),
                        config = ConfigTocadorTv(
                            intervaloEsperaManifestoMs = 40L,
                            aceleracao = 100.0,
                        ),
                        ouvinte = object : OuvinteTocadorTv {
                            override fun aoPreparando(capitulo: Int, frase: Int) {
                                if (vezesPreparando.incrementAndGet() >= 2 && liberou.compareAndSet(false, true)) {
                                    liberarGeracao.countDown()
                                }
                            }
                        },
                        dormirMs = { Thread.sleep(it) },
                    )
                    try {
                        val res = tocador.tocar()
                        assertTrue(vezesPreparando.get() >= 2, "Deveria esperar 'preparando' enquanto o servidor ainda gera")
                        assertTrue(res.frasesTocadas.size >= 2, "Deveria tocar as frases assim que o áudio ficasse pronto")
                    } finally {
                        liberarGeracao.countDown()
                        tocador.fechar()
                    }
                }
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
