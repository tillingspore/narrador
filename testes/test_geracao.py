"""Testes de áudio OGG/Opus, migração de cache WAV, geração em segundo plano e download WAV."""

from __future__ import annotations

import io
import sqlite3
import threading
import time
import wave
from pathlib import Path
from unittest.mock import patch

import numpy as np
import soundfile as sf
from fastapi.testclient import TestClient

from servidor import audio
from servidor.app import criar_app
from servidor.biblioteca import Biblioteca
from servidor.geracao import GeradorLivros
from servidor.vozes import Sintetizador, migrar_cache_wav_para_opus
from .conftest import aguardar_livro


def _criar_livro_texto(client: TestClient, titulo: str, texto: str) -> dict:
    r = client.post("/api/livros/texto", json={"titulo": titulo, "texto": texto})
    assert r.status_code == 202
    livro = aguardar_livro(client, r.json()["id"])
    assert livro["status"] == "pronto", livro.get("erro")
    return livro


def _esperar_geracao(
    client: TestClient,
    livro_id: str,
    estados: set[str | None],
    voz: str = "piper:faber",
    timeout: float = 30.0,
) -> dict:
    limite = time.monotonic() + timeout
    ultimo = None
    while time.monotonic() < limite:
        r = client.get(f"/api/livros/{livro_id}/geracao", params={"voz": voz})
        assert r.status_code == 200
        ultimo = r.json()
        if ultimo["estado"] in estados:
            return ultimo
        time.sleep(0.08)
    raise AssertionError(f"Tempo esgotado esperando estado em {estados}. Último: {ultimo}")


def test_audio_opus_reamostra_tmp_e_tamanho_menor_que_20_porcento_do_wav(tmp_path: Path):
    # Testa gravar em extensão .tmp com 22050 Hz (Piper) -> reamostrado para 24000 Hz mono Opus
    sint = Sintetizador(tmp_path / "cache")
    frase = (
        "A manhã trouxera silêncio e café fresco à varanda enquanto o sol iluminava as folhas "
        "verdes do quintal silencioso."
    )
    arq_opus, hit = sint.obter_audio("livro_tam", "piper:faber", frase)
    assert not hit
    assert arq_opus.suffix == ".opus"
    assert audio.eh_ogg(arq_opus)

    amostras_opus, taxa_opus = audio.ler(arq_opus)
    assert taxa_opus == 24000
    assert amostras_opus.ndim == 1
    assert amostras_opus.size > 0

    # Compara com WAV PCM16 24 kHz de mesma duração
    wav_equivalente = tmp_path / "equiv.wav"
    sf.write(str(wav_equivalente), amostras_opus, 24000, format="WAV", subtype="PCM_16")
    razao = arq_opus.stat().st_size / wav_equivalente.stat().st_size
    assert razao < 0.20, f"Opus ficou grande demais: {razao:.3f} (>= 0.20)"

    # Testa gravar() diretamente em arquivo .tmp a 22050 Hz (estéreo -> mono)
    t = np.linspace(0.0, 1.0, 22050, endpoint=False, dtype=np.float32)
    estereo = np.column_stack([0.4 * np.sin(2 * np.pi * 440 * t), 0.2 * np.sin(2 * np.pi * 880 * t)])
    destino_tmp = tmp_path / "qualquer.tmp"
    audio.gravar(destino_tmp, estereo, 22050)
    assert audio.eh_ogg(destino_tmp)
    lido, taxa_lida = audio.ler(destino_tmp)
    assert taxa_lida == 24000
    assert lido.ndim == 1
    assert abs((lido.size / taxa_lida) - 1.0) < 0.05


