"""Utilitários compartilhados entre extratores de livros."""

from __future__ import annotations

import os
import re
import shutil
import subprocess
import zipfile
from pathlib import Path

from bs4 import BeautifulSoup, NavigableString, Tag

from ..config import (
    DIR_TESSDATA,
    LIMITE_DESCOMPACTADO_BYTES,
    PRAZO_OCR_PAGINA_SEG,
    PRAZO_SUBPROCESSO_SEG,
    TAMANHO_PARTE_SEM_SUMARIO,
)
from ..texto import limpar_linha, limpar_texto
from .modelos import BlocoExtraido, CapituloExtraido, ErroExtracao

_RE_CAPITULO = re.compile(
    r"^(?:"
    r"cap[íi]tulo\s+(?:\d+|[IVXLCDM]+|um|uma|dois|duas|tr[êe]s|quatro|cinco|seis|sete|oito|nove|dez)"
    r"|cap\.\s*(?:\d+|[IVXLCDM]+)"
    r"|chapter\s+(?:\d+|[IVXLCDM]+)"
    r"|parte\s+(?:\d+|[IVXLCDM]+|primeira|segunda|terceira|quarta)"
    r"|livro\s+(?:\d+|[IVXLCDM]+|primeiro|segundo|terceiro)"
    r"|pr[óo]logo"
    r"|ep[íi]logo"
    r"|introdu[çc][ãa]o"
    r"|pref[áa]cio"
    r"|posf[áa]cio"
    r"|ap[êe]ndice(?:\s+[A-Z\d]+)?"
    r")\b.*$",
    re.IGNORECASE,
)

_RE_HIFEN_QUEBRA = re.compile(r"([A-Za-zÁÉÍÓÚÀÂÊÔÃÕÇáéíóúàâêôãõç])-\n([a-záéíóúàâêôãõç])")

_TAGS_IGNORAR = frozenset({
    "script", "style", "noscript", "svg", "math", "head", "title", "meta", "link",
})
_TAGS_TITULO = frozenset({"h1", "h2", "h3", "h4", "h5", "h6"})
_TAGS_BLOCO = frozenset({
    "p", "li", "blockquote", "pre", "dt", "dd", "figcaption", "address",
})
_TAGS_CONTAINER = frozenset({
    "body", "div", "section", "article", "main", "header", "footer", "aside",
    "ul", "ol", "dl", "table", "thead", "tbody", "tfoot", "tr", "td", "th",
    "figure", "form", "fieldset", "nav", "html", "center",
})


def comando_disponivel(nome: str) -> bool:
    return shutil.which(nome) is not None


def executar_subprocesso(
    args: list[str],
    prazo: int = PRAZO_SUBPROCESSO_SEG,
    cwd: Path | None = None,
    env: dict[str, str] | None = None,
    binario_saida: bool = False,
) -> subprocess.CompletedProcess:
    """Executa subprocesso com lista de argumentos e prazo."""
    if not args:
        raise ErroExtracao("Comando interno vazio.")
    if not comando_disponivel(args[0]):
        raise ErroExtracao(
            f"O programa '{args[0]}' não está instalado nesta máquina. "
            "Instale-o para importar este formato."
        )
    try:
        return subprocess.run(
            args,
            cwd=str(cwd) if cwd else None,
            env=env,
            capture_output=True,
            text=not binario_saida,
            timeout=prazo,
            check=False,
        )
    except subprocess.TimeoutExpired as exc:
        raise ErroExtracao(
            f"O processamento com '{args[0]}' demorou mais de {prazo} segundos e foi interrompido."
        ) from exc
    except OSError as exc:
        raise ErroExtracao(f"Não foi possível executar '{args[0]}': {exc}") from exc


