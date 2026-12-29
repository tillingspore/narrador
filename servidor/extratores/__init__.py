"""Registro de extratores e detecção de formato pelo conteúdo do arquivo."""

from __future__ import annotations

import zipfile
from pathlib import Path

from .comum import comando_disponivel
from .djvu import extrair_djvu
from .epub import extrair_epub
from .fb2 import extrair_fb2
from .imagens import extrair_cbz, extrair_imagem
from .mobi import extrair_mobi
from .modelos import ErroExtracao, LivroExtraido, ProgressoCallback
from .office import extrair_office
from .pdf import extrair_pdf
from .texto_simples import extrair_html, extrair_md, extrair_srt, extrair_txt, extrair_vtt

TODAS_EXTENSOES = (
    ".epub", ".pdf",
    ".mobi", ".azw", ".azw3", ".prc",
    ".docx", ".doc", ".odt", ".rtf",
    ".pptx", ".ppt", ".odp",
    ".fb2", ".fb2.zip",
    ".djvu", ".cbz",
    ".txt", ".md", ".html", ".xhtml", ".srt", ".vtt",
    ".png", ".jpg", ".jpeg", ".webp", ".tif", ".tiff",
)

EXTENSOES_OFFICE = (".docx", ".doc", ".odt", ".rtf", ".pptx", ".ppt", ".odp")
EXTENSOES_OCR = (".png", ".jpg", ".jpeg", ".webp", ".tif", ".tiff", ".cbz")


def listar_formatos() -> dict:
    """Retorna {extensoes:[...], indisponiveis:[{extensao, motivo}]}."""
    extensoes: list[str] = []
    indisponiveis: list[dict[str, str]] = []

    tem_lo = comando_disponivel("libreoffice")
    tem_ocr = comando_disponivel("tesseract")
    tem_djvu = comando_disponivel("djvutxt") or (comando_disponivel("ddjvu") and tem_ocr)

    for ext in TODAS_EXTENSOES:
        if ext in EXTENSOES_OFFICE and not tem_lo:
            indisponiveis.append({"extensao": ext, "motivo": "Requer LibreOffice instalado"})
        elif ext in EXTENSOES_OCR and not tem_ocr:
            indisponiveis.append({"extensao": ext, "motivo": "Requer tesseract instalado para OCR"})
        elif ext == ".djvu" and not tem_djvu:
            indisponiveis.append({"extensao": ext, "motivo": "Requer djvutxt ou ddjvu + tesseract"})
        else:
            extensoes.append(ext)

    return {"extensoes": extensoes, "indisponiveis": indisponiveis}


def _detectar_zip(caminho: Path, ext_sugerida: str) -> str:
    try:
        with zipfile.ZipFile(caminho, "r") as zf:
            nomes = set(zf.namelist())
            nomes_lower = {n.lower() for n in nomes}
            if "meta-inf/container.xml" in nomes_lower:
                return ".epub"
            if "word/document.xml" in nomes_lower:
                return ".docx"
            if "ppt/presentation.xml" in nomes_lower:
                return ".pptx"
            if "mimetype" in nomes_lower:
                try:
                    mime = zf.read("mimetype").decode("ascii", errors="ignore").strip().lower()
                    if "epub" in mime:
                        return ".epub"
                    if "opendocument.text" in mime:
                        return ".odt"
                    if "opendocument.presentation" in mime:
                        return ".odp"
                except Exception:
                    pass
            if any(n.endswith(".fb2") for n in nomes_lower):
                return ".fb2.zip"
            if any(
                n.endswith((".png", ".jpg", ".jpeg", ".webp", ".tif", ".tiff"))
                for n in nomes_lower
            ):
                return ".cbz"
    except zipfile.BadZipFile:
        raise ErroExtracao("O arquivo compactado está corrompido e não pôde ser aberto.")
    return ext_sugerida


