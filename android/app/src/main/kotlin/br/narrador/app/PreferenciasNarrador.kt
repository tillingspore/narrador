package br.narrador.app

import android.content.Context
import android.os.Looper
import br.narrador.nucleo.VOZ_PADRAO

/**
 * Preferências leves do app (acesso sempre fora da thread principal).
 */
class PreferenciasNarrador(context: Context) {

    private val appContext = context.applicationContext
    private val prefs by lazy {
        exigirForaDaMain()
        appContext.getSharedPreferences(NOME_PREFS, Context.MODE_PRIVATE)
    }

    fun lerSoGerarCarregando(): Boolean {
        exigirForaDaMain()
        return prefs.getBoolean(CHAVE_SO_CARREGANDO, false)
    }

    fun salvarSoGerarCarregando(valor: Boolean) {
        exigirForaDaMain()
        prefs.edit().putBoolean(CHAVE_SO_CARREGANDO, valor).commit()
    }

    fun lerLivrosAguardandoCarregador(): Set<String> {
        exigirForaDaMain()
        return prefs.getStringSet(CHAVE_AGUARDANDO_CARREGADOR, emptySet())?.toSet().orEmpty()
    }

    fun salvarLivrosAguardandoCarregador(ids: Set<String>) {
        exigirForaDaMain()
        prefs.edit().putStringSet(CHAVE_AGUARDANDO_CARREGADOR, ids.toSet()).commit()
    }

    fun lerUltimaVelocidadeAudioPorSeg(): Double? {
        exigirForaDaMain()
        if (!prefs.contains(CHAVE_VELOCIDADE_AUDIO_POR_SEG)) return null
        val bits = prefs.getLong(CHAVE_VELOCIDADE_AUDIO_POR_SEG, 0L)
        val valor = java.lang.Double.longBitsToDouble(bits)
        return if (valor.isFinite() && valor > 0.0) valor else null
    }

    fun salvarUltimaVelocidadeAudioPorSeg(valor: Double) {
        exigirForaDaMain()
        if (!valor.isFinite() || valor <= 0.0) return
        prefs.edit()
            .putLong(CHAVE_VELOCIDADE_AUDIO_POR_SEG, java.lang.Double.doubleToRawLongBits(valor))
            .commit()
    }

    fun lerVozPadrao(): String {
        exigirForaDaMain()
        return prefs.getString(CHAVE_VOZ_PADRAO, VOZ_PADRAO)?.takeIf { it.isNotBlank() } ?: VOZ_PADRAO
    }

    fun salvarVozPadrao(vozId: String) {
        exigirForaDaMain()
        prefs.edit().putString(CHAVE_VOZ_PADRAO, vozId).commit()
    }

    private fun exigirForaDaMain() {
        check(Looper.myLooper() != Looper.getMainLooper()) {
            "PreferenciasNarrador não pode ser acessado na thread principal."
        }
    }

    companion object {
        private const val NOME_PREFS = "narrador_prefs"
        private const val CHAVE_SO_CARREGANDO = "so_gerar_carregando"
        private const val CHAVE_AGUARDANDO_CARREGADOR = "aguardando_carregador"
        private const val CHAVE_VELOCIDADE_AUDIO_POR_SEG = "velocidade_audio_por_seg"
        private const val CHAVE_VOZ_PADRAO = "voz_padrao"
    }
}
