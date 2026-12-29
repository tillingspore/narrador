package br.narrador.app

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import br.narrador.nucleo.ResumoLivro
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ItemLivroUi(
    val resumo: ResumoLivro,
    val aguardandoCarregador: Boolean,
    val tocandoAgora: Boolean,
)

data class EstadoBiblioteca(
    val carregandoInicial: Boolean = true,
    val livros: List<ItemLivroUi> = emptyList(),
    val soGerarCarregando: Boolean = false,
    val carregandoEnergia: Boolean = false,
    val importando: Boolean = false,
    val mensagemInfo: String? = null,
    val mensagemErro: String? = null,
)

class BibliotecaViewModel(application: Application) : AndroidViewModel(application) {

    private val app: NarradorApp = NarradorApplication.obter(application)

    private val _estado = MutableStateFlow(EstadoBiblioteca())
    val estado: StateFlow<EstadoBiblioteca> = _estado.asStateFlow()

    init {
        viewModelScope.launch {
            app.aguardarPronto()
            _estado.update { it.copy(carregandoInicial = false) }
            combine(
                app.resumoLivros,
                app.livrosAguardandoCarregador,
                app.soGerarCarregando,
                app.estaCarregandoEnergia,
                app.tocador.estado,
            ) { resumos, aguardando, soCarregando, energia, tocador ->
                val itens = resumos.map { r ->
                    ItemLivroUi(
                        resumo = r,
                        aguardandoCarregador = r.id in aguardando,
                        tocandoAgora = tocador.livroId == r.id && tocador.ativo,
                    )
                }
                Triple(itens, soCarregando to energia, Unit)
            }.collect { (itens, flags, _) ->
                _estado.update {
                    it.copy(
                        carregandoInicial = false,
                        livros = itens,
                        soGerarCarregando = flags.first,
                        carregandoEnergia = flags.second,
                    )
                }
            }
        }
    }

    fun importarUri(uri: Uri, aoImportar: (livroId: String) -> Unit = {}) {
        if (_estado.value.importando) return
        _estado.update { it.copy(importando = true, mensagemErro = null, mensagemInfo = null) }
        viewModelScope.launch {
            try {
                val meta = app.importarUri(uri)
                _estado.update {
                    it.copy(
                        importando = false,
                        mensagemInfo = "Livro importado: ${meta.titulo} (${meta.capitulosCount} cap., ${meta.totalFrases} frases).",
                    )
                }
                aoImportar(meta.id)
            } catch (e: Throwable) {
                _estado.update {
                    it.copy(
                        importando = false,
                        mensagemErro = e.message ?: "Não foi possível importar o arquivo.",
                    )
                }
            }
        }
    }

    fun prepararLivro(livroId: String) {
        viewModelScope.launch {
            try {
                val st = app.prepararLivro(livroId)
                if (st == null) {
                    _estado.update {
                        it.copy(
                            mensagemInfo = "Aguardando carregador (opção 'só gerar carregando' ativa).",
                            mensagemErro = null,
                        )
                    }
                } else {
                    _estado.update { it.copy(mensagemErro = null) }
                }
            } catch (e: Throwable) {
                _estado.update {
                    it.copy(mensagemErro = e.message ?: "Falha ao iniciar preparação.")
                }
            }
        }
    }

    fun pausarLivro(livroId: String) {
        viewModelScope.launch {
            try {
                app.pausarLivro(livroId)
            } catch (e: Throwable) {
                _estado.update {
                    it.copy(mensagemErro = e.message ?: "Falha ao pausar preparação.")
                }
            }
        }
    }

    fun excluirLivro(livroId: String) {
        viewModelScope.launch {
            try {
                app.excluirLivro(livroId)
                _estado.update { it.copy(mensagemInfo = "Livro excluído.", mensagemErro = null) }
            } catch (e: Throwable) {
                _estado.update {
                    it.copy(mensagemErro = e.message ?: "Falha ao excluir livro.")
                }
            }
        }
    }

    fun definirSoGerarCarregando(ativo: Boolean) {
        viewModelScope.launch {
            app.definirSoGerarCarregando(ativo)
        }
    }

    fun limparMensagens() {
        _estado.update { it.copy(mensagemErro = null, mensagemInfo = null) }
    }
}
