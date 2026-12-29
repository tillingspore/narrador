package br.narrador.tv

import android.util.Log

/** Registro central da TV com a tag `NarradorTv`. Erros são sempre registrados. */
object LogTv {
    const val TAG = "NarradorTv"

    fun info(mensagem: String) {
        if (BuildConfig.DEBUG) {
            Log.i(TAG, mensagem)
        }
    }

    fun aviso(mensagem: String, erro: Throwable? = null) {
        if (erro != null) {
            Log.w(TAG, mensagem, erro)
        } else {
            Log.w(TAG, mensagem)
        }
    }

    fun erro(mensagem: String, erro: Throwable? = null) {
        if (erro != null) {
            Log.e(TAG, mensagem, erro)
        } else {
            Log.e(TAG, mensagem)
        }
    }
}
