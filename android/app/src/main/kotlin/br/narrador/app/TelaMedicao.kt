package br.narrador.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import br.narrador.nucleo.VOZES_KOKORO
import java.util.Locale

private val OPCOES_THREADS = listOf(1, 2, 4, 6, 8)
private val LOCALE_PT_BR = Locale.forLanguageTag("pt-BR")

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TelaMedicao(
    estado: EstadoTelaMedicao,
    aoEscolherVoz: (String) -> Unit,
    aoEscolherThreads: (Int) -> Unit,
    aoMedir: () -> Unit,
    aoAlternarReproducao: () -> Unit,
    aoVoltar: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.navigationBars)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            IconButton(onClick = aoVoltar) {
                Icon(
                    painter = painterResource(id = R.drawable.ic_voltar),
                    contentDescription = "Voltar para TV",
                )
            }
            Text(
                text = "Medição — Kokoro",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
            )
        }
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = "Voz",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        for (voz in VOZES_KOKORO) {
                            FilterChip(
                                selected = estado.vozSelecionada == voz.id,
                                onClick = { aoEscolherVoz(voz.id) },
                                enabled = !estado.medindo,
                                label = { Text("${voz.nome} (${voz.falanteId})") },
                            )
                        }
                    }

                    Text(
                        text = "Threads",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    val opcoesThreads = (OPCOES_THREADS + estado.threadsSelecionados).distinct().sorted()
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        for (threads in opcoesThreads) {
                            FilterChip(
                                selected = estado.threadsSelecionados == threads,
                                onClick = { aoEscolherThreads(threads) },
                                enabled = !estado.medindo,
                                label = { Text(threads.toString()) },
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Button(
                            onClick = aoMedir,
                            enabled = !estado.medindo,
                            modifier = Modifier.weight(1f),
                        ) {
                            if (estado.medindo) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Medindo...")
                            } else {
                                Text("Medir")
                            }
                        }

                        OutlinedButton(
                            onClick = aoAlternarReproducao,
                            enabled = !estado.medindo && estado.resultado != null,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(if (estado.tocando) "Parar áudio" else "Ouvir resultado")
                        }
                    }

                    if (estado.medindo && estado.progresso.isNotBlank()) {
                        Text(
                            text = estado.progresso,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            if (estado.erro != null) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                    ),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = "Erro na medição",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = estado.erro,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                }
            }

            estado.resultado?.let { r ->
                CartaoResultados(r)
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                ),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "Texto de medição (${MedidorKokoro.FRASES_MEDICAO.size} frases)",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = MedidorKokoro.TEXTO_MEDICAO,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }

@Composable
private fun CartaoResultados(r: ResultadoMedicao) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "Resultados",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )

            LinhaMedida("Carregar modelo", formatarMs(r.tempoCarregarMs))
            LinhaMedida(
                "Geração por seg. de áudio",
                String.format(LOCALE_PT_BR, "%.3f s/s", r.segGeracaoPorSegAudio),
            )
            LinhaMedida(
                "Tempo de geração",
                "${formatarMs(r.tempoGeracaoMs)} (síntese ${formatarMs(r.tempoSinteseMs)}, Opus ${formatarMs(r.tempoCodificacaoMs)})",
            )
            LinhaMedida("Duração do áudio", formatarMs(r.duracaoAudioMs))
            LinhaMedida("Tamanho do Opus", formatarBytes(r.tamanhoOpusBytes, r.duracaoAudioMs))

            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

            LinhaMedida(
                "Temperatura da bateria",
                "${formatarTemp(r.antes.temperaturaBateriaC)} → ${formatarTemp(r.depois.temperaturaBateriaC)}",
            )
            LinhaMedida(
                "Thermal headroom",
                formatarHeadroom(r.antes.thermalHeadroom, r.depois.thermalHeadroom),
            )
            LinhaMedida(
                "Nível de bateria",
                formatarBateria(r.antes.nivelBateriaPct, r.depois.nivelBateriaPct),
            )

            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

            Text(
                text = "Arquivo Opus: ${r.arquivoOpus.absolutePath}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun LinhaMedida(rotulo: String, valor: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = rotulo,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = valor,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
        )
    }
}

private fun formatarMs(ms: Long): String {
    return if (ms >= 1_000L) {
        String.format(LOCALE_PT_BR, "%.2f s", ms / 1000.0)
    } else {
        "$ms ms"
    }
}

private fun formatarBytes(bytes: Long, duracaoMs: Long): String {
    val kb = bytes / 1024.0
    val kbps = if (duracaoMs > 0L) (bytes * 8.0) / duracaoMs.toDouble() else 0.0
    return String.format(LOCALE_PT_BR, "%.1f KB (%d B, %.1f kbps)", kb, bytes, kbps)
}

private fun formatarTemp(tempC: Float?): String =
    if (tempC != null) String.format(LOCALE_PT_BR, "%.1f °C", tempC) else "indisponível"

private fun formatarHeadroom(antes: Float?, depois: Float?): String {
    if (antes == null && depois == null) return "indisponível"
    val a = if (antes != null) String.format(LOCALE_PT_BR, "%.2f", antes) else "n/d"
    val d = if (depois != null) String.format(LOCALE_PT_BR, "%.2f", depois) else "n/d"
    return "$a → $d"
}

private fun formatarBateria(antes: Int?, depois: Int?): String {
    if (antes == null && depois == null) return "indisponível"
    val a = antes?.let { "$it%" } ?: "n/d"
    val d = depois?.let { "$it%" } ?: "n/d"
    return if (a == d) a else "$a → $d"
}
