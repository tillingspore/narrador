"""Extrator para FictionBook (FB2 e FB2.ZIP) usando defusedxml."""

from __future__ import annotations

import base64
import tempfile
from pathlib import Path

from defusedxml import ElementTree as ET

from ..texto import limpar_linha
from .comum import decodificar_bytes_texto, extrair_zip_seguro
from .modelos import (
    BlocoExtraido,
    CapituloExtraido,
    ErroExtracao,
    LivroExtraido,
    ProgressoCallback,
)


def _local(tag: str) -> str:
    if "}" in tag:
        return tag.split("}", 1)[1].lower()
    return tag.lower()


def _texto_completo(elem) -> str:
    return limpar_linha("".join(elem.itertext()))


def _blocos_do_corpo(elem) -> list[BlocoExtraido]:
    """Blocos de um filho direto de <body> que não é <section>: título, epígrafe e parágrafos."""
    cn = _local(elem.tag)
    if cn in ("title", "subtitle"):
        # Cada <p> do título vira um trecho separado por espaço, sem colar palavras
        partes = [_texto_completo(f) for f in elem] or [_texto_completo(elem)]
        t = " ".join(p for p in partes if p)
        return [BlocoExtraido(tipo="titulo", texto=t)] if t else []
    if cn in ("p", "v", "text-author"):
        t = _texto_completo(elem)
        return [BlocoExtraido(tipo="paragrafo", texto=t)] if t else []
    blocos: list[BlocoExtraido] = []
    if cn in ("epigraph", "cite", "poem"):
        for sub in elem.iter():
            if _local(sub.tag) in ("p", "v", "text-author"):
                t = _texto_completo(sub)
                if t:
                    blocos.append(BlocoExtraido(tipo="paragrafo", texto=t))
    return blocos


