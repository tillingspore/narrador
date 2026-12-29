package br.narrador.tv

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle

class MainActivity : ComponentActivity() {

    private lateinit var appTv: EstadoAppTv

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        appTv = EstadoAppTv(applicationContext)

        val (hostExtra, portaExtra) = extrairExtrasDepuracao(intent)
        appTv.inicializar(hostExtra, portaExtra)

        setContent {
            val ui by appTv.ui.collectAsStateWithLifecycle()

            LaunchedEffect(ui.tocando) {
                if (ui.tocando) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }

            AppNarradorTv(ui = ui, app = appTv)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (BuildConfig.DEBUG) {
            val (hostExtra, portaExtra) = extrairExtrasDepuracao(intent)
            if (!hostExtra.isNullOrBlank()) appTv.atualizarHost(hostExtra)
            if (portaExtra != null && portaExtra > 0) appTv.atualizarPorta(portaExtra.toString())
        }
    }

    override fun onStop() {
        super.onStop()
        appTv.pausarAoSair()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onDestroy() {
        appTv.destruir()
        super.onDestroy()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && appTv.ui.value.tela == TelaTv.LEITOR) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    appTv.alternarTocarPausar()
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PLAY -> {
                    appTv.definirTocandoPorTecla(true)
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                    appTv.definirTocandoPorTecla(false)
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun extrairExtrasDepuracao(intent: Intent?): Pair<String?, Int?> {
        if (!BuildConfig.DEBUG || intent == null) return null to null
        val host = intent.getStringExtra("host")
        val porta = if (intent.hasExtra("porta")) {
            val intVal = intent.getIntExtra("porta", -1)
            if (intVal > 0) {
                intVal
            } else {
                intent.getStringExtra("porta")?.toIntOrNull()
            }
        } else {
            null
        }
        return host to porta
    }
}
