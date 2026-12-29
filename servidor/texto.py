"""Limpeza e divisão de texto em frases para português do Brasil."""

from __future__ import annotations

import re
import unicodedata

from .config import TAMANHO_MAX_FRASE

# Abreviações comuns em português (sem o ponto final, em minúsculas)
ABREVIACOES_SIMPLES = frozenset({
    "sr", "sra", "srta", "srs", "sras",
    "dr", "dra", "drs", "dras",
    "prof", "profa", "profs", "profas",
    "eng", "enga", "arq", "adv", "med",
    "exmo", "exma", "ilmo", "ilma", "v", "exa",
    "av", "r", "al", "tr", "tv", "rod", "est", "esq",
    "st", "sto", "sta",
    "ex", "etc", "cf", "ed", "vol", "vols",
    "p", "pp", "pág", "págs", "pag", "pags",
    "cap", "caps", "sec", "seç", "par",
    "n", "no", "num", "núm",
    "art", "arts", "inc", "alín", "alin",
    "tel", "cel", "obs", "fig", "tab", "ref", "rev",
    "vs", "aprox", "máx", "max", "mín", "min",
    "org", "orgs", "trad", "coord", "ilust", "il",
    "op", "cit", "ib", "ibid", "id", "cf", "apud",
    "et", "al", "s", "ss", "f", "fl", "fls",
    "jan", "fev", "mar", "abr", "mai", "jun",
    "jul", "ago", "set", "out", "nov", "dez",
    "seg", "ter", "qua", "qui", "sex", "sáb", "sab", "dom",
    "ltda", "cia", "me", "epp", "sa",
})

# Também são palavras comuns, ou costumam fechar a frase ("olhou o mar.", "etc.").
# Só contam como abreviação se a continuação começar por minúscula ou número.
ABREVIACOES_AMBIGUAS = frozenset({
    "etc", "me", "no", "par", "al", "ter", "set", "dom", "est", "mar", "sa", "s",
    "tab", "med", "cap", "caps", "ago", "sec", "ex", "max", "min", "ref", "id",
    "qua", "qui", "seg", "sex", "sab", "sáb", "org", "cel", "tel", "inc", "ed",
    "jan", "fev", "abr", "mai", "jun", "jul", "out", "nov", "dez", "cia", "ltda",
    "epp", "aprox", "arts", "vols", "pags", "págs", "cit", "tv", "ib", "il", "rev",
})

# Abreviações compostas conhecidas (final da janela antes do ponto)
_RE_ABREV_COMPOSTA = re.compile(
    r"(?:\bp\.\s*ex|\bi\.\s*e|\be\.\s*g|\ba\.\s*C|\bd\.\s*C|\ba\.\s*m|\bp\.\s*m|\bv\.\s*exa|\bop\.\s*cit|\bet\s+al|\bdr\.\s*h\.\s*c)\.$",
    re.IGNORECASE,
)

# Normalização de quebras de linha e espaços redundantes
_RE_ESPACOS_HORIZ = re.compile(r"[^\S\n]+")
_RE_MUITAS_LINHAS = re.compile(r"\n{3,}")
_RE_CANDIDATO_FIM = re.compile(r"(\.{2,}|…|[.!?]+(?:[”\"'»\)\]]*))\s+")
_RE_SO_INICIAL = re.compile(r"(?:^|[\s(\[—–\-])([A-ZÁÉÍÓÚÀÂÊÔÃÕÇ])$")
_RE_NUMERO_ANTES_PONTO = re.compile(r"\d$")
_RE_PALAVRA_ANTES_PONTO = re.compile(r"([A-Za-zÁÉÍÓÚÀÂÊÔÃÕÇáéíóúàâêôãõç]+)$")
_RE_PONTO_ORDINAL = re.compile(r"^[ºª°]")


def limpar_texto(texto: str) -> str:
    """Normaliza unicode, quebras de linha e remove caracteres de controle invisíveis."""
    if not texto:
        return ""
    texto = unicodedata.normalize("NFC", texto)
    texto = texto.replace("\r\n", "\n").replace("\r", "\n")
    # Remove bytes nulos e caracteres de controle (exceto \n e \t)
    texto = "".join(
        ch for ch in texto
        if ch in ("\n", "\t") or (ord(ch) >= 32 and ch != "\x7f")
    )
    # Substitui espaço não-quebrável por espaço comum
    texto = texto.replace("\u00a0", " ").replace("\u200b", "").replace("\ufeff", "")
    texto = texto.replace("\t", " ")
    texto = _RE_ESPACOS_HORIZ.sub(" ", texto)
    texto = _RE_MUITAS_LINHAS.sub("\n\n", texto)
    linhas = [ln.strip() for ln in texto.split("\n")]
    return "\n".join(linhas).strip()


def limpar_linha(texto: str) -> str:
    """Limpa um parágrafo ou título em uma única linha normalizada."""
    t = limpar_texto(texto)
    return re.sub(r"\s+", " ", t).strip()


def tem_conteudo_pronunciavel(texto: str) -> bool:
    """Retorna True se houver ao menos uma letra ou dígito pronunciável."""
    return any(ch.isalnum() for ch in texto)


