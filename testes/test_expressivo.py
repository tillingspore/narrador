"""Fila da voz com emoção, com um gerador de mentira no lugar do modelo."""

from __future__ import annotations

import sys
import time
from pathlib import Path

import pytest

from servidor.emocao import EMOCAO_MAXIMA, interpretar
from servidor.expressivo import Descartado, FilaExpressiva, Item, MotorIndisponivel

FALSO = """
import json, sys, time
print(json.dumps({"pronto": True}), flush=True)
for l in sys.stdin:
    itens = json.loads(l)["itens"]
    open(sys.argv[1], "a").write("|".join(i["texto"] for i in itens) + "\\n")
    if any(i["texto"] == "CAIR" for i in itens): sys.exit(1)
    time.sleep(0.3)
    for n, i in enumerate(itens):
        if i["texto"] == "RUIM": print(json.dumps({"i": n, "ok": False, "erro": "falhou"}), flush=True); continue
        if i["texto"] == "LENTA": time.sleep(2)
        open(i["destino"], "w").write(i["texto"]); print(json.dumps({"i": n, "ok": True}), flush=True)
"""


@pytest.fixture()
def cena(tmp_path: Path):
    diario = tmp_path / "diario.txt"
    fila = FilaExpressiva([sys.executable, "-c", FALSO, str(diario)])

    def itens(*nomes: str, de: int = 0, livro: str = "l"):
        return [Item(tmp_path / livro / "v" / n, (livro, "v"), (0, de + k), n, "w", 0.5, 0.2)
                for k, n in enumerate(nomes)]

    yield fila, itens, lambda: diario.read_text().splitlines()
    fila.fechar()


def _esperar(cond, prazo=5.0):
    fim = time.monotonic() + prazo
    while not cond():
        assert time.monotonic() < fim
        time.sleep(0.02)


def test_adianta_as_proximas_na_ordem(cena, tmp_path: Path):
    fila, itens, diario = cena
    assert fila.pedir(itens(*"abcdefgh"), True).result(5).read_text() == "a"
    _esperar(lambda: (tmp_path / "l/v/h").exists())
    assert diario() == ["a", "b|c|d|e", "f|g|h"]


def test_pular_descarta_o_que_ficou_para_tras(cena):
    fila, itens, diario = cena
    fila.pedir(itens(*"abcd"), True)
    _esperar(lambda: fila._gerando)
    velha = fila.pedir(itens("e", de=4), False)
    assert fila.pedir(itens("x", "y", de=50), True).result(5).name == "x"
    with pytest.raises(Descartado):
        velha.result(1)
    assert diario()[:2] == ["a", "x"]


def test_mesma_frase_pedida_duas_vezes_gera_uma(cena):
    fila, itens, diario = cena
    um, dois = fila.pedir(itens("a"), True), fila.pedir(itens("a"), False)
    assert um.result(5) == dois.result(5)
    assert diario() == ["a"]


def test_falha_e_queda_do_gerador_nao_travam_a_fila(cena):
    fila, itens, _ = cena
    with pytest.raises(RuntimeError, match="falhou"):
        fila.pedir(itens("RUIM"), True).result(5)
    with pytest.raises(RuntimeError, match="parou de responder"):
        fila.pedir(itens("CAIR"), True).result(5)
    assert fila.pedir(itens("ok"), True).result(5).read_text() == "ok"


def test_livro_excluido_durante_a_geracao_nao_deixa_restos(cena, tmp_path: Path):
    fila, itens, _ = cena
    f = fila.pedir(itens("a"), True)
    _esperar(lambda: fila._gerando)
    fila.esquecer("l")
    with pytest.raises(Descartado, match="excluído"):
        f.result(5)
    _esperar(lambda: not fila._gerando)
    assert not (tmp_path / "l").exists()


def test_emocao_acompanha_a_escrita():
    calma = interpretar("A casa ficava no fim da rua.")
    grito = interpretar("— Socorro! — gritou ela.")
    suspense = interpretar("Alguém respirava no escuro...")
    assert calma[0] < suspense[0] < grito[0] <= EMOCAO_MAXIMA
    assert suspense[1] > calma[1]


def test_fundo_cede_a_vez_e_sobrevive_ao_pulo(cena):
    fila, itens, diario = cena
    fila.pedir(itens("a"), True)
    _esperar(lambda: fila._gerando)
    fundo = fila.pedir(itens("m", "n"), False, fundo=True)
    assert fila.pedir(itens("x", "y", "z", de=50), True).result(5).name == "x"
    assert fundo.result(5).name == "m"
    assert diario()[:3] == ["a", "x", "y|z"]


def test_modelo_que_nao_abre_e_avisado(tmp_path: Path):
    aviso = "import json; print(json.dumps({'pronto': False, 'erro': 'sem arquivo'}))"
    fila = FilaExpressiva([sys.executable, "-c", aviso])
    with pytest.raises(MotorIndisponivel, match="sem arquivo"):
        fila.pedir([Item(tmp_path / "l/v/a", ("l", "v"), (0, 0), "a", "w", 0.5, 0.2)], True).result(5)
    fila.fechar()


def test_fundo_respeita_a_ordem_pedida_ao_dar_a_volta(cena, tmp_path: Path):
    fila, itens, diario = cena
    fila.pedir(itens("fim", de=90) + itens("comeco", de=0), False, fundo=True).result(5)
    _esperar(lambda: (tmp_path / "l/v/comeco").exists())
    assert diario() == ["fim", "comeco"]


def test_cada_frase_e_entregue_sem_esperar_o_lote(cena):
    fila, itens, diario = cena
    fila.pedir(itens("a", "b", "LENTA"), True)
    fila.pedir(itens("b", "LENTA", de=1), False).result(1.5)  # o lote inteiro levaria mais de 2 s
    assert diario() == ["a", "b|LENTA"]