def test_migracao_wav_para_opus_na_subida_e_corrompido_ignorado(dir_dados: Path):
    pasta_voz = dir_dados / "cache" / "livro_mig" / "piper_faber"
    pasta_voz.mkdir(parents=True, exist_ok=True)

    # Cria WAV válido de 1.2 s em 22050 Hz
    t = np.linspace(0.0, 1.2, int(22050 * 1.2), endpoint=False, dtype=np.float32)
    sinal = 0.5 * np.sin(2 * np.pi * 330 * t)
    wav_ok = pasta_voz / "abc123.wav"
    sf.write(str(wav_ok), sinal, 22050, format="WAV", subtype="PCM_16")

    # Cria WAV corrompido
    wav_ruim = pasta_voz / "corrompido.wav"
    wav_ruim.write_bytes(b"RIFFlixo_invalido_nao_e_wav")

    app = criar_app(dir_dados=dir_dados)
    with TestClient(app, base_url="http://127.0.0.1:8756"):
        opus_ok = pasta_voz / "abc123.opus"
        limite = time.monotonic() + 10.0
        while time.monotonic() < limite:
            if opus_ok.exists() and not wav_ok.exists():
                break
            time.sleep(0.05)

        assert opus_ok.exists(), "WAV válido não foi migrado para .opus"
        assert not wav_ok.exists(), "WAV original deveria ter sido apagado após validação"
        amostras_op, taxa_op = audio.ler(opus_ok)
        assert abs((amostras_op.size / taxa_op) - 1.2) <= 0.1

        # Corrompido é ignorado e permanece intacto sem gerar .opus
        assert wav_ruim.exists()
        assert not (pasta_voz / "corrompido.opus").exists()


def test_migracao_nao_apaga_wav_se_duracao_divergir(tmp_path: Path):
    pasta = tmp_path / "cache" / "l" / "v"
    pasta.mkdir(parents=True)
    wav_orig = pasta / "x.wav"
    sf.write(str(wav_orig), np.zeros(24000, dtype=np.float32), 24000, format="WAV", subtype="PCM_16")

    gravar_real = audio.gravar

    def gravar_curto(destino: Path, amostras: np.ndarray, taxa: int) -> None:
        # Grava metade da duração para forçar divergência > 0.1 s
        gravar_real(destino, np.zeros(6000, dtype=np.float32), 24000)

    with patch("servidor.vozes.audio.gravar", side_effect=gravar_curto):
        conv, ign = migrar_cache_wav_para_opus(tmp_path / "cache")

    assert conv == 0
    assert ign == 1
    assert wav_orig.exists()


