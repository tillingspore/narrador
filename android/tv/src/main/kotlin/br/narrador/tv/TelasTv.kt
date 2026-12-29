package br.narrador.tv

import androidx.compose.runtime.withFrameNanos
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import br.narrador.cliente.LivroTv

/** Margens seguras de ~5% para telas de TV (960×540dp). */
private val MargemTvHorizontal = 48.dp
private val MargemTvVertical = 28.dp

@Composable
fun AppNarradorTv(
    ui: UiEstadoTv,
    app: EstadoAppTv,
) {
    TemaTv {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(CoresTv.Fundo)
                .padding(horizontal = MargemTvHorizontal, vertical = MargemTvVertical),
        ) {
            when (ui.tela) {
                TelaTv.CONECTAR -> TelaConectar(ui, app)
                TelaTv.BIBLIOTECA -> TelaBiblioteca(ui, app)
                TelaTv.LEITOR -> TelaLeitor(ui, app)
            }
        }
    }
}

@Composable
private fun TelaConectar(
    ui: UiEstadoTv,
    app: EstadoAppTv,
) {
    val focoInicial = remember { FocusRequester() }

    LaunchedEffect(ui.pareando) {
        runCatching { focoInicial.requestFocus() }
    }

    if (ui.pareando && ui.codigoPareamento != null) {
        BackHandler { app.cancelarPareamento() }
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = "Digite este código no telefone ou no PC",
                color = CoresTv.TextoDiscreto,
                fontSize = 26.sp,
            )
            Spacer(Modifier.height(20.dp))
            Text(
                text = ui.codigoPareamento.chunked(3).joinToString(" "),
                color = CoresTv.Texto,
                fontSize = 72.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
                letterSpacing = 6.sp,
            )
            Spacer(Modifier.height(24.dp))
            CircularProgressIndicator(color = CoresTv.Primaria)
            Spacer(Modifier.height(16.dp))
            Text(
                text = "Aguardando aprovação em ${ui.hostDigitado}:${ui.portaDigitada}",
                color = CoresTv.TextoDiscreto,
                fontSize = 20.sp,
            )
            Spacer(Modifier.height(32.dp))
            BotaoTv(
                texto = "Cancelar",
                aoClicar = { app.cancelarPareamento() },
                modifier = Modifier.focusRequester(focoInicial),
            )
        }
        return
    }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column {
                Text(
                    text = "Narrador TV",
                    color = CoresTv.Texto,
                    fontSize = 36.sp,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = "Conecte ao Narrador no telefone ou no PC pela rede local.",
                    color = CoresTv.TextoDiscreto,
                    fontSize = 20.sp,
                )
            }
            if (ui.estadoPareado != null) {
                BotaoTv(
                    texto = "Desparear",
                    aoClicar = { app.desparear() },
                )
            }
        }

        if (ui.conectando) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                CircularProgressIndicator(color = CoresTv.Primaria, modifier = Modifier.width(28.dp).height(28.dp))
                Text(
                    text = ui.mensagemConexao ?: "Conectando...",
                    color = CoresTv.Texto,
                    fontSize = 22.sp,
                )
            }
        }

        ui.erroConexao?.let { erro ->
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF4A1822), RoundedCornerShape(10.dp))
                    .padding(horizontal = 20.dp, vertical = 14.dp),
            ) {
                Text(text = erro, color = Color(0xFFFFD6D6), fontSize = 20.sp)
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().weight(1f),
            horizontalArrangement = Arrangement.spacedBy(32.dp),
        ) {
            // Coluna esquerda: telefones encontrados via NSD
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "Na sua rede",
                    color = CoresTv.Texto,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                if (ui.servidoresNsd.isEmpty()) {
                    Text(
                        text = "Procurando automaticamente (_narrador._tcp)...",
                        color = CoresTv.TextoDiscreto,
                        fontSize = 18.sp,
                    )
                } else {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        itemsIndexed(ui.servidoresNsd) { _, srv ->
                            CartaoFocavelTv(
                                aoClicar = { app.selecionarServidorNsd(srv) },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column {
                                    Text(
                                        text = srv.nome,
                                        color = CoresTv.Texto,
                                        fontSize = 22.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = "${srv.host}:${srv.porta}",
                                        color = CoresTv.TextoDiscreto,
                                        fontSize = 18.sp,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Coluna direita: endereço manual
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "Endereço manual",
                    color = CoresTv.Texto,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                OutlinedTextField(
                    value = ui.hostDigitado,
                    onValueChange = { app.atualizarHost(it) },
                    label = { Text("Endereço IP", fontSize = 18.sp) },
                    singleLine = true,
                    colors = coresCampoTv(),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = ui.portaDigitada,
                    onValueChange = { app.atualizarPorta(it) },
                    label = { Text("Porta", fontSize = 18.sp) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    colors = coresCampoTv(),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(4.dp))
                BotaoTv(
                    texto = if (ui.estadoPareado != null) "Conectar" else "Conectar e parear",
                    aoClicar = { app.conectarOuParearManual() },
                    primario = true,
                    habilitado = !ui.conectando,
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focoInicial),
                )
            }
        }
    }
}

@Composable
private fun coresCampoTv() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = CoresTv.Texto,
    unfocusedTextColor = CoresTv.Texto,
    focusedBorderColor = CoresTv.FocoBorda,
    unfocusedBorderColor = Color(0x55FFFFFF),
    focusedLabelColor = CoresTv.Primaria,
    unfocusedLabelColor = CoresTv.TextoDiscreto,
    cursorColor = CoresTv.Primaria,
)

@Composable
private fun TelaBiblioteca(
    ui: UiEstadoTv,
    app: EstadoAppTv,
) {
    val focoInicial = remember { FocusRequester() }

    LaunchedEffect(ui.livros.size, ui.carregandoLivros) {
        if (!ui.carregandoLivros) {
            runCatching { focoInicial.requestFocus() }
        }
    }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "Biblioteca",
                color = CoresTv.Texto,
                fontSize = 36.sp,
                fontWeight = FontWeight.Bold,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                BotaoTv(
                    texto = "Atualizar",
                    aoClicar = { app.carregarLivros() },
                    modifier = if (ui.livros.isEmpty()) Modifier.focusRequester(focoInicial) else Modifier,
                )
                BotaoTv(
                    texto = "Trocar",
                    aoClicar = { app.trocarServidor() },
                )
                BotaoTv(
                    texto = "Desparear",
                    aoClicar = { app.desparear() },
                )
            }
        }

        ui.erroBiblioteca?.let { erro ->
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF4A1822), RoundedCornerShape(10.dp))
                    .padding(horizontal = 20.dp, vertical = 14.dp),
            ) {
                Text(text = erro, color = Color(0xFFFFD6D6), fontSize = 20.sp)
            }
        }

        when {
            ui.carregandoLivros && ui.livros.isEmpty() -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = CoresTv.Primaria)
                }
            }
            ui.livros.isEmpty() -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = "Nenhum livro encontrado no telefone.",
                        color = CoresTv.TextoDiscreto,
                        fontSize = 24.sp,
                    )
                }
            }
            else -> {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    itemsIndexed(ui.livros, key = { _, l -> l.id }) { index, livro ->
                        CartaoLivroTv(
                            livro = livro,
                            aoClicar = { app.abrirLivro(livro) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .then(if (index == 0) Modifier.focusRequester(focoInicial) else Modifier),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CartaoLivroTv(
    livro: LivroTv,
    aoClicar: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val corLivro = CoresTv.corDoLivro(livro.id)
    val (rotuloEstado, corEstado) = when {
        livro.pronto -> "Pronto" to CoresTv.VerdePronto
        livro.estado == "preparando" -> "Preparando ${livro.porcentagem}%" to CoresTv.Primaria
        livro.estado == "pausado" -> "Pausado (${livro.porcentagem}%)" to CoresTv.AmareloAviso
        livro.estado == "falhou" -> "Falhou" to CoresTv.Perigo
        else -> "${traduzirEstado(livro.estado)} (${livro.porcentagem}%)" to CoresTv.TextoDiscreto
    }

    CartaoFocavelTv(
        aoClicar = aoClicar,
        modifier = modifier,
        padding = PaddingValues(horizontal = 24.dp, vertical = 18.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f),
            ) {
                Box(
                    modifier = Modifier
                        .width(8.dp)
                        .height(52.dp)
                        .background(corLivro, RoundedCornerShape(4.dp)),
                )
                Spacer(Modifier.width(18.dp))
                Column {
                    Text(
                        text = livro.titulo,
                        color = CoresTv.Texto,
                        fontSize = 24.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (livro.autor.isNotBlank()) {
                        Text(
                            text = livro.autor,
                            color = CoresTv.TextoDiscreto,
                            fontSize = 18.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            Spacer(Modifier.width(20.dp))
            Box(
                modifier = Modifier
                    .background(corEstado.copy(alpha = 0.2f), RoundedCornerShape(8.dp))
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            ) {
                Text(
                    text = rotuloEstado,
                    color = corEstado,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }
}

@Composable
private fun TelaLeitor(
    ui: UiEstadoTv,
    app: EstadoAppTv,
) {
    val focoTocar = remember { FocusRequester() }
    var mostrarCapitulos by remember { mutableStateOf(false) }

    BackHandler {
        if (mostrarCapitulos) {
            mostrarCapitulos = false
        } else {
            app.voltarParaBiblioteca()
        }
    }

    LaunchedEffect(Unit) {
        runCatching { focoTocar.requestFocus() }
    }

    if (mostrarCapitulos) {
        DialogCapitulos(
            ui = ui,
            aoSelecionar = { cap ->
                mostrarCapitulos = false
                app.saltarCapitulo(cap)
            },
            aoFechar = { mostrarCapitulos = false },
        )
    }

    val fraseAnterior = ui.frasesCapitulo.getOrNull(ui.fraseAtual - 1)
    val fraseAtualTexto = ui.frasesCapitulo.getOrNull(ui.fraseAtual)
    val fraseProxima = ui.frasesCapitulo.getOrNull(ui.fraseAtual + 1)

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        // Cabeçalho
        Column {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = ui.livroAtual?.titulo.orEmpty(),
                        color = CoresTv.Texto,
                        fontSize = 28.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = buildString {
                            if (ui.tituloCapitulo.isNotBlank()) {
                                append(ui.tituloCapitulo)
                            } else {
                                append("Capítulo ${ui.capituloAtual + 1}")
                            }
                            if (ui.frasesCapitulo.isNotEmpty()) {
                                append("  •  Frase ${ui.fraseAtual + 1} de ${ui.frasesCapitulo.size}")
                            }
                        },
                        color = CoresTv.TextoDiscreto,
                        fontSize = 18.sp,
                    )
                }
                if (ui.semConexao) {
                    Box(
                        modifier = Modifier
                            .background(CoresTv.AmareloAviso.copy(alpha = 0.2f), RoundedCornerShape(8.dp))
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = "Sem conexão — reconectando...",
                            color = CoresTv.AmareloAviso,
                            fontSize = 18.sp,
                        )
                    }
                }
            }
        }

        // Área central com a frase destacada e centralizada
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(horizontal = 24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            ui.erroLeitor?.let { erro ->
                Box(
                    modifier = Modifier
                        .background(Color(0xFF4A1822), RoundedCornerShape(10.dp))
                        .padding(horizontal = 24.dp, vertical = 16.dp),
                ) {
                    Text(text = erro, color = Color(0xFFFFD6D6), fontSize = 22.sp, textAlign = TextAlign.Center)
                }
                Spacer(Modifier.height(16.dp))
            }

            if (ui.precisaPrepararNoTelefone && !ui.tocando) {
                Box(
                    modifier = Modifier
                        .background(CoresTv.AmareloAviso.copy(alpha = 0.18f), RoundedCornerShape(14.dp))
                        .padding(horizontal = 28.dp, vertical = 18.dp),
                ) {
                    Text(
                        text = "Toque em Preparar no telefone",
                        color = CoresTv.AmareloAviso,
                        fontSize = 28.sp,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center,
                    )
                }
                Spacer(Modifier.height(18.dp))
            } else if (ui.preparando && !ui.tocando) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularProgressIndicator(color = CoresTv.Primaria, modifier = Modifier.width(26.dp).height(26.dp))
                    Text(
                        text = "Preparando áudio no telefone...",
                        color = CoresTv.Primaria,
                        fontSize = 22.sp,
                    )
                }
                Spacer(Modifier.height(18.dp))
            }

            if (!fraseAnterior.isNullOrBlank()) {
                Text(
                    text = fraseAnterior,
                    color = CoresTv.TextoLido.copy(alpha = 0.6f),
                    fontSize = 22.sp,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(16.dp))
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(CoresTv.DestaqueFrase, RoundedCornerShape(16.dp))
                    .padding(horizontal = 28.dp, vertical = 22.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = fraseAtualTexto ?: if (ui.precisaPrepararNoTelefone) {
                        "Aguardando áudio do telefone."
                    } else {
                        "Carregando texto..."
                    },
                    color = CoresTv.Texto,
                    fontSize = 32.sp,
                    lineHeight = 42.sp,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                    maxLines = 5,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (!fraseProxima.isNullOrBlank()) {
                Spacer(Modifier.height(16.dp))
                Text(
                    text = fraseProxima,
                    color = CoresTv.TextoLido.copy(alpha = 0.6f),
                    fontSize = 22.sp,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // Controles inferiores (D-pad)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BotaoTv(
                texto = "Voltar",
                aoClicar = { app.voltarParaBiblioteca() },
            )
            Spacer(Modifier.width(16.dp))
            BotaoTv(
                texto = "Anterior",
                aoClicar = { app.fraseAnterior() },
            )
            Spacer(Modifier.width(16.dp))
            BotaoTv(
                texto = if (ui.pausado || !ui.tocando) "Tocar" else "Pausar",
                aoClicar = { app.alternarTocarPausar() },
                primario = true,
                modifier = Modifier.focusRequester(focoTocar),
            )
            Spacer(Modifier.width(16.dp))
            BotaoTv(
                texto = "Próxima",
                aoClicar = { app.proximaFrase() },
            )
            Spacer(Modifier.width(16.dp))
            BotaoTv(
                texto = "Capítulos",
                aoClicar = { mostrarCapitulos = true },
                habilitado = ui.indiceCapitulos.isNotEmpty(),
            )
        }
    }
}

@Composable
private fun DialogCapitulos(
    ui: UiEstadoTv,
    aoSelecionar: (Int) -> Unit,
    aoFechar: () -> Unit,
) {
    val focoCap = remember { FocusRequester() }
    // A lista abre já no capítulo atual: item fora da tela não existe e não recebe o foco.
    val posicaoAtual = ui.indiceCapitulos.indexOfFirst { it.i == ui.capituloAtual }.coerceAtLeast(0)
    val estadoLista = rememberLazyListState(initialFirstVisibleItemIndex = maxOf(0, posicaoAtual - 2))
    LaunchedEffect(Unit) {
        withFrameNanos { }
        runCatching { focoCap.requestFocus() }
    }

    Dialog(onDismissRequest = aoFechar) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(CoresTv.Superficie, RoundedCornerShape(16.dp))
                .padding(28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Capítulos",
                color = CoresTv.Texto,
                fontSize = 28.sp,
                fontWeight = FontWeight.Bold,
            )
            LazyColumn(
                state = estadoLista,
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.height(320.dp),
            ) {
                itemsIndexed(ui.indiceCapitulos) { _, item ->
                    val atual = item.i == ui.capituloAtual
                    CartaoFocavelTv(
                        aoClicar = { aoSelecionar(item.i) },
                        corFundo = if (atual) CoresTv.DestaqueFrase else CoresTv.Sutil,
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(if (atual) Modifier.focusRequester(focoCap) else Modifier),
                    ) {
                        Text(
                            text = item.titulo.ifBlank { "Capítulo ${item.i + 1}" },
                            color = CoresTv.Texto,
                            fontSize = 20.sp,
                            fontWeight = if (atual) FontWeight.Bold else FontWeight.Normal,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            BotaoTv(
                texto = "Fechar",
                aoClicar = aoFechar,
                modifier = Modifier.align(Alignment.End),
            )
        }
    }
}

private fun traduzirEstado(estado: String): String = when (estado) {
    "importando" -> "Importando"
    "na_fila" -> "Na fila"
    "preparando" -> "Preparando"
    "pausado" -> "Pausado"
    "pronto" -> "Pronto"
    "falhou" -> "Falhou"
    else -> estado
}
