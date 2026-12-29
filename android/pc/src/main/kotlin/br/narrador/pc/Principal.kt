package br.narrador.pc

import br.narrador.nucleo.Biblioteca
import br.narrador.nucleo.ConfigJanela
import br.narrador.nucleo.EstadoLivro
import br.narrador.nucleo.Gerador
import br.narrador.nucleo.GerenciadorPareamento
import br.narrador.nucleo.ServidorProtocolo
import java.net.Inet4Address
import java.net.NetworkInterface
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import javax.jmdns.JmDNS
import javax.jmdns.ServiceInfo
import kotlin.system.exitProcess

private const val GIB = 1024L * 1024 * 1024

/** Primeiro IPv4 privado de uma placa de rede de verdade (ignora VPN, contêiner e afins). */
private fun enderecoLocal(): Inet4Address? = NetworkInterface.getNetworkInterfaces().toList()
    .filter { it.isUp && !it.isLoopback && !it.isVirtual && !it.isPointToPoint }
    .filterNot { n -> listOf("docker", "br-", "veth", "virbr", "tun", "tap", "wg", "tailscale").any(n.name::startsWith) }
    .flatMap { it.inetAddresses.toList() }
    .filterIsInstance<Inet4Address>()
    .firstOrNull { it.isSiteLocalAddress }

fun main() {
    val casa = Path.of(System.getProperty("user.home"))
    val raiz = Path.of(System.getProperty("narrador.raiz") ?: ".").toAbsolutePath()
    val dados = System.getenv("NARRADOR_DADOS")?.let(Path::of) ?: casa.resolve(".local/share/narrador-pc")
    val modeloEmocao = System.getenv("NARRADOR_MODELO_EMOCAO")?.let(Path::of) ?: raiz.resolve("modelos/emocao")
    val modeloKokoro = System.getenv("NARRADOR_MODELO_KOKORO")?.let(Path::of)
        ?: raiz.resolve("android/app/src/main/assets/kokoro")
    Files.createDirectories(dados)

    val trava = FileChannel.open(dados.resolve("trava"), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
    if (trava.tryLock() == null) {
        System.err.println("O Narrador do PC já está aberto.")
        exitProcess(1)
    }

    val sintetizador = SintetizadorPc({ motor ->
        val pasta = raiz.resolve("android/pc")
        listOf(
            pasta.resolve(".venv-$motor/bin/python").toString(), "-I", pasta.resolve("ajudante_voz.py").toString(),
            motor, (if (motor == "emocao") modeloEmocao else modeloKokoro).toString(),
        )
    })
    val biblioteca = Biblioteca(dados)
    // No PC sobra disco: só entra na janela um livro realmente enorme.
    val gerador = Gerador(biblioteca, sintetizador, cfgJanela = ConfigJanela(limite = 2 * GIB, teto = 3 * GIB))
    val pareamento = GerenciadorPareamento(dados.resolve("pareamento.json"))

    val ip = enderecoLocal()
    val servidorTv = ServidorProtocolo(
        biblioteca, gerador, pareamento, sslContext = contextoTls(dados), host = ip?.hostAddress,
    )
    val portaTv = servidorTv.iniciar()
    val anuncio = ip?.let {
        runCatching {
            JmDNS.create(it).apply { registerService(ServiceInfo.create("_narrador._tcp.local.", "Narrador no PC", portaTv, "")) }
        }.onFailure { e -> System.err.println("Sem anúncio na rede: ${e.message}") }.getOrNull()
    }
    val endereco = ip?.let { "${it.hostAddress}:$portaTv" } ?: "sem rede local"
    val pagina = Pagina(biblioteca, gerador, pareamento, { endereco }, System.getenv("NARRADOR_PORTA")?.toInt() ?: 8760)

    gerador.iniciar()
    gerador.obterResumoLivros()
        .filter { it.estado == EstadoLivro.NA_FILA || it.estado == EstadoLivro.PREPARANDO }
        .forEach { gerador.retomar(it.id) }

    Runtime.getRuntime().addShutdownHook(Thread {
        anuncio?.close()
        pagina.close()
        servidorTv.parar()
        gerador.fechar()
        sintetizador.close()
    })
    println("Narrador no PC: http://127.0.0.1:${pagina.porta}   (TV: $endereco)")
    Thread.currentThread().join()
}
