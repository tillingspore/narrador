"""Extrator de livros DJVU (texto embutido via djvutxt ou OCR via ddjvu+tesseract)."""

from __future__ import annotations

import re
import tempfile
from pathlib import Path

from .comum import (
    comando_disponivel,
    dividir_blocos_em_capitulos,
    eh_titulo_capitulo,
    executar_subprocesso,
    juntar_linhas_paragrafo,
    ocr_imagem,
)
from .modelos import BlocoExtraido, ErroExtracao, LivroExtraido, ProgressoCallback


def _contar_paginas_djvu(caminho: Path) -> int:
    if not comando_disponivel("djvudump"):
        return 0
    proc = executar_subprocesso(["djvudump", str(caminho)], prazo=30)
    if proc.returncode != 0:
        return 0
    m = re.search(r"(\d+)\s+page", proc.stdout or "", re.IGNORECASE)
    return int(m.group(1)) if m else 0


def extrair_djvu(
    caminho: Path,
    titulo_padrao: str,
    progresso: ProgressoCallback | None = None,
) -> LivroExtraido:
    if progresso:
        progresso("Lendo arquivo DJVU", 0.1)

    texto_paginas: list[str] = []
    if comando_disponivel("djvutxt"):
        proc = executar_subprocesso(["djvutxt", str(caminho)], prazo=120)
        if proc.returncode == 0 and proc.stdout:
            paginas = proc.stdout.split("\x0c")
            texto_paginas = [p for p in paginas if p.strip()]

    total_chars = sum(len(p.strip()) for p in texto_paginas)
    if total_chars < 15:
        # Fallback para OCR página a página
        if not comando_disponivel("ddjvu"):
            raise ErroExtracao(
                "Este DJVU não tem texto embutido e o programa 'ddjvu' não está instalado para OCR."
            )
        num_paginas = _contar_paginas_djvu(caminho) or 1
        texto_paginas = []
        with tempfile.TemporaryDirectory(prefix="narrador_djvu_") as tmp:
            pasta = Path(tmp)
            for p in range(1, num_paginas + 1):
                if progresso:
                    progresso(
                        f"Reconhecendo texto DJVU página {p} de {num_paginas}",
                        0.15 + 0.75 * ((p - 1) / num_paginas),
                    )
                tif = pasta / f"pag_{p}.tif"
                proc = executar_subprocesso([
                    "ddjvu",
                    "-format=tiff",
                    f"-page={p}",
                    str(caminho),
                    str(tif),
                ], prazo=60)
                if proc.returncode != 0 or not tif.exists():
                    continue
                texto_paginas.append(ocr_imagem(tif, lang="por+eng"))
                try:
                    tif.unlink()
                except OSError:
                    pass

    blocos: list[BlocoExtraido] = []
    for pag in texto_paginas:
        for p in juntar_linhas_paragrafo(pag):
            blocos.append(BlocoExtraido(
                tipo="titulo" if eh_titulo_capitulo(p) else "paragrafo",
                texto=p,
            ))

    capitulos = dividir_blocos_em_capitulos(blocos, titulo_padrao=titulo_padrao)
    if progresso:
        progresso("Concluindo DJVU", 0.95)
    return LivroExtraido(titulo=titulo_padrao, capitulos=capitulos)