def test_api_geracao_completa_frases_repetidas_wav_capitulo_e_seguranca(client: TestClient):
    texto = (
        "Capítulo 1\n\n"
        "Sol claro hoje. Sol claro hoje. Vento leve.\n\n"
        "Capítulo 2\n\n"
        "Noite tranquila."
    )
    livro = _criar_livro_texto(client, "Livro Completo", texto)
    livro_id = livro["id"]

    # Antes de preparar: estado null e download do capítulo devolve 409
    r_ini = client.get(f"/api/livros/{livro_id}/geracao", params={"voz": "piper:faber"})
    assert r_ini.status_code == 200
    d_ini = r_ini.json()
    assert d_ini["estado"] is None
    assert d_ini["prontas"] == 0
    assert d_ini["total"] == 6  # título + 3 frases no cap 1, título + 1 frase no cap 2
    assert d_ini["prontas_por_capitulo"] == [0, 0]

    r_409 = client.get(f"/api/livros/{livro_id}/audio/0.wav", params={"voz": "piper:faber"})
    assert r_409.status_code == 409

    # Proteção Host/Origin nas novas rotas
    assert client.get(
        f"/api/livros/{livro_id}/geracao",
        headers={"Host": "evil.example.com"},
    ).status_code == 403
    assert client.post(
        f"/api/livros/{livro_id}/geracao",
        json={"voz": "piper:faber"},
        headers={"Origin": "https://evil.example.com"},
    ).status_code == 403
    assert client.delete(
        f"/api/livros/{livro_id}/geracao",
        params={"voz": "piper:faber"},
        headers={"Origin": "https://evil.example.com"},
    ).status_code == 403

    # Inicia geração
    r_post = client.post(f"/api/livros/{livro_id}/geracao", json={"voz": "piper:faber"})
    assert r_post.status_code == 200

    fim = _esperar_geracao(client, livro_id, {"pronto"}, voz="piper:faber", timeout=30.0)
    assert fim["estado"] == "pronto"
    assert fim["prontas"] == fim["total"] == 6  # frase repetida conta!
    assert fim["prontas_por_capitulo"] == [4, 2]
    assert fim["bytes"] > 0

    # Listagem da biblioteca traz o resumo da geração
    livros = client.get("/api/livros").json()
    este = next(l for l in livros if l["id"] == livro_id)
    assert any(g["voz"] == "piper:faber" and g["estado"] == "pronto" for g in este["geracoes"])

    # Baixar capítulo 0 em WAV PCM16 24 kHz e conferir cabeçalho + duração igual à soma das frases
    r_wav = client.get(f"/api/livros/{livro_id}/audio/0.wav", params={"voz": "piper:faber"})
    assert r_wav.status_code == 200
    assert r_wav.headers["content-type"] == "audio/wav"
    wav_bytes = r_wav.content
    assert int(r_wav.headers["content-length"]) == len(wav_bytes)

    with wave.open(io.BytesIO(wav_bytes), "rb") as wf:
        assert wf.getnchannels() == 1
        assert wf.getsampwidth() == 2
        assert wf.getframerate() == 24000
        dur_wav = wf.getnframes() / wf.getframerate()
        assert len(wav_bytes) == 44 + wf.getnframes() * 2

    # Soma das durações das frases do capítulo 0
    cap0 = client.get(f"/api/livros/{livro_id}/capitulos/0").json()
    soma_dur = 0.0
    for bloco in cap0["blocos"]:
        for f in bloco["frases"]:
            r_f = client.get(f"/api/livros/{livro_id}/audio/0/{f['i']}", params={"voz": "piper:faber"})
            assert r_f.status_code == 200
            assert r_f.headers["x-cache"] == "hit"
            am, sr = sf.read(io.BytesIO(r_f.content), dtype="float32")
            soma_dur += len(am) / sr
    assert abs(dur_wav - soma_dur) < 0.02, f"Duração WAV ({dur_wav}) != soma frases ({soma_dur})"

    # DELETE /geracao apaga o áudio desta voz mas mantém o livro
    r_del = client.delete(f"/api/livros/{livro_id}/geracao", params={"voz": "piper:faber"})
    assert r_del.status_code == 204
    pos_del = client.get(f"/api/livros/{livro_id}/geracao", params={"voz": "piper:faber"}).json()
    assert pos_del["estado"] is None
    assert pos_del["prontas"] == 0
    assert pos_del["bytes"] == 0
    assert client.get(f"/api/livros/{livro_id}").status_code == 200


def test_pausa_e_retomada_durante_geracao(dir_dados: Path):
    app = criar_app(dir_dados=dir_dados)
    sint = app.state.sintetizador
    orig_obter = sint.obter_audio
    iniciou_primeira = threading.Event()
    liberar_primeira = threading.Event()
    chamadas = {"n": 0}

    def obter_lento(livro_id, voz_id, texto):
        chamadas["n"] += 1
        res = orig_obter(livro_id, voz_id, texto)
        if chamadas["n"] == 1:
            iniciou_primeira.set()
            liberar_primeira.wait(timeout=5.0)
        return res

    with patch.object(sint, "obter_audio", side_effect=obter_lento):
        with TestClient(app, base_url="http://127.0.0.1:8756") as c:
            frases = " ".join(f"Frase número {i} para testar pausa." for i in range(6))
            livro = _criar_livro_texto(c, "Pausa", f"Capítulo 1\n\n{frases}")
            lid = livro["id"]

            r = c.post(f"/api/livros/{lid}/geracao", json={"voz": "piper:faber"})
            assert r.status_code == 200
            assert iniciou_primeira.wait(timeout=15.0)

            r_p = c.post(f"/api/livros/{lid}/geracao/pausar", json={"voz": "piper:faber"})
            assert r_p.status_code == 200
            assert r_p.json()["estado"] == "pausado"
            liberar_primeira.set()
            time.sleep(0.25)

            st_pausado = c.get(f"/api/livros/{lid}/geracao", params={"voz": "piper:faber"}).json()
            assert st_pausado["estado"] == "pausado"
            assert st_pausado["prontas"] < st_pausado["total"]

            # Retoma e conclui
            r_ret = c.post(f"/api/livros/{lid}/geracao", json={"voz": "piper:faber"})
            assert r_ret.status_code == 200
            fim = _esperar_geracao(c, lid, {"pronto"}, timeout=30.0)
            assert fim["prontas"] == fim["total"]


