package br.narrador.app

import androidx.core.view.WindowCompat
import androidx.compose.ui.platform.LocalView
import androidx.compose.runtime.DisposableEffect
import android.app.Activity
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import br.narrador.nucleo.EstadoLivro
import br.narrador.nucleo.VOZES_KOKORO

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun TelaLeitor(
    estado: EstadoLeitor,
    aoAlternarTocarPausar: () -> Unit,
    aoIrParaFrase: (Int, Int) -> Unit,
    aoIrParaCapitulo: (Int) -> Unit,
    aoFraseAnterior: () -> Unit,
    aoProximaFrase: () -> Unit,
    aoPreparar: () -> Unit,
    aoPausarGeracao: () -> Unit,
    aoEscolherVoz: (String) -> Unit,
    aoOuvirAmostraVoz: (String) -> Unit,
    aoVoltarBiblioteca: () -> Unit,
    aoLimparMensagens: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val livro = estado.livro
    if (estado.carregando) {
        Column(
            modifier = modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .windowInsetsPadding(WindowInsets.statusBars),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            CircularProgressIndicator()
            Spacer(modifier = Modifier.height(10.dp))
            Text("Abrindo livro...")
        }
        return
    }

    if (livro == null) {
        Column(
            modifier = modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .windowInsetsPadding(WindowInsets.statusBars)
                .padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                modifier = Modifier
                    .size(64.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(id = R.drawable.ic_leitor),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(30.dp),
                )
            }
            Spacer(modifier = Modifier.height(14.dp))
            Text(
                text = "Nenhum livro aberto",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Escolha um livro na biblioteca para ler e ouvir.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(16.dp))
            Button(
                onClick = aoVoltarBiblioteca,
                shape = RoundedCornerShape(999.dp),
            ) {
                Text("Ir para a Biblioteca")
            }
        }
        return
    }

    val capAtual = estado.capituloSelecionado
    val frases = capAtual?.frases.orEmpty()
    val listState = rememberLazyListState()
    var sumarioAberto by remember { mutableStateOf(false) }
    var buscaCapitulo by remember { mutableStateOf("") }
    val corCabecalho = CoresNarrador.AzulMarca

    LaunchedEffect(estado.capituloAtual, estado.fraseAtual) {
        val posNaLista = frases.indexOfFirst { it.indice == estado.fraseAtual }
        if (posNaLista >= 0) {
            listState.animateScrollToItem(posNaLista)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        // Cabeçalho azul do leitor (como em web/index.html)
        IconesClarosNaBarraDeStatus()
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = corCabecalho,
            contentColor = Color.White,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.statusBars)
                    .padding(horizontal = 6.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = aoVoltarBiblioteca) {
                    Icon(
                        painter = painterResource(id = R.drawable.ic_voltar),
                        contentDescription = "Voltar para a biblioteca",
                        tint = Color.White,
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = livro.titulo,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = capAtual?.let {
                            "Cap. ${it.indice + 1}/${estado.capitulos.size} · ${it.titulo}"
                        } ?: "",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.White.copy(alpha = 0.88f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButton(onClick = { sumarioAberto = true }) {
                    Icon(
                        painter = painterResource(id = R.drawable.ic_capitulos),
                        contentDescription = "Sumário de capítulos",
                        tint = Color.White,
                    )
                }
            }
        }

        // Vozes, amostra e preparo
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    for (voz in VOZES_KOKORO) {
                        val selecionada = livro.vozAtiva == voz.id
                        FilterChip(
                            selected = selecionada,
                            onClick = { aoEscolherVoz(voz.id) },
                            label = { Text(voz.nome) },
                        )
                    }

                    val vozAtiva = livro.vozAtiva
                    val carregandoAmostra = estado.amostraVozCarregando == vozAtiva
                    val tocandoAmostra = estado.amostraVozTocando == vozAtiva
                    OutlinedButton(
                        onClick = { aoOuvirAmostraVoz(vozAtiva) },
                        enabled = estado.amostraVozCarregando == null || carregandoAmostra,
                        shape = RoundedCornerShape(999.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.height(36.dp).align(Alignment.CenterVertically),
                    ) {
                        if (carregandoAmostra) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Gerando...", style = MaterialTheme.typography.labelMedium)
                        } else {
                            Icon(
                                painter = painterResource(
                                    id = if (tocandoAmostra) R.drawable.ic_pausar else R.drawable.ic_amostra,
                                ),
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = if (tocandoAmostra) "Parar" else "Amostra",
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                }

                val st = estado.statusGeracao
                if (st != null) {
                    val emAndamento = st.estado == EstadoLivro.PREPARANDO || st.estado == EstadoLivro.NA_FILA
                    val resumoSt = buildString {
                        append(
                            when {
                                estado.aguardandoCarregador -> "Aguardando carregador"
                                st.estado == EstadoLivro.PREPARANDO -> "Preparando · ${st.porcentagem}%"
                                st.estado == EstadoLivro.NA_FILA -> "Na fila · ${st.porcentagem}%"
                                st.estado == EstadoLivro.PRONTO -> "Pronto (100%)"
                                st.estado == EstadoLivro.FALHOU -> "Falhou · ${st.porcentagem}%"
                                else -> "Pausado · ${st.porcentagem}%"
                            },
                        )
                        if (st.pronto && st.estado != EstadoLivro.PRONTO) {
                            append(" · Pronto para tocar")
                        } else if (!st.pronto) {
                            val esp = st.esperaSeg
                            if (esp != null && esp > 0) {
                                append(" · Falta ~${formatarEsperaSeg(esp)}")
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = resumoSt,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        if (emAndamento || estado.aguardandoCarregador) {
                            TextButton(
                                onClick = aoPausarGeracao,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                            ) { Text("Pausar") }
                        } else if (st.estado != EstadoLivro.PRONTO) {
                            TextButton(
                                onClick = aoPreparar,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                            ) { Text("Preparar") }
                        }
                    }

                    LinearProgressIndicator(
                        progress = { (st.porcentagem / 100f).coerceIn(0f, 1f) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(5.dp)
                            .clip(RoundedCornerShape(999.dp)),
                        color = corCabecalho,
                        trackColor = MaterialTheme.colorScheme.surfaceVariant,
                    )

                    // Frases que falharam na geração com opção de tentar novamente
                    if (st.frasesFalhas.isNotEmpty()) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.errorContainer,
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                val qtd = st.frasesFalhas.size
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = if (qtd == 1) {
                                            "1 frase falhou na geração"
                                        } else {
                                            "$qtd frases falharam na geração"
                                        },
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                    )
                                    TextButton(
                                        onClick = aoPreparar,
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    ) {
                                        Text(
                                            text = "Tentar de novo",
                                            color = MaterialTheme.colorScheme.error,
                                            fontWeight = FontWeight.Bold,
                                        )
                                    }
                                }
                                st.frasesFalhas.take(3).forEach { falha ->
                                    val previa = falha.texto.take(70).let {
                                        if (falha.texto.length > 70) "$it…" else it
                                    }
                                    Text(
                                        text = "Cap. ${falha.capitulo + 1}, frase ${falha.frase + 1}: \"$previa\" (${falha.erro})",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                        modifier = Modifier.clickable {
                                            aoIrParaFrase(falha.capitulo, falha.frase)
                                        },
                                    )
                                }
                                if (st.frasesFalhas.size > 3) {
                                    Text(
                                        text = "+${st.frasesFalhas.size - 3} outra(s) frase(s)",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Avisos (erro, pausa pela TV, info)
        val avisoTocador = if (estado.tocador.livroId == livro.id) estado.tocador.mensagem else null
        val bannerErro = estado.mensagemErro
        val bannerInfo = avisoTocador ?: estado.mensagemInfo

        if (bannerErro != null) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 2.dp),
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.errorContainer,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = bannerErro,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = aoLimparMensagens) { Text("OK") }
                }
            }
        } else if (bannerInfo != null) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 2.dp),
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = bannerInfo,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    if (estado.mensagemInfo != null) {
                        TextButton(onClick = aoLimparMensagens) { Text("OK") }
                    }
                }
            }
        }

        // Texto do capítulo com a frase atual destacada
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(horizontal = 12.dp),
            contentPadding = PaddingValues(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(frases, key = { "${estado.capituloAtual}_${it.indice}" }) { frase ->
                val ativa = frase.indice == estado.fraseAtual
                val fundo = if (ativa) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    Color.Transparent
                }
                val corTexto = if (ativa) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onBackground
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Min)
                        .clip(RoundedCornerShape(10.dp))
                        .background(fundo)
                        .clickable { aoIrParaFrase(estado.capituloAtual, frase.indice) },
                ) {
                    if (ativa) {
                        Box(
                            modifier = Modifier
                                .width(4.dp)
                                .fillMaxHeight()
                                .background(MaterialTheme.colorScheme.primary),
                        )
                    }
                    Text(
                        text = frase.texto,
                        style = if (frase.ehTitulo) {
                            MaterialTheme.typography.titleMedium
                        } else {
                            MaterialTheme.typography.bodyLarge.copy(lineHeight = 26.sp)
                        },
                        fontWeight = when {
                            frase.ehTitulo -> FontWeight.Bold
                            ativa -> FontWeight.Medium
                            else -> FontWeight.Normal
                        },
                        color = corTexto,
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 12.dp, vertical = if (frase.ehTitulo) 12.dp else 9.dp),
                    )
                }
            }
        }

        // Barra do tocador (estilo web/index.html)
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = corCabecalho,
            contentColor = Color.White,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (frases.isNotEmpty()) {
                            "Frase ${estado.fraseAtual + 1} / ${frases.size}"
                        } else {
                            "Frase 0 / 0"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.White.copy(alpha = 0.9f),
                    )
                    if (estado.aguardandoEsteLivro) {
                        val esperaTexto = estado.tocador.esperaSeg?.let {
                            if (it > 0) "Preparando (~${formatarEsperaSeg(it)})..."
                            else "Preparando próxima frase..."
                        } ?: "Preparando áudio..."
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(12.dp),
                                strokeWidth = 2.dp,
                                color = Color.White,
                            )
                            Text(
                                text = esperaTexto,
                                style = MaterialTheme.typography.labelSmall,
                                color = Color.White,
                            )
                        }
                    } else if (estado.statusGeracao?.pronto == false) {
                        val esp = estado.statusGeracao.esperaSeg
                        Text(
                            text = if (esp != null && esp > 0) {
                                "Espera estimada: ~${formatarEsperaSeg(esp)}"
                            } else {
                                "Áudio ainda sendo preparado"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White.copy(alpha = 0.85f),
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(
                        onClick = aoFraseAnterior,
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(
                            painter = painterResource(id = R.drawable.ic_anterior),
                            contentDescription = "Frase anterior",
                            tint = Color.White,
                            modifier = Modifier.size(26.dp),
                        )
                    }
                    Spacer(modifier = Modifier.width(20.dp))
                    Button(
                        onClick = aoAlternarTocarPausar,
                        shape = CircleShape,
                        contentPadding = PaddingValues(0.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color.White,
                            contentColor = corCabecalho,
                        ),
                        modifier = Modifier.size(56.dp),
                    ) {
                        Icon(
                            painter = painterResource(
                                id = if (estado.tocandoEsteLivro || estado.aguardandoEsteLivro) {
                                    R.drawable.ic_pausar
                                } else {
                                    R.drawable.ic_tocar
                                },
                            ),
                            contentDescription = when {
                                estado.tocandoEsteLivro -> "Pausar"
                                estado.aguardandoEsteLivro -> "Cancelar espera"
                                else -> "Tocar"
                            },
                            modifier = Modifier.size(26.dp),
                        )
                    }
                    Spacer(modifier = Modifier.width(20.dp))
                    IconButton(
                        onClick = aoProximaFrase,
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(
                            painter = painterResource(id = R.drawable.ic_proxima),
                            contentDescription = "Próxima frase",
                            tint = Color.White,
                            modifier = Modifier.size(26.dp),
                        )
                    }
                }
            }
        }
    }

    if (sumarioAberto) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { sumarioAberto = false },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "Sumário (${estado.capitulos.size})",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )
                OutlinedTextField(
                    value = buscaCapitulo,
                    onValueChange = { buscaCapitulo = it },
                    placeholder = { Text("Buscar capítulo...") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                )
                val filtrados = if (buscaCapitulo.isBlank()) {
                    estado.capitulos
                } else {
                    val termo = buscaCapitulo.trim().lowercase()
                    estado.capitulos.filter {
                        it.titulo.lowercase().contains(termo) ||
                            "${it.indice + 1}".contains(termo)
                    }
                }
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(340.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(filtrados, key = { it.indice }) { cap ->
                        val atual = cap.indice == estado.capituloAtual
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable {
                                    sumarioAberto = false
                                    buscaCapitulo = ""
                                    aoIrParaCapitulo(cap.indice)
                                },
                            color = if (atual) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                Color.Transparent
                            },
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 12.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "${cap.indice + 1}. ${cap.titulo}",
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = if (atual) FontWeight.Bold else FontWeight.Normal,
                                    color = if (atual) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = "${cap.frases.size} fr.",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** O cabeçalho do leitor é azul escuro: os ícones do sistema ficam claros enquanto ele está visível. */
@Composable
private fun IconesClarosNaBarraDeStatus() {
    val view = LocalView.current
    DisposableEffect(view) {
        val controle = (view.context as? Activity)?.window?.let { WindowCompat.getInsetsController(it, view) }
        val anterior = controle?.isAppearanceLightStatusBars
        controle?.isAppearanceLightStatusBars = false
        onDispose {
            if (controle != null && anterior != null) controle.isAppearanceLightStatusBars = anterior
        }
    }
}
