"""Extrator de livros EPUB (ordem do spine, sumário nav/ncx, capa e metadados)."""

from __future__ import annotations

import posixpath
import re
import tempfile
from pathlib import Path
from urllib.parse import unquote

from bs4 import BeautifulSoup
from defusedxml import ElementTree as ET

from ..texto import limpar_linha
from .comum import (
    decodificar_bytes_texto,
    dividir_blocos_em_capitulos,
    extrair_zip_seguro,
    html_para_blocos,
    indice_marcador,
)
from .modelos import (
    CapituloExtraido,
    ErroExtracao,
    LivroExtraido,
    ProgressoCallback,
)


# caminho do documento -> [(âncora ou "", título)] na ordem do sumário
Sumario = dict[str, list[tuple[str, str]]]


def _local(tag: str) -> str:
    if "}" in tag:
        return tag.split("}", 1)[1].lower()
    return tag.lower()


def _dentro_da_pasta(pasta: Path, relativo: str) -> Path | None:
    """Caminho resolvido de `relativo` dentro de `pasta`, ou None se ele sair da pasta."""
    raiz = pasta.resolve()
    alvo = (raiz / relativo).resolve()
    return alvo if alvo.is_relative_to(raiz) else None


def _norm_href(base_dir: str, href: str) -> str:
    sem_frag = href.split("#", 1)[0]
    sem_frag = unquote(sem_frag).strip()
    if not sem_frag:
        return ""
    if base_dir:
        return posixpath.normpath(posixpath.join(base_dir, sem_frag))
    return posixpath.normpath(sem_frag)


def _fragmento(href: str) -> str:
    return unquote(href.split("#", 1)[1]).strip() if "#" in href else ""


def _ler_toc_nav(caminho_nav: Path, base_opf: str, base_nav: str) -> Sumario:
    """Extrai mapa caminho_relativo -> [(âncora, título)] a partir do documento nav (EPUB 3)."""
    mapa: Sumario = {}
    try:
        html = decodificar_bytes_texto(caminho_nav.read_bytes())
        soup = BeautifulSoup(html, "html.parser")
        nav = None
        for n in soup.find_all("nav"):
            tipos = n.get("epub:type", "") or n.get("type", "") or ""
            if isinstance(tipos, list):
                tipos = " ".join(tipos)
            if "toc" in tipos.lower():
                nav = n
                break
        if nav is None:
            nav = soup.find("nav")
        if nav:
            for a in nav.find_all("a", href=True):
                titulo = limpar_linha(a.get_text(" ", strip=True))
                href_norm = _norm_href(base_nav, a["href"])
                if href_norm and titulo:
                    mapa.setdefault(href_norm, []).append((_fragmento(a["href"]), titulo))
    except Exception:
        pass
    return mapa


def _ler_toc_ncx(caminho_ncx: Path, base_ncx: str) -> Sumario:
    """Extrai mapa caminho_relativo -> [(âncora, título)] a partir do TOC NCX (EPUB 2)."""
    mapa: Sumario = {}
    try:
        raiz = ET.fromstring(caminho_ncx.read_bytes())
        for np_elem in raiz.iter():
            if _local(np_elem.tag) != "navpoint":
                continue
            titulo = ""
            src = ""
            for ch in np_elem:
                cn = _local(ch.tag)
                if cn == "navlabel":
                    for t in ch.iter():
                        if _local(t.tag) == "text" and t.text:
                            titulo = limpar_linha(t.text)
                            break
                elif cn == "content":
                    src = ch.attrib.get("src", "")
            href_norm = _norm_href(base_ncx, src)
            if href_norm and titulo:
                mapa.setdefault(href_norm, []).append((_fragmento(src), titulo))
    except Exception:
        pass
    return mapa


