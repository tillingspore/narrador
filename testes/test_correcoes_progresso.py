"""Progresso percentual da biblioteca (correção F1)."""

from __future__ import annotations

from fastapi.testclient import TestClient

from servidor.biblioteca import calcular_progresso_pct
from .conftest import MARCADORES, aguardar_livro


def test_calcular_progresso_pct():
    assert calcular_progresso_pct(0, 0, [80]) == 0
    assert calcular_progresso_pct(0, 60, [80]) == 75
    assert calcular_progresso_pct(1, 1, [3, 2]) == 80
    assert calcular_progresso_pct(0, 0, []) == 0


def test_progresso_pct_na_listagem(client: TestClient):
    r = client.post("/api/livros/texto", json={"titulo": "Progresso", "texto": "\n\n".join(MARCADORES)})
    livro_id = r.json()["id"]
    livro = aguardar_livro(client, livro_id)
    total = sum(c["frases"] for c in livro["capitulos"])

    def pct() -> float:
        lista = client.get("/api/livros").json()
        return next(item for item in lista if item["id"] == livro_id)["progresso_pct"]

    assert pct() == 0
    client.put(f"/api/livros/{livro_id}/progresso", json={"capitulo": 0, "frase": 2})
    assert pct() == round(100 * 2 / total, 2)
