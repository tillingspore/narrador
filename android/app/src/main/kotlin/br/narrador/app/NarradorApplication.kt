package br.narrador.app

import android.app.Application
import android.content.Context

/**
 * Classe [Application] que cria e mantém a instância única de [NarradorApp].
 * Toda E/S de disco e `fsync` do núcleo acontece em segundo plano (`Dispatchers.IO`).
 */
class NarradorApplication : Application() {

    lateinit var narradorApp: NarradorApp
        private set

    override fun onCreate() {
        super.onCreate()
        narradorApp = NarradorApp(this)
        narradorApp.iniciarEmSegundoPlano()
    }

    companion object {
        fun obter(context: Context): NarradorApp =
            (context.applicationContext as NarradorApplication).narradorApp
    }
}
