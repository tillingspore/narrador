"""Texto direto em <body> no FB2 (correção F3)."""

from __future__ import annotations

from pathlib import Path

from servidor.extratores import extrair_livro

FB2 = """<?xml version="1.0" encoding="utf-8"?>
<FictionBook>
<description><title-info><book-title>Corpo</book-title></title-info></description>
<body>
<title><p>Título Principal</p></title>
<epigraph><p>Epígrafe aqui</p></epigraph>
<p>Prólogo solto.</p>
<section><title><p>Um</p></title><p>Texto um.</p></section>
<section><title><p>Dois</p></title><p>Texto dois.</p></section>
</body>
<body name="notes">
<section><title><p>1</p></title><p>Nota de rodapé.</p></section>
</body>
</FictionBook>
"""


def test_fb2_texto_direto_no_body_em_ordem(tmp_path: Path):
    fb2 = tmp_path / "corpo.fb2"
    fb2.write_text(FB2, encoding="utf-8")
    livro, _ = extrair_livro(fb2, fb2.name, "FB2")
    textos = [b.texto for cap in livro.capitulos for b in cap.blocos]
    assert textos[:3] == ["Título Principal", "Epígrafe aqui", "Prólogo solto."]
    assert textos.count("Título Principal") == 1
    assert textos.count("Texto um.") == 1
    assert textos.index("Texto um.") < textos.index("Texto dois.")
    assert "Nota de rodapé." in textos


def test_fb2_titulo_do_body_com_dois_paragrafos_nao_cola(tmp_path: Path):
    fb2 = tmp_path / "titulo.fb2"
    fb2.write_text(
        FB2.replace("<p>Título Principal</p>", "<p>Machado de Assis</p><p>Dom Casmurro</p>"),
        encoding="utf-8",
    )
    livro, _ = extrair_livro(fb2, fb2.name, "FB2")
    assert livro.capitulos[0].blocos[0].texto == "Machado de Assis Dom Casmurro"