def extrair_epub(
    caminho: Path,
    titulo_padrao: str,
    progresso: ProgressoCallback | None = None,
) -> LivroExtraido:
    if progresso:
        progresso("Extraindo pacote EPUB", 0.1)

    with tempfile.TemporaryDirectory(prefix="narrador_epub_") as tmp:
        pasta = Path(tmp)
        extrair_zip_seguro(caminho, pasta)

        container = pasta / "META-INF" / "container.xml"
        if not container.exists():
            raise ErroExtracao("O arquivo EPUB não contém META-INF/container.xml válido.")

        try:
            raiz_container = ET.fromstring(container.read_bytes())
        except Exception as exc:
            raise ErroExtracao(f"container.xml inválido no EPUB: {exc}") from exc

        opf_rel = ""
        for elem in raiz_container.iter():
            if _local(elem.tag) == "rootfile":
                opf_rel = elem.attrib.get("full-path", "").strip()
                if opf_rel:
                    break
        if not opf_rel:
            raise ErroExtracao("Não foi possível localizar o arquivo OPF no EPUB.")

        caminho_opf = _dentro_da_pasta(pasta, unquote(opf_rel))
        if caminho_opf is None:
            raise ErroExtracao("O caminho do OPF no EPUB aponta para fora do pacote.")
        if not caminho_opf.exists():
            raise ErroExtracao(f"Arquivo OPF ausente no EPUB: {opf_rel}")

        base_opf = posixpath.dirname(opf_rel)

        try:
            raiz_opf = ET.fromstring(caminho_opf.read_bytes())
        except Exception as exc:
            raise ErroExtracao(f"Arquivo OPF corrompido no EPUB: {exc}") from exc

        titulo = titulo_padrao
        autores: list[str] = []
        cover_meta_id = ""

        # Metadados
        for elem in raiz_opf.iter():
            ln = _local(elem.tag)
            if ln == "title" and elem.text and titulo == titulo_padrao:
                t = limpar_linha(elem.text)
                if t:
                    titulo = t
            elif ln == "creator" and elem.text:
                a = limpar_linha(elem.text)
                if a:
                    autores.append(a)
            elif ln == "meta" and elem.attrib.get("name") == "cover":
                cover_meta_id = elem.attrib.get("content", "").strip()

        # Manifest
        manifest: dict[str, dict] = {}
        nav_item = None
        ncx_item = None
        cover_item = None

        for elem in raiz_opf.iter():
            if _local(elem.tag) == "item":
                item_id = elem.attrib.get("id", "")
                href = elem.attrib.get("href", "")
                media = elem.attrib.get("media-type", "")
                props = elem.attrib.get("properties", "")
                info = {
                    "id": item_id,
                    "href": href,
                    "href_norm": _norm_href(base_opf, href),
                    "media": media,
                    "props": props,
                }
                if item_id:
                    manifest[item_id] = info
                if "nav" in props.split():
                    nav_item = info
                if media == "application/x-dtbncx+xml":
                    ncx_item = info
                if "cover-image" in props.split():
                    cover_item = info

        if cover_item is None and cover_meta_id and cover_meta_id in manifest:
            cover_item = manifest[cover_meta_id]

        # Spine
        spine_ids: list[str] = []
        spine_toc_id = ""
        for elem in raiz_opf.iter():
            ln = _local(elem.tag)
            if ln == "spine":
                spine_toc_id = elem.attrib.get("toc", "")
            elif ln == "itemref":
                idref = elem.attrib.get("idref", "")
                if idref:
                    spine_ids.append(idref)

        if ncx_item is None and spine_toc_id and spine_toc_id in manifest:
            ncx_item = manifest[spine_toc_id]

        # Sumário (nav tem prioridade, complementa com ncx)
        mapa_titulos: Sumario = {}
        if ncx_item:
            p_ncx = _dentro_da_pasta(pasta, ncx_item["href_norm"])
            if p_ncx is not None and p_ncx.exists():
                mapa_titulos.update(_ler_toc_ncx(p_ncx, posixpath.dirname(ncx_item["href_norm"])))
        if nav_item:
            p_nav = _dentro_da_pasta(pasta, nav_item["href_norm"])
            if p_nav is not None and p_nav.exists():
                mapa_titulos.update(_ler_toc_nav(p_nav, base_opf, posixpath.dirname(nav_item["href_norm"])))

        # Capa
        capa_bytes = None
        capa_mime = None
        if cover_item:
            p_capa = _dentro_da_pasta(pasta, cover_item["href_norm"])
            if p_capa is not None and p_capa.exists() and p_capa.is_file():
                capa_bytes = p_capa.read_bytes()
                capa_mime = cover_item["media"] or "image/jpeg"

        # Leitura dos itens do spine na ordem
        capitulos: list[CapituloExtraido] = []
        total_itens = max(1, len(spine_ids))
        for idx, idref in enumerate(spine_ids):
            if progresso:
                progresso(
                    f"Lendo seção {idx + 1} de {total_itens}",
                    0.15 + 0.75 * (idx / total_itens),
                )
            item = manifest.get(idref)
            if not item:
                continue
            media = item["media"].lower()
            if "html" not in media and "xml" not in media and not item["href_norm"].lower().endswith((".xhtml", ".html", ".htm")):
                continue
            # Pula o próprio arquivo de navegação se estiver no spine sem conteúdo literário
            if nav_item and item["id"] == nav_item["id"] and "nav" in item["props"].split():
                continue

            arq = _dentro_da_pasta(pasta, item["href_norm"])
            if arq is None or not arq.exists() or not arq.is_file():
                continue

            html = decodificar_bytes_texto(arq.read_bytes())
            entradas = mapa_titulos.get(item["href_norm"], [])
            blocos, titulo_doc = html_para_blocos(
                html, ignorar_nav=True, ancoras=[frag for frag, _ in entradas if frag]
            )
            titulos_ancora = [t for frag, t in entradas if frag]

            # Separa o documento nos pontos indicados pelo sumário
            inicio: list = []
            secoes: list[CapituloExtraido] = []
            for b in blocos:
                n = indice_marcador(b)
                if n is not None:
                    if secoes and not secoes[-1].blocos:
                        continue  # duas entradas no mesmo ponto
                    # Número solto ("IX") logo antes da âncora pertence ao capítulo que começa
                    anteriores = secoes[-1].blocos if secoes else inicio
                    numero: list = []
                    if (
                        len(anteriores) > 1
                        and anteriores[-1].tipo == "titulo"
                        and re.fullmatch(r"[IVXLCDM]+\.?|\d+\.?", anteriores[-1].texto)
                    ):
                        numero = [anteriores.pop()]
                    secoes.append(CapituloExtraido(titulo=titulos_ancora[n], blocos=numero))
                else:
                    (secoes[-1].blocos if secoes else inicio).append(b)

            if inicio:
                titulo_cap = next((t for frag, t in entradas if not frag), "")
                if not titulo_cap and entradas and not secoes:
                    titulo_cap = entradas[0][1]  # âncora inexistente no documento
                continua = not titulo_cap and bool(capitulos) and bool(mapa_titulos) and inicio[0].tipo != "titulo"
                if continua:
                    # O arquivo foi cortado por tamanho: segue o capítulo anterior
                    capitulos[-1].blocos.extend(inicio)
                else:
                    if not titulo_cap:
                        titulo_cap = next(
                            (b.texto for b in inicio if b.tipo == "titulo" and len(b.texto) <= 120), ""
                        )
                    if not titulo_cap and titulo_doc and titulo_doc.lower() != titulo.lower():
                        titulo_cap = titulo_doc
                    capitulos.append(CapituloExtraido(
                        titulo=titulo_cap or f"Capítulo {len(capitulos) + 1}", blocos=inicio
                    ))
            capitulos.extend(c for c in secoes if c.blocos)

        # Se o EPUB tiver só um arquivo gigante no spine, tenta dividir por títulos/"Capítulo X"
        if len(capitulos) == 1:
            subcaps = dividir_blocos_em_capitulos(capitulos[0].blocos, titulo_padrao=titulo)
            if len(subcaps) > 1:
                capitulos = subcaps

        if progresso:
            progresso("Finalizando EPUB", 0.95)

        return LivroExtraido(
            titulo=titulo,
            autor=", ".join(autores),
            capitulos=capitulos,
            capa_bytes=capa_bytes,
            capa_mime=capa_mime,
        )
