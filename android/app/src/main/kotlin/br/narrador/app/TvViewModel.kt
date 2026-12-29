package br.narrador.app

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import br.narrador.nucleo.DispositivoPareado
import br.narrador.nucleo.PedidoPareamentoInfo
import br.narrador.nucleo.ResultadoAprovacao
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class EstadoTvUi(
    val servidor: EstadoServidor = EstadoServidor(),
    val pendentes: List<PedidoPareamentoInfo> = emptyList(),
    val dispositivos: List<DispositivoPareado> = emptyList(),
    val codigoDigitado: String = "",
    val ocupado: Boolean = false,
    val mensagem: String? = null,
    val erro: String? = null,
)

class TvViewModel(application: Application) : AndroidViewModel(application) {

    private val app: NarradorApp = NarradorApplication.obter(application)

    private val _estado = MutableStateFlow(EstadoTvUi())
    val estado: StateFlow<EstadoTvUi> = _estado.asStateFlow()

    init {
        viewModelScope.launch {
            app.aguardarPronto()
            app.atualizarEstadoPareamento()
            combine(
                app.estadoServidor,
                app.pendentesPareamento,
                app.dispositivosPareados,
            ) { srv, pend, disp ->
                Triple(srv, pend, disp)
            }.collect { (srv, pend, disp) ->
                _estado.update {
                    it.copy(
                        servidor = srv,
                        pendentes = pend,
                        dispositivos = disp,
                        erro = srv.erro ?: it.erro,
                    )
                }
            }
        }
    }

    fun alternarServidor(ligar: Boolean) {
        if (_estado.value.ocupado) return
        _estado.update { it.copy(ocupado = true, mensagem = null, erro = null) }
        viewModelScope.launch {
            try {
                if (ligar) {
                    val srv = app.ligarServidor(loopback = false)
                    _estado.update {
                        it.copy(
                            ocupado = false,
                            servidor = srv,
                            erro = srv.erro,
                            mensagem = if (srv.ativo) "Servidor ativo em ${srv.endereco}" else null,
                        )
                    }
                } else {
                    app.desligarServidor()
                    _estado.update {
                        it.copy(
                            ocupado = false,
                            mensagem = "Servidor desligado.",
                            erro = null,
                        )
                    }
                }
            } catch (e: Throwable) {
                _estado.update {
                    it.copy(
                        ocupado = false,
                        erro = e.message ?: "Erro ao alterar estado do servidor.",
                    )
                }
            }
        }
    }

    fun atualizarCodigo(texto: String) {
        val digitos = texto.filter { it.isDigit() }.take(6)
        _estado.update { it.copy(codigoDigitado = digitos, erro = null) }
    }

    fun aprovarCodigo(codigoOverride: String? = null) {
        val codigo = (codigoOverride ?: _estado.value.codigoDigitado).trim()
        if (codigo.length != 6 || !codigo.all { it.isDigit() }) {
            _estado.update { it.copy(erro = "Digite o código de 6 dígitos exibido na TV.") }
            return
        }
        viewModelScope.launch {
            try {
                when (val res = app.aprovarCodigoPareamento(codigo)) {
                    is ResultadoAprovacao.Aprovado -> {
                        _estado.update {
                            it.copy(
                                codigoDigitado = "",
                                mensagem = "TV pareada: ${res.dispositivo.nome}",
                                erro = null,
                            )
                        }
                    }
                    is ResultadoAprovacao.CodigoIncorreto -> {
                        val msg = if (res.pendentesCancelados) {
                            "Código incorreto. Limite de tentativas atingido; pedidos pendentes cancelados."
                        } else {
                            "Código incorreto. Tentativas restantes: ${res.tentativasRestantes}."
                        }
                        _estado.update { it.copy(erro = msg, mensagem = null) }
                    }
                }
            } catch (e: Throwable) {
                _estado.update { it.copy(erro = e.message ?: "Erro ao aprovar pareamento.") }
            }
        }
    }

    fun recusarPedido(pedidoId: String) {
        viewModelScope.launch {
            app.recusarPedidoPareamento(pedidoId)
            _estado.update { it.copy(mensagem = "Pedido recusado.", erro = null) }
        }
    }

    fun revogarDispositivo(id: String) {
        viewModelScope.launch {
            val ok = app.revogarDispositivo(id)
            if (ok) {
                _estado.update { it.copy(mensagem = "Acesso da TV revogado.", erro = null) }
            }
        }
    }

    fun atualizar() {
        viewModelScope.launch {
            app.atualizarEstadoPareamento()
        }
    }

    fun limparMensagens() {
        _estado.update { it.copy(mensagem = null, erro = null) }
    }
}
