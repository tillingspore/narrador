"""Testes de integração da regra de armazenamento em janela com o gerador e a API."""

from __future__ import annotations

import sqlite3
import threading
import time
from collections.abc import Callable
from pathlib import Path

import numpy as np
import pytest
from fastapi.testclient import TestClient

from servidor import audio
from servidor.app import criar_app
from servidor.config import (
    obter_alvo_bloco_seg,
    obter_config_janela,
    obter_tempo_confirmacao_salto_seg,
)
from servidor.geracao import dividir_capitulos_em_blocos
from servidor.janela import Config as ConfigJanela
from servidor.vozes import InfoVoz, Sintetizador, estimar_frase
from .conftest import aguardar_livro


class SintetizadorFalso(Sintetizador):
    """Sintetizador rápido para testes: gera OGG/Opus reais pequenos em < 1 ms sem carregar modelos."""

    def __init__(
        self,
        dir_cache: Path,
        *,
        duracao_seg: float = 0.8,
        ao_sintetizar: Callable[[InfoVoz, str, Path], None] | None = None,
    ) -> None:
        super().__init__(dir_cache)
        self.duracao_seg = duracao_seg
        self.ao_sintetizar = ao_sintetizar
        self.sintetizadas: list[tuple[str, str]] = []
        self._lock_reg = threading.Lock()

    def _sintetizar_para_arquivo(self, info: InfoVoz, texto: str, destino_tmp: Path) -> None:
        with self._lock_reg:
            self.sintetizadas.append((info.id, texto))
        if self.ao_sintetizar is not None:
            self.ao_sintetizar(info, texto, destino_tmp)
            if destino_tmp.exists():
                return
        n_amostras = max(240, int(round(audio.TAXA_PADRAO * self.duracao_seg)))
        t = np.linspace(0.0, self.duracao_seg, n_amostras, endpoint=False, dtype=np.float32)
        # Tom determinístico com variação por texto para produzir Opus com tamanho previsível (~1,5 a 3 KB)
        freq = 220.0 + (sum(ord(c) for c in texto) % 300)
        sinal = 0.35 * np.sin(2.0 * np.pi * freq * t) + 0.1 * np.sin(2.0 * np.pi * (freq * 1.5) * t)
        audio.gravar(destino_tmp, sinal.astype(np.float32), audio.TAXA_PADRAO)


def _importar_texto(client: TestClient, titulo: str, texto: str) -> dict:
    r = client.post("/api/livros/texto", json={"titulo": titulo, "texto": texto})
    assert r.status_code == 202
    livro = aguardar_livro(client, r.json()["id"])
    assert livro["status"] == "pronto", livro.get("erro")
    return livro


def _esperar_status(
    client: TestClient,
    livro_id: str,
    condicao: Callable[[dict], bool],
    voz: str = "piper:faber",
    timeout: float = 10.0,
) -> dict:
    limite = time.monotonic() + timeout
    ultimo = None
    while time.monotonic() < limite:
        r = client.get(f"/api/livros/{livro_id}/geracao", params={"voz": voz})
        assert r.status_code == 200
        ultimo = r.json()
        if condicao(ultimo):
            return ultimo
        time.sleep(0.03)
    raise AssertionError(f"Tempo esgotado esperando condição. Último status: {ultimo}")


def _montar_livro_capitulos(num_caps: int, frases_por_cap: int = 3, prefixo: str = "Frase") -> str:
    partes = []
    for c in range(1, num_caps + 1):
        frases = " ".join(
            f"{prefixo} {c} item {f}."
            for f in range(1, frases_por_cap + 1)
        )
        partes.append(f"Capítulo {c}\n\n{frases}")
    return "\n\n".join(partes)


