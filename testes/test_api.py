"""Testes da API HTTP, segurança, persistência e ciclo de vida."""

from __future__ import annotations

import sqlite3
from pathlib import Path

from fastapi.testclient import TestClient

from servidor.app import criar_app
from .conftest import MARCADORES, aguardar_livro, conferir_ordem_marcadores, gerar_epub_teste, texto_completo_livro


def test_formatos_e_vozes(client: TestClient):
    r_fmt = client.get("/api/formatos")
    assert r_fmt.status_code == 200
    dados_fmt = r_fmt.json()
    assert ".epub" in dados_fmt["extensoes"]
    assert ".pdf" in dados_fmt["extensoes"]
    assert isinstance(dados_fmt["indisponiveis"], list)

    r_vozes = client.get("/api/vozes")
    assert r_vozes.status_code == 200
    vozes = r_vozes.json()
    assert any(v["id"] == "piper:faber" and v["padrao"] for v in vozes)


def test_importar_epub_capa_audio_cache_e_exclusao(client: TestClient, dir_dados: Path, tmp_path: Path):
    arq = gerar_epub_teste(tmp_path / "meu_livro.epub")
    with open(arq, "rb") as f:
        r_imp = client.post(
            "/api/livros",
            files={"arquivo": ("meu_livro.epub", f, "application/epub+zip")},
        )
    assert r_imp.status_code == 202
    livro_id = r_imp.json()["id"]
    assert 0 <= r_imp.json()["cor"] <= 7

    livro = aguardar_livro(client, livro_id)
    assert livro["status"] == "pronto", livro.get("erro")
    assert livro["tem_capa"] is True
    assert len(livro["capitulos"]) == 3
    conferir_ordem_marcadores(texto_completo_livro(client, livro_id))

    # Capa
    r_capa = client.get(f"/api/livros/{livro_id}/capa")
    assert r_capa.status_code == 200
    assert r_capa.headers["content-type"].startswith("image/")

    # Antes de preparar: áudio não sintetiza sob demanda (409)
    r_409 = client.get(f"/api/livros/{livro_id}/audio/0/0?voz=piper:faber")
    assert r_409.status_code == 409

    # Prepara o livro e aguarda ficar pronto para ouvir
    assert client.post(f"/api/livros/{livro_id}/geracao", json={"voz": "piper:faber"}).status_code == 200
    import time
    limite = time.monotonic() + 30.0
    while time.monotonic() < limite:
        st = client.get(f"/api/livros/{livro_id}/geracao?voz=piper:faber").json()
        if st["pronto"]:
            break
        time.sleep(0.05)
    assert st["pronto"] is True

    # Áudio pronto servido do cache (OGG/Opus)
    r_a1 = client.get(f"/api/livros/{livro_id}/audio/0/0?voz=piper:faber")
    assert r_a1.status_code == 200
    assert r_a1.headers["content-type"] == "audio/ogg"
    assert r_a1.headers["x-cache"] == "hit"
    assert r_a1.content[:4] == b"OggS"

    r_a2 = client.get(f"/api/livros/{livro_id}/audio/0/0?voz=piper:faber")
    assert r_a2.status_code == 200
    assert r_a2.headers["x-cache"] == "hit"

    cache_livro = dir_dados / "cache" / livro_id
    assert cache_livro.exists()

    # Exclusão remove livro e cache
    r_del = client.delete(f"/api/livros/{livro_id}")
    assert r_del.status_code == 204
    assert client.get(f"/api/livros/{livro_id}").status_code == 404
    assert not cache_livro.exists()


def test_progresso_persistido_apos_reiniciar(dir_dados: Path):
    app1 = criar_app(dir_dados=dir_dados)
    with TestClient(app1, base_url="http://127.0.0.1:8756") as c1:
        r = c1.post(
            "/api/livros/texto",
            json={"titulo": "Persistência", "texto": "\n\n".join(MARCADORES)},
        )
        assert r.status_code == 202
        livro_id = r.json()["id"]
        livro = aguardar_livro(c1, livro_id)
        assert livro["status"] == "pronto"

        r_prog = c1.put(f"/api/livros/{livro_id}/progresso", json={"capitulo": 0, "frase": 2})
        assert r_prog.status_code == 204

    # Recria o app (simula reinício)
    app2 = criar_app(dir_dados=dir_dados)
    with TestClient(app2, base_url="http://127.0.0.1:8756") as c2:
        r_get = c2.get(f"/api/livros/{livro_id}")
        assert r_get.status_code == 200
        dados = r_get.json()
        assert dados["capitulo"] == 0
        assert dados["frase"] == 2
        assert dados["aberto_em"] is not None


def test_recuperacao_processando_ao_reiniciar(dir_dados: Path):
    db_path = dir_dados / "narrador.db"
    # Cria o banco via app e injeta um livro travado em 'processando'
    app1 = criar_app(dir_dados=dir_dados)
    with TestClient(app1, base_url="http://127.0.0.1:8756"):
        pass

    conn = sqlite3.connect(str(db_path))
    conn.execute(
        """
        INSERT INTO livros (id, titulo, autor, formato, status, etapa, fracao, criado_em)
        VALUES ('travado123', 'Livro Travado', '', '.pdf', 'processando', 'OCR', 0.4, '2026-01-01T00:00:00+00:00')
        """
    )
    conn.commit()
    conn.close()

    app2 = criar_app(dir_dados=dir_dados)
    with TestClient(app2, base_url="http://127.0.0.1:8756") as c2:
        r = c2.get("/api/livros/travado123")
        assert r.status_code == 200
        assert r.json()["status"] == "erro"
        assert r.json()["erro"]


def test_seguranca_host_origin_nome_malicioso_e_corrompido(client: TestClient, dir_dados: Path):
    # Host rejeitado
    r_host = client.get("/api/formatos", headers={"Host": "evil.example.com"})
    assert r_host.status_code == 403

    # Origin rejeitado em mutação
    r_orig = client.post(
        "/api/livros/texto",
        json={"titulo": "X", "texto": "Y"},
        headers={"Origin": "https://evil.example.com"},
    )
    assert r_orig.status_code == 403

    # Nome de arquivo malicioso não escapa da pasta
    r_mal = client.post(
        "/api/livros",
        files={"arquivo": ("../../etc/passwd.txt", b"Ola mundo acentuado!", "text/plain")},
    )
    assert r_mal.status_code == 202
    livro_mal = aguardar_livro(client, r_mal.json()["id"])
    assert livro_mal["status"] == "pronto"
    assert not any("passwd" in p.name for p in dir_dados.rglob("*"))

    # Arquivo corrompido vira status 'erro' sem derrubar o servidor
    r_cor = client.post(
        "/api/livros",
        files={"arquivo": ("quebrado.epub", b"PK\x03\x04lixo_corrompido_123", "application/epub+zip")},
    )
    assert r_cor.status_code == 202
    livro_cor = aguardar_livro(client, r_cor.json()["id"])
    assert livro_cor["status"] == "erro"
    assert livro_cor["erro"]
