"""Estruturas de dados retornadas pelos extratores de livros."""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import Callable, Literal

TipoBloco = Literal["titulo", "paragrafo"]
ProgressoCallback = Callable[[str, float], None]


class ErroExtracao(Exception):
    """Erro claro e amigável ao usuário durante a extração de um livro."""


@dataclass
class BlocoExtraido:
    tipo: TipoBloco
    texto: str


@dataclass
class CapituloExtraido:
    titulo: str
    blocos: list[BlocoExtraido] = field(default_factory=list)


@dataclass
class LivroExtraido:
    titulo: str
    autor: str = ""
    capitulos: list[CapituloExtraido] = field(default_factory=list)
    capa_bytes: bytes | None = None
    capa_mime: str | None = None
