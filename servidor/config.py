"""Configurações e caminhos do servidor Narrador."""

from __future__ import annotations

import os
from pathlib import Path

from .janela import Config as ConfigJanela

RAIZ_PROJETO = Path(__file__).resolve().parent.parent
DIR_MODELOS = RAIZ_PROJETO / "modelos"
DIR_PIPER = DIR_MODELOS / "piper"
DIR_KOKORO = DIR_MODELOS / "kokoro"
DIR_EMOCAO = DIR_MODELOS / "emocao"
DIR_EXPRESSIVO = RAIZ_PROJETO / "expressivo"
DIR_TESSDATA = DIR_MODELOS / "tessdata"
DIR_WEB = RAIZ_PROJETO / "web"

LIMITE_UPLOAD_BYTES = 500 * 1024 * 1024  # 500 MB
LIMITE_DESCOMPACTADO_BYTES = 2 * 1024 * 1024 * 1024  # 2 GB
LIMITE_TEXTO_CARACTERES = 10_000_000  # 10 milhões de caracteres
TAMANHO_PARTE_SEM_SUMARIO = 15_000  # ~15 mil caracteres
TAMANHO_MAX_FRASE = 350

PRAZO_SUBPROCESSO_SEG = 300
PRAZO_OCR_PAGINA_SEG = 60

PORTA_PADRAO = 8756
HOST_PADRAO = "127.0.0.1"

BLOCO_ALVO_SEG_PADRAO = 900.0  # ~15 minutos por bloco
SALTO_CONFIRMACAO_SEG_PADRAO = 300.0  # 5 minutos para confirmar salto


def obter_dir_dados() -> Path:
    env = os.environ.get("NARRADOR_DADOS")
    if env:
        return Path(env).resolve()
    return (RAIZ_PROJETO / "dados").resolve()


def _env_int(nome: str, padrao: int) -> int:
    bruto = os.environ.get(nome)
    if bruto is None or not bruto.strip():
        return padrao
    return int(bruto.strip())


def _env_float(nome: str, padrao: float) -> float:
    bruto = os.environ.get(nome)
    if bruto is None or not bruto.strip():
        return padrao
    return float(bruto.strip())


def obter_config_janela() -> ConfigJanela:
    """Lê os limites da janela a partir das variáveis de ambiente, usando o padrão da seção 6."""
    padrao = ConfigJanela()
    limite_env = os.environ.get("NARRADOR_JANELA_LIMITE_BYTES")
    teto_env = os.environ.get("NARRADOR_JANELA_TETO_BYTES")

    limite = int(limite_env.strip()) if (limite_env and limite_env.strip()) else padrao.limite
    if teto_env and teto_env.strip():
        teto = int(teto_env.strip())
    elif limite_env and limite_env.strip():
        teto = max(limite, int(round(limite * 1.5)))
    else:
        teto = padrao.teto

    return ConfigJanela(
        limite=limite,
        teto=teto,
        minimo_segundos=_env_float("NARRADOR_JANELA_MINIMO_SEG", float(padrao.minimo_segundos)),
        capitulos_atras=_env_int("NARRADOR_JANELA_CAPITULOS_ATRAS", padrao.capitulos_atras),
        blocos_ouvidos_minimos=_env_int(
            "NARRADOR_JANELA_BLOCOS_OUVIDOS_MINIMOS", padrao.blocos_ouvidos_minimos
        ),
    )


def obter_alvo_bloco_seg() -> float:
    return _env_float("NARRADOR_BLOCO_ALVO_SEG", BLOCO_ALVO_SEG_PADRAO)


def obter_tempo_confirmacao_salto_seg() -> float:
    return _env_float("NARRADOR_SALTO_CONFIRMACAO_SEG", SALTO_CONFIRMACAO_SEG_PADRAO)