def test_divisao_estavel_blocos_e_estimativa_por_motor(dir_dados: Path):
    texto_longo = "Esta é uma frase de teste para verificar estimativa por caracteres e divisão."
    seg_p, bytes_p = estimar_frase(texto_longo, "piper")
    seg_c, bytes_c = estimar_frase(texto_longo, "chatterbox")
    assert seg_p == seg_c and seg_p > 0
    assert bytes_c > bytes_p  # chatterbox (~20 MiB/h) > piper (~10 MiB/h)

    # Capítulo longo vira vários blocos, sempre entre frases
    frases_cap = [(i, f"Frase número {i} " + "palavra " * 15 + ".") for i in range(40)]
    blocos_div = dividir_capitulos_em_blocos([frases_cap], "piper", alvo_bloco_seg=60.0)
    assert len(blocos_div) >= 3
    assert blocos_div[0]["frase_inicio"] == 0
    assert blocos_div[-1]["frase_fim"] == 39
    for a, b in zip(blocos_div, blocos_div[1:]):
        assert a["capitulo"] == b["capitulo"] == 0
        assert a["frase_fim"] + 1 == b["frase_inicio"]

    # Divisão gravada no banco não muda mesmo mudando alvo_bloco_seg ao reiniciar
    sint1 = SintetizadorFalso(dir_dados / "cache", duracao_seg=0.4)
    app1 = criar_app(dir_dados=dir_dados, alvo_bloco_seg=4.0, sintetizador=sint1)
    with TestClient(app1, base_url="http://127.0.0.1:8756") as c1:
        livro = _importar_texto(c1, "Estavel", _montar_livro_capitulos(1, frases_por_cap=10))
        lid = livro["id"]
        c1.post(f"/api/livros/{lid}/geracao", json={"voz": "piper:faber"})
        _esperar_status(c1, lid, lambda s: s["estado"] == "pronto")
        blocos_antes = app1.state.biblioteca.listar_blocos_geracao(lid, "piper:faber")
        assert len(blocos_antes) >= 2

    sint2 = SintetizadorFalso(dir_dados / "cache", duracao_seg=0.4)
    app2 = criar_app(dir_dados=dir_dados, alvo_bloco_seg=900.0, sintetizador=sint2)
    with TestClient(app2, base_url="http://127.0.0.1:8756") as c2:
        st = c2.get(f"/api/livros/{lid}/geracao", params={"voz": "piper:faber"}).json()
        assert st["pronto"] is True
        blocos_depois = app2.state.biblioteca.listar_blocos_geracao(lid, "piper:faber")
        assert [
            (b["indice"], b["capitulo"], b["frase_inicio"], b["frase_fim"]) for b in blocos_depois
        ] == [
            (b["indice"], b["capitulo"], b["frase_inicio"], b["frase_fim"]) for b in blocos_antes
        ]


def test_r1_livro_pequeno_so_pronto_com_100_porcento(dir_dados: Path):
    """R1: livro que cabe no limite fica em modo inteiro e não entrega áudio antes de 100%."""
    pausar_no_cap2 = threading.Event()
    liberar_cap2 = threading.Event()

    def hook(_info: InfoVoz, texto: str, _tmp: Path) -> None:
        if "capítulo 2" in texto.lower() and not pausar_no_cap2.is_set():
            pausar_no_cap2.set()
            liberar_cap2.wait(timeout=10.0)

    sint = SintetizadorFalso(dir_dados / "cache", duracao_seg=0.5, ao_sintetizar=hook)
    cfg = ConfigJanela(limite=500_000, teto=750_000, minimo_segundos=1.0)
    app = criar_app(dir_dados=dir_dados, cfg_janela=cfg, sintetizador=sint)

    with TestClient(app, base_url="http://127.0.0.1:8756") as c:
        livro = _importar_texto(c, "Livro Pequeno R1", _montar_livro_capitulos(3, frases_por_cap=2))
        lid = livro["id"]

        # Antes de preparar: áudio e reserva retornam 409 sem sintetizar nada
        r_aud = c.get(f"/api/livros/{lid}/audio/0/0", params={"voz": "piper:faber"})
        assert r_aud.status_code == 409
        assert "pronto" in r_aud.json()["detail"].lower() or "preparado" in r_aud.json()["detail"].lower()

        r_res = c.get(f"/api/livros/{lid}/reserva/0/0", params={"voz": "piper:faber"})
        assert r_res.status_code == 409
        assert sint.sintetizadas == []

        st0 = c.get(f"/api/livros/{lid}/geracao", params={"voz": "piper:faber"}).json()
        assert st0["modo"] == "inteiro"
        assert st0["pronto"] is False
        assert st0["porcentagem"] == 0

        # Inicia preparo; bloqueia ao começar o capítulo 2 (capítulo 1 já está 100% em disco!)
        c.post(f"/api/livros/{lid}/geracao", json={"voz": "piper:faber"})
        assert pausar_no_cap2.wait(timeout=5.0)

        st_meio = c.get(f"/api/livros/{lid}/geracao", params={"voz": "piper:faber"}).json()
        assert st_meio["modo"] == "inteiro"
        assert st_meio["pronto"] is False
        assert 0 < st_meio["porcentagem"] < 100

        # Mesmo com capítulo 0 já em disco, R1 proíbe tocar antes de 100%
        r_antes = c.get(f"/api/livros/{lid}/audio/0/0", params={"voz": "piper:faber"})
        assert r_antes.status_code == 409

        liberar_cap2.set()
        st_fim = _esperar_status(c, lid, lambda s: s["estado"] == "pronto")
        assert st_fim["modo"] == "inteiro"
        assert st_fim["pronto"] is True
        assert st_fim["porcentagem"] == 100
        assert st_fim["prontas"] == st_fim["total"]

        # Agora o áudio e a reserva saem com 200
        r_ok = c.get(f"/api/livros/{lid}/audio/0/0", params={"voz": "piper:faber"})
        assert r_ok.status_code == 200
        assert r_ok.headers["content-type"] == "audio/ogg"
        assert r_ok.headers["x-cache"] == "hit"
        assert r_ok.content[:4] == b"OggS"

        r_res_ok = c.get(f"/api/livros/{lid}/reserva/0/0", params={"voz": "piper:faber"})
        assert r_res_ok.status_code == 200
        assert r_res_ok.json()["pode_tocar"] is True


