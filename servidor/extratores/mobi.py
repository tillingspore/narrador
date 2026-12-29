"""Extrator de MOBI, AZW, AZW3 e PRC usando o pacote mobi."""

from __future__ import annotations

import shutil
import tempfile
from pathlib import Path

import mobi

from ..config import LIMITE_DESCOMPACTADO_BYTES
from .epub import extrair_epub
from .modelos import ErroExtracao, LivroExtraido, ProgressoCallback
from .texto_simples import extrair_html


def _verificar_tamanho_extraido(pasta: Path, limite_bytes: int) -> None:
    total = 0
    for item in pasta.rglob("*"):
        if not item.is_file() or item.is_symlink():
            continue
        total += item.stat().st_size
        if total > limite_bytes:
            raise ErroExtracao(
                "O conteúdo descompactado ultrapassa o limite de 2 GB e foi recusado."
            )


def extrair_mobi(
    caminho: Path,
    titulo_padrao: str,
    progresso: ProgressoCallback | None = None,
    limite_bytes: int = LIMITE_DESCOMPACTADO_BYTES,
) -> LivroExtraido:
    if progresso:
        progresso("Desempacotando arquivo Kindle/MOBI", 0.1)

    tempdir = None
    try:
        try:
            tempdir, filepath = mobi.extract(str(caminho))
        except Exception as exc:
            msg = str(exc).lower()
            if any(k in msg for k in ("drm", "encrypt", "criptograf", "protected", "senha")):
                raise ErroExtracao(
                    "Este arquivo está protegido por DRM e não pode ser importado."
                ) from exc
            raise ErroExtracao(
                f"Não foi possível extrair o arquivo MOBI/AZW: {exc}"
            ) from exc

        if tempdir:
            _verificar_tamanho_extraido(Path(tempdir), limite_bytes)

        extraido = Path(filepath)
        if not extraido.exists():
            raise ErroExtracao("O pacote MOBI/AZW não produziu conteúdo legível.")

        if progresso:
            progresso("Lendo texto extraído", 0.4)

        ext = extraido.suffix.lower()
        if ext == ".epub":
            livro = extrair_epub(extraido, titulo_padrao=titulo_padrao, progresso=progresso)
        elif ext in (".html", ".xhtml", ".htm"):
            livro = extrair_html(extraido, titulo_padrao=titulo_padrao, progresso=progresso)
        else:
            # Tenta ler como HTML mesmo com extensão diferente
            livro = extrair_html(extraido, titulo_padrao=titulo_padrao, progresso=progresso)

        # Se a biblioteca não encontrou capa dentro do HTML, procura imagem de capa na pasta
        if not livro.capa_bytes and tempdir:
            pasta_tmp = Path(tempdir)
            for padrao in ("*cover*.jpg", "*cover*.jpeg", "*cover*.png", "*Cover*.jpg", "*Cover*.png"):
                achados = list(pasta_tmp.rglob(padrao))
                if achados:
                    img = achados[0]
                    livro.capa_bytes = img.read_bytes()
                    livro.capa_mime = "image/png" if img.suffix.lower() == ".png" else "image/jpeg"
                    break

        return livro
    finally:
        if tempdir:
            shutil.rmtree(tempdir, ignore_errors=True)
