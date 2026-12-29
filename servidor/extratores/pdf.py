"""Extrator de PDF: texto por página, marcadores, limpeza de cabeçalho/rodapé e OCR."""

from __future__ import annotations

import re
import tempfile
from collections import Counter
from pathlib import Path

from pypdf import PdfReader

from ..texto import limpar_linha
from .comum import (
    comando_disponivel,
    dividir_blocos_em_capitulos,
    eh_titulo_capitulo,
    executar_subprocesso,
    juntar_linhas_paragrafo,
    ocr_imagem,
)
from .modelos import (
    BlocoExtraido,
    CapituloExtraido,
    ErroExtracao,
    LivroExtraido,
    ProgressoCallback,
)

_RE_NUM_PAGINA = re.compile(r"^\s*(?:[-–—]\s*)?(?:p[áa]g\.?\s*)?\d{1,5}(?:\s*/\s*\d{1,5})?(?:\s*[-–—])?\s*$", re.IGNORECASE)


def _limpar_cabecalhos_rodapes(paginas: list[str]) -> list[str]:
    """Remove números de página isolados e linhas repetidas no topo/rodapé."""
    if not paginas:
        return []

    linhas_por_pag: list[list[str]] = [
        [ln.strip() for ln in p.replace("\r\n", "\n").replace("\r", "\n").split("\n")]
        for p in paginas
    ]

    topo_counts: Counter[str] = Counter()
    rodape_counts: Counter[str] = Counter()
    if len(linhas_por_pag) >= 3:
        for lns in linhas_por_pag:
            nao_vazias = [x for x in lns if x]
            if not nao_vazias:
                continue
            topo_counts[nao_vazias[0]] += 1
            if len(nao_vazias) > 1:
                rodape_counts[nao_vazias[-1]] += 1

    limite_rep = max(3, int(len(linhas_por_pag) * 0.6))
    repetidos_topo = {t for t, c in topo_counts.items() if c >= limite_rep and len(t) <= 120}
    repetidos_rodape = {t for t, c in rodape_counts.items() if c >= limite_rep and len(t) <= 120}

    limpas: list[str] = []
    for lns in linhas_por_pag:
        nao_vazias_idx = [i for i, x in enumerate(lns) if x]
        if not nao_vazias_idx:
            limpas.append("")
            continue
        primeiro = nao_vazias_idx[0]
        ultimo = nao_vazias_idx[-1]
        out: list[str] = []
        for i, ln in enumerate(lns):
            if not ln:
                out.append("")
                continue
            if i == primeiro and (ln in repetidos_topo or _RE_NUM_PAGINA.match(ln)):
                continue
            if i == ultimo and (ln in repetidos_rodape or _RE_NUM_PAGINA.match(ln)):
                continue
            out.append(ln)
        limpas.append("\n".join(out))
    return limpas


def _extrair_marcadores(reader: PdfReader) -> list[tuple[str, int]]:
    """Retorna lista ordenada de (titulo, pagina_0_indexed) a partir do outline do PDF."""
    marcadores: list[tuple[str, int]] = []

    def percorrer(items) -> None:
        for item in items:
            if isinstance(item, list):
                percorrer(item)
                continue
            try:
                titulo = limpar_linha(getattr(item, "title", "") or "")
                pag = reader.get_destination_page_number(item)
                if titulo and pag is not None and pag >= 0:
                    marcadores.append((titulo, int(pag)))
            except Exception:
                continue

    try:
        outline = reader.outline
        if outline:
            percorrer(outline)
    except Exception:
        pass

    # Ordena por página e remove duplicatas na mesma página mantendo o primeiro
    marcadores.sort(key=lambda x: x[1])
    dedup: list[tuple[str, int]] = []
    paginas_vistas: set[int] = set()
    for tit, pg in marcadores:
        if pg not in paginas_vistas:
            paginas_vistas.add(pg)
            dedup.append((tit, pg))
    return dedup


def _extrair_texto_pdftotext(caminho: Path) -> list[str] | None:
    if not comando_disponivel("pdftotext"):
        return None
    proc = executar_subprocesso(["pdftotext", "-enc", "UTF-8", str(caminho), "-"])
    if proc.returncode != 0:
        return None
    # pdftotext separa páginas com form feed (\x0c)
    paginas = (proc.stdout or "").split("\x0c")
    # Remove última string vazia gerada pelo \x0c final
    if paginas and not paginas[-1].strip():
        paginas.pop()
    return paginas


