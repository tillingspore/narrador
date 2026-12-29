"""Testes de extração para todos os formatos suportados."""

from __future__ import annotations

import unicodedata
import zipfile
from pathlib import Path

import pytest

from servidor.extratores import detectar_formato, extrair_livro
from .conftest import (
    MARCADORES,
    conferir_ordem_marcadores,
    converter_libreoffice,
    gerar_epub_teste,
    gerar_fb2_teste,
    gerar_imagem_texto,
)

AMOSTRAS_DIR = Path(__file__).parent / "amostras"


def _texto_extraido(livro) -> str:
    return " ".join(b.texto for cap in livro.capitulos for b in cap.blocos)


def _norm_ocr(texto: str) -> str:
    nfd = unicodedata.normalize("NFD", texto.lower())
    sem = "".join(ch for ch in nfd if unicodedata.category(ch) != "Mn")
    return " ".join(sem.split())


def _conferir_ocr_marcadores(texto: str) -> None:
    norm = _norm_ocr(texto)
    pos = -1
    for m in MARCADORES:
        # Confere palavras-chave em ordem tolerando pequenas falhas de OCR
        alvo = _norm_ocr(m).replace(".", "")
        palavras = [p for p in alvo.split() if len(p) >= 5]
        encontrado = -1
        for p in palavras:
            idx = norm.find(p, max(0, pos))
            if idx != -1:
                encontrado = idx
                break
        assert encontrado != -1, f"Marcador OCR não encontrado: {m!r}\nTexto OCR: {texto!r}"
        assert encontrado >= pos
        pos = encontrado


def test_epub_gerado_com_capa_e_metadados(tmp_path: Path):
    arq = gerar_epub_teste(tmp_path / "teste.epub")
    livro, fmt = extrair_livro(arq, "teste.epub", "Fallback")
    assert fmt == ".epub"
    assert livro.titulo == "Livro de Teste EPUB"
    assert livro.autor == "Autora Fictícia"
    assert livro.capa_bytes is not None
    assert len(livro.capitulos) == 3
    assert [c.titulo for c in livro.capitulos] == [
        "Primeiro Capítulo",
        "Segundo Capítulo",
        "Terceiro Capítulo",
    ]
    conferir_ordem_marcadores(_texto_extraido(livro))


def test_epub_com_extensao_errada_detecta_por_conteudo(tmp_path: Path):
    arq = gerar_epub_teste(tmp_path / "disfarcado.txt")
    assert detectar_formato(arq, "disfarcado.txt") == ".epub"
    livro, fmt = extrair_livro(arq, "disfarcado.txt", "Fallback")
    assert fmt == ".epub"
    conferir_ordem_marcadores(_texto_extraido(livro))


@pytest.mark.parametrize("encoding", ["utf-8", "utf-16", "cp1252"])
def test_txt_encodings(tmp_path: Path, encoding: str):
    arq = tmp_path / f"livro_{encoding}.txt"
    conteudo = "\n\n".join(
        f"Capítulo {i}\n\n{m}" for i, m in enumerate(MARCADORES, start=1)
    )
    arq.write_bytes(conteudo.encode(encoding))
    livro, fmt = extrair_livro(arq, arq.name, "TXT Teste")
    assert fmt == ".txt"
    assert len(livro.capitulos) == 3
    conferir_ordem_marcadores(_texto_extraido(livro))


def test_txt_sem_sumario_divide_por_tamanho(tmp_path: Path):
    arq = tmp_path / "longo.txt"
    paragrafo = "Este parágrafo longo serve para testar a divisão automática em partes menores. " * 6
    conteudo = "\n\n".join([paragrafo] * 60)
    arq.write_text(conteudo, encoding="utf-8")
    livro, _ = extrair_livro(arq, arq.name, "Longo")
    assert len(livro.capitulos) >= 2