def _avancar_contiguo_ate(
    client: TestClient,
    livro_id: str,
    cap_ini: int,
    cap_fim: int,
    frases_por_cap: list[int],
    voz: str = "piper:faber",
) -> None:
    """Avança frase a frase (avanço contíguo) do capítulo cap_ini até o início de cap_fim."""
    for c_idx in range(cap_ini, cap_fim):
        for f_idx in range(frases_por_cap[c_idx]):
            r_p = client.put(f"/api/livros/{livro_id}/progresso", json={"capitulo": c_idx, "frase": f_idx})
            assert r_p.status_code == 204
        r_prox = client.put(f"/api/livros/{livro_id}/progresso", json={"capitulo": c_idx + 1, "frase": 0})
        assert r_prox.status_code == 204
        _esperar_status(
            client,
            livro_id,
            lambda s: s["estado"] == "pronto" and s["pronto"] is True,
            voz=voz,
        )


def test_r2_e_r3_janela_pausa_no_limite_e_avanco_apaga_antigos(dir_dados: Path):
    """R2 e R3: gera só a primeira janela e pausa; avançando, mantém atual+2 atrás, apaga antigos e gera adiante."""
    sint = SintetizadorFalso(dir_dados / "cache", duracao_seg=0.5)
    # Cada capítulo (título + 3 frases = 4 frases) tem ~10-14 KB reais.
    # Com limite=28 KB e teto=45 KB, a janela inicial fecha em ~2-3 capítulos (nunca gera todos os 8).
    cfg = ConfigJanela(
        limite=28_000,
        teto=45_000,
        minimo_segundos=2.0,
        capitulos_atras=2,
        blocos_ouvidos_minimos=2,
    )
    app = criar_app(dir_dados=dir_dados, cfg_janela=cfg, sintetizador=sint)

    with TestClient(app, base_url="http://127.0.0.1:8756") as c:
        livro = _importar_texto(c, "Livro Grande R2 R3", _montar_livro_capitulos(8, frases_por_cap=3))
        lid = livro["id"]

        c.post(f"/api/livros/{lid}/geracao", json={"voz": "piper:faber"})
        st = _esperar_status(c, lid, lambda s: s["estado"] == "pronto")

        assert st["modo"] == "janela"
        assert st["pronto"] is True
        assert st["porcentagem"] == 100

        blocos_r2 = app.state.biblioteca.listar_blocos_geracao(lid, "piper:faber")
        prontos_r2 = [b["capitulo"] for b in blocos_r2 if b["estado"] == "pronto"]
        pendentes_r2 = [b["capitulo"] for b in blocos_r2 if b["estado"] == "pendente"]
        assert 0 in prontos_r2 and 1 in prontos_r2
        assert len(pendentes_r2) >= 3, f"R2 falhou: gerou demais ({prontos_r2})"

        # Espera curta para garantir que não continua gerando sem a leitura avançar (R2)
        contagem_sint = len(sint.sintetizadas)
        time.sleep(0.25)
        assert len(sint.sintetizadas) == contagem_sint

        # Capítulo pronto toca; capítulo fora da janela devolve 409 sem sintetizar
        assert c.get(f"/api/livros/{lid}/audio/0/0", params={"voz": "piper:faber"}).status_code == 200
        cap_pendente = pendentes_r2[-1]
        assert c.get(f"/api/livros/{lid}/audio/{cap_pendente}/0", params={"voz": "piper:faber"}).status_code == 409
        assert len(sint.sintetizadas) == contagem_sint

        # R3: avança contiguamente (frase a frase) até o capítulo 4
        frases_por_cap = [cap["frases"] for cap in livro["capitulos"]]
        _avancar_contiguo_ate(c, lid, 0, 4, frases_por_cap)

        blocos_r3 = app.state.biblioteca.listar_blocos_geracao(lid, "piper:faber")
        por_cap = {b["capitulo"]: b for b in blocos_r3}

        # Capítulos < c-2 (0 e 1 quando c=4) foram apagados, guardando último tamanho e duração reais
        assert por_cap[0]["estado"] == "apagado"
        assert por_cap[0]["bytes_real"] is not None and por_cap[0]["bytes_real"] > 0
        assert por_cap[0]["segundos_real"] is not None and por_cap[0]["segundos_real"] > 0
        assert por_cap[1]["estado"] == "apagado"

        # Capítulo atual (4) e 2 anteriores (3 e 2) continuam mantidos e tocáveis
        for cap_mantido in (2, 3, 4):
            assert por_cap[cap_mantido]["estado"] == "pronto"
            assert c.get(f"/api/livros/{lid}/audio/{cap_mantido}/0", params={"voz": "piper:faber"}).status_code == 200

        # Capítulo apagado devolve 409
        assert c.get(f"/api/livros/{lid}/audio/0/0", params={"voz": "piper:faber"}).status_code == 409

        # Gerou adiante além da janela inicial
        assert max(b["capitulo"] for b in blocos_r3 if b["estado"] == "pronto") > max(prontos_r2)


