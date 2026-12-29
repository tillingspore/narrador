package br.narrador.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import br.narrador.nucleo.VOZ_PADRAO
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

private const val CHAVE_ABA = "aba"

class MainActivity : ComponentActivity() {

    private lateinit var bibliotecaVm: BibliotecaViewModel
    private lateinit var leitorVm: LeitorViewModel
    private lateinit var tvVm: TvViewModel
    private lateinit var medicaoVm: MedicaoViewModel

    private val abaAtual = MutableStateFlow(AbaNarrador.BIBLIOTECA)

    private val seletorDocumento = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            bibliotecaVm.importarUri(uri) { livroId ->
                leitorVm.abrirLivro(livroId)
                abaAtual.value = AbaNarrador.LEITOR
            }
        }
    }

    private val pedirNotificacao = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { _ -> }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(CHAVE_ABA, abaAtual.value.name)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        savedInstanceState?.getString(CHAVE_ABA)?.let { nome ->
            AbaNarrador.entries.firstOrNull { it.name == nome }?.let { abaAtual.value = it }
        }

        val app = NarradorApplication.obter(this)
        bibliotecaVm = ViewModelProvider(this)[BibliotecaViewModel::class.java]
        leitorVm = ViewModelProvider(this)[LeitorViewModel::class.java]
        tvVm = ViewModelProvider(this)[TvViewModel::class.java]
        medicaoVm = ViewModelProvider(this)[MedicaoViewModel::class.java]

        // Retoma gerações pendentes ao abrir o app (fora da thread principal).
        lifecycleScope.launch {
            ignorarFalha { app.retomarPendentesAoAbrir() }
        }

        val temExtrasTeste = LogTeste.ehDebug(this) && temAlgumExtraAutomatizado(intent)
        if (!temExtrasTeste) {
            solicitarPermissaoNotificacaoSeNecessario()
        }

        if (savedInstanceState == null) {
            processarIntent(intent)
        }

        setContent {
            val aba by abaAtual.collectAsStateWithLifecycle()
            val estadoBib by bibliotecaVm.estado.collectAsStateWithLifecycle()
            val estadoLeitor by leitorVm.estado.collectAsStateWithLifecycle()
            val estadoTv by tvVm.estado.collectAsStateWithLifecycle()
            val estadoMed by medicaoVm.estado.collectAsStateWithLifecycle()

            LaunchedEffect(estadoMed.medindo) {
                if (estadoMed.medindo) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }

            TemaNarrador {
                AppNarradorUi(
                    abaAtual = aba,
                    aoMudarAba = { novaAba ->
                        abaAtual.value = novaAba
                        if (novaAba == AbaNarrador.TV) {
                            tvVm.atualizar()
                        }
                    },
                    estadoBiblioteca = estadoBib,
                    aoImportarClick = {
                        seletorDocumento.launch(
                            arrayOf(
                                "text/plain",
                                "application/epub+zip",
                                "application/octet-stream",
                            ),
                        )
                    },
                    aoAbrirLivro = { livroId ->
                        leitorVm.abrirLivro(livroId)
                        abaAtual.value = AbaNarrador.LEITOR
                    },
                    aoPrepararLivroBiblioteca = bibliotecaVm::prepararLivro,
                    aoPausarLivroBiblioteca = bibliotecaVm::pausarLivro,
                    aoExcluirLivro = bibliotecaVm::excluirLivro,
                    aoAlternarSoCarregando = bibliotecaVm::definirSoGerarCarregando,
                    aoLimparMensagensBiblioteca = bibliotecaVm::limparMensagens,
                    estadoLeitor = estadoLeitor,
                    aoAlternarTocarPausar = leitorVm::alternarTocarPausar,
                    aoIrParaFrase = leitorVm::irParaFrase,
                    aoIrParaCapitulo = leitorVm::irParaCapitulo,
                    aoFraseAnterior = leitorVm::fraseAnterior,
                    aoProximaFrase = leitorVm::proximaFrase,
                    aoPrepararLeitor = leitorVm::preparar,
                    aoPausarGeracaoLeitor = leitorVm::pausarGeracao,
                    aoEscolherVozLeitor = leitorVm::escolherVoz,
                    aoOuvirAmostraVozLeitor = leitorVm::ouvirAmostraVoz,
                    aoLimparMensagensLeitor = leitorVm::limparMensagens,
                    estadoTv = estadoTv,
                    aoAlternarServidor = tvVm::alternarServidor,
                    aoDigitarCodigoTv = tvVm::atualizarCodigo,
                    aoAprovarCodigoTv = { tvVm.aprovarCodigo() },
                    aoRecusarPedidoTv = tvVm::recusarPedido,
                    aoRevogarDispositivoTv = tvVm::revogarDispositivo,
                    aoLimparMensagensTv = tvVm::limparMensagens,
                    estadoMedicao = estadoMed,
                    aoEscolherVozMedicao = medicaoVm::escolherVoz,
                    aoEscolherThreadsMedicao = medicaoVm::escolherThreads,
                    aoMedir = { medicaoVm.iniciarMedicao() },
                    aoAlternarReproducaoMedicao = medicaoVm::alternarReproducao,
                    aoAbrirMedicao = { abaAtual.value = AbaNarrador.MEDICAO },
                    aoVoltarDeMedicao = { abaAtual.value = AbaNarrador.TV },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        processarIntent(intent)
    }

    private fun solicitarPermissaoNotificacaoSeNecessario() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val concedida = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (!concedida) {
            pedirNotificacao.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun temAlgumExtraAutomatizado(intent: Intent?): Boolean {
        if (intent == null) return false
        return intent.hasExtra(EXTRA_IMPORTAR) ||
            intent.getBooleanExtra(EXTRA_PREPARAR, false) ||
            intent.getBooleanExtra(EXTRA_TOCAR, false) ||
            intent.getBooleanExtra(EXTRA_SERVIDOR_LOOPBACK, false) ||
            intent.hasExtra(EXTRA_APROVAR) ||
            intent.getBooleanExtra(EXTRA_MEDIR, false)
    }

    private fun processarIntent(intent: Intent?) {
        if (intent == null) return

        // Mantém compatibilidade com a medição automatizada do Kokoro.
        if (intent.getBooleanExtra(EXTRA_MEDIR, false)) {
            val threads = if (intent.hasExtra(EXTRA_THREADS)) {
                intent.getIntExtra(EXTRA_THREADS, MotorKokoro.THREADS_PADRAO)
            } else {
                MotorKokoro.THREADS_PADRAO
            }
            val voz = intent.getStringExtra(EXTRA_VOZ)
            intent.removeExtra(EXTRA_MEDIR)
            abaAtual.value = AbaNarrador.MEDICAO
            Log.i(
                MedidorKokoro.TAG_LOG,
                "inicio_automatico threads=$threads voz=${voz ?: VOZ_PADRAO}",
            )
            medicaoVm.iniciarMedicao(vozOverride = voz, threadsOverride = threads)
        }

        // Extras de teste automatizado: ativos exclusivamente em build debug (FLAG_DEBUGGABLE).
        if (!LogTeste.ehDebug(this)) return

        val arquivoImportar = intent.getStringExtra(EXTRA_IMPORTAR)?.takeIf { it.isNotBlank() }
        val preparar = intent.getBooleanExtra(EXTRA_PREPARAR, false)
        val tocar = intent.getBooleanExtra(EXTRA_TOCAR, false)
        val servidorLoopback = intent.getBooleanExtra(EXTRA_SERVIDOR_LOOPBACK, false)
        val codigoAprovar = intent.getStringExtra(EXTRA_APROVAR)?.takeIf { it.isNotBlank() }

        intent.removeExtra(EXTRA_IMPORTAR)
        intent.removeExtra(EXTRA_PREPARAR)
        intent.removeExtra(EXTRA_TOCAR)
        intent.removeExtra(EXTRA_SERVIDOR_LOOPBACK)
        intent.removeExtra(EXTRA_APROVAR)

        if (arquivoImportar == null && !preparar && !tocar && !servidorLoopback && codigoAprovar == null) {
            return
        }

        val app = NarradorApplication.obter(this)
        lifecycleScope.launch {
            app.aguardarPronto()

            var livroAlvoId: String? = app.livroAbertoId.value

            if (arquivoImportar != null) {
                val meta = runCatching { app.importarExternalFilesDir(arquivoImportar) }.getOrNull()
                if (meta != null) {
                    livroAlvoId = meta.id
                    leitorVm.abrirLivro(meta.id)
                    abaAtual.value = AbaNarrador.LEITOR
                }
            }

            if (livroAlvoId == null && (preparar || tocar)) {
                app.atualizarResumoLivros()
                livroAlvoId = app.resumoLivros.value.firstOrNull()?.id
                if (livroAlvoId != null) {
                    leitorVm.abrirLivro(livroAlvoId)
                }
            }

            if (preparar && livroAlvoId != null) {
                ignorarFalha { app.prepararLivro(livroAlvoId) }
            }

            if (tocar && livroAlvoId != null) {
                abaAtual.value = AbaNarrador.LEITOR
                app.tocador.tocarLivro(livroAlvoId)
            }

            if (servidorLoopback) {
                ignorarFalha { app.ligarServidor(loopback = true) }
                if (!tocar && arquivoImportar == null) {
                    abaAtual.value = AbaNarrador.TV
                }
            }

            if (codigoAprovar != null) {
                ignorarFalha { app.aprovarCodigoPareamento(codigoAprovar) }
            }
        }
    }

    companion object {
        const val EXTRA_IMPORTAR: String = "importar"
        const val EXTRA_PREPARAR: String = "preparar"
        const val EXTRA_TOCAR: String = "tocar"
        const val EXTRA_SERVIDOR_LOOPBACK: String = "servidorLoopback"
        const val EXTRA_APROVAR: String = "aprovar"

        const val EXTRA_MEDIR: String = "medir"
        const val EXTRA_THREADS: String = "threads"
        const val EXTRA_VOZ: String = "voz"
    }
}
