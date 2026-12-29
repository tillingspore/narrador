package br.narrador.nucleo

import kotlin.math.ceil

/** Reserva fixa padrão (em segundos) quando o gerador é ao menos tão rápido quanto o tempo real (`v >= 1`). */
const val RESERVA_MINIMA_RAPIDA_SEG: Double = 30.0

/**
 * Resultado do cálculo puro de prontidão para tocar enquanto o gerador trabalha.
 *
 * @property podeTocar `true` se já há áudio contíguo suficiente a partir da posição atual para tocar sem engasgar.
 * @property esperaSeg Estimativa em segundos de relógio até poder tocar (`0` se [podeTocar], `null` se ainda sem medida de velocidade).
 * @property alvoSeg Reserva de áudio em segundos necessária a partir da posição atual.
 */
data class ReservaReproducao(
    val podeTocar: Boolean,
    val esperaSeg: Int?,
    val alvoSeg: Double,
)

/**
 * Função pura que decide se já é possível começar a ouvir da posição atual antes da geração terminar.
 *
 * Não altera a regra da janela (`planejarJanela`).
 *
 * Regras:
 * - Se não falta nada por gerar (`R <= 0`), está pronto (`esperaSeg = 0`).
 * - Se falta gerar e ainda não há velocidade medida (`v == null` ou `v <= 0`), não está pronto (`esperaSeg = null`).
 * - Se `v >= 1` (gera ao menos em tempo real), basta reserva fixa de [reservaMinimaRapidaSeg] segundos
 *   (ou tudo o que falta, se `A + R` for menor).
 * - Se `0 < v < 1` (gera mais devagar que a reprodução), exige `A >= R * (1/v - 1)` e devolve a espera
 *   estimada em segundos de relógio `ceil(R * (1/v - 1) - A)`.
 *
 * @param segundosProntosContiguos `A`: segundos prontos contíguos a partir da posição atual.
 * @param segundosRestantesGerar `R`: segundos estimados ainda por gerar (limitado à janela no modo janela).
 * @param velocidadeAudioPorSeg `v`: segundos de áudio gerados por segundo de relógio, ou `null` se sem medida.
 * @param reservaMinimaRapidaSeg Reserva fixa exigida quando `v >= 1` (padrão: `30.0` s).
 */
fun calcularReservaReproducao(
    segundosProntosContiguos: Double,
    segundosRestantesGerar: Double,
    velocidadeAudioPorSeg: Double?,
    reservaMinimaRapidaSeg: Double = RESERVA_MINIMA_RAPIDA_SEG,
): ReservaReproducao {
    require(segundosProntosContiguos >= 0.0 && segundosProntosContiguos.isFinite()) {
        "segundosProntosContiguos deve ser finito e >= 0"
    }
    require(segundosRestantesGerar >= 0.0 && segundosRestantesGerar.isFinite()) {
        "segundosRestantesGerar deve ser finito e >= 0"
    }
    require(reservaMinimaRapidaSeg >= 0.0 && reservaMinimaRapidaSeg.isFinite()) {
        "reservaMinimaRapidaSeg deve ser finito e >= 0"
    }

    if (segundosRestantesGerar <= 0.0) {
        return ReservaReproducao(podeTocar = true, esperaSeg = 0, alvoSeg = 0.0)
    }

    if (velocidadeAudioPorSeg == null || velocidadeAudioPorSeg <= 0.0 || !velocidadeAudioPorSeg.isFinite()) {
        return ReservaReproducao(podeTocar = false, esperaSeg = null, alvoSeg = 0.0)
    }

    if (velocidadeAudioPorSeg >= 1.0) {
        val total = segundosProntosContiguos + segundosRestantesGerar
        val alvo = minOf(reservaMinimaRapidaSeg, total)
        val faltaAudio = alvo - segundosProntosContiguos
        return if (segundosProntosContiguos > 0.0 && faltaAudio <= 1e-6) {
            ReservaReproducao(podeTocar = true, esperaSeg = 0, alvoSeg = alvo)
        } else {
            val espera = ceil(maxOf(0.0, faltaAudio) / velocidadeAudioPorSeg).toInt().coerceAtLeast(1)
            ReservaReproducao(podeTocar = false, esperaSeg = espera, alvoSeg = alvo)
        }
    }

    // 0 < v < 1: A' + R' >= R'/v  <=>  A >= R * (1/v - 1); espera em tempo de relógio t = R*(1/v - 1) - A.
    val alvo = segundosRestantesGerar * (1.0 / velocidadeAudioPorSeg - 1.0)
    val esperaReal = alvo - segundosProntosContiguos
    return if (segundosProntosContiguos > 0.0 && esperaReal <= 1e-6) {
        ReservaReproducao(podeTocar = true, esperaSeg = 0, alvoSeg = alvo)
    } else {
        val espera = ceil(maxOf(0.0, esperaReal)).toInt().coerceAtLeast(1)
        ReservaReproducao(podeTocar = false, esperaSeg = espera, alvoSeg = alvo)
    }
}