def extrair_zip_seguro(
    caminho_zip: Path,
    destino: Path,
    limite_bytes: int = LIMITE_DESCOMPACTADO_BYTES,
) -> None:
    """Extrai arquivo ZIP bloqueando path traversal e bomba de descompressão."""
    destino_abs = destino.resolve()
    destino_abs.mkdir(parents=True, exist_ok=True)
    total = 0

    try:
        with zipfile.ZipFile(caminho_zip, "r") as zf:
            for info in zf.infolist():
                # Ignora symlinks
                if (info.external_attr >> 16) & 0o170000 == 0o120000:
                    continue
                alvo = (destino_abs / info.filename).resolve()
                if alvo != destino_abs and not str(alvo).startswith(str(destino_abs) + os.sep):
                    raise ErroExtracao("Arquivo compactado contém caminhos inválidos e foi bloqueado por segurança.")
                if info.is_dir():
                    alvo.mkdir(parents=True, exist_ok=True)
                    continue
                alvo.parent.mkdir(parents=True, exist_ok=True)
                with zf.open(info, "r") as origem, open(alvo, "wb") as saida:
                    while True:
                        bloco = origem.read(1024 * 1024)
                        if not bloco:
                            break
                        total += len(bloco)
                        if total > limite_bytes:
                            raise ErroExtracao(
                                "O conteúdo descompactado ultrapassa o limite de 2 GB e foi recusado."
                            )
                        saida.write(bloco)
    except zipfile.BadZipFile as exc:
        raise ErroExtracao("O arquivo está corrompido ou não é um pacote ZIP válido.") from exc


def ocr_imagem(caminho_imagem: Path, lang: str = "por+eng") -> str:
    """Executa OCR em uma imagem usando tesseract e modelos/tessdata."""
    if not comando_disponivel("tesseract"):
        raise ErroExtracao(
            "O tesseract não está instalado. Instale o tesseract para ler imagens e PDFs digitalizados."
        )
    args = ["tesseract", str(caminho_imagem), "stdout"]
    if DIR_TESSDATA.exists():
        args.extend(["--tessdata-dir", str(DIR_TESSDATA)])
    # Usa apenas os idiomas disponíveis em DIR_TESSDATA, fallback para o que existir
    idiomas = []
    for cod in lang.split("+"):
        if (DIR_TESSDATA / f"{cod}.traineddata").exists() or not DIR_TESSDATA.exists():
            idiomas.append(cod)
    if idiomas:
        args.extend(["-l", "+".join(idiomas)])
    args.extend(["--psm", "3"])

    proc = executar_subprocesso(args, prazo=PRAZO_OCR_PAGINA_SEG)
    if proc.returncode != 0:
        detalhe = (proc.stderr or "").strip()
        raise ErroExtracao(f"Falha no OCR da imagem: {detalhe or 'erro desconhecido'}")
    return proc.stdout or ""


def decodificar_bytes_texto(dados: bytes) -> str:
    """Detecta UTF-8 (com/sem BOM), UTF-16 ou cp1252."""
    if not dados:
        return ""
    if dados.startswith(b"\xef\xbb\xbf"):
        return dados.decode("utf-8-sig", errors="replace")
    if dados.startswith((b"\xff\xfe", b"\xfe\xff")):
        try:
            return dados.decode("utf-16")
        except UnicodeDecodeError:
            pass
    # Heurística para UTF-16 sem BOM (muitos bytes nulos em posições alternadas)
    amostra = dados[:2000]
    if len(amostra) >= 4:
        nulos_pares = sum(1 for i in range(0, len(amostra), 2) if amostra[i] == 0)
        nulos_impares = sum(1 for i in range(1, len(amostra), 2) if amostra[i] == 0)
        metade = len(amostra) / 2
        if nulos_impares > metade * 0.4 and nulos_pares < metade * 0.05:
            try:
                return dados.decode("utf-16-le")
            except UnicodeDecodeError:
                pass
        if nulos_pares > metade * 0.4 and nulos_impares < metade * 0.05:
            try:
                return dados.decode("utf-16-be")
            except UnicodeDecodeError:
                pass
    try:
        return dados.decode("utf-8")
    except UnicodeDecodeError:
        pass
    try:
        return dados.decode("cp1252")
    except UnicodeDecodeError:
        return dados.decode("latin-1", errors="replace")


