"""Caminhos do EPUB que saem da pasta extraída."""

from __future__ import annotations

import io
import zipfile
from pathlib import Path

from PIL import Image

from servidor.extratores import extrair_livro

CONTAINER = (
    '<?xml version="1.0"?><container version="1.0" '
    'xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles>'
    '<rootfile full-path="c.opf" media-type="application/oebps-package+xml"/>'
    "</rootfiles></container>"
)


def _extrair(tmp_path: Path, href_capa: str):
    opf = (
        '<?xml version="1.0"?><package xmlns="http://www.idpf.org/2007/opf" version="3.0">'
        '<metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>T</dc:title></metadata>'
        '<manifest><item id="a" href="a.xhtml" media-type="application/xhtml+xml"/>'
        f'<item id="c" href="{href_capa}" media-type="image/png" properties="cover-image"/>'
        '</manifest><spine><itemref idref="a"/></spine></package>'
    )
    png = io.BytesIO()
    Image.new("RGB", (4, 4), "red").save(png, format="PNG")
    arq = tmp_path / "t.epub"
    with zipfile.ZipFile(arq, "w") as z:
        z.writestr("mimetype", "application/epub+zip")
        z.writestr("META-INF/container.xml", CONTAINER)
        z.writestr("c.opf", opf)
        z.writestr("a.xhtml", "<html><body><p>Texto interno.</p></body></html>")
        z.writestr("capa.png", png.getvalue())
    livro, _ = extrair_livro(arq, arq.name, "EPUB")
    return livro


def test_capa_dentro_do_pacote_continua_lida(tmp_path: Path):
    assert _extrair(tmp_path, "capa.png").capa_bytes


def test_capa_fora_do_pacote_e_ignorada(tmp_path: Path):
    segredo = tmp_path / "segredo.txt"
    segredo.write_text("SEGREDO")
    livro = _extrair(tmp_path, str(segredo))
    assert livro.capa_bytes is None
    assert [b.texto for c in livro.capitulos for b in c.blocos] == ["Texto interno."]
