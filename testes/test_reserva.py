"""Reserva de áudio: quanto falta para tocar sem parar."""

from __future__ import annotations

import numpy as np
import soundfile as sf

from servidor.vozes import Sintetizador

VOZ = "chatterbox:contadora"


class FilaFalsa:
    ritmo = 2.0

    def __init__(self):
        self.pedidos = []

    def pedir(self, itens, urgente, fundo=False):
        self.pedidos.append([i.texto for i in itens])


def test_espera_ate_ter_reserva_e_depois_libera(tmp_path):
    s = Sintetizador(tmp_path)
    s.fila = fila = FilaFalsa()
    frases = [(0, i, f"Frase número {i} " + "a" * 100) for i in range(50)]
    itens = s._itens_expressivos("l", VOZ, frases)

    def gravar(item, seg=8.0):
        item.caminho.parent.mkdir(parents=True, exist_ok=True)
        sf.write(item.caminho, np.zeros(int(seg * 24000), np.float32), 24000, format="OGG", subtype="OPUS")

    r = s.reserva("l", VOZ, frases, 1.0)
    assert not r["pode_tocar"] and not r["atual_pronta"] and r["espera_seg"] > 0
    assert fila.pedidos == []  # reserva não sintetiza mais sob demanda

    gravar(itens[0])
    gravar(itens[2])  # solta não conta: a leitura para no buraco
    r = s.reserva("l", VOZ, frases, 1.0)
    assert r["atual_pronta"] and not r["pode_tocar"] and 7.5 < r["pronto_seg"] < 8.5

    for item in itens[:30]:
        gravar(item)
    r = s.reserva("l", VOZ, frases, 1.0)
    assert r["pode_tocar"] and r["pronto_seg"] >= r["alvo_seg"]

    mais_rapido = s.reserva("l", VOZ, frases, 2.0)
    assert mais_rapido["alvo_seg"] > r["alvo_seg"]