def juntar_linhas_paragrafo(texto: str) -> list[str]:
    """Junta palavras hifenizadas na quebra de linha e une linhas do mesmo parágrafo."""
    t = limpar_texto(texto)
    if not t:
        return []
    # Separa em parágrafos (linhas em branco)
    brutos = re.split(r"\n{2,}", t)
    paragrafos: list[str] = []
    for p in brutos:
        p = p.strip()
        if not p:
            continue
        # Junta hifenização de fim de linha (ex: "es-\ncola" -> "escola")
        p = _RE_HIFEN_QUEBRA.sub(r"\1\2", p)
        # Se alguma linha começar com travessão de diálogo, preserva como parágrafo próprio
        linhas = [ln.strip() for ln in p.split("\n") if ln.strip()]
        buf: list[str] = []
        for ln in linhas:
            if buf and (ln.startswith(("—", "–")) or eh_titulo_capitulo(ln)):
                paragrafos.append(limpar_linha(" ".join(buf)))
                buf = [ln]
            elif buf and eh_titulo_capitulo(buf[-1]) and len(buf) == 1:
                paragrafos.append(limpar_linha(" ".join(buf)))
                buf = [ln]
            else:
                buf.append(ln)
        if buf:
            paragrafos.append(limpar_linha(" ".join(buf)))
    return [p for p in paragrafos if p]


def eh_titulo_capitulo(texto: str) -> bool:
    t = limpar_linha(texto)
    if not t or len(t) > 140:
        return False
    # Não trata frases longas terminadas em ponto como título de capítulo
    if t.endswith(".") and len(t) > 60:
        return False
    return bool(_RE_CAPITULO.match(t))


def dividir_blocos_em_capitulos(
    blocos: list[BlocoExtraido],
    titulo_padrao: str = "Livro",
    tamanho_parte: int = TAMANHO_PARTE_SEM_SUMARIO,
) -> list[CapituloExtraido]:
    """Divide uma lista plana de blocos em capítulos por títulos ou por ~15 mil caracteres."""
    blocos_limpos = [
        BlocoExtraido(tipo=b.tipo, texto=limpar_linha(b.texto))
        for b in blocos
        if limpar_linha(b.texto)
    ]
    if not blocos_limpos:
        return []

    # 1) Tenta dividir usando blocos marcados como "titulo" ou padrão "Capítulo X"
    indices_inicio: list[int] = []
    for idx, b in enumerate(blocos_limpos):
        if b.tipo == "titulo" and (len(b.texto) <= 140):
            indices_inicio.append(idx)
        elif b.tipo == "paragrafo" and eh_titulo_capitulo(b.texto):
            indices_inicio.append(idx)

    if len(indices_inicio) >= 2:
        capitulos: list[CapituloExtraido] = []
        # Texto antes do primeiro título (se substancial)
        if indices_inicio[0] > 0:
            antes = blocos_limpos[:indices_inicio[0]]
            if any(b.texto for b in antes):
                capitulos.append(CapituloExtraido(titulo="Início", blocos=antes))
        for pos, start in enumerate(indices_inicio):
            end = indices_inicio[pos + 1] if pos + 1 < len(indices_inicio) else len(blocos_limpos)
            titulo = blocos_limpos[start].texto
            trecho = blocos_limpos[start:end]
            trecho[0] = BlocoExtraido(tipo="titulo", texto=titulo)
            capitulos.append(CapituloExtraido(titulo=titulo, blocos=trecho))
        return capitulos

    # 2) Fallback: divide em partes de ~tamanho_parte caracteres em fronteira de parágrafo
    total_chars = sum(len(b.texto) for b in blocos_limpos)
    if total_chars <= tamanho_parte * 1.2:
        titulo = blocos_limpos[0].texto if blocos_limpos[0].tipo == "titulo" else titulo_padrao
        return [CapituloExtraido(titulo=titulo, blocos=blocos_limpos)]

    capitulos = []
    atual: list[BlocoExtraido] = []
    chars_atual = 0
    for b in blocos_limpos:
        if atual and chars_atual + len(b.texto) > tamanho_parte:
            n = len(capitulos) + 1
            capitulos.append(CapituloExtraido(titulo=f"Parte {n}", blocos=atual))
            atual = []
            chars_atual = 0
        atual.append(b)
        chars_atual += len(b.texto)
    if atual:
        n = len(capitulos) + 1
        capitulos.append(CapituloExtraido(titulo=f"Parte {n}", blocos=atual))
    return capitulos