def test_md_html_xhtml_srt_vtt(tmp_path: Path):
    # MD
    md = tmp_path / "livro.md"
    md.write_text(
        "\n\n".join(f"# Capítulo {i}\n\n{m}" for i, m in enumerate(MARCADORES, start=1)),
        encoding="utf-8",
    )
    livro_md, _ = extrair_livro(md, md.name, "MD")
    assert len(livro_md.capitulos) == 3
    conferir_ordem_marcadores(_texto_extraido(livro_md))

    # HTML / XHTML
    html_txt = "<!doctype html><html><head><title>Meu HTML</title></head><body>"
    for i, m in enumerate(MARCADORES, start=1):
        html_txt += f"<h1>Capítulo {i}</h1><p>{m}</p>"
    html_txt += "</body></html>"
    for ext in (".html", ".xhtml"):
        arq = tmp_path / f"livro{ext}"
        arq.write_text(html_txt, encoding="utf-8")
        livro_h, fmt = extrair_livro(arq, arq.name, "HTML")
        assert fmt == ext
        assert livro_h.titulo == "Meu HTML"
        conferir_ordem_marcadores(_texto_extraido(livro_h))

    # SRT
    srt = tmp_path / "legenda.srt"
    srt.write_text(
        f"1\n00:00:01,000 --> 00:00:03,000\n{MARCADORES[0]}\n\n"
        f"2\n00:00:04,000 --> 00:00:06,000\n{MARCADORES[1]}\n\n"
        f"3\n00:00:07,000 --> 00:00:09,000\n{MARCADORES[2]}\n",
        encoding="utf-8",
    )
    livro_srt, _ = extrair_livro(srt, srt.name, "SRT")
    conferir_ordem_marcadores(_texto_extraido(livro_srt))

    # VTT
    vtt = tmp_path / "legenda.vtt"
    vtt.write_text(
        f"WEBVTT\n\n"
        f"00:00:01.000 --> 00:00:03.000\n{MARCADORES[0]}\n\n"
        f"00:00:04.000 --> 00:00:06.000\n{MARCADORES[1]}\n\n"
        f"00:00:07.000 --> 00:00:09.000\n{MARCADORES[2]}\n",
        encoding="utf-8",
    )
    livro_vtt, _ = extrair_livro(vtt, vtt.name, "VTT")
    conferir_ordem_marcadores(_texto_extraido(livro_vtt))


def test_fb2_e_fb2_zip(tmp_path: Path):
    fb2 = gerar_fb2_teste(tmp_path / "livro.fb2")
    livro, fmt = extrair_livro(fb2, fb2.name, "FB2")
    assert fmt == ".fb2"
    assert livro.titulo == "Livro Teste FB2"
    assert livro.autor == "João Silva"
    assert len(livro.capitulos) == 3
    conferir_ordem_marcadores(_texto_extraido(livro))

    fb2_zip = tmp_path / "livro.fb2.zip"
    with zipfile.ZipFile(fb2_zip, "w") as zf:
        zf.write(fb2, arcname="livro.fb2")
    livro_z, fmt_z = extrair_livro(fb2_zip, fb2_zip.name, "FB2Z")
    assert fmt_z == ".fb2.zip"
    conferir_ordem_marcadores(_texto_extraido(livro_z))


def test_office_e_pdf_via_libreoffice(tmp_path: Path):
    html = tmp_path / "origem.html"
    corpo = "<!doctype html><html><head><meta charset='utf-8'></head><body>"
    for i, m in enumerate(MARCADORES, start=1):
        corpo += f"<h1>Capítulo {i}</h1><p>{m}</p>"
    corpo += "</body></html>"
    html.write_text(corpo, encoding="utf-8")

    # Converte HTML -> ODT primeiro (LibreOffice não converte HTML -> DOCX diretamente)
    odt = converter_libreoffice(html, "odt", tmp_path)
    livro_odt, fmt_odt = extrair_livro(odt, odt.name, "Teste odt")
    assert fmt_odt == ".odt"
    conferir_ordem_marcadores(_texto_extraido(livro_odt))

    for ext in ("docx", "doc", "rtf", "pdf"):
        arq = converter_libreoffice(odt, ext, tmp_path)
        livro, fmt = extrair_livro(arq, arq.name, f"Teste {ext}")
        assert fmt == f".{ext}"
        conferir_ordem_marcadores(_texto_extraido(livro))