def test_migracao_banco_antigo_preservar_true_sem_apagar(dir_dados: Path):
    """Migração: toda geração existente antes desta versão recebe preservar=True e nada é apagado."""
    db_path = dir_dados / "narrador.db"
    cache_voz = dir_dados / "cache" / "liv_antigo" / "piper_faber"
    cache_voz.mkdir(parents=True, exist_ok=True)

    # Cria banco no esquema antigo (sem modo, ja_pronto, preservar nem blocos_geracao)
    conn = sqlite3.connect(str(db_path))
    conn.executescript("""
        CREATE TABLE livros (
            id TEXT PRIMARY KEY,
            titulo TEXT NOT NULL,
            autor TEXT NOT NULL DEFAULT '',
            formato TEXT NOT NULL,
            status TEXT NOT NULL,
            etapa TEXT NOT NULL DEFAULT '',
            fracao REAL NOT NULL DEFAULT 0.0,
            erro TEXT,
            tem_capa INTEGER NOT NULL DEFAULT 0,
            cor INTEGER NOT NULL DEFAULT 0,
            capitulo INTEGER NOT NULL DEFAULT 0,
            frase INTEGER NOT NULL DEFAULT 0,
            total_caracteres INTEGER NOT NULL DEFAULT 0,
            criado_em TEXT NOT NULL,
            aberto_em TEXT
        );
        CREATE TABLE capitulos (
            livro_id TEXT NOT NULL,
            indice INTEGER NOT NULL,
            titulo TEXT NOT NULL,
            frases_count INTEGER NOT NULL,
            caracteres INTEGER NOT NULL,
            blocos_json TEXT NOT NULL,
            PRIMARY KEY (livro_id, indice)
        );
        CREATE TABLE geracoes (
            livro_id TEXT NOT NULL,
            voz TEXT NOT NULL,
            estado TEXT NOT NULL,
            mensagem TEXT NOT NULL DEFAULT '',
            criado_em TEXT NOT NULL,
            atualizado_em TEXT NOT NULL,
            PRIMARY KEY (livro_id, voz)
        );
    """)
    conn.execute(
        """
        INSERT INTO livros (id, titulo, autor, formato, status, etapa, fracao, criado_em)
        VALUES ('liv_antigo', 'Livro Antigo', 'Autor', '.txt', 'pronto', 'pronto', 1.0, '2026-01-01T00:00:00+00:00')
        """
    )

    sint_prep = SintetizadorFalso(dir_dados / "cache", duracao_seg=1.0)
    arquivos_antigos: list[Path] = []
    import json

    for cap_idx in range(5):
        frases = [
            {"i": 0, "texto": f"Capítulo antigo {cap_idx + 1}."},
            {"i": 1, "texto": f"Texto preservado número {cap_idx + 1} de antes da atualização."},
        ]
        for f in frases:
            cam, _ = sint_prep.obter_audio("liv_antigo", "piper:faber", f["texto"])
            arquivos_antigos.append(cam)
        blocos_json = json.dumps([{"tipo": "paragrafo", "frases": frases}], ensure_ascii=False)
        conn.execute(
            """
            INSERT INTO capitulos (livro_id, indice, titulo, frases_count, caracteres, blocos_json)
            VALUES ('liv_antigo', ?, ?, 2, 80, ?)
            """,
            (cap_idx, f"Capítulo {cap_idx + 1}", blocos_json),
        )

    conn.execute(
        """
        INSERT INTO geracoes (livro_id, voz, estado, mensagem, criado_em, atualizado_em)
        VALUES ('liv_antigo', 'piper:faber', 'pronto', '', '2026-01-01T00:00:00+00:00', '2026-01-01T00:00:00+00:00')
        """
    )
    conn.commit()
    conn.close()

    total_bytes_antigos = sum(p.stat().st_size for p in arquivos_antigos)
    # Limite bem menor que o áudio existente para provar que nada é apagado
    cfg = ConfigJanela(limite=total_bytes_antigos // 4, teto=total_bytes_antigos // 3, minimo_segundos=1.0)
    sint = SintetizadorFalso(dir_dados / "cache", duracao_seg=1.0)
    app = criar_app(dir_dados=dir_dados, cfg_janela=cfg, sintetizador=sint)

    with TestClient(app, base_url="http://127.0.0.1:8756") as c:
        reg = app.state.biblioteca.obter_geracao("liv_antigo", "piper:faber")
        assert reg is not None
        assert reg["preservar"] is True
        assert reg["modo"] == "inteiro"
        assert reg["ja_pronto"] is True

        st = c.get("/api/livros/liv_antigo/geracao", params={"voz": "piper:faber"}).json()
        assert st["modo"] == "inteiro"
        assert st["pronto"] is True

        # Mesmo avançando até o capítulo 4, nenhum arquivo antigo é apagado
        for cap_dest in (1, 2, 3, 4):
            assert c.put("/api/livros/liv_antigo/progresso", json={"capitulo": cap_dest, "frase": 0}).status_code == 204
        time.sleep(0.15)

        for arq in arquivos_antigos:
            assert arq.exists(), f"Migração apagou arquivo antigo: {arq}"
        assert c.get("/api/livros/liv_antigo/audio/0/0", params={"voz": "piper:faber"}).status_code == 200
        assert c.get("/api/livros/liv_antigo/audio/4/1", params={"voz": "piper:faber"}).status_code == 200

        # Uma nova voz iniciada após a migração tem preservar=False e entra em modo janela
        c.post("/api/livros/liv_antigo/geracao", json={"voz": "piper:cadu"})
        st_nova = _esperar_status(c, "liv_antigo", lambda s: s["estado"] == "pronto", voz="piper:cadu")
        reg_nova = app.state.biblioteca.obter_geracao("liv_antigo", "piper:cadu")
        assert reg_nova is not None and reg_nova["preservar"] is False
        assert st_nova["modo"] == "janela"


def test_frases_repetidas_nao_apagam_arquivo_compartilhado_nem_fora_do_cache(dir_dados: Path, tmp_path: Path):
    """Frases iguais compartilham arquivo; apagar bloco antigo nunca remove arquivo usado por bloco mantido."""
    frase_comum = "Esta frase exata se repete em capítulos distantes."
    frase_unica_cap0 = "Esta frase existe somente no primeiro capítulo."
    partes = [
        f"Capítulo 1\n\n{frase_comum} {frase_unica_cap0}",
        "Capítulo 2\n\nConteúdo exclusivo do segundo capítulo. Mais uma frase aqui.",
        "Capítulo 3\n\nConteúdo exclusivo do terceiro capítulo. Outra frase distinta.",
        f"Capítulo 4\n\n{frase_comum} Texto novo do quarto capítulo.",
        "Capítulo 5\n\nConteúdo exclusivo do quinto capítulo. Seguindo adiante.",
        "Capítulo 6\n\nConteúdo exclusivo do sexto capítulo. Fim da história.",
    ]
    texto = "\n\n".join(partes)

    sint = SintetizadorFalso(dir_dados / "cache", duracao_seg=1.0)
    cfg = ConfigJanela(limite=22_000, teto=35_000, minimo_segundos=2.0, capitulos_atras=2, blocos_ouvidos_minimos=2)
    app = criar_app(dir_dados=dir_dados, cfg_janela=cfg, sintetizador=sint)

    # Cria arquivo fora da pasta de cache para confirmar que nunca é tocado
    arquivo_externo = tmp_path / "nao_tocar.opus"
    arquivo_externo.write_bytes(b"OggS" + b"x" * 100)

    with TestClient(app, base_url="http://127.0.0.1:8756") as c:
        livro = _importar_texto(c, "Repetidas", texto)
        lid = livro["id"]

        c.post(f"/api/livros/{lid}/geracao", json={"voz": "piper:faber"})
        _esperar_status(c, lid, lambda s: s["estado"] == "pronto")

        arq_comum = sint.caminho_frase(lid, "piper:faber", frase_comum)
        arq_unica = sint.caminho_frase(lid, "piper:faber", frase_unica_cap0)
        assert arq_comum.exists()
        assert arq_unica.exists()

        # Avança contiguamente (frase a frase) até capítulo 3 (capítulo 0 sai da janela, capítulo 3 fica mantido)
        frases_por_cap = [cap["frases"] for cap in livro["capitulos"]]
        _avancar_contiguo_ate(c, lid, 0, 3, frases_por_cap)

        blocos = app.state.biblioteca.listar_blocos_geracao(lid, "piper:faber")
        por_cap = {b["capitulo"]: b for b in blocos}
        assert por_cap[0]["estado"] == "apagado"
        assert por_cap[3]["estado"] == "pronto"

        # A frase única do cap 0 sumiu; a frase compartilhada com o cap 3 permanece intacta e tocável!
        assert not arq_unica.exists()
        assert arq_comum.exists()
        assert c.get(f"/api/livros/{lid}/audio/3/1", params={"voz": "piper:faber"}).status_code == 200
        assert arquivo_externo.exists()


def test_salto_nao_confirmado_volta_e_confirmacao_apos_5_min(dir_dados: Path):
    """Salto fica não confirmado até acumular tempo ouvido contíguo; voltar antes preserva tudo; relógio parado não conta."""
    agora = {"t": 100.0}

    def relogio() -> float:
        return agora["t"]

    sint = SintetizadorFalso(dir_dados / "cache", duracao_seg=0.5)
    cfg = ConfigJanela(limite=28_000, teto=45_000, minimo_segundos=2.0, capitulos_atras=2, blocos_ouvidos_minimos=2)
    app = criar_app(
        dir_dados=dir_dados,
        cfg_janela=cfg,
        tempo_confirmacao_salto_seg=1.0,
        relogio=relogio,
        sintetizador=sint,
    )

    with TestClient(app, base_url="http://127.0.0.1:8756") as c:
        livro = _importar_texto(c, "Saltos", _montar_livro_capitulos(8, frases_por_cap=3))
        lid = livro["id"]

        c.post(f"/api/livros/{lid}/geracao", json={"voz": "piper:faber"})
        _esperar_status(c, lid, lambda s: s["estado"] == "pronto")

        blocos_ini = app.state.biblioteca.listar_blocos_geracao(lid, "piper:faber")
        assert blocos_ini[0]["estado"] == "pronto"
        assert blocos_ini[1]["estado"] == "pronto"
        assert blocos_ini[5]["estado"] == "pendente"

        # 1) Salto para o capítulo 5 em t=100: gera obrigatório no capítulo 5, mas NÃO apaga capítulo 0
        assert c.put(f"/api/livros/{lid}/progresso", json={"capitulo": 5, "frase": 0}).status_code == 204
        _esperar_status(c, lid, lambda s: s["estado"] == "pronto" and s["pronto"] is True)

        blocos_salto = {b["capitulo"]: b for b in app.state.biblioteca.listar_blocos_geracao(lid, "piper:faber")}
        assert blocos_salto[5]["estado"] == "pronto"
        assert blocos_salto[0]["estado"] == "pronto"  # nada apagado antes de ouvir o tempo mínimo!

        # 2) Volta para o capítulo 0 antes de confirmar (t=220): nada do início foi perdido
        agora["t"] = 220.0
        assert c.put(f"/api/livros/{lid}/progresso", json={"capitulo": 0, "frase": 0}).status_code == 204
        _esperar_status(c, lid, lambda s: s["estado"] == "pronto" and s["pronto"] is True)
        assert c.get(f"/api/livros/{lid}/audio/0/0", params={"voz": "piper:faber"}).status_code == 200

        # 3) Novo salto para o capítulo 5 em t=300
        agora["t"] = 300.0
        assert c.put(f"/api/livros/{lid}/progresso", json={"capitulo": 5, "frase": 0}).status_code == 204
        _esperar_status(c, lid, lambda s: s["estado"] == "pronto" and s["pronto"] is True)

        # Relógio avança 400 s parado e depois só 1 frase (0,5 s < 1,0 s) é percorrida: ainda NÃO confirmou!
        agora["t"] = 700.0
        assert c.put(f"/api/livros/{lid}/progresso", json={"capitulo": 5, "frase": 1}).status_code == 204
        time.sleep(0.1)
        blocos_antes = {b["capitulo"]: b for b in app.state.biblioteca.listar_blocos_geracao(lid, "piper:faber")}
        assert blocos_antes[0]["estado"] == "pronto"

        # Mais 1 frase contígua ouvida (0,5 s -> total 1,0 s >= limite): confirma o salto!
        agora["t"] = 700.5
        assert c.put(f"/api/livros/{lid}/progresso", json={"capitulo": 5, "frase": 2}).status_code == 204
        _esperar_status(c, lid, lambda s: s["estado"] == "pronto" and s["pronto"] is True)

        blocos_apos = {b["capitulo"]: b for b in app.state.biblioteca.listar_blocos_geracao(lid, "piper:faber")}
        assert blocos_apos[0]["estado"] == "apagado"
        assert blocos_apos[1]["estado"] == "apagado"
        assert blocos_apos[5]["estado"] == "pronto"


def test_queda_no_meio_de_um_bloco_e_retomada(dir_dados: Path):
    """Queda no meio de um bloco: bloco incompleto não fica pronto; ao reiniciar, retoma e conclui."""
    feitas_antes = {"n": 0}
    atingiu_metade = threading.Event()
    travar = threading.Event()

    def hook(_info: InfoVoz, _texto: str, _tmp: Path) -> None:
        feitas_antes["n"] += 1
        if feitas_antes["n"] == 3:
            atingiu_metade.set()
            travar.wait(timeout=10.0)

    sint1 = SintetizadorFalso(dir_dados / "cache", duracao_seg=0.4, ao_sintetizar=hook)
    app1 = criar_app(dir_dados=dir_dados, sintetizador=sint1)
    with TestClient(app1, base_url="http://127.0.0.1:8756") as c1:
        livro = _importar_texto(c1, "Queda Meio", _montar_livro_capitulos(1, frases_por_cap=6))
        lid = livro["id"]

        c1.post(f"/api/livros/{lid}/geracao", json={"voz": "piper:faber"})
        assert atingiu_metade.wait(timeout=5.0)

        # Ainda no meio do bloco: não está pronto e não entrega áudio
        assert c1.get(f"/api/livros/{lid}/audio/0/0", params={"voz": "piper:faber"}).status_code == 409
        st_meio = c1.get(f"/api/livros/{lid}/geracao", params={"voz": "piper:faber"}).json()
        assert st_meio["pronto"] is False

        # Encerra abruptamente (simula queda do servidor no meio do bloco)
        app1.state.gerador.avisar_fim()
        travar.set()

    # Força estado 'gerando' no bloco no SQLite como se o processo tivesse morrido sem cleanup
    conn = sqlite3.connect(str(dir_dados / "narrador.db"))
    conn.execute("UPDATE geracoes SET estado = 'gerando' WHERE livro_id = ?", (lid,))
    conn.execute("UPDATE blocos_geracao SET estado = 'gerando' WHERE livro_id = ? AND indice = 0", (lid,))
    conn.commit()
    conn.close()

    # Reinicia: recupera bloco interrompido, reaproveita as frases já prontas e conclui
    sint2 = SintetizadorFalso(dir_dados / "cache", duracao_seg=0.4)
    app2 = criar_app(dir_dados=dir_dados, sintetizador=sint2)
    with TestClient(app2, base_url="http://127.0.0.1:8756") as c2:
        st_fim = _esperar_status(c2, lid, lambda s: s["estado"] == "pronto")
        assert st_fim["pronto"] is True
        assert st_fim["porcentagem"] == 100
        assert st_fim["prontas"] == st_fim["total"] == 7
        # Reaproveitou pelo menos as 2 primeiras frases já gravadas em disco
        assert len(sint2.sintetizadas) <= 5
        assert c2.get(f"/api/livros/{lid}/audio/0/0", params={"voz": "piper:faber"}).status_code == 200


def test_frase_que_falha_duas_vezes_ou_duracao_zero_impede_bloco_pronto(dir_dados: Path):
    """Frase que falha 2x (erro ou áudio sem duração) impede bloco de ficar pronto e aparece na mensagem."""
    tentativas = {"erro": 0, "vazio": 0}

    def hook(_info: InfoVoz, texto: str, destino_tmp: Path) -> None:
        if "frase explosiva" in texto.lower():
            tentativas["erro"] += 1
            raise RuntimeError("falha simulada na síntese")
        if "frase vazia" in texto.lower():
            tentativas["vazio"] += 1
            destino_tmp.write_bytes(b"OggS" + b"\x00" * 60)  # inválido / sem duração

    sint = SintetizadorFalso(dir_dados / "cache", duracao_seg=0.4, ao_sintetizar=hook)
    app = criar_app(dir_dados=dir_dados, sintetizador=sint)

    with TestClient(app, base_url="http://127.0.0.1:8756") as c:
        livro1 = _importar_texto(
            c, "Falha Erro", "Capítulo 1\n\nFrase boa um. Frase explosiva aqui. Frase boa dois."
        )
        lid1 = livro1["id"]
        c.post(f"/api/livros/{lid1}/geracao", json={"voz": "piper:faber"})
        st1 = _esperar_status(c, lid1, lambda s: s["estado"] == "erro")

        assert tentativas["erro"] == 2
        assert st1["pronto"] is False
        assert "Frase explosiva aqui." in st1["mensagem"]
        blocos1 = app.state.biblioteca.listar_blocos_geracao(lid1, "piper:faber")
        assert blocos1[0]["estado"] != "pronto"
        assert c.get(f"/api/livros/{lid1}/audio/0/0", params={"voz": "piper:faber"}).status_code == 409

        livro2 = _importar_texto(
            c, "Falha Zero", "Capítulo 1\n\nFrase boa um. Frase vazia aqui."
        )
        lid2 = livro2["id"]
        c.post(f"/api/livros/{lid2}/geracao", json={"voz": "piper:faber"})
        st2 = _esperar_status(c, lid2, lambda s: s["estado"] == "erro")

        assert tentativas["vazio"] == 2
        assert st2["pronto"] is False
        assert "Frase vazia aqui." in st2["mensagem"]
        blocos2 = app.state.biblioteca.listar_blocos_geracao(lid2, "piper:faber")
        assert blocos2[0]["estado"] != "pronto"


def test_amostra_voz_e_limites_por_variavel_de_ambiente(
    dir_dados: Path, monkeypatch: pytest.MonkeyPatch
):
    monkeypatch.setenv("NARRADOR_JANELA_LIMITE_BYTES", "12345")
    monkeypatch.setenv("NARRADOR_JANELA_MINIMO_SEG", "45")
    monkeypatch.setenv("NARRADOR_JANELA_CAPITULOS_ATRAS", "1")
    monkeypatch.setenv("NARRADOR_JANELA_BLOCOS_OUVIDOS_MINIMOS", "3")
    monkeypatch.setenv("NARRADOR_BLOCO_ALVO_SEG", "120")
    monkeypatch.setenv("NARRADOR_SALTO_CONFIRMACAO_SEG", "90")

    cfg = obter_config_janela()
    assert cfg.limite == 12345
    assert cfg.teto == int(round(12345 * 1.5))
    assert cfg.minimo_segundos == 45.0
    assert cfg.capitulos_atras == 1
    assert cfg.blocos_ouvidos_minimos == 3
    assert obter_alvo_bloco_seg() == 120.0
    assert obter_tempo_confirmacao_salto_seg() == 90.0

    sint = SintetizadorFalso(dir_dados / "cache", duracao_seg=0.5)
    app = criar_app(dir_dados=dir_dados, sintetizador=sint)
    with TestClient(app, base_url="http://127.0.0.1:8756") as c:
        r1 = c.get("/api/vozes/amostra", params={"voz": "piper:faber"})
        assert r1.status_code == 200
        assert r1.headers["content-type"] == "audio/ogg"
        assert r1.headers["x-cache"] == "miss"
        assert r1.content[:4] == b"OggS"

        r2 = c.get("/api/vozes/amostra", params={"voz": "piper:faber"})
        assert r2.status_code == 200
        assert r2.headers["x-cache"] == "hit"
        assert len(sint.sintetizadas) == 1

        r_bad = c.get("/api/vozes/amostra", params={"voz": "inexistente:x"})
        assert r_bad.status_code == 400
