package br.narrador.tv

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs

/** Paleta da TV alinhada ao `CoresNarrador` do app do telefone (`TemaNarrador.kt`). */
object CoresTv {
    val AzulMarca = Color(0xFF2B3FF2)
    val Primaria = Color(0xFF7B8BFF)
    val Fundo = Color(0xFF100F1F)
    val Superficie = Color(0xFF18162E)
    val Sutil = Color(0xFF221F3D)
    val Texto = Color(0xFFF2F3FA)
    val TextoLido = Color(0xFFABA9C0)
    val TextoDiscreto = Color(0xFFB4B2CA)
    val DestaqueFrase = Color(0xFF26224C)
    val Perigo = Color(0xFFFF7B7B)
    val VerdePronto = Color(0xFF00805F)
    val AmareloAviso = Color(0xFFFFC21A)
    val FocoBorda = Color(0xFF9EA9FF)

    private val PaletaLivros = listOf(
        Color(0xFF2B3FF2),
        Color(0xFFFF5A4F),
        Color(0xFF00805F),
        Color(0xFFFFC21A),
        Color(0xFFD6247F),
        Color(0xFF087682),
        Color(0xFF7A3FF2),
        Color(0xFFFF7A1A),
    )

    fun corDoLivro(id: String): Color =
        PaletaLivros[abs(id.hashCode()) % PaletaLivros.size]
}

private val EsquemaTv = darkColorScheme(
    primary = CoresTv.Primaria,
    onPrimary = CoresTv.Fundo,
    primaryContainer = CoresTv.DestaqueFrase,
    onPrimaryContainer = CoresTv.Texto,
    secondary = CoresTv.Texto,
    onSecondary = CoresTv.Fundo,
    secondaryContainer = CoresTv.Sutil,
    onSecondaryContainer = CoresTv.Texto,
    background = CoresTv.Fundo,
    onBackground = CoresTv.Texto,
    surface = CoresTv.Superficie,
    onSurface = CoresTv.Texto,
    surfaceVariant = CoresTv.Sutil,
    onSurfaceVariant = CoresTv.TextoDiscreto,
    error = CoresTv.Perigo,
    onError = CoresTv.Fundo,
)

@Composable
fun TemaTv(conteudo: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = EsquemaTv,
        content = conteudo,
    )
}

/** Cartão/superfície com destaque visível de foco para controle remoto (D-pad). */
@Composable
fun CartaoFocavelTv(
    aoClicar: () -> Unit,
    modifier: Modifier = Modifier,
    corFundo: Color = CoresTv.Superficie,
    corFundoFocado: Color = CoresTv.DestaqueFrase,
    padding: PaddingValues = PaddingValues(horizontal = 24.dp, vertical = 18.dp),
    conteudo: @Composable BoxScope.(focado: Boolean) -> Unit,
) {
    var focado by remember { mutableStateOf(false) }
    val forma = RoundedCornerShape(14.dp)
    val borda = if (focado) {
        BorderStroke(3.dp, CoresTv.FocoBorda)
    } else {
        BorderStroke(1.dp, Color(0x33FFFFFF))
    }

    Box(
        modifier = modifier
            .clip(forma)
            .background(if (focado) corFundoFocado else corFundo, forma)
            .border(borda, forma)
            .onFocusChanged { focado = it.isFocused }
            .clickable(onClick = aoClicar)
            .padding(padding),
    ) {
        conteudo(focado)
    }
}

/** Botão simples de TV com foco claro para D-pad. */
@Composable
fun BotaoTv(
    texto: String,
    aoClicar: () -> Unit,
    modifier: Modifier = Modifier,
    primario: Boolean = false,
    habilitado: Boolean = true,
) {
    var focado by remember { mutableStateOf(false) }
    val forma = RoundedCornerShape(12.dp)
    val corFundo = when {
        !habilitado -> CoresTv.Sutil.copy(alpha = 0.5f)
        primario && focado -> CoresTv.Primaria
        primario -> CoresTv.AzulMarca
        focado -> CoresTv.DestaqueFrase
        else -> CoresTv.Sutil
    }
    val corTexto = when {
        !habilitado -> CoresTv.TextoDiscreto
        primario && focado -> CoresTv.Fundo
        else -> CoresTv.Texto
    }
    val borda = if (focado) {
        BorderStroke(3.dp, Color.White)
    } else {
        BorderStroke(1.dp, Color(0x33FFFFFF))
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .clip(forma)
            .background(corFundo, forma)
            .border(borda, forma)
            .onFocusChanged { focado = it.isFocused }
            .clickable(enabled = habilitado, onClick = aoClicar)
            .padding(horizontal = 24.dp, vertical = 14.dp),
    ) {
        Text(
            text = texto,
            color = corTexto,
            fontSize = 20.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}