def _texto_inline(no: Tag) -> str:
    """Texto corrido do elemento. Não separa letras capitulares ("<b>E</b>ra" é "Era")."""
    partes: list[str] = []
    for d in no.descendants:
        if isinstance(d, NavigableString):
            partes.append(str(d))
        elif d.name in ("br", "td", "th"):
            partes.append(" ")
    return "".join(partes)


def _marcar_ancoras(soup: BeautifulSoup, ancoras: list[str]) -> None:
    """Insere um título-sentinela antes do bloco onde cada âncora do sumário está."""
    por_id: dict[str, Tag] = {}
    for tag in soup.find_all(True):
        for chave in (tag.get("id"), tag.get("name")):
            if isinstance(chave, str):
                por_id.setdefault(chave, tag)
    for n, ancora in enumerate(ancoras):
        alvo = por_id.get(ancora)
        if alvo is None or alvo.name in ("body", "html"):
            continue
        blocos = _TAGS_TITULO | _TAGS_BLOCO
        if alvo.name not in blocos:
            alvo = alvo.find_parent(list(blocos)) or alvo
        marca = soup.new_tag("h6")
        marca.string = f"\ue000{n}\ue000"
        alvo.insert_before(marca)


def indice_marcador(bloco: BlocoExtraido) -> int | None:
    """Índice da âncora, se o bloco for um sentinela criado por html_para_blocos."""
    t = bloco.texto
    if len(t) > 2 and t[0] == t[-1] == "\ue000" and t[1:-1].isdigit():
        return int(t[1:-1])
    return None


def html_para_blocos(
    html: str,
    ignorar_nav: bool = True,
    ancoras: list[str] | None = None,
) -> tuple[list[BlocoExtraido], str]:
    """Extrai blocos ordenados (titulo / paragrafo) e o <title> de um HTML/XHTML.

    Com `ancoras`, devolve também blocos-sentinela (ver indice_marcador).
    """
    html = html.replace("\ue000", "")
    soup = BeautifulSoup(html, "html.parser")
    titulo_doc = ""
    if soup.title and soup.title.string:
        titulo_doc = limpar_linha(soup.title.string)

    tags_remover = set(_TAGS_IGNORAR)
    if ignorar_nav:
        tags_remover.add("nav")

    for tag in soup.find_all(list(tags_remover)):
        tag.decompose()

    if ancoras:
        _marcar_ancoras(soup, ancoras)

    raiz = soup.body if soup.body else soup
    blocos: list[BlocoExtraido] = []

    def coletar(no: Tag) -> None:
        buf_inline: list[str] = []

        def flush_inline() -> None:
            if not buf_inline:
                return
            t = limpar_linha("".join(buf_inline))
            buf_inline.clear()
            if t:
                blocos.append(BlocoExtraido(tipo="paragrafo", texto=t))

        for filho in no.children:
            if isinstance(filho, NavigableString):
                txt = str(filho)
                if txt.strip() or buf_inline:
                    buf_inline.append(txt)
                continue
            if not isinstance(filho, Tag):
                continue
            nome = (filho.name or "").lower()
            if nome in tags_remover:
                continue
            if nome in _TAGS_TITULO:
                flush_inline()
                t = limpar_linha(_texto_inline(filho))
                if t:
                    blocos.append(BlocoExtraido(tipo="titulo", texto=t))
            elif nome in _TAGS_BLOCO:
                flush_inline()
                # Se contém blocos internos (ex: blockquote com <p>), desce neles
                if filho.find(list(_TAGS_TITULO | _TAGS_BLOCO)):
                    coletar(filho)
                else:
                    t = limpar_linha(_texto_inline(filho))
                    if t:
                        blocos.append(BlocoExtraido(tipo="paragrafo", texto=t))
            elif nome == "br":
                flush_inline()
            elif nome in _TAGS_CONTAINER:
                flush_inline()
                coletar(filho)
            else:
                txt = _texto_inline(filho)
                if txt:
                    buf_inline.append(txt)

        flush_inline()

    coletar(raiz)
    return blocos, titulo_doc
