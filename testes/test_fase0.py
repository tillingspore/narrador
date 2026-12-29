"""Testes da Fase 0: lockfile, script de modelos, limites de texto/MOBI e Origin com porta."""

from __future__ import annotations

import hashlib
import http.server
import threading
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from ferramentas import obter_modelos
from servidor.config import LIMITE_DESCOMPACTADO_BYTES, LIMITE_TEXTO_CARACTERES
from servidor.extratores import mobi as extrator_mobi
from servidor.extratores.modelos import ErroExtracao


def test_requirements_lock_travado():
    lock = Path(__file__).resolve().parent.parent / "requirements.lock"
    assert lock.is_file()
    linhas = [ln.strip() for ln in lock.read_text(encoding="utf-8").splitlines() if ln.strip()]
    assert len(linhas) >= 10
    assert all("==" in ln for ln in linhas)


def test_origin_exige_mesma_porta_do_host(client: TestClient):
    # POST, PUT e DELETE com outra porta local recebem 403
    r_post = client.post(
        "/api/livros/texto",
        json={"titulo": "T", "texto": "Conteúdo válido."},
        headers={"Host": "127.0.0.1:8756", "Origin": "http://127.0.0.1:9999"},
    )
    assert r_post.status_code == 403

    r_post_lh = client.post(
        "/api/livros/texto",
        json={"titulo": "T", "texto": "Conteúdo válido."},
        headers={"Host": "127.0.0.1:8756", "Origin": "http://localhost:9999"},
    )
    assert r_post_lh.status_code == 403

    r_put = client.put(
        "/api/livros/inexistente/progresso",
        json={"capitulo": 0, "frase": 0},
        headers={"Host": "127.0.0.1:8756", "Origin": "http://127.0.0.1:8080"},
    )
    assert r_put.status_code == 403

    r_del = client.delete(
        "/api/livros/inexistente",
        headers={"Host": "127.0.0.1:8756", "Origin": "http://localhost:80"},
    )
    assert r_del.status_code == 403

    # Origin sem porta explícita (porta 80) difere de Host com porta 8756
    r_sem_porta = client.post(
        "/api/livros/texto",
        json={"titulo": "T", "texto": "Conteúdo válido."},
        headers={"Host": "127.0.0.1:8756", "Origin": "http://127.0.0.1"},
    )
    assert r_sem_porta.status_code == 403

    # Origin com mesma porta (127.0.0.1 ou localhost) é aceito
    r_ok_ip = client.post(
        "/api/livros/texto",
        json={"titulo": "OK IP", "texto": "Um texto simples."},
        headers={"Host": "127.0.0.1:8756", "Origin": "http://127.0.0.1:8756"},
    )
    assert r_ok_ip.status_code == 202

    r_ok_lh = client.post(
        "/api/livros/texto",
        json={"titulo": "OK LH", "texto": "Outro texto simples."},
        headers={"Host": "127.0.0.1:8756", "Origin": "http://localhost:8756"},
    )
    assert r_ok_lh.status_code == 202

    # Sem Origin continua aceito
    r_sem_origin = client.post(
        "/api/livros/texto",
        json={"titulo": "Sem Origin", "texto": "Texto sem cabeçalho Origin."},
        headers={"Host": "127.0.0.1:8756"},
    )
    assert r_sem_origin.status_code == 202


def test_limite_texto_colado_413(client: TestClient):
    assert LIMITE_TEXTO_CARACTERES == 10_000_000
    texto_grande = "a" * (LIMITE_TEXTO_CARACTERES + 1)
    r = client.post(
        "/api/livros/texto",
        json={"titulo": "Grande", "texto": texto_grande},
    )
    assert r.status_code == 413
    detail = r.json()["detail"].lower()
    assert "limite" in detail
    assert "10 milh" in detail


def test_limite_descompactado_mobi(tmp_path: Path, monkeypatch: pytest.MonkeyPatch):
    assert LIMITE_DESCOMPACTADO_BYTES == 2 * 1024 * 1024 * 1024
    pasta_extraida = tmp_path / "mobi_tmp"
    pasta_extraida.mkdir()
    html = pasta_extraida / "book.html"
    html.write_bytes(b"x" * 2048)

    def fake_extract(_caminho: str):
        return str(pasta_extraida), str(html)

    monkeypatch.setattr(extrator_mobi.mobi, "extract", fake_extract)

    with pytest.raises(ErroExtracao, match="2 GB"):
        extrator_mobi.extrair_mobi(
            tmp_path / "falso.mobi",
            titulo_padrao="Falso",
            limite_bytes=1024,
        )
    assert not pasta_extraida.exists()


def test_obter_modelos_verificar_e_baixar(tmp_path: Path, capsys: pytest.CaptureFixture[str]):
    assert len(obter_modelos.MANIFESTO) > 0
    for item in obter_modelos.MANIFESTO:
        assert item["caminho"]
        assert isinstance(item["tamanho"], int) and item["tamanho"] > 0
        assert isinstance(item["sha256"], str) and len(item["sha256"]) == 64

    conteudo = b"modelo-de-teste-fase-0"
    sha_ok = hashlib.sha256(conteudo).hexdigest()

    # Servir arquivo por HTTP local para testar download com conferência de hash
    pasta_http = tmp_path / "http"
    pasta_http.mkdir()
    (pasta_http / "ok.bin").write_bytes(conteudo)
    (pasta_http / "corrupto.bin").write_bytes(b"bytes-errados-mesmo-tam")

    class Handler(http.server.SimpleHTTPRequestHandler):
        def __init__(self, *args, **kwargs):
            super().__init__(*args, directory=str(pasta_http), **kwargs)

        def log_message(self, format, *args):
            pass

    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    porta = server.server_address[1]
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        manifesto_ok = (
            {
                "caminho": "sub/ok.bin",
                "tamanho": len(conteudo),
                "sha256": sha_ok,
                "url": f"http://127.0.0.1:{porta}/ok.bin",
                "como_obter": "http local",
            },
            {
                "caminho": "emocao/sem_url.onnx",
                "tamanho": 10,
                "sha256": "0" * 64,
                "url": None,
                "como_obter": "Gere com expressivo/converter.py.",
            },
        )
        base = tmp_path / "modelos"
        # --verificar falha quando ausente
        assert obter_modelos.executar(base=base, manifesto=manifesto_ok, somente_verificar=True) == 1
        # Sem --verificar baixa o que tem URL e explica o que não tem
        assert obter_modelos.executar(base=base, manifesto=manifesto_ok, somente_verificar=False) == 1
        assert (base / "sub/ok.bin").read_bytes() == conteudo
        err = capsys.readouterr().err
        assert "expressivo/converter.py" in err

        # Download com hash incorreto não grava o arquivo final nem deixa .tmp
        manifesto_ruin = (
            {
                "caminho": "sub/ruin.bin",
                "tamanho": len(b"bytes-errados-mesmo-tam"),
                "sha256": "f" * 64,
                "url": f"http://127.0.0.1:{porta}/corrupto.bin",
                "como_obter": "http local",
            },
        )
        assert obter_modelos.executar(base=base, manifesto=manifesto_ruin, somente_verificar=False) == 1
        assert not (base / "sub/ruin.bin").exists()
        assert list((base / "sub").glob("*.tmp")) == []
    finally:
        server.shutdown()
        server.server_close()
