"""Fixtures compartilhadas para os testes do Narrador."""

from __future__ import annotations

import shutil
import subprocess
import time
import zipfile
from pathlib import Path

import pytest
from fastapi.testclient import TestClient
from PIL import Image, ImageDraw, ImageFont

from servidor.app import criar_app

MARCADORES = (
    "A manhã trouxera silêncio e café fresco à varanda.",
    "Os pássaros cantavam próximo às árvores da praça.",
    "Amanhã recomeçaremos a leitura com atenção e calma.",
)


@pytest.fixture()
def dir_dados(tmp_path: Path) -> Path:
    d = tmp_path / "dados"
    d.mkdir(parents=True, exist_ok=True)
    return d


@pytest.fixture()
def client(dir_dados: Path):
    app = criar_app(dir_dados=dir_dados)
    with TestClient(app, base_url="http://127.0.0.1:8756") as c:
        yield c


def aguardar_livro(client: TestClient, livro_id: str, timeout: float = 30.0) -> dict:
    limite = time.monotonic() + timeout
    while time.monotonic() < limite:
        resp = client.get(f"/api/livros/{livro_id}")
        assert resp.status_code == 200
        dados = resp.json()
        if dados["status"] in ("pronto", "erro"):
            return dados
        time.sleep(0.1)
    raise AssertionError(f"Livro {livro_id} não terminou de processar em {timeout}s.")


def texto_completo_livro(client: TestClient, livro_id: str) -> str:
    livro = client.get(f"/api/livros/{livro_id}").json()
    partes = []
    for cap in livro.get("capitulos", []):
        dados_cap = client.get(f"/api/livros/{livro_id}/capitulos/{cap['indice']}").json()
        for bloco in dados_cap["blocos"]:
            for f in bloco["frases"]:
                partes.append(f["texto"])
    return " ".join(partes)


def conferir_ordem_marcadores(texto: str, marcadores=MARCADORES) -> None:
    pos = -1
    for m in marcadores:
        idx = texto.find(m)
        assert idx != -1, f"Marcador não encontrado: {m!r}\nTexto obtido:\n{texto[:1000]}"
        assert idx > pos, f"Marcador fora de ordem: {m!r} (idx={idx}, anterior={pos})"
        pos = idx


def fonte_teste(tamanho: int = 32):
    candidatos = [
        "/usr/share/fonts/TTF/DejaVuSans.ttf",
        "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf",
        "/usr/share/fonts/liberation/LiberationSans-Regular.ttf",
        "/usr/share/fonts/noto/NotoSans-Regular.ttf",
    ]
    for c in candidatos:
        if Path(c).exists():
            return ImageFont.truetype(c, tamanho)
    return ImageFont.load_default()


def gerar_imagem_texto(destino: Path, linhas: list[str], formato: str | None = None) -> Path:
    img = Image.new("RGB", (1400, 420), "white")
    draw = ImageDraw.Draw(img)
    font = fonte_teste(34)
    y = 50
    for ln in linhas:
        draw.text((50, y), ln, fill="black", font=font)
        y += 80
    img.save(str(destino), format=formato)
    return destino


def gerar_epub_teste(destino: Path, marcadores=MARCADORES) -> Path:
    # Gera uma capa PNG simples
    from io import BytesIO
    buf = BytesIO()
    Image.new("RGB", (120, 180), (40, 80, 120)).save(buf, format="PNG")
    capa_png = buf.getvalue()

    container_xml = """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles>
    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
  </rootfiles>
</container>"""

    content_opf = """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="bookid">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:identifier id="bookid">urn:uuid:12345678-1234-1234-1234-1234567890ab</dc:identifier>
    <dc:title>Livro de Teste EPUB</dc:title>
    <dc:creator>Autora Fictícia</dc:creator>
    <dc:language>pt-BR</dc:language>
  </metadata>
  <manifest>
    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
    <item id="cover" href="cover.png" media-type="image/png" properties="cover-image"/>
    <item id="c1" href="cap1.xhtml" media-type="application/xhtml+xml"/>
    <item id="c2" href="cap2.xhtml" media-type="application/xhtml+xml"/>
    <item id="c3" href="cap3.xhtml" media-type="application/xhtml+xml"/>
  </manifest>
  <spine>
    <itemref idref="c1"/>
    <itemref idref="c2"/>
    <itemref idref="c3"/>
  </spine>
</package>"""

    nav_xhtml = """<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
<head><title>Sumário</title></head>
<body>
  <nav epub:type="toc">
    <ol>
      <li><a href="cap1.xhtml">Primeiro Capítulo</a></li>
      <li><a href="cap2.xhtml">Segundo Capítulo</a></li>
      <li><a href="cap3.xhtml">Terceiro Capítulo</a></li>
    </ol>
  </nav>
</body>
</html>"""

    with zipfile.ZipFile(destino, "w") as zf:
        zf.writestr("mimetype", "application/epub+zip", compress_type=zipfile.ZIP_STORED)
        zf.writestr("META-INF/container.xml", container_xml)
        zf.writestr("OEBPS/content.opf", content_opf)
        zf.writestr("OEBPS/nav.xhtml", nav_xhtml)
        zf.writestr("OEBPS/cover.png", capa_png)
        for i, m in enumerate(marcadores, start=1):
            xhtml = f"""<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml">
<head><title>Cap {i}</title></head>
<body>
  <h1>Capítulo {i}</h1>
  <p>{m}</p>
</body>
</html>"""
            zf.writestr(f"OEBPS/cap{i}.xhtml", xhtml)
    return destino


def gerar_fb2_teste(destino: Path, marcadores=MARCADORES) -> Path:
    conteudo = f"""<?xml version="1.0" encoding="UTF-8"?>
<FictionBook xmlns="http://www.gribuser.ru/xml/fictionbook/2.0">
  <description>
    <title-info>
      <author><first-name>João</first-name><last-name>Silva</last-name></author>
      <book-title>Livro Teste FB2</book-title>
    </title-info>
  </description>
  <body>
    <section>
      <title><p>Capítulo 1</p></title>
      <p>{marcadores[0]}</p>
    </section>
    <section>
      <title><p>Capítulo 2</p></title>
      <p>{marcadores[1]}</p>
    </section>
    <section>
      <title><p>Capítulo 3</p></title>
      <p>{marcadores[2]}</p>
    </section>
  </body>
</FictionBook>"""
    destino.write_text(conteudo, encoding="utf-8")
    return destino


def converter_libreoffice(origem: Path, destino_ext: str, pasta_saida: Path) -> Path:
    perfil = pasta_saida / f"lo_perfil_{destino_ext}"
    perfil.mkdir(parents=True, exist_ok=True)
    proc = subprocess.run(
        [
            "libreoffice",
            "--headless",
            "--norestore",
            "--nolockcheck",
            f"-env:UserInstallation={perfil.as_uri()}",
            "--convert-to",
            destino_ext,
            "--outdir",
            str(pasta_saida),
            str(origem),
        ],
        capture_output=True,
        text=True,
        timeout=60,
        check=True,
    )
    alvo = pasta_saida / f"{origem.stem}.{destino_ext}"
    assert alvo.exists(), f"LibreOffice não gerou {alvo}: {proc.stdout} {proc.stderr}"
    return alvo
