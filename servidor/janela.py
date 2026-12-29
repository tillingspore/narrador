"""Regra pura de armazenamento em janela (docs/PROJETO.md, seção 6)."""

from __future__ import annotations

from collections.abc import Sequence
from dataclasses import dataclass
from typing import Literal

Modo = Literal["inteiro", "janela"]

MIB = 1024 * 1024


@dataclass(frozen=True)
class Bloco:
    indice: int
    capitulo: int
    bytes: int
    segundos: int | float
    pronto: bool = False


@dataclass(frozen=True)
class Config:
    limite: int = 100 * MIB
    teto: int = 150 * MIB
    minimo_segundos: int | float = 3600
    capitulos_atras: int = 2
    blocos_ouvidos_minimos: int = 2


@dataclass(frozen=True)
class Plano:
    modo: Modo
    apagar: list[int]
    gerar: list[int]
    pronto: bool


def _validar(blocos: Sequence[Bloco], posicao: int, modo: Modo, cfg: Config) -> None:
    if modo not in ("inteiro", "janela"):
        raise ValueError(f"modo inválido: {modo!r}")
    if cfg.limite < 0:
        raise ValueError("cfg.limite deve ser >= 0")
    if cfg.teto < cfg.limite:
        raise ValueError("cfg.teto deve ser >= cfg.limite")
    if cfg.minimo_segundos < 0:
        raise ValueError("cfg.minimo_segundos deve ser >= 0")
    if cfg.capitulos_atras < 0:
        raise ValueError("cfg.capitulos_atras deve ser >= 0")
    if cfg.blocos_ouvidos_minimos < 0:
        raise ValueError("cfg.blocos_ouvidos_minimos deve ser >= 0")
    if not blocos:
        raise ValueError("blocos não pode ser vazio")
    if not (0 <= posicao < len(blocos)):
        raise ValueError(f"posicao fora do intervalo: {posicao}")

    cap_anterior: int | None = None
    for i, bloco in enumerate(blocos):
        if bloco.indice != i:
            raise ValueError(f"índice esperado {i}, recebido {bloco.indice}")
        if bloco.bytes < 0 or bloco.segundos < 0:
            raise ValueError(f"bytes e segundos devem ser >= 0 no bloco {i}")
        if cap_anterior is not None and bloco.capitulo < cap_anterior:
            raise ValueError(f"capítulo decrescente no bloco {i}")
        cap_anterior = bloco.capitulo


def planejar(
    blocos: Sequence[Bloco],
    posicao: int,
    modo: Modo = "inteiro",
    ja_pronto: bool = False,
    confirmada: bool = True,
    cfg: Config = Config(),
    preservar: bool = False,
) -> Plano:
    """Planeja quais blocos apagar e gerar a partir da posição de leitura.

    Função pura, sem E/S.

    Contrato com o chamador: ao apagar um bloco que já foi gerado, o chamador
    deve guardar o último tamanho real (``bytes`` e ``segundos``) em vez de
    restaurar a estimativa inicial. Isso garante a convergência quando o
    tamanho real de um bloco supera o estimado e ultrapassa ``cfg.teto``.
    """
    _validar(blocos, posicao, modo, cfg)
    n = len(blocos)

    if preservar or sum(b.bytes for b in blocos) <= cfg.limite:
        pendentes = [b.indice for b in blocos if not b.pronto]
        return Plano(modo="inteiro", apagar=[], gerar=pendentes, pronto=not pendentes)

    # Soma passa do limite (e preservar=False): opera em modo janela.

    # Prioridades (1) p, sempre; (2) blocos a partir de p até somar minimo_segundos.
    m_end = posicao
    soma_seg = blocos[posicao].segundos
    while soma_seg < cfg.minimo_segundos and m_end + 1 < n:
        m_end += 1
        soma_seg += blocos[m_end].segundos
    obrigatorios = list(range(posicao, m_end + 1))

    if not confirmada:
        gerar = [i for i in obrigatorios if not blocos[i].pronto]
        pronto = blocos[posicao].pronto and (not gerar or ja_pronto)
        return Plano(modo="janela", apagar=[], gerar=gerar, pronto=pronto)

    cap_atual = blocos[posicao].capitulo
    cap_minimo = cap_atual - cfg.capitulos_atras

    # Nunca apaga os blocos_ouvidos_minimos imediatamente antes de p.
    inicio_protegido = max(0, posicao - cfg.blocos_ouvidos_minimos)
    protegidos_atras = {
        i for i in range(inicio_protegido, posicao) if blocos[i].pronto
    }

    antigos_apagar: list[int] = []
    hist_elegiveis: list[int] = []
    for i in range(posicao):
        if not blocos[i].pronto or i in protegidos_atras:
            continue
        if blocos[i].capitulo < cap_minimo:
            antigos_apagar.append(i)
        else:
            hist_elegiveis.append(i)

    # Prioridade (3): manter o já lido de c antes de p, c-1, ..., c-capitulos_atras,
    # do mais recente ao mais antigo, até o limite junto com (1), (2) e protegidos.
    uso_obrigatorios = sum(blocos[i].bytes for i in obrigatorios)
    uso_protegidos = sum(blocos[i].bytes for i in protegidos_atras)
    uso = uso_obrigatorios + uso_protegidos

    hist_mantidos: set[int] = set()
    hist_apagar_rev: list[int] = []
    estourou_hist = False
    for i in reversed(hist_elegiveis):
        if not estourou_hist and uso + blocos[i].bytes <= cfg.limite:
            hist_mantidos.add(i)
            uso += blocos[i].bytes
        else:
            estourou_hist = True
            hist_apagar_rev.append(i)
    hist_apagar = list(reversed(hist_apagar_rev))

    uso_historia = uso_protegidos + sum(blocos[i].bytes for i in hist_mantidos)

    # Prioridade (4): o que sobrar vai para a frente de forma contínua a partir de p.
    frente = list(obrigatorios)
    k = m_end + 1
    while k < n and uso < cfg.limite:
        if uso + blocos[k].bytes > cfg.teto:
            break
        frente.append(k)
        uso += blocos[k].bytes
        k += 1

    # Avança bloco a bloco até fechar o capítulo em que o limite foi atingido,
    # enquanto uso + bloco <= teto.
    cap_limite: int | None = None
    acc = uso_historia
    for i in frente:
        if acc < cfg.limite <= acc + blocos[i].bytes:
            cap_limite = blocos[i].capitulo
            break
        acc += blocos[i].bytes

    if cap_limite is not None and blocos[frente[-1]].capitulo == cap_limite:
        while k < n and blocos[k].capitulo == cap_limite:
            if uso + blocos[k].bytes > cfg.teto:
                break
            frente.append(k)
            uso += blocos[k].bytes
            k += 1

    # Prontos além da frente contínua: só ficam se ainda couberem no limite.
    frente_apagar_asc: list[int] = []
    estourou_frente = False
    for i in range(k, n):
        if not blocos[i].pronto:
            continue
        if not estourou_frente and uso + blocos[i].bytes <= cfg.limite:
            uso += blocos[i].bytes
        else:
            estourou_frente = True
            frente_apagar_asc.append(i)
    frente_apagar = list(reversed(frente_apagar_asc))

    apagar = antigos_apagar + frente_apagar + hist_apagar
    gerar = [i for i in frente if not blocos[i].pronto]
    pronto = blocos[posicao].pronto and (not gerar or ja_pronto)
    return Plano(modo="janela", apagar=apagar, gerar=gerar, pronto=pronto)