def _ocr_pdf(
    caminho: Path,
    num_paginas: int,
    progresso: ProgressoCallback | None = None,
) -> list[str]:
    if not comando_disponivel("pdftoppm"):
        raise ErroExtracao(
            "O PDF não tem camada de texto e o programa 'pdftoppm' não está disponível para OCR."
        )
    resultados: list[str] = []
    with tempfile.TemporaryDirectory(prefix="narrador_pdf_ocr_") as tmp:
        pasta = Path(tmp)
        total = max(1, num_paginas)
        for p in range(1, num_paginas + 1):
            if progresso:
                progresso(
                    f"Reconhecendo texto (OCR) página {p} de {num_paginas}",
                    0.1 + 0.8 * ((p - 1) / total),
                )
            prefixo = pasta / f"pag_{p}"
            proc = executar_subprocesso([
                "pdftoppm",
                "-png",
                "-r", "200",
                "-f", str(p),
                "-l", str(p),
                str(caminho),
                str(prefixo),
            ])
            if proc.returncode != 0:
                resultados.append("")
                continue
            imgs = sorted(pasta.glob(f"pag_{p}*.png"))
            if not imgs:
                resultados.append("")
                continue
            txt = ocr_imagem(imgs[0], lang="por+eng")
            resultados.append(txt)
            # Limpa PNG para economizar espaço
            for img in imgs:
                try:
                    img.unlink()
                except OSError:
                    pass
    return resultados


def extrair_pdf(
    caminho: Path,
    titulo_padrao: str,
    progresso: ProgressoCallback | None = None,
) -> LivroExtraido:
    if progresso:
        progresso("Analisando PDF", 0.05)

    try:
        reader = PdfReader(str(caminho))
    except Exception as exc:
        raise ErroExtracao(f"Não foi possível abrir o PDF (arquivo corrompido ou protegido): {exc}") from exc

    if reader.is_encrypted:
        try:
            ok = reader.decrypt("")
            if not ok:
                raise ErroExtracao("Este PDF está protegido por senha. Remova a senha antes de importar.")
        except ErroExtracao:
            raise
        except Exception as exc:
            raise ErroExtracao("Este PDF está protegido por senha e não pôde ser lido.") from exc

    meta = reader.metadata
    titulo = titulo_padrao
    autor = ""
    if meta:
        if meta.title:
            t = limpar_linha(str(meta.title))
            if t:
                titulo = t
        if meta.author:
            autor = limpar_linha(str(meta.author))

    num_paginas = len(reader.pages)
    if num_paginas == 0:
        raise ErroExtracao("O PDF não contém páginas.")

    marcadores = _extrair_marcadores(reader)

    # 1) Tenta pdftotext primeiro (geralmente preserva acentos e ordem melhor)
    paginas_texto = _extrair_texto_pdftotext(caminho)
    if paginas_texto is None or len(paginas_texto) == 0:
        paginas_texto = []
        for idx, page in enumerate(reader.pages):
            if progresso:
                progresso(f"Lendo página {idx + 1} de {num_paginas}", 0.05 + 0.65 * (idx / num_paginas))
            try:
                paginas_texto.append(page.extract_text() or "")
            except Exception:
                paginas_texto.append("")

    # Verifica se há camada de texto real
    total_chars = sum(len(p.strip()) for p in paginas_texto)
    if total_chars < max(15, num_paginas * 5):
        # Fallback para OCR com progresso em fracao
        paginas_texto = _ocr_pdf(caminho, num_paginas, progresso=progresso)

    if progresso:
        progresso("Limpando cabeçalhos e parágrafos", 0.9)

    paginas_limpas = _limpar_cabecalhos_rodapes(paginas_texto)

    # Se houver marcadores válidos, usa-os para dividir os capítulos
    capitulos: list[CapituloExtraido] = []
    if marcadores:
        # Conteúdo antes do primeiro marcador
        if marcadores[0][1] > 0:
            blocos_pre = _paginas_para_blocos(paginas_limpas[:marcadores[0][1]])
            if blocos_pre:
                capitulos.append(CapituloExtraido(titulo="Início", blocos=blocos_pre))
        for idx, (tit, pg_ini) in enumerate(marcadores):
            pg_fim = marcadores[idx + 1][1] if idx + 1 < len(marcadores) else len(paginas_limpas)
            if pg_ini >= len(paginas_limpas):
                continue
            blocos = _paginas_para_blocos(paginas_limpas[pg_ini:pg_fim])
            if blocos:
                capitulos.append(CapituloExtraido(titulo=tit, blocos=blocos))
    else:
        blocos = _paginas_para_blocos(paginas_limpas)
        capitulos = dividir_blocos_em_capitulos(blocos, titulo_padrao=titulo)

    if progresso:
        progresso("Concluindo PDF", 0.98)

    return LivroExtraido(titulo=titulo, autor=autor, capitulos=capitulos)


def _paginas_para_blocos(paginas: list[str]) -> list[BlocoExtraido]:
    blocos: list[BlocoExtraido] = []
    for pag in paginas:
        for p in juntar_linhas_paragrafo(pag):
            blocos.append(BlocoExtraido(
                tipo="titulo" if eh_titulo_capitulo(p) else "paragrafo",
                texto=p,
            ))
    return blocos
