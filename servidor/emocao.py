"""Decide, pela escrita, quanta emoção e quanta pausa cada frase pede."""

from __future__ import annotations

import re

EMOCAO_MAXIMA = 0.85  # acima disso as palavras começam a sair emboladas

_DIALOGO = re.compile(r'^\s*[—–"“«-]')
_INTENSO = re.compile(
    r"\b(grit\w*|berr\w*|exclam\w*|chor\w*|solu[çc]\w*|l[áa]grima\w*|desesper\w*|p[âa]nico|terror\w*|"
    r"horror\w*|pavor\w*|medo|raiva|f[úu]ria|furios\w*|[óo]dio|morr\w*|morte|sangue|socorro|"
    r"corr[ae]m?|paix[ãa]o|apaixon\w*|gargalh\w*|al[ée]gri\w*|felicidade)\b",
    re.IGNORECASE,
)


def interpretar(texto: str) -> tuple[float, float]:
    """Devolve (emoção de 0.5 a 0.85, pausa em segundos depois da frase)."""
    t = texto.strip().rstrip("\"”»'’)")
    emocao, pausa = 0.5, 0.22
    if _DIALOGO.match(texto):
        emocao += 0.1
    if "!" in texto:
        emocao += 0.25
    elif "?" in texto:
        emocao += 0.1
    if "..." in texto or "…" in texto:
        emocao += 0.1
    if _INTENSO.search(texto):
        emocao += 0.1
    if t.endswith(("...", "…")):
        pausa = 0.55
    elif t.endswith(("!", "?")):
        pausa = 0.32
    elif t.endswith((",", ";", ":")):
        pausa = 0.1
    return round(min(EMOCAO_MAXIMA, emocao), 2), pausa
