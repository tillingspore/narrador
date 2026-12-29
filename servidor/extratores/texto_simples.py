"""Extratores para TXT, MD, HTML, XHTML, SRT e VTT."""

from __future__ import annotations

import re
from pathlib import Path

import markdown as md_lib

from ..texto import limpar_linha
from .comum import (
    decodificar_bytes_texto,
    dividir_blocos_em_capitulos,
    eh_titulo_capitulo,
    html_para_blocos,
    juntar_linhas_paragrafo,
)
from .modelos import BlocoExtraido, CapituloExtraido, LivroExtraido, ProgressoCallback

_RE_TIMESTAMP_SRT = re.compile(
    r"^\s*\d{1,2}:\d{2}:\d{2}[,.]\d{3}\s*-->\s*\d{1,2}:\d{2}:\d{2}[,.]\d{3}"
)
_RE_TIMESTAMP_VTT = re.compile(
    r"^\s*(?:\d{1,2}:)?\d{2}:\d{2}\.\d{3}\s*-->\s*(?:\d{1,2}:)?\d{2}:\d{2}\.\d{3}"
)
_RE_TAGS_SUB = re.compile(r"<[^>]+>")


def _eh_indice_de_legenda(linhas: list[str], i: int, eh_vtt: bool) -> bool:
    """Uma linha só de dígitos é índice se a linha seguinte é o tempo da legenda."""
    if i + 1 >= len(linhas):
        return False
    regex = _RE_TIMESTAMP_VTT if eh_vtt else _RE_TIMESTAMP_SRT
    return bool(regex.match(linhas[i + 1].strip()))


def extrair_txt(
    caminho: Path,
    titulo_padrao: str,
    progresso: ProgressoCallback | None = None,
) -> LivroExtraido:
    if progresso:
        progresso("Lendo texto", 0.2)
    texto = decodificar_bytes_texto(caminho.read_bytes())
    paragrafos = juntar_linhas_paragrafo(texto)
    blocos = [
        BlocoExtraido(tipo="titulo" if eh_titulo_capitulo(p) else "paragrafo", texto=p)
        for p in paragrafos
    ]
    capitulos = dividir_blocos_em_capitulos(blocos, titulo_padrao=titulo_padrao)
    if progresso:
        progresso("Organizando capítulos", 0.9)
    return LivroExtraido(titulo=titulo_padrao, capitulos=capitulos)


def extrair_md(
    caminho: Path,
    titulo_padrao: str,
    progresso: ProgressoCallback | None = None,
) -> LivroExtraido:
    if progresso:
        progresso("Lendo Markdown", 0.2)
    texto = decodificar_bytes_texto(caminho.read_bytes())
    html = md_lib.markdown(texto, extensions=["extra", "sane_lists"])
    blocos, _ = html_para_blocos(html)
    capitulos = dividir_blocos_em_capitulos(blocos, titulo_padrao=titulo_padrao)
    if progresso:
        progresso("Organizando capítulos", 0.9)
    return LivroExtraido(titulo=titulo_padrao, capitulos=capitulos)


def extrair_html(
    caminho: Path,
    titulo_padrao: str,
    progresso: ProgressoCallback | None = None,
) -> LivroExtraido:
    if progresso:
        progresso("Lendo HTML", 0.2)
    texto = decodificar_bytes_texto(caminho.read_bytes())
    blocos, titulo_doc = html_para_blocos(texto)
    titulo = titulo_doc or titulo_padrao
    capitulos = dividir_blocos_em_capitulos(blocos, titulo_padrao=titulo)
    if progresso:
        progresso("Organizando capítulos", 0.9)
    return LivroExtraido(titulo=titulo, capitulos=capitulos)


def _extrair_legendas(
    caminho: Path,
    titulo_padrao: str,
    eh_vtt: bool,
    progresso: ProgressoCallback | None = None,
) -> LivroExtraido:
    if progresso:
        progresso("Lendo legendas", 0.2)
    texto = decodificar_bytes_texto(caminho.read_bytes()).replace("\r\n", "\n").replace("\r", "\n")
    linhas_limpas: list[str] = []
    em_cabecalho_vtt = eh_vtt

    linhas = texto.split("\n")
    for i, ln in enumerate(linhas):
        s = ln.strip()
        if not s:
            em_cabecalho_vtt = False
            continue
        if em_cabecalho_vtt:
            if s.upper().startswith(("WEBVTT", "NOTE", "STYLE", "REGION", "KIND:", "LANGUAGE:")):
                continue
        if eh_vtt and _RE_TIMESTAMP_VTT.match(s):
            em_cabecalho_vtt = False
            continue
        if not eh_vtt and _RE_TIMESTAMP_SRT.match(s):
            continue
        if s.isdigit() and _eh_indice_de_legenda(linhas, i, eh_vtt):
            continue
        sem_tags = _RE_TAGS_SUB.sub("", s)
        sem_tags = limpar_linha(sem_tags)
        if sem_tags:
            linhas_limpas.append(sem_tags)

    blocos = [BlocoExtraido(tipo="paragrafo", texto=ln) for ln in linhas_limpas]
    capitulos = dividir_blocos_em_capitulos(blocos, titulo_padrao=titulo_padrao)
    if not capitulos and blocos:
        capitulos = [CapituloExtraido(titulo=titulo_padrao, blocos=blocos)]
    if progresso:
        progresso("Organizando legendas", 0.9)
    return LivroExtraido(titulo=titulo_padrao, capitulos=capitulos)


def extrair_srt(
    caminho: Path,
    titulo_padrao: str,
    progresso: ProgressoCallback | None = None,
) -> LivroExtraido:
    return _extrair_legendas(caminho, titulo_padrao, eh_vtt=False, progresso=progresso)


def extrair_vtt(
    caminho: Path,
    titulo_padrao: str,
    progresso: ProgressoCallback | None = None,
) -> LivroExtraido:
    return _extrair_legendas(caminho, titulo_padrao, eh_vtt=True, progresso=progresso)
