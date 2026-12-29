package br.narrador.app

import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import br.narrador.nucleo.sha256Hex
import java.math.BigInteger
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Calendar
import java.util.Date
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.security.auth.x500.X500Principal

data class ContextoTlsServidor(
    val sslContext: SSLContext,
    val impressaoSha256: String,
    val algoritmo: String,
)

/**
 * Gera (ou reutiliza) a chave privada e o certificado autoassinado no `AndroidKeyStore`
 * para o servidor HTTPS local do protocolo Narrador v1.
 *
 * Configura digests e paddings compatíveis com handshakes TLS 1.2 e TLS 1.3 no Conscrypt:
 * - Preferencialmente EC P-256 (`secp256r1`) com `PURPOSE_SIGN` e digests `NONE`, `SHA-256`,
 *   `SHA-384` e `SHA-512` (cobre `ecdsa_secp256r1_sha256` em TLS 1.3 e `ECDHE_ECDSA` em TLS 1.2).
 * - Fallback para RSA 2048 com `PURPOSE_SIGN | PURPOSE_DECRYPT`, digests `NONE`, `SHA-1`,
 *   `SHA-256`, `SHA-384`, `SHA-512` e paddings `RSA_PKCS1` + `RSA_PSS` (TLS 1.2 e TLS 1.3).
 */
object CertificadoTls {

    private const val PROVIDER_KEYSTORE = "AndroidKeyStore"
    private const val ALIAS_EC = "narrador_tls_ec_v1"
    private const val ALIAS_RSA = "narrador_tls_rsa_v1"
    private const val VALIDADE_ANOS = 10

    private val lock = Any()

    fun obterOuCriarContexto(): ContextoTlsServidor {
        check(Looper.myLooper() != Looper.getMainLooper()) {
            "CertificadoTls não pode ser executado na thread principal."
        }
        return synchronized(lock) {
            val ks = KeyStore.getInstance(PROVIDER_KEYSTORE).apply { load(null) }

            val entradaExistente = carregarEntradaValida(ks, ALIAS_EC)
                ?: carregarEntradaValida(ks, ALIAS_RSA)

            val entrada = entradaExistente ?: criarNovaEntrada(ks)
            montarContexto(entrada)
        }
    }

    private data class EntradaTls(
        val alias: String,
        val chavePrivada: PrivateKey,
        val cadeia: Array<X509Certificate>,
    )

    private fun carregarEntradaValida(ks: KeyStore, alias: String): EntradaTls? {
        if (!ks.containsAlias(alias)) return null
        val chave = runCatching { ks.getKey(alias, null) as? PrivateKey }.getOrNull() ?: return null
        val chainRaw = runCatching { ks.getCertificateChain(alias) }.getOrNull()
        val cadeia = chainRaw?.mapNotNull { it as? X509Certificate }?.toTypedArray()
            ?: (ks.getCertificate(alias) as? X509Certificate)?.let { arrayOf(it) }
            ?: return null
        if (cadeia.isEmpty()) return null

        val agora = Date()
        val folha = cadeia[0]
        val valido = runCatching {
            folha.checkValidity(agora)
            true
        }.getOrDefault(false)
        if (!valido) {
            ignorarFalha { ks.deleteEntry(alias) }
            return null
        }
        return EntradaTls(alias = alias, chavePrivada = chave, cadeia = cadeia)
    }

    private fun criarNovaEntrada(ks: KeyStore): EntradaTls {
        val inicio = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }.time
        val fim = Calendar.getInstance().apply { add(Calendar.YEAR, VALIDADE_ANOS) }.time
        val serial = BigInteger(64, SecureRandom()).abs().max(BigInteger.ONE)
        val subject = X500Principal("CN=Narrador")