def test_imagens_ocr_e_cbz(tmp_path: Path):
    linhas = list(MARCADORES)
    # PNG
    png = gerar_imagem_texto(tmp_path / "pagina.png", linhas, formato="PNG")
    livro_png, fmt_png = extrair_livro(png, png.name, "PNG")
    assert fmt_png == ".png"
    _conferir_ocr_marcadores(_texto_extraido(livro_png))

    # JPG
    jpg = gerar_imagem_texto(tmp_path / "pagina.jpg", linhas, formato="JPEG")
    livro_jpg, fmt_jpg = extrair_livro(jpg, jpg.name, "JPG")
    assert fmt_jpg == ".jpg"
    _conferir_ocr_marcadores(_texto_extraido(livro_jpg))

    # WEBP
    webp = gerar_imagem_texto(tmp_path / "pagina.webp", linhas, formato="WEBP")
    livro_webp, fmt_webp = extrair_livro(webp, webp.name, "WEBP")
    assert fmt_webp == ".webp"
    _conferir_ocr_marcadores(_texto_extraido(livro_webp))

    # TIFF
    tiff = gerar_imagem_texto(tmp_path / "pagina.tiff", linhas, formato="TIFF")
    livro_tiff, fmt_tiff = extrair_livro(tiff, tiff.name, "TIFF")
    assert fmt_tiff == ".tiff"
    _conferir_ocr_marcadores(_texto_extraido(livro_tiff))

    # CBZ com 3 páginas
    cbz = tmp_path / "hq.cbz"
    with zipfile.ZipFile(cbz, "w") as zf:
        for i, m in enumerate(MARCADORES, start=1):
            p = gerar_imagem_texto(tmp_path / f"p{i}.png", [m], formato="PNG")
            zf.write(p, arcname=f"0{i}.png")
    livro_cbz, fmt_cbz = extrair_livro(cbz, cbz.name, "CBZ")
    assert fmt_cbz == ".cbz"
    assert livro_cbz.capa_bytes is not None
    _conferir_ocr_marcadores(_texto_extraido(livro_cbz))


def test_gutenberg_dom_casmurro_epub_e_mobi():
    epub = AMOSTRAS_DIR / "dom_casmurro.epub"
    if epub.exists():
        livro_e, fmt_e = extrair_livro(epub, epub.name, "Dom Casmurro")
        assert fmt_e == ".epub"
        titulos = [c.titulo for c in livro_e.capitulos]
        assert len(titulos) >= 148  # o romance tem 148 capítulos, em só 8 arquivos
        opera = livro_e.capitulos[titulos.index("A opera.")]
        assert [b.texto for b in opera.blocos[:2]] == ["IX", "A opera."]
        assert titulos.index("Do titulo.") < titulos.index("Do livro.") < titulos.index("A denuncia.")
        txt_e = _texto_extraido(livro_e)
        assert "Dom Casmurro" in txt_e or "DOM CASMURRO" in txt_e
        assert "Capitu" in txt_e or "Capitú" in txt_e
    else:
        pytest.skip("Amostra dom_casmurro.epub não encontrada.")

    mobi = AMOSTRAS_DIR / "dom_casmurro.mobi"
    if mobi.exists():
        livro_m, fmt_m = extrair_livro(mobi, mobi.name, "Dom Casmurro")
        assert fmt_m == ".mobi"
        txt_m = _texto_extraido(livro_m)
        assert len(txt_m) > 50_000
        assert "Capitu" in txt_m or "Capitú" in txt_m
    else:
        pytest.skip("Amostra dom_casmurro.mobi não encontrada.")


def test_html_letra_capitular_e_enfase_nao_separam_palavras():
    from servidor.extratores.comum import html_para_blocos

    blocos, _ = html_para_blocos("<body><p><span>E</span>ra <i>tarde</i>, disse.<br/>Fim.</p></body>")
    assert [b.texto for b in blocos] == ["Era tarde, disse. Fim."]