def extrair_fb2(
    caminho: Path,
    titulo_padrao: str,
    progresso: ProgressoCallback | None = None,
) -> LivroExtraido:
    if progresso:
        progresso("Lendo FB2", 0.2)

    dados = caminho.read_bytes()
    # Se for ZIP (fb2.zip), extrai primeiro
    if dados[:4] == b"PK\x03\x04":
        with tempfile.TemporaryDirectory(prefix="narrador_fb2_") as tmp:
            pasta = Path(tmp)
            extrair_zip_seguro(caminho, pasta)
            arquivos_fb2 = sorted(pasta.rglob("*.fb2"))
            if not arquivos_fb2:
                arquivos_fb2 = [
                    p for p in sorted(pasta.rglob("*"))
                    if p.is_file() and p.suffix.lower() not in {".jpg", ".jpeg", ".png", ".gif"}
                ]
            if not arquivos_fb2:
                raise ErroExtracao("Nenhum arquivo .fb2 encontrado dentro do pacote ZIP.")
            dados = arquivos_fb2[0].read_bytes()

    texto_xml = decodificar_bytes_texto(dados)
    try:
        raiz = ET.fromstring(texto_xml.encode("utf-8"))
    except Exception as exc:
        raise ErroExtracao(f"O arquivo FB2 parece corrompido ou malformado: {exc}") from exc

    titulo = titulo_padrao
    autor = ""
    capa_id = None
    binarios: dict[str, tuple[bytes, str]] = {}

    for elem in raiz.iter():
        nome = _local(elem.tag)
        if nome == "binary":
            bid = elem.attrib.get("id")
            if bid and elem.text:
                ctype = elem.attrib.get("content-type", "image/jpeg")
                try:
                    binarios[bid] = (base64.b64decode(elem.text), ctype)
                except Exception:
                    pass

    # Metadados
    for desc in raiz:
        if _local(desc.tag) == "description":
            for ti in desc:
                if _local(ti.tag) == "title-info":
                    autores: list[str] = []
                    for child in ti:
                        cn = _local(child.tag)
                        if cn == "book-title":
                            t = _texto_completo(child)
                            if t:
                                titulo = t
                        elif cn == "author":
                            partes = []
                            for a in child:
                                if _local(a.tag) in ("first-name", "middle-name", "last-name"):
                                    v = _texto_completo(a)
                                    if v:
                                        partes.append(v)
                            if partes:
                                autores.append(" ".join(partes))
                        elif cn == "coverpage":
                            for img in child:
                                if _local(img.tag) == "image":
                                    for k, v in img.attrib.items():
                                        if k.endswith("href") and v.startswith("#"):
                                            capa_id = v[1:]
                    if autores:
                        autor = ", ".join(autores)

    capitulos: list[CapituloExtraido] = []

    def processar_section(sec) -> None:
        subsecoes = [c for c in sec if _local(c.tag) == "section"]
        if subsecoes:
            # Se houver título ou parágrafos antes das subseções
            titulo_sec = ""
            blocos_pre: list[BlocoExtraido] = []
            for c in sec:
                cn = _local(c.tag)
                if cn == "section":
                    break
                if cn == "title":
                    t = _texto_completo(c)
                    if t:
                        titulo_sec = t
                        blocos_pre.append(BlocoExtraido(tipo="titulo", texto=t))
                elif cn in ("p", "subtitle"):
                    t = _texto_completo(c)
                    if t:
                        blocos_pre.append(BlocoExtraido(tipo="paragrafo", texto=t))
            if blocos_pre:
                capitulos.append(CapituloExtraido(
                    titulo=titulo_sec or f"Capítulo {len(capitulos) + 1}",
                    blocos=blocos_pre,
                ))
            for sub in subsecoes:
                processar_section(sub)
            return

        titulo_sec = ""
        blocos: list[BlocoExtraido] = []
        for c in sec:
            cn = _local(c.tag)
            if cn == "title":
                t = _texto_completo(c)
                if t:
                    titulo_sec = t
                    blocos.append(BlocoExtraido(tipo="titulo", texto=t))
            elif cn in ("subtitle",):
                t = _texto_completo(c)
                if t:
                    blocos.append(BlocoExtraido(tipo="titulo", texto=t))
            elif cn in ("p", "v", "text-author"):
                t = _texto_completo(c)
                if t:
                    blocos.append(BlocoExtraido(tipo="paragrafo", texto=t))
            elif cn in ("poem", "cite", "epigraph"):
                for sub in c.iter():
                    if _local(sub.tag) in ("p", "v", "text-author"):
                        t = _texto_completo(sub)
                        if t:
                            blocos.append(BlocoExtraido(tipo="paragrafo", texto=t))
        if blocos:
            capitulos.append(CapituloExtraido(
                titulo=titulo_sec or f"Capítulo {len(capitulos) + 1}",
                blocos=blocos,
            ))

    def fechar_pendentes(pendentes: list[BlocoExtraido]) -> None:
        if pendentes:
            titulo_pre = next((b.texto for b in pendentes if b.tipo == "titulo"), "")
            capitulos.append(CapituloExtraido(
                titulo=titulo_pre or f"Capítulo {len(capitulos) + 1}",
                blocos=list(pendentes),
            ))
            pendentes.clear()

    for body in raiz:
        if _local(body.tag) != "body":
            continue
        # Corpo de notas de rodapé: só as seções, como antes
        notas = body.attrib.get("name", "").strip().lower() == "notes"
        pendentes: list[BlocoExtraido] = []
        for c in body:
            if _local(c.tag) == "section":
                fechar_pendentes(pendentes)
                processar_section(c)
            elif not notas:
                pendentes.extend(_blocos_do_corpo(c))
        fechar_pendentes(pendentes)

    capa_bytes = None
    capa_mime = None
    if capa_id and capa_id in binarios:
        capa_bytes, capa_mime = binarios[capa_id]

    if progresso:
        progresso("Concluindo leitura FB2", 0.9)

    return LivroExtraido(
        titulo=titulo,
        autor=autor,
        capitulos=capitulos,
        capa_bytes=capa_bytes,
        capa_mime=capa_mime,
    )
