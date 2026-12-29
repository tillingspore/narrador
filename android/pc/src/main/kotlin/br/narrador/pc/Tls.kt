package br.narrador.pc

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyStore
import java.security.SecureRandom
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/** Certificado autoassinado persistente: a TV o fixa no pareamento, então ele não pode mudar. */
fun contextoTls(pasta: Path): SSLContext {
    val cofre = pasta.resolve("tls.p12")
    val arquivoSenha = pasta.resolve("tls.senha")
    if (!Files.exists(cofre) || !Files.exists(arquivoSenha)) {
        Files.deleteIfExists(cofre)
        Files.deleteIfExists(arquivoSenha)
        val nova = ByteArray(24).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        Files.createFile(arquivoSenha, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        Files.writeString(arquivoSenha, nova)
        val keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString()
        val processo = ProcessBuilder(
            keytool, "-genkeypair", "-alias", "narrador", "-keyalg", "EC", "-groupname", "secp256r1",
            "-sigalg", "SHA256withECDSA", "-dname", "CN=Narrador PC", "-validity", "3650",
            "-storetype", "PKCS12", "-keystore", cofre.toString(), "-storepass:file", arquivoSenha.toString(),
        ).inheritIO().start()
        if (processo.waitFor() != 0) throw IOException("Não foi possível criar o certificado.")
        Files.setPosixFilePermissions(cofre, PosixFilePermissions.fromString("rw-------"))
    }
    val senha = Files.readString(arquivoSenha).trim().toCharArray()
    val chaves = KeyStore.getInstance("PKCS12")
    Files.newInputStream(cofre).use { chaves.load(it, senha) }
    val gerentes = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(chaves, senha) }
    return SSLContext.getInstance("TLS").apply { init(gerentes.keyManagers, null, null) }
}
