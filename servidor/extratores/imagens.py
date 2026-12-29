"""Extrator de imagens (PNG, JPG, WEBP, TIFF) e quadrinhos CBZ via OCR."""

from __future__ import annotations

import tempfile
from pathlib import Path

from .comum import (
    dividir_blocos_em_capitulos,
    eh_titulo_capitulo,
    extrair_zip_seguro,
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

EXTENSOES_IMAGEM = {".png", ".jpg", ".jpeg", ".webp", ".tif", ".tiff"}


def extrair_imagem(
    caminho: Path,
    titulo_padrao: str,
    progresso: ProgressoCallback | None = None,
) -> LivroExtraido:
    if progresso:
        progresso("Executando OCR na imagem", 0.25)
    texto = ocr_imagem(caminho, lang="por+eng")
    paragrafos = juntar_linhas_paragrafo(texto)
    blocos = [
        BlocoExtraido(tipo="titulo" if eh_titulo_capitulo(p) else "paragrafo", texto=p)
        for p in paragrafos
    ]
    capitulos = dividir_blocos_em_capitulos(blocos, titulo_padrao=titulo_padrao)
    if not capitulos and blocos:
        capitulos = [CapituloExtraido(titulo=titulo_padrao, blocos=blocos)]

    if progresso:
        progresso("Concluindo OCR", 0.95)
    return LivroExtraido(titulo=titulo_padrao, capitulos=capitulos)


def extrair_cbz(
    caminho: Path,
    titulo_padrao: str,
    progresso: ProgressoCallback | None = None,
) -> LivroExtraido:
    if progresso:
        progresso("Extraindo páginas do CBZ", 0.1)

    with tempfile.TemporaryDirectory(prefix="narrador_cbz_") as tmp:
        pasta = Path(tmp)
        extrair_zip_seguro(caminho, pasta)

        imagens = sorted(
            p for p in pasta.rglob("*")
            if p.is_file() and p.suffix.lower() in EXTENSOES_IMAGEM
        )
        if not imagens:
            raise ErroExtracao("Nenhuma imagem encontrada dentro do arquivo CBZ.")

        capa_bytes = imagens[0].read_bytes()
        ext0 = imagens[0].suffix.lower()
        capa_mime = "image/png" if ext0 == ".png" else ("image/webp" if ext0 == ".webp" else "image/jpeg")

        blocos: list[BlocoExtraido] = []
        total = len(imagens)
        for idx, img in enumerate(imagens):
            if progresso:
                progresso(
                    f"Reconhecendo texto página {idx + 1} de {total}",
                    0.15 + 0.75 * (idx / total),
                )
            texto = ocr_imagem(img, lang="por+eng")
            for p in juntar_linhas_paragrafo(texto):
                blocos.append(BlocoExtraido(
                    tipo="titulo" if eh_titulo_capitulo(p) else "paragrafo",
                    texto=p,
                ))

        capitulos = dividir_blocos_em_capitulos(blocos, titulo_padrao=titulo_padrao)
        if progresso:
            progresso("Concluindo CBZ", 0.95)
        return LivroExtraido(
            titulo=titulo_padrao,
            capitulos=capitulos,
            capa_bytes=capa_bytes,
            capa_mime=capa_mime,
        )
