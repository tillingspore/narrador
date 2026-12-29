"""Legendas com fala só de dígitos (correção F2)."""

from __future__ import annotations

from pathlib import Path

from servidor.extratores import extrair_livro


def _textos(livro) -> list[str]:
    return [b.texto for cap in livro.capitulos for b in cap.blocos]


def test_srt_fala_so_de_digitos_preservada(tmp_path: Path):
    srt = tmp_path / "numeros.srt"
    srt.write_text(
        "1\n00:00:01,000 --> 00:00:02,000\n1984\n\n"
        "2\n00:00:03,000 --> 00:00:04,000\n42\n\n"
        "3\n00:00:05,000 --> 00:00:06,000\nFim.\n",
        encoding="utf-8",
    )
    livro, _ = extrair_livro(srt, srt.name, "SRT")
    assert _textos(livro) == ["1984", "42", "Fim."]


def test_vtt_fala_so_de_digitos_preservada(tmp_path: Path):
    vtt = tmp_path / "numeros.vtt"
    vtt.write_text(
        "WEBVTT\n\n"
        "1\n00:00:01.000 --> 00:00:02.000\n1984\n\n"
        "00:00:03.000 --> 00:00:04.000\n42\n",
        encoding="utf-8",
    )
    livro, _ = extrair_livro(vtt, vtt.name, "VTT")
    assert _textos(livro) == ["1984", "42"]