def test_retomada_automatica_apos_reiniciar(dir_dados: Path):
    # Primeiro ciclo: importa livro e registra geração em 'gerando' no SQLite
    app1 = criar_app(dir_dados=dir_dados)
    with TestClient(app1, base_url="http://127.0.0.1:8756") as c1:
        livro = _criar_livro_texto(c1, "Retomar", "Capítulo 1\n\nUm dia bonito. Outro dia calmo.")
        lid = livro["id"]

    # Injeta estado 'gerando' diretamente no SQLite como se o servidor tivesse caído durante o preparo
    conn = sqlite3.connect(str(dir_dados / "narrador.db"))
    conn.execute(
        """
        INSERT INTO geracoes (livro_id, voz, estado, mensagem, criado_em, atualizado_em)
        VALUES (?, 'piper:faber', 'gerando', '', '2026-01-01T00:00:00+00:00', '2026-01-01T00:00:00+00:00')
        """,
        (lid,),
    )
    conn.commit()
    conn.close()

    # Segundo ciclo (reinício): deve retomar sozinho sem nenhum POST
    app2 = criar_app(dir_dados=dir_dados)
    with TestClient(app2, base_url="http://127.0.0.1:8756") as c2:
        fim = _esperar_geracao(c2, lid, {"pronto"}, voz="piper:faber", timeout=30.0)
        assert fim["estado"] == "pronto"
        assert fim["prontas"] == fim["total"] == 3


def test_exclusao_durante_geracao_nao_deixa_restos(dir_dados: Path):
    app = criar_app(dir_dados=dir_dados)
    sint = app.state.sintetizador
    orig_obter = sint.obter_audio
    rodando = threading.Event()
    chamadas = {"n": 0}

    def obter_lento(livro_id, voz_id, texto):
        chamadas["n"] += 1
        res = orig_obter(livro_id, voz_id, texto)
        if chamadas["n"] == 1:
            rodando.set()
            time.sleep(0.3)
        return res

    with patch.object(sint, "obter_audio", side_effect=obter_lento):
        with TestClient(app, base_url="http://127.0.0.1:8756") as c:
            frases = " ".join(f"Frase longa {i} para excluir durante geração." for i in range(8))
            livro = _criar_livro_texto(c, "Apagar Meio", f"Capítulo 1\n\n{frases}")
            lid = livro["id"]

            c.post(f"/api/livros/{lid}/geracao", json={"voz": "piper:faber"})
            assert rodando.wait(timeout=15.0)

            r_del = c.delete(f"/api/livros/{lid}")
            assert r_del.status_code == 204

            time.sleep(0.4)
            assert not (dir_dados / "cache" / lid).exists()
            assert c.get(f"/api/livros/{lid}").status_code == 404
            assert app.state.biblioteca.listar_geracoes(livro_id=lid) == []


