package br.narrador.cliente

import java.security.MessageDigest

/** Porta padrão do protocolo Narrador v1 (`contrato/PROTOCOLO.md`). */
const val PORTA_PROTOCOLO_PADRAO: Int = 8757

/** Cabeçalho obrigatório de versão presente em todas as respostas do protocolo. */
const val CABECALHO_PROTOCOLO: String = "X-Narrador-Protocolo"

/** Versão atual do protocolo. */
const val VERSAO_PROTOCOLO: String = "1"

/** Tipo de serviço mDNS/NSD anunciado pelo telefone. */
const val TIPO_SERVICO_NSD: String = "_narrador._tcp"

internal fun sha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    val hex = CharArray(digest.size * 2)
    val chars = "0123456789abcdef"
    for (i in digest.indices) {
        val v = digest[i].toInt() and 0xFF
        hex[i * 2] = chars[v ushr 4]
        hex[i * 2 + 1] = chars[v and 0x0F]
    }
    return String(hex)
}