        val ecErro = runCatching {
            if (ks.containsAlias(ALIAS_EC)) ks.deleteEntry(ALIAS_EC)
            val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER_KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(ALIAS_EC, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(
                    KeyProperties.DIGEST_NONE,
                    KeyProperties.DIGEST_SHA256,
                    KeyProperties.DIGEST_SHA384,
                    KeyProperties.DIGEST_SHA512,
                )
                .setCertificateSubject(subject)
                .setCertificateSerialNumber(serial)
                .setCertificateNotBefore(inicio)
                .setCertificateNotAfter(fim)
                .build()
            kpg.initialize(spec)
            kpg.generateKeyPair()
            carregarEntradaValida(ks, ALIAS_EC)
                ?: error("Entrada EC gerada no AndroidKeyStore não pôde ser recarregada.")
        }
        ecErro.getOrNull()?.let { return it }

        // Fallback RSA 2048 com PKCS1 + PSS para compatibilidade com TLS 1.2 e TLS 1.3.
        if (ks.containsAlias(ALIAS_RSA)) ks.deleteEntry(ALIAS_RSA)
        val kpgRsa = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, PROVIDER_KEYSTORE)
        val specRsa = KeyGenParameterSpec.Builder(
            ALIAS_RSA,
            KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_DECRYPT,
        )
            .setKeySize(2048)
            .setDigests(
                KeyProperties.DIGEST_NONE,
                KeyProperties.DIGEST_SHA1,
                KeyProperties.DIGEST_SHA256,
                KeyProperties.DIGEST_SHA384,
                KeyProperties.DIGEST_SHA512,
            )
            .setSignaturePaddings(
                KeyProperties.SIGNATURE_PADDING_RSA_PKCS1,
                KeyProperties.SIGNATURE_PADDING_RSA_PSS,
            )
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_PKCS1)
            .setCertificateSubject(subject)
            .setCertificateSerialNumber(serial)
            .setCertificateNotBefore(inicio)
            .setCertificateNotAfter(fim)
            .build()
        kpgRsa.initialize(specRsa)
        kpgRsa.generateKeyPair()

        return carregarEntradaValida(ks, ALIAS_RSA)
            ?: throw IllegalStateException(
                "Não foi possível gerar certificado TLS no AndroidKeyStore.",
                ecErro.exceptionOrNull(),
            )
    }

    private fun montarContexto(entrada: EntradaTls): ContextoTlsServidor {
        val algoritmoChave = entrada.cadeia[0].publicKey.algorithm
        val keyManager = object : X509ExtendedKeyManager() {
            private fun correspondeTipo(keyType: String?): Boolean {
                if (keyType.isNullOrBlank()) return true
                val upper = keyType.uppercase()
                return when (algoritmoChave.uppercase()) {
                    "EC", "ECDSA" -> upper == "EC" || upper == "EC_EC" || upper == "EC_RSA" || upper == "ECDSA"
                    "RSA" -> upper == "RSA" || upper == "RSA_PSS"
                    else -> upper.equals(algoritmoChave, ignoreCase = true)
                }
            }

            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null

            override fun chooseClientAlias(
                keyType: Array<out String>?,
                issuers: Array<out Principal>?,
                socket: Socket?,
            ): String? = null

            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
                if (correspondeTipo(keyType)) arrayOf(entrada.alias) else null

            override fun chooseServerAlias(
                keyType: String?,
                issuers: Array<out Principal>?,
                socket: Socket?,
            ): String? = if (correspondeTipo(keyType)) entrada.alias else null

            override fun chooseEngineServerAlias(
                keyType: String?,
                issuers: Array<out Principal>?,
                engine: SSLEngine?,
            ): String? = if (correspondeTipo(keyType)) entrada.alias else null

            override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
                if (alias == entrada.alias) entrada.cadeia.clone() else null

            override fun getPrivateKey(alias: String?): PrivateKey? =
                if (alias == entrada.alias) entrada.chavePrivada else null
        }

        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(arrayOf(keyManager), null, null)
        val impressao = sha256Hex(entrada.cadeia[0].encoded)
        return ContextoTlsServidor(
            sslContext = sslContext,
            impressaoSha256 = impressao,
            algoritmo = algoritmoChave,
        )
    }
}