def test_falha_frase_tenta_duas_vezes_segue_e_marca_erro(dir_dados: Path):
    bib = Biblioteca(dir_dados)
    sint = Sintetizador(bib.dir_cache)
    ger = GeradorLivros(bib, sint, janela_ceder_seg=0.0)
    try:
        from servidor.extratores.modelos import BlocoExtraido, CapituloExtraido, LivroExtraido

        bib.criar_livro_processando("liv_err", "Teste Erro", ".txt")
        bib.concluir_importacao(
            "liv_err",
            LivroExtraido(
                titulo="Teste Erro",
                capitulos=[
                    CapituloExtraido(
                        titulo="Cap 1",
                        blocos=[
                            BlocoExtraido("paragrafo", "Frase boa um. Frase ruim aqui. Frase boa dois.")
                        ],
                    )
                ],
            ),
        )

        orig = sint.obter_audio
        tentativas_ruim = {"n": 0}

        def obter_com_falha(livro_id, voz_id, texto):
            if "ruim" in texto:
                tentativas_ruim["n"] += 1
                raise RuntimeError("falha simulada")
            return orig(livro_id, voz_id, texto)

        with patch.object(sint, "obter_audio", side_effect=obter_com_falha):
            ger.iniciar_ou_retomar("liv_err", "piper:faber")
            limite = time.monotonic() + 20.0
            while time.monotonic() < limite:
                st = ger.obter_status("liv_err", "piper:faber")
                if st["estado"] == "erro":
                    break
                time.sleep(0.05)

        assert tentativas_ruim["n"] == 2
        st = ger.obter_status("liv_err", "piper:faber")
        assert st["estado"] == "erro"
        assert "1" in st["mensagem"]
        assert st["prontas"] == 2
        assert st["total"] == 3
    finally:
        ger.fechar()
        bib.fechar()


def test_cede_a_vez_e_lote_chatterbox_fundo(dir_dados: Path):
    bib = Biblioteca(dir_dados)
    sint = Sintetizador(bib.dir_cache)
    ger = GeradorLivros(bib, sint, janela_ceder_seg=0.6)
    try:
        from servidor.extratores.modelos import BlocoExtraido, CapituloExtraido, LivroExtraido

        bib.criar_livro_processando("liv_cede", "Ceder", ".txt")
        bib.concluir_importacao(
            "liv_cede",
            LivroExtraido(
                titulo="Ceder",
                capitulos=[
                    CapituloExtraido(
                        titulo="Cap 1",
                        blocos=[BlocoExtraido("paragrafo", "Primeira frase curta.")],
                    )
                ],
            ),
        )

        # Registra atividade interativa e verifica que o worker espera a janela
        ger.registrar_atividade_interativa()
        t_inicio = time.monotonic()
        ger.iniciar_ou_retomar("liv_cede", "piper:faber")
        limite = time.monotonic() + 15.0
        while time.monotonic() < limite:
            if ger.obter_status("liv_cede", "piper:faber")["estado"] == "pronto":
                break
            time.sleep(0.03)
        dur = time.monotonic() - t_inicio
        assert dur >= 0.5, f"Gerador não cedeu a vez: concluiu em {dur:.2f}s"

        # Testa caminho chatterbox com mock (sem GPU), verificando urgente=False, fundo=True e lote de 8
        frases_10 = " ".join(f"Frase expressiva {i}." for i in range(10))
        bib.criar_livro_processando("liv_emo", "Emo", ".txt")
        bib.concluir_importacao(
            "liv_emo",
            LivroExtraido(
                titulo="Emo",
                capitulos=[CapituloExtraido(titulo="Cap 1", blocos=[BlocoExtraido("paragrafo", frases_10)])],
            ),
        )

        chamadas_emo: list[tuple[int, bool, bool]] = []

        def fake_expressivo(livro_id, voz_id, frases, urgente, fundo=False):
            chamadas_emo.append((len(frases), urgente, fundo))
            # Grava a primeira frase do lote em Opus
            cap, idx, txt = frases[0]
            cam = sint.caminho_frase(livro_id, voz_id, txt)
            cam.parent.mkdir(parents=True, exist_ok=True)
            audio.gravar_silencio(cam, duracao_seg=0.1)
            return cam, False

        with patch.object(sint, "obter_audio_expressivo", side_effect=fake_expressivo):
            ger.janela_ceder_seg = 0.0
            ger.iniciar_ou_retomar("liv_emo", "chatterbox:contadora")
            limite = time.monotonic() + 10.0
            while time.monotonic() < limite:
                if ger.obter_status("liv_emo", "chatterbox:contadora")["estado"] == "pronto":
                    break
                time.sleep(0.03)

        assert ger.obter_status("liv_emo", "chatterbox:contadora")["estado"] == "pronto"
        assert chamadas_emo
        assert chamadas_emo[0] == (8, False, True)
        assert all((not urg) and fundo for _, urg, fundo in chamadas_emo)
    finally:
        ger.fechar()
        bib.fechar()
