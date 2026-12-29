package br.narrador.app

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import kotlin.math.abs

/** Cores extras do protótipo `web/estilo.css` e `web/biblioteca.js`. */
object CoresNarrador {
    val AzulMarca = Color(0xFF2B3FF2)
    val TintaBase = Color(0xFF14122B)
    val Branco = Color(0xFFFFFFFF)

    val FundoClaro = Color(0xFFF2F3FA)
    val SuperficieClara = Color(0xFFFFFFFF)
    val SutilClaro = Color(0xFFE6E8F4)
    val TextoLidoClaro = Color(0xFF4F4D66)
    val TextoDiscretoClaro = Color(0xFF4D4B63)
    val DestaqueFraseClaro = Color(0xFFDDE1FF)
    val PerigoClaro = Color(0xFFB91C1C)

    val FundoEscuro = Color(0xFF100F1F)
    val SuperficieEscura = Color(0xFF18162E)
    val SutilEscuro = Color(0xFF221F3D)
    val TextoClaro = Color(0xFFF2F3FA)
    val TextoLidoEscuro = Color(0xFFABA9C0)
    val TextoDiscretoEscuro = Color(0xFFB4B2CA)
    val DestaqueFraseEscuro = Color(0xFF26224C)
    val PerigoEscuro = Color(0xFFFF7B7B)

    val VerdePronto = Color(0xFF00805F)
    val AmareloAviso = Color(0xFFFFC21A)

    /** Paleta de livros idêntica à `CORES_LIVRO` em `web/biblioteca.js`. */
    val PaletaLivros: List<Color> = listOf(
        Color(0xFF2B3FF2), // azul
        Color(0xFFFF5A4F), // coral
        Color(0xFF00805F), // verde
        Color(0xFFFFC21A), // amarelo
        Color(0xFFD6247F), // magenta
        Color(0xFF087682), // turquesa
        Color(0xFF7A3FF2), // violeta
        Color(0xFFFF7A1A), // laranja
    )

    fun corDoLivro(id: String): Color =
        PaletaLivros[abs(id.hashCode()) % PaletaLivros.size]
}

private val EsquemaClaro = lightColorScheme(
    primary = CoresNarrador.AzulMarca,
    onPrimary = CoresNarrador.Branco,
    primaryContainer = CoresNarrador.DestaqueFraseClaro,
    onPrimaryContainer = CoresNarrador.TintaBase,
    secondary = CoresNarrador.TintaBase,
    onSecondary = CoresNarrador.Branco,
    secondaryContainer = CoresNarrador.SutilClaro,
    onSecondaryContainer = CoresNarrador.TintaBase,
    background = CoresNarrador.FundoClaro,
    onBackground = CoresNarrador.TintaBase,
    surface = CoresNarrador.SuperficieClara,
    onSurface = CoresNarrador.TintaBase,
    surfaceVariant = CoresNarrador.SutilClaro,
    onSurfaceVariant = CoresNarrador.TextoDiscretoClaro,
    outline = Color(0x4714122B),
    outlineVariant = Color(0x2414122B),
    error = CoresNarrador.PerigoClaro,
    onError = CoresNarrador.Branco,
    errorContainer = Color(0xFFFEE2E2),
    onErrorContainer = Color(0xFF7F1D1D),
)

private val EsquemaEscuro = darkColorScheme(
    primary = Color(0xFF7B8BFF),
    onPrimary = CoresNarrador.FundoEscuro,
    primaryContainer = CoresNarrador.DestaqueFraseEscuro,
    onPrimaryContainer = CoresNarrador.TextoClaro,
    secondary = CoresNarrador.TextoClaro,
    onSecondary = CoresNarrador.FundoEscuro,
    secondaryContainer = CoresNarrador.SutilEscuro,
    onSecondaryContainer = CoresNarrador.TextoClaro,
    background = CoresNarrador.FundoEscuro,
    onBackground = CoresNarrador.TextoClaro,
    surface = CoresNarrador.SuperficieEscura,
    onSurface = CoresNarrador.TextoClaro,
    surfaceVariant = CoresNarrador.SutilEscuro,
    onSurfaceVariant = CoresNarrador.TextoDiscretoEscuro,
    outline = Color(0x52F2F3FA),
    outlineVariant = Color(0x29F2F3FA),
    error = CoresNarrador.PerigoEscuro,
    onError = CoresNarrador.FundoEscuro,
    errorContainer = Color(0xFF4A1822),
    onErrorContainer = Color(0xFFFFD6D6),
)

@Composable
fun TemaNarrador(
    temaEscuro: Boolean = isSystemInDarkTheme(),
    conteudo: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (temaEscuro) EsquemaEscuro else EsquemaClaro,
        content = conteudo,
    )
}
