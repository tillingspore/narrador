package br.narrador.app

import android.content.Context
import android.content.pm.ApplicationInfo
import android.util.Log
import br.narrador.nucleo.LivroMeta
import br.narrador.nucleo.ResultadoAprovacao
import br.narrador.nucleo.StatusGeracao

/**
 * Registro estruturado no logcat (`NarradorTeste`) exclusivamente em builds debug
 * (`ApplicationInfo.FLAG_DEBUGGABLE`), usado pelos testes automatizados.
 */
object LogTeste {

    const val TAG: String = "NarradorTeste"

    fun ehDebug(context: Context): Boolean =
        (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    fun livroImportado(context: Context, meta: LivroMeta) {
        if (!ehDebug(context)) return
        Log.i(
            TAG,
            "livro_importado id=${meta.id} titulo=\"${meta.titulo}\" capitulos=${meta.capitulosCount} frases=${meta.totalFrases}",
        )
    }

    fun erroImportacao(context: Context, detalhe: String) {
        if (!ehDebug(context)) return
        Log.e(TAG, "livro_importado erro=$detalhe")
    }

    fun geracao(context: Context, status: StatusGeracao) {
        if (!ehDebug(context)) return
        Log.i(
            TAG,
            "geracao livro=${status.livroId} estado=${status.estado.name.lowercase()} porcentagem=${status.porcentagem} pronto=${status.pronto} espera_seg=${status.esperaSeg ?: "nd"} frases=${status.frasesProntas}/${status.totalFrases}",
        )
    }

    fun fraseTocando(context: Context, livroId: String, capitulo: Int, frase: Int) {
        if (!ehDebug(context)) return
        Log.i(TAG, "frase_tocando livro=$livroId capitulo=$capitulo frase=$frase")
    }

    fun tocadorPausado(context: Context, livroId: String?, motivo: String) {
        if (!ehDebug(context)) return
        Log.i(TAG, "tocador_pausado livro=${livroId ?: "nenhum"} motivo=$motivo")
    }

    fun servidorAtivo(context: Context, host: String, porta: Int, loopback: Boolean) {
        if (!ehDebug(context)) return
        Log.i(TAG, "servidor_ativo host=$host porta=$porta loopback=$loopback")
    }

    fun servidorParado(context: Context) {
        if (!ehDebug(context)) return
        Log.i(TAG, "servidor_parado")
    }

    fun servidorErro(context: Context, detalhe: String) {
        if (!ehDebug(context)) return
        Log.e(TAG, "servidor_erro detalhe=$detalhe")
    }

    fun pareamento(context: Context, resultado: ResultadoAprovacao) {
        if (!ehDebug(context)) return
        when (resultado) {
            is ResultadoAprovacao.Aprovado -> Log.i(
                TAG,
                "pareamento_aprovado id=${resultado.dispositivo.id} nome=\"${resultado.dispositivo.nome}\"",
            )
            is ResultadoAprovacao.CodigoIncorreto -> Log.i(
                TAG,
                "pareamento_recusado tentativas_restantes=${resultado.tentativasRestantes} pendentes_cancelados=${resultado.pendentesCancelados}",
            )
        }
    }
}
