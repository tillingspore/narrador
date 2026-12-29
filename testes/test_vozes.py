"""Testes de síntese local (Piper e Kokoro), cache e concorrência."""

from __future__ import annotations

import threading
from pathlib import Path
from unittest.mock import patch

import numpy as np

from servidor import audio
from servidor.vozes import Sintetizador, listar_vozes


def _validar_opus_nao_silencioso(caminho: Path) -> None:
    assert caminho.exists()
    assert caminho.suffix == ".opus"
    assert audio.eh_ogg(caminho)
    amostras, taxa = audio.ler(caminho)
    assert taxa in audio.TAXAS_OPUS
    assert amostras.size > 0
    assert float(np.max(np.abs(amostras))) > 0.01, "Áudio parece silencioso demais."


def test_listar_vozes_tem_padrao_faber():
    vozes = listar_vozes()
    ids = {v["id"] for v in vozes}
    assert "piper:faber" in ids
    assert "kokoro:pf_dora" in ids
    padroes = [v["id"] for v in vozes if v["padrao"]]
    assert padroes == ["piper:faber"]


def test_piper_sintese_e_cache_hit_miss(tmp_path: Path):
    sint = Sintetizador(tmp_path / "cache")
    texto = "A manhã trouxera silêncio e café fresco."

    arq1, hit1 = sint.obter_audio("livro1", "piper:faber", texto)
    assert not hit1
    _validar_opus_nao_silencioso(arq1)

    arq2, hit2 = sint.obter_audio("livro1", "piper:faber", texto)
    assert hit2
    assert arq2 == arq1


def test_kokoro_sintese_valida_e_nao_silenciosa(tmp_path: Path):
    sint = Sintetizador(tmp_path / "cache")
    texto = "Olá, este é um teste de voz."

    arq, hit = sint.obter_audio("livro2", "kokoro:pf_dora", texto)
    assert not hit
    _validar_opus_nao_silencioso(arq)


def test_frase_so_simbolos_gera_silencio_curto(tmp_path: Path):
    sint = Sintetizador(tmp_path / "cache")
    arq, hit = sint.obter_audio("livro3", "piper:faber", "*** — ... ***")
    assert not hit
    assert arq.exists()
    assert audio.eh_ogg(arq)
    amostras, taxa = audio.ler(arq)
    assert amostras.size > 0 and taxa == audio.TAXA_PADRAO


def test_concorrencia_sintetiza_uma_unica_vez(tmp_path: Path):
    sint = Sintetizador(tmp_path / "cache")
    contagem = {"chamadas": 0}
    lock = threading.Lock()
    original = sint._sintetizar_para_arquivo

    def wrapper(info, texto, destino_tmp):
        with lock:
            contagem["chamadas"] += 1
        return original(info, texto, destino_tmp)

    resultados: list[tuple[Path, bool]] = []
    erros: list[Exception] = []

    def worker():
        try:
            resultados.append(sint.obter_audio("livro_conc", "piper:faber", "Teste simultâneo."))
        except Exception as exc:
            erros.append(exc)

    with patch.object(sint, "_sintetizar_para_arquivo", side_effect=wrapper):
        t1 = threading.Thread(target=worker)
        t2 = threading.Thread(target=worker)
        t1.start()
        t2.start()
        t1.join(timeout=30)
        t2.join(timeout=30)

    assert not erros
    assert len(resultados) == 2
    assert contagem["chamadas"] == 1
    assert sum(1 for _, hit in resultados if hit) == 1