def detectar_formato(caminho: Path, nome_original: str = "") -> str:
    """Identifica o formato pelo conteúdo (magic bytes / estrutura) e usa a extensão como pista."""
    nome_lower = (nome_original or caminho.name).lower()
    if nome_lower.endswith(".fb2.zip"):
        ext_sug = ".fb2.zip"
    else:
        ext_sug = Path(nome_lower).suffix

    try:
        with open(caminho, "rb") as f:
            cab = f.read(4096)
    except OSError as exc:
        raise ErroExtracao(f"Não foi possível ler o arquivo enviado: {exc}") from exc

    if not cab:
        raise ErroExtracao("O arquivo enviado está vazio.")

    # PDF
    if cab.startswith(b"%PDF-"):
        return ".pdf"
    # RTF
    if cab.startswith(b"{\\rtf"):
        return ".rtf"
    # DJVU
    if cab.startswith(b"AT&TFORM") and b"DJV" in cab[:20]:
        return ".djvu"
    # Imagens
    if cab.startswith(b"\x89PNG\r\n\x1a\n"):
        return ".png"
    if cab.startswith(b"\xff\xd8\xff"):
        return ".jpg"
    if cab.startswith(b"RIFF") and cab[8:12] == b"WEBP":
        return ".webp"
    if cab.startswith((b"II*\x00", b"MM\x00*")):
        return ".tiff"
    # ZIP-based (EPUB, DOCX, PPTX, ODT, ODP, FB2.ZIP, CBZ)
    if cab.startswith(b"PK\x03\x04"):
        return _detectar_zip(caminho, ext_sug)
    # OLE2 (DOC, PPT)
    if cab.startswith(b"\xd0\xcf\x11\xe0\xa1\xb1\x1a\xe1"):
        return ext_sug if ext_sug in (".doc", ".ppt") else ".doc"
    # MOBI / PRC / AZW / AZW3 (header PalmDOC / BOOKMOBI no offset 60)
    if len(cab) >= 68 and cab[60:68] in (b"BOOKMOBI", b"TEXtREAd"):
        return ext_sug if ext_sug in (".mobi", ".azw", ".azw3", ".prc") else ".mobi"

    # Formatos textuais
    try:
        amostra_txt = cab.decode("utf-8", errors="ignore")
    except Exception:
        amostra_txt = ""
    amostra_low = amostra_txt.lstrip().lower()

    if amostra_low.startswith("webvtt"):
        return ".vtt"
    if "<fictionbook" in amostra_low:
        return ".fb2"
    if amostra_low.startswith("<!doctype html") or "<html" in amostra_low or "<xhtml" in amostra_low:
        return ".xhtml" if ext_sug == ".xhtml" else ".html"
    if "-->" in amostra_txt and ext_sug in (".srt", ".txt", ""):
        import re
        if re.search(r"\d{1,2}:\d{2}:\d{2},\d{3}\s*-->", amostra_txt):
            return ".srt"
    if ext_sug in (".md", ".markdown"):
        return ".md"
    if ext_sug in (".html", ".htm"):
        return ".html"
    if ext_sug == ".xhtml":
        return ".xhtml"
    if ext_sug == ".srt":
        return ".srt"
    if ext_sug == ".vtt":
        return ".vtt"
    if ext_sug == ".fb2":
        return ".fb2"
    if ext_sug in (".mobi", ".azw", ".azw3", ".prc"):
        return ext_sug

    return ext_sug or ".txt"


def extrair_livro(
    caminho: Path,
    nome_original: str,
    titulo_padrao: str,
    progresso: ProgressoCallback | None = None,
) -> tuple[LivroExtraido, str]:
    """Detecta o formato pelo conteúdo e executa o extrator adequado."""
    formato = detectar_formato(caminho, nome_original=nome_original)

    if formato == ".epub":
        return extrair_epub(caminho, titulo_padrao=titulo_padrao, progresso=progresso), formato
    if formato == ".pdf":
        return extrair_pdf(caminho, titulo_padrao=titulo_padrao, progresso=progresso), formato
    if formato in (".mobi", ".azw", ".azw3", ".prc"):
        return extrair_mobi(caminho, titulo_padrao=titulo_padrao, progresso=progresso), formato
    if formato in (".docx", ".doc", ".odt", ".rtf", ".pptx", ".ppt", ".odp"):
        return extrair_office(caminho, titulo_padrao=titulo_padrao, formato=formato, progresso=progresso), formato
    if formato in (".fb2", ".fb2.zip"):
        return extrair_fb2(caminho, titulo_padrao=titulo_padrao, progresso=progresso), formato
    if formato == ".djvu":
        return extrair_djvu(caminho, titulo_padrao=titulo_padrao, progresso=progresso), formato
    if formato == ".cbz":
        return extrair_cbz(caminho, titulo_padrao=titulo_padrao, progresso=progresso), formato
    if formato in (".png", ".jpg", ".jpeg", ".webp", ".tif", ".tiff"):
        return extrair_imagem(caminho, titulo_padrao=titulo_padrao, progresso=progresso), formato
    if formato == ".md":
        return extrair_md(caminho, titulo_padrao=titulo_padrao, progresso=progresso), formato
    if formato in (".html", ".htm", ".xhtml"):
        return extrair_html(caminho, titulo_padrao=titulo_padrao, progresso=progresso), formato
    if formato == ".srt":
        return extrair_srt(caminho, titulo_padrao=titulo_padrao, progresso=progresso), formato
    if formato == ".vtt":
        return extrair_vtt(caminho, titulo_padrao=titulo_padrao, progresso=progresso), formato
    if formato == ".txt":
        return extrair_txt(caminho, titulo_padrao=titulo_padrao, progresso=progresso), formato

    raise ErroExtracao(
        f"Formato não suportado: '{formato}'. Consulte os formatos aceitos em /api/formatos."
    )