def _eh_nao_quebra(texto: str, pos_fim_pont: int, punct: str, pos_depois_espaco: int) -> bool:
    """Decide se um sinal de pontuação candidato NÃO deve encerrar a frase."""
    seguinte = texto[pos_depois_espaco:pos_depois_espaco + 3]
    # Fala interrompida pelo narrador: "— Vamos! — disse ele."
    if re.match(r"[—–-]\s?[a-záéíóúàâêôãõç]", seguinte):
        return True
    # Reticências, "!" e "?" só encerram a frase se a seguinte não começa em minúscula
    if punct.startswith("..") or "…" in punct or punct[0] in "!?":
        return seguinte[:1].islower()

    # Só verificamos abreviações/números/iniciais quando o sinal é um único '.'
    # (ou '.' seguido de aspas/parênteses fechando)
    base_punct = punct.rstrip("”\"'»)]")
    if base_punct != ".":
        return False

    pos_ponto = pos_fim_pont - len(punct)
    antes = texto[:pos_ponto]
    depois = texto[pos_depois_espaco:]

    if not depois:
        return False

    # Número decimal / separador de milhar / ordinal: "3.14", "1.500", "2.º"
    if _RE_NUMERO_ANTES_PONTO.search(antes):
        if depois[0].isdigit() or _RE_PONTO_ORDINAL.match(depois):
            return True

    # Abreviação composta: "p. ex.", "a.C.", "d.C.", "i.e."
    trecho_com_ponto = texto[max(0, pos_ponto - 16):pos_ponto + 1]
    if _RE_ABREV_COMPOSTA.search(trecho_com_ponto):
        return True

    # "p. ex." - caso específico do "p." seguido de "ex."
    if antes.endswith("p") and (not antes[:-1] or not antes[:-1][-1].isalpha()):
        if re.match(r"^ex\.", depois, re.IGNORECASE):
            return True

    # Inicial isolada: "J. K. Rowling", "M. Assis"
    if _RE_SO_INICIAL.search(antes):
        return True

    # Abreviação simples
    m_pal = _RE_PALAVRA_ANTES_PONTO.search(antes)
    if m_pal:
        palavra = m_pal.group(1).lower()
        if palavra in ABREVIACOES_SIMPLES:
            # Se a palavra é uma abreviação comum (ex: Sr., Dra., etc., p.)
            # e a frase continua na sequência, não corta.
            # Exceção: se for "etc." seguido de travessão de diálogo.
            if depois[0] in ("—", "–"):
                return False
            if palavra in ABREVIACOES_AMBIGUAS:
                return depois[0].islower() or depois[0].isdigit()
            return True

    return False


def _dividir_frase_longa(frase: str, max_chars: int = TAMANHO_MAX_FRASE) -> list[str]:
    """Divide frases com mais de max_chars em vírgula, ponto e vírgula, dois-pontos ou espaço."""
    frase = frase.strip()
    if len(frase) <= max_chars:
        return [frase] if frase else []

    partes: list[str] = []
    restante = frase

    while len(restante) > max_chars:
        janela = restante[:max_chars]
        corte = -1

        # Prioridade 1: ponto e vírgula ou dois-pontos (idealmente na segunda metade)
        min_pos = max_chars // 3
        for sep in ("; ", ": "):
            idx = janela.rfind(sep)
            if idx >= min_pos:
                corte = idx + 1  # inclui o separador na parte atual
                break

        # Prioridade 2: vírgula ou travessão com espaço
        if corte == -1:
            for sep in (", ", " — ", " – "):
                idx = janela.rfind(sep)
                if idx >= min_pos:
                    corte = idx + 1 if sep == ", " else idx + len(sep)
                    break

        # Prioridade 3: qualquer vírgula/ponto-e-vírgula mais cedo
        if corte == -1:
            for sep in ("; ", ", "):
                idx = janela.rfind(sep)
                if idx > 0:
                    corte = idx + 1
                    break

        # Prioridade 4: espaço
        if corte == -1:
            idx = janela.rfind(" ")
            if idx > 0:
                corte = idx
            else:
                # Palavra gigante sem espaço: corta em max_chars
                corte = max_chars

        pedaco = restante[:corte].strip()
        if pedaco:
            partes.append(pedaco)
        restante = restante[corte:].strip()

    if restante:
        partes.append(restante)

    return partes


def dividir_em_frases(texto: str, max_chars: int = TAMANHO_MAX_FRASE) -> list[str]:
    """Divide um bloco de texto em frases em português sem perder conteúdo."""
    limpo = limpar_linha(texto)
    if not limpo:
        return []

    brutas: list[str] = []
    inicio = 0

    for m in _RE_CANDIDATO_FIM.finditer(limpo):
        punct = m.group(1)
        pos_fim_pont = m.end(1)
        pos_depois_espaco = m.end()

        if _eh_nao_quebra(limpo, pos_fim_pont, punct, pos_depois_espaco):
            continue

        frase = limpo[inicio:pos_fim_pont].strip()
        if frase:
            brutas.append(frase)
        inicio = pos_depois_espaco

    resto = limpo[inicio:].strip()
    if resto:
        brutas.append(resto)

    # Garante limite de tamanho por frase
    resultado: list[str] = []
    for f in brutas:
        resultado.extend(_dividir_frase_longa(f, max_chars=max_chars))

    return resultado
