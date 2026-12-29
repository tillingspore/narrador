package br.narrador.app

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp

enum class AbaNarrador(val titulo: String, val iconeRes: Int) {
    BIBLIOTECA("Biblioteca", R.drawable.ic_biblioteca),
    LEITOR("Leitor", R.drawable.ic_leitor),
    TV("TV", R.drawable.ic_tv),
    MEDICAO("Medição", R.drawable.ic_medicao),
}

private val ABAS_PRINCIPAIS = listOf(
    AbaNarrador.BIBLIOTECA,
    AbaNarrador.LEITOR,
    AbaNarrador.TV,
)

@Composable
fun AppNarradorUi(
    abaAtual: AbaNarrador,
    aoMudarAba: (AbaNarrador) -> Unit,
    estadoBiblioteca: EstadoBiblioteca,
    aoImportarClick: () -> Unit,
    aoAbrirLivro: (String) -> Unit,
    aoPrepararLivroBiblioteca: (String) -> Unit,
    aoPausarLivroBiblioteca: (String) -> Unit,
    aoExcluirLivro: (String) -> Unit,
    aoAlternarSoCarregando: (Boolean) -> Unit,
    aoLimparMensagensBiblioteca: () -> Unit,
    estadoLeitor: EstadoLeitor,
    aoAlternarTocarPausar: () -> Unit,
    aoIrParaFrase: (Int, Int) -> Unit,
    aoIrParaCapitulo: (Int) -> Unit,
    aoFraseAnterior: () -> Unit,
    aoProximaFrase: () -> Unit,
    aoPrepararLeitor: () -> Unit,
    aoPausarGeracaoLeitor: () -> Unit,
    aoEscolherVozLeitor: (String) -> Unit,
    aoOuvirAmostraVozLeitor: (String) -> Unit,
    aoLimparMensagensLeitor: () -> Unit,
    estadoTv: EstadoTvUi,
    aoAlternarServidor: (Boolean) -> Unit,
    aoDigitarCodigoTv: (String) -> Unit,
    aoAprovarCodigoTv: () -> Unit,
    aoRecusarPedidoTv: (String) -> Unit,
    aoRevogarDispositivoTv: (String) -> Unit,
    aoLimparMensagensTv: () -> Unit,
    estadoMedicao: EstadoTelaMedicao,
    aoEscolherVozMedicao: (String) -> Unit,
    aoEscolherThreadsMedicao: (Int) -> Unit,
    aoMedir: () -> Unit,
    aoAlternarReproducaoMedicao: () -> Unit,
    aoAbrirMedicao: () -> Unit,
    aoVoltarDeMedicao: () -> Unit,
) {
    val mostrarBarraInferior = abaAtual != AbaNarrador.MEDICAO

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        bottomBar = {
            if (mostrarBarraInferior) {
                NavigationBar(
                    containerColor = MaterialTheme.colorScheme.surface,
                    tonalElevation = 2.dp,
                ) {
                    ABAS_PRINCIPAIS.forEach { aba ->
                        val selecionada = abaAtual == aba
                        NavigationBarItem(
                            selected = selecionada,
                            onClick = { aoMudarAba(aba) },
                            icon = {
                                Icon(
                                    painter = painterResource(id = aba.iconeRes),
                                    contentDescription = aba.titulo,
                                    modifier = Modifier.size(22.dp),
                                )
                            },
                            label = { Text(aba.titulo) },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = MaterialTheme.colorScheme.primary,
                                selectedTextColor = MaterialTheme.colorScheme.primary,
                                indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                                unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            ),
                        )
                    }
                }
            }
        },
    ) { paddingInterno ->
        val modTela = Modifier.padding(paddingInterno)
        when (abaAtual) {
            AbaNarrador.BIBLIOTECA -> TelaBiblioteca(
                estado = estadoBiblioteca,
                aoImportarClick = aoImportarClick,
                aoAbrirLivro = aoAbrirLivro,
                aoPrepararLivro = aoPrepararLivroBiblioteca,
                aoPausarLivro = aoPausarLivroBiblioteca,
                aoExcluirLivro = aoExcluirLivro,
                aoAlternarSoCarregando = aoAlternarSoCarregando,
                aoLimparMensagens = aoLimparMensagensBiblioteca,
                modifier = modTela,
            )

            AbaNarrador.LEITOR -> TelaLeitor(
                estado = estadoLeitor,
                aoAlternarTocarPausar = aoAlternarTocarPausar,
                aoIrParaFrase = aoIrParaFrase,
                aoIrParaCapitulo = aoIrParaCapitulo,
                aoFraseAnterior = aoFraseAnterior,
                aoProximaFrase = aoProximaFrase,
                aoPreparar = aoPrepararLeitor,
                aoPausarGeracao = aoPausarGeracaoLeitor,
                aoEscolherVoz = aoEscolherVozLeitor,
                aoOuvirAmostraVoz = aoOuvirAmostraVozLeitor,
                aoVoltarBiblioteca = { aoMudarAba(AbaNarrador.BIBLIOTECA) },
                aoLimparMensagens = aoLimparMensagensLeitor,
                modifier = modTela,
            )

            AbaNarrador.TV -> TelaTv(
                estado = estadoTv,
                aoAlternarServidor = aoAlternarServidor,
                aoDigitarCodigo = aoDigitarCodigoTv,
                aoAprovarCodigo = aoAprovarCodigoTv,
                aoRecusarPedido = aoRecusarPedidoTv,
                aoRevogarDispositivo = aoRevogarDispositivoTv,
                aoLimparMensagens = aoLimparMensagensTv,
                aoAbrirMedicao = aoAbrirMedicao,
                modifier = modTela,
            )

            AbaNarrador.MEDICAO -> TelaMedicao(
                estado = estadoMedicao,
                aoEscolherVoz = aoEscolherVozMedicao,
                aoEscolherThreads = aoEscolherThreadsMedicao,
                aoMedir = aoMedir,
                aoAlternarReproducao = aoAlternarReproducaoMedicao,
                aoVoltar = aoVoltarDeMedicao,
                modifier = modTela,
            )
        }
    }
}
