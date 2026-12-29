"""Testes de regressão para os defeitos do servidor (A1-A10, B1-B4, PUT /progresso e estabilidade)."""

from __future__ import annotations

import io
import random
import sqlite3
import threading
import time
import wave
from pathlib import Path

import numpy as np
import pytest
from fastapi.testclient import TestClient

from servidor import audio
from servidor.app import criar_app
from servidor.biblioteca import Biblioteca
from servidor.extratores.modelos import BlocoExtraido, CapituloExtraido, LivroExtraido
from servidor.geracao import AudioIndisponivelError, GeradorLivros
from servidor.janela import Config as ConfigJanela
from servidor.vozes import InfoVoz, Sintetizador

VOZ = "piper:faber"
GIGANTE = ConfigJanela(limite=10**9, teto=2 * 10**9)


class RelogioFalso:
    def __init__(self, t: float = 1000.0) -> None:
        self.t = t

    def __call__(self) -> float:
        return self.t


class SintFalso(Sintetizador):
    def __init__(self, dir_cache: Path, dur: float = 0.8) -> None:
        super().__init__(dir_cache)
        self.dur = dur
        self.n = 0
        self.gancho = None

    def _sintetizar_para_arquivo(self, info: InfoVoz, texto: str, destino_tmp: Path) -> None:
        self.n += 1
        if self.gancho is not None:
            self.gancho(texto)
        n_amostras = max(240, int(round(audio.TAXA_PADRAO * self.dur)))
        t = np.linspace(0.0, self.dur, n_amostras, endpoint=False, dtype=np.float32)
        freq = 220.0 + (sum(map(ord, texto)) % 300)
        sinal = (0.4 * np.sin(2.0 * np.pi * freq * t)).astype(np.float32)
        audio.gravar(destino_tmp, sinal, audio.TAXA_PADRAO)


def _cfg_pequena(limite: int = 26_000, atras: int = 2) -> ConfigJanela:
    return ConfigJanela(
        limite=limite,
        teto=int(limite * 1.5),
        minimo_segundos=1.0,
        capitulos_atras=atras,
        blocos_ouvidos_minimos=2,
    )


def _criar_livro(
    bib: Biblioteca,
    caps: int | list[list[str]],
    lid: str = "livro1",
    frases_por_cap: int = 4,
) -> str:
    if isinstance(caps, int):
        caps_lista = [
            [f"Frase {c} numero {f} do livro." for f in range(frases_por_cap)]
            for c in range(caps)
        ]
    else:
        caps_lista = caps
    bib.criar_livro_processando(lid, "T", ".txt")
    bib.concluir_importacao(
        lid,
        LivroExtraido(
            titulo="T",
            capitulos=[
                CapituloExtraido(
                    titulo=f"C{i}",
                    blocos=[BlocoExtraido(tipo="paragrafo", texto=f) for f in fr],
                )
                for i, fr in enumerate(caps_lista)
            ],
        ),
    )
    return lid


def _montar(
    d: Path,
    cfg: ConfigJanela = GIGANTE,
    *,
    alvo: float = 1.0,
    relogio: RelogioFalso | None = None,
    tempo_salto: float = 300.0,
    manual: bool = True,
) -> tuple[Biblioteca, SintFalso, GeradorLivros]:
    bib = Biblioteca(d)
    sint = SintFalso(bib.dir_cache)
    ger = GeradorLivros(
        bib,
        sint,
        janela_ceder_seg=0.0,
        cfg_janela=cfg,
        alvo_bloco_seg=alvo,
        tempo_confirmacao_salto_seg=tempo_salto,
        relogio=relogio or RelogioFalso(),
    )
    if manual:
        ger.iniciar = lambda: None  # type: ignore[method-assign]
    return bib, sint, ger


def _estados(bib: Biblioteca, lid: str = "livro1", voz: str = VOZ) -> str:
    mapa = {"pronto": "P", "apagado": "A", "pendente": ".", "gerando": "g"}
    return "".join(mapa[b["estado"]] for b in bib.listar_blocos_geracao(lid, voz))


def _arquivos_opus(sint: Sintetizador, lid: str = "livro1") -> list[Path]:
    pasta = sint.pasta_cache_livro(lid)
    if not pasta.exists():
        return []
    return sorted(pasta.rglob("*.opus"))


def _avancar_contiguo(
    ger: GeradorLivros,
    ate_cap: int,
    frases_por_cap: int = 4,
    lid: str = "livro1",
    rodar: bool = True,
) -> None:
    for c in range(ate_cap + 1):
        for f in range(frases_por_cap):
            ger.registrar_progresso(lid, c, f)
            if rodar and ger.biblioteca.listar_geracoes(livro_id=lid, estado="gerando"):
                ger._executar_trabalho(lid, VOZ)


def _esperar_ocioso(ger: GeradorLivros, bib: Biblioteca, timeout: float = 15.0) -> None:
    fim = time.monotonic() + timeout
    time.sleep(0.05)
    while time.monotonic() < fim:
        if ger._atual is None and not bib.listar_geracoes(estado="gerando"):
            return
        time.sleep(0.03)
    raise AssertionError("Gerador não ficou ocioso a tempo.")


def _criar_banco_antigo(d: Path, estado_ger: str | None, cap: int = 7) -> Path:
    """Cria banco no esquema antigo (pré-janela, commit 8efc524) com áudio já no cache."""
    bib, sint, _ = _montar(d)
    _criar_livro(bib, 8)
    for frs in bib.obter_frases_livro("livro1") or []:
        for _, texto in frs:
            sint.obter_audio("livro1", VOZ, texto)
    bib.atualizar_progresso_leitura("livro1", cap, 0)
    bib.fechar()

    conn = sqlite3.connect(str(d / "narrador.db"))
    conn.executescript(
        """
        PRAGMA foreign_keys=OFF;
        CREATE TABLE livros_old (
            id TEXT PRIMARY KEY, titulo TEXT NOT NULL, autor TEXT NOT NULL DEFAULT '',
            formato TEXT NOT NULL, status TEXT NOT NULL, etapa TEXT NOT NULL DEFAULT '',
            fracao REAL NOT NULL DEFAULT 0.0, erro TEXT, tem_capa INTEGER NOT NULL DEFAULT 0,
            cor INTEGER NOT NULL DEFAULT 0, capitulo INTEGER NOT NULL DEFAULT 0,
            frase INTEGER NOT NULL DEFAULT 0, total_caracteres INTEGER NOT NULL DEFAULT 0,
            criado_em TEXT NOT NULL, aberto_em TEXT
        );
        INSERT INTO livros_old
            SELECT id, titulo, autor, formato, status, etapa, fracao, erro, tem_capa, cor,
                   capitulo, frase, total_caracteres, criado_em, aberto_em
            FROM livros;
        DROP TABLE livros;
        ALTER TABLE livros_old RENAME TO livros;
        DROP TABLE blocos_geracao;
        DROP TABLE geracoes;
        CREATE TABLE geracoes (
            livro_id TEXT NOT NULL, voz TEXT NOT NULL, estado TEXT NOT NULL,
            mensagem TEXT NOT NULL DEFAULT '', criado_em TEXT NOT NULL,
            atualizado_em TEXT NOT NULL, PRIMARY KEY (livro_id, voz),
            FOREIGN KEY (livro_id) REFERENCES livros(id) ON DELETE CASCADE
        );
        """
    )
    if estado_ger is not None:
        conn.execute(
            "INSERT INTO geracoes VALUES ('livro1', ?, ?, '', '2026-01-01', '2026-01-01')",
            (VOZ, estado_ger),
        )
    conn.commit()
    conn.close()
    return d


# --- 1. Disco contra banco (A1, A2, A3) ---


def test_a1_delete_e_post_nao_se_atravessam(tmp_path: Path):
    bib, sint, ger = _montar(tmp_path / "dados", manual=False)
    try:
        _criar_livro(bib, 3)
        entrou = threading.Event()
        soltar = threading.Event()

        def gancho(_texto: str) -> None:
            entrou.set()
            soltar.wait(timeout=10.0)

        sint.gancho = gancho
        ger.iniciar_ou_retomar("livro1", VOZ)
        assert entrou.wait(timeout=5.0)

        t_del = threading.Thread(target=ger.cancelar_e_apagar, args=("livro1", VOZ))
        t_del.start()
        limite = time.monotonic() + 5.0
        while bib.obter_geracao("livro1", VOZ) is not None and time.monotonic() < limite:
            time.sleep(0.01)

        # POST concorrente enquanto DELETE ainda espera o fio parar e apagar o disco
        t_post = threading.Thread(target=ger.iniciar_ou_retomar, args=("livro1", VOZ))
        t_post.start()
        time.sleep(0.05)
        sint.gancho = None
        soltar.set()

        t_del.join(timeout=10.0)
        t_post.join(timeout=10.0)
        assert not t_del.is_alive() and not t_post.is_alive()

        _esperar_ocioso(ger, bib)
        st = ger.obter_status("livro1", VOZ)
        assert st["estado"] == "pronto"
        assert st["pronto"] is True
        assert st["prontas"] == st["total"] == 12
        assert len(_arquivos_opus(sint)) == 12
        assert ger.obter_audio_pronto_frase("livro1", 0, 0, VOZ).exists()
    finally:
        ger.fechar()
        bib.fechar()


@pytest.mark.parametrize("caso", ["removido", "vazio"])
def test_a2_blocos_prontos_conferidos_no_disco_subida_e_post(tmp_path: Path, caso: str):
    d = tmp_path / f"dados_{caso}"
    bib, sint, ger = _montar(d, GIGANTE)
    _criar_livro(bib, 2)
    ger.iniciar_ou_retomar("livro1", VOZ)
    ger._executar_trabalho("livro1", VOZ)
    texto0 = bib.obter_texto_frase("livro1", 0, 0)
    assert texto0 is not None
    arq0 = sint.caminho_frase("livro1", VOZ, texto0)
    assert arq0.exists()

    # Caso 1: arquivo some ou fica vazio entre reinícios (subida do servidor confere)
    if caso == "removido":
        arq0.unlink()
    else:
        arq0.write_bytes(b"")
    bib.fechar()

    bib2, sint2, ger2 = _montar(d, GIGANTE)
    blocos_subida = bib2.listar_blocos_geracao("livro1", VOZ)
    assert blocos_subida[0]["estado"] == "pendente"
    assert bib2.obter_geracao("livro1", VOZ)["estado"] == "gerando"
    ger2._executar_trabalho("livro1", VOZ)
    assert ger2.obter_status("livro1", VOZ)["pronto"] is True
    assert ger2.obter_audio_pronto_frase("livro1", 0, 0, VOZ).stat().st_size > 44

    # Caso 2: arquivo some ou fica vazio com o servidor já rodando; POST/retomada confere e regenera
    arq0_b = sint2.caminho_frase("livro1", VOZ, texto0)
    if caso == "removido":
        arq0_b.unlink()
    else:
        arq0_b.write_bytes(b"")
    ger2.iniciar_ou_retomar("livro1", VOZ)
    assert bib2.listar_blocos_geracao("livro1", VOZ)[0]["estado"] == "pendente"
    assert bib2.obter_geracao("livro1", VOZ)["estado"] == "gerando"
    ger2._executar_trabalho("livro1", VOZ)
    assert ger2.obter_status("livro1", VOZ)["pronto"] is True
    assert ger2.obter_audio_pronto_frase("livro1", 0, 0, VOZ).stat().st_size > 44
    bib2.fechar()


def test_a3_marca_apagado_no_banco_antes_do_unlink(tmp_path: Path):
    d = tmp_path / "dados"
    bib, sint, ger = _montar(d, _cfg_pequena())
    _criar_livro(bib, 8)
    ger.iniciar_ou_retomar("livro1", VOZ)
    ger._executar_trabalho("livro1", VOZ)
    _avancar_contiguo(ger, 2)

    orig_atualizar = bib.atualizar_bloco_estado

    def falhar_ao_apagar(lid: str, voz: str, idx: int, estado: str, **kw):
        if estado == "apagado":
            raise KeyboardInterrupt("queda antes de gravar apagado")
        return orig_atualizar(lid, voz, idx, estado, **kw)

    bib.atualizar_bloco_estado = falhar_ao_apagar  # type: ignore[method-assign]
    with pytest.raises(KeyboardInterrupt):
        for f in range(4):
            ger.registrar_progresso("livro1", 3, f)
            if bib.listar_geracoes(estado="gerando"):
                ger._executar_trabalho("livro1", VOZ)
    bib.fechar()

    # Reabre: nenhum bloco 'pronto' perdeu seu arquivo no disco
    bib2, sint2, ger2 = _montar(d, _cfg_pequena())
    frases = bib2.obter_frases_livro("livro1") or []
    for b in bib2.listar_blocos_geracao("livro1", VOZ):
        if b["estado"] == "pronto":
            for i, texto in frases[b["capitulo"]]:
                if b["frase_inicio"] <= i <= b["frase_fim"]:
                    assert sint2.caminho_frase("livro1", VOZ, texto).stat().st_size > 44
    bib2.fechar()


# --- 2. Migração (A4, A4b) ---


def test_a4_migracao_atomica_queda_entre_alter_e_update(tmp_path: Path, monkeypatch: pytest.MonkeyPatch):
    d = _criar_banco_antigo(tmp_path / "dados", "pronto", cap=7)
    real_connect = sqlite3.connect

    class ConexaoCai(sqlite3.Connection):
        def execute(self, sql, *args):
            if "SET preservar = 1" in sql:
                raise KeyboardInterrupt("queda no meio da migração")
            return super().execute(sql, *args)

    monkeypatch.setattr(sqlite3, "connect", lambda *a, **k: real_connect(*a, factory=ConexaoCai, **k))
    with pytest.raises(KeyboardInterrupt):
        Biblioteca(d)
    monkeypatch.undo()

    bib, sint, ger = _montar(d, _cfg_pequena())
    reg = bib.obter_geracao("livro1", VOZ)
    assert reg is not None
    assert reg["preservar"] is True
    assert reg["ja_pronto"] is True
    assert reg["modo"] == "inteiro"

    antes = len(_arquivos_opus(sint))
    assert antes == 32
    ger.registrar_progresso("livro1", 7, 1)
    if bib.listar_geracoes(estado="gerando"):
        ger._executar_trabalho("livro1", VOZ)
    assert len(_arquivos_opus(sint)) == 32
    bib.fechar()


def test_a4b_migracao_cache_antigo_sem_linha_e_nao_desliga_janela_em_novo_livro(tmp_path: Path):
    d = _criar_banco_antigo(tmp_path / "dados", estado_ger=None, cap=7)
    bib, sint, ger = _montar(d, _cfg_pequena())
    assert len(_arquivos_opus(sint)) == 32

    # Migração única preservou o cache antigo mesmo sem linha prévia em geracoes
    reg_migrado = bib.obter_geracao("livro1", VOZ)
    assert reg_migrado is not None
    assert reg_migrado["preservar"] is True

    ger.iniciar_ou_retomar("livro1", VOZ)
    if bib.listar_geracoes(estado="gerando"):
        ger._executar_trabalho("livro1", VOZ)
    assert len(_arquivos_opus(sint)) == 32
    assert set(_estados(bib)) == {"P"}

    # Livro novo com arquivo solto no cache e amostra de voz gerada NÃO desliga a janela
    sint.obter_amostra(VOZ)
    _criar_livro(bib, 8, lid="livro_novo")
    solto = sint.pasta_cache_voz("livro_novo", VOZ) / "solto.opus"
    solto.parent.mkdir(parents=True, exist_ok=True)
    audio.gravar_silencio(solto, duracao_seg=0.5)

    ger.iniciar_ou_retomar("livro_novo", VOZ)
    ger._executar_trabalho("livro_novo", VOZ)
    reg_novo = bib.obter_geracao("livro_novo", VOZ)
    assert reg_novo is not None
    assert reg_novo["preservar"] is False
    assert reg_novo["modo"] == "janela"
    assert "." in _estados(bib, lid="livro_novo")
    bib.fechar()


# --- 3. Saltos (A5, A6, A7, A8) ---


def test_a5_corrida_put_salto_gravado_na_mesma_transacao(tmp_path: Path):
    bib, sint, ger = _montar(tmp_path / "dados", _cfg_pequena())
    _criar_livro(bib, 8)
    ger.iniciar_ou_retomar("livro1", VOZ)
    ger._executar_trabalho("livro1", VOZ)
    _avancar_contiguo(ger, 3)

    prontos_antes = {b["indice"] for b in bib.listar_blocos_geracao("livro1", VOZ) if b["estado"] == "pronto"}

    # Simula gerador planejando entre atualizar_progresso_leitura e notificar_progresso
    bib.atualizar_progresso_leitura("livro1", 7, 0)
    est = bib.obter_estado_leitura("livro1")
    assert est is not None and est["salto_ativo"] is True
    ger._executar_trabalho("livro1", VOZ)

    prontos_depois = {b["indice"] for b in bib.listar_blocos_geracao("livro1", VOZ) if b["estado"] == "pronto"}
    assert prontos_antes.issubset(prontos_depois)

    # Voltando imediatamente ao cap 3, tudo que estava pronto antes do salto continua tocável
    ger.registrar_progresso("livro1", 3, 3)
    assert ger.obter_audio_pronto_frase("livro1", 3, 3, VOZ).exists()
    assert ger.obter_audio_pronto_frase("livro1", 3, 2, VOZ).exists()
    bib.fechar()


def test_a6_salto_nao_confirmado_sobrevive_a_reinicio(tmp_path: Path):
    for finalizar_antes in (False, True):
        d = tmp_path / f"dados_{finalizar_antes}"
        bib, sint, ger = _montar(d, _cfg_pequena())
        _criar_livro(bib, 8)
        ger.iniciar_ou_retomar("livro1", VOZ)
        ger._executar_trabalho("livro1", VOZ)
        _avancar_contiguo(ger, 3)

        prontos_antes = {b["indice"] for b in bib.listar_blocos_geracao("livro1", VOZ) if b["estado"] == "pronto"}
        ger.registrar_progresso("livro1", 7, 0)
        if finalizar_antes:
            ger._executar_trabalho("livro1", VOZ)
        bib.fechar()

        bib2, sint2, ger2 = _montar(d, _cfg_pequena())
        est = bib2.obter_estado_leitura("livro1")
        assert est is not None and est["salto_ativo"] is True
        if finalizar_antes:
            ger2.registrar_progresso("livro1", 7, 1)
        if bib2.listar_geracoes(estado="gerando"):
            ger2._executar_trabalho("livro1", VOZ)

        prontos_depois = {b["indice"] for b in bib2.listar_blocos_geracao("livro1", VOZ) if b["estado"] == "pronto"}
        assert prontos_antes.issubset(prontos_depois)
        bib2.fechar()


def test_a7_tempo_relogio_parado_nao_conta_e_debounce_2_ou_3_frases_soma(tmp_path: Path):
    rel = RelogioFalso(1000.0)
    bib, sint, ger = _montar(tmp_path / "dados", _cfg_pequena(), relogio=rel, tempo_salto=3.0)
    _criar_livro(bib, 8, frases_por_cap=8)
    ger.iniciar_ou_retomar("livro1", VOZ)
    ger._executar_trabalho("livro1", VOZ)
    _avancar_contiguo(ger, 3, frases_por_cap=8)

    prontos_antes = {b["indice"] for b in bib.listar_blocos_geracao("livro1", VOZ) if b["estado"] == "pronto"}

    # Salto para cap 6 em t=1000
    ger.registrar_progresso("livro1", 6, 0)
    ger._executar_trabalho("livro1", VOZ)

    # 1) Relógio parado 400 s sem avançar frases: nada confirmado nem apagado
    rel.t += 400.0
    ger.replanejar("livro1")
    if bib.listar_geracoes(estado="gerando"):
        ger._executar_trabalho("livro1", VOZ)
    assert bib.obter_estado_leitura("livro1")["salto_ativo"] is True
    assert prontos_antes.issubset({b["indice"] for b in bib.listar_blocos_geracao("livro1", VOZ) if b["estado"] == "pronto"})

    # 2) Após 400 s parado, avança só 1 frase (~0,8 s de áudio): soma no máximo a duração da frase, não 400 s
    ger.registrar_progresso("livro1", 6, 1)
    est1 = bib.obter_estado_leitura("livro1")
    assert est1["salto_ativo"] is True
    assert 0.5 <= est1["salto_ouvido_seg"] <= 1.0

    # 3) Cliques rápidos em 0 s de relógio não somam tempo
    ger.registrar_progresso("livro1", 6, 2)
    est2 = bib.obter_estado_leitura("livro1")
    assert est2["salto_ouvido_seg"] == pytest.approx(est1["salto_ouvido_seg"], abs=1e-6)

    # 4) Avanços contíguos agrupados de 2 e 3 frases (simulando atraso de 1 s da tela) somam tempo e confirmam
    rel.t += 1.6
    ger.registrar_progresso("livro1", 6, 4)  # delta=2 (~1,6 s)
    assert bib.obter_estado_leitura("livro1")["salto_ativo"] is True
    rel.t += 2.4
    ger.registrar_progresso("livro1", 6, 7)  # delta=3 (~2,4 s) -> total >= 3,0 s -> confirma!
    assert bib.obter_estado_leitura("livro1")["salto_ativo"] is False
    if bib.listar_geracoes(estado="gerando"):
        ger._executar_trabalho("livro1", VOZ)

    # Histórico antigo (cap 3 e anteriores) foi apagado após confirmação real
    blocos_finais = bib.listar_blocos_geracao("livro1", VOZ)
    assert any(b["capitulo"] == 3 and b["estado"] == "apagado" for b in blocos_finais)
    bib.fechar()


def test_a8_pular_do_comeco_de_capitulo_para_seguinte_e_salto(tmp_path: Path):
    for frases_cap in (3, 4):
        d = tmp_path / f"dados_{frases_cap}"
        bib, sint, ger = _montar(d, _cfg_pequena())
        _criar_livro(bib, 8, frases_por_cap=frases_cap)
        ger.iniciar_ou_retomar("livro1", VOZ)
        ger._executar_trabalho("livro1", VOZ)

        prontos_ini = {b["indice"] for b in bib.listar_blocos_geracao("livro1", VOZ) if b["estado"] == "pronto"}

        # 5 cliques em "próximo capítulo" a partir do começo de cada capítulo
        for cap in (1, 2, 3, 4, 5):
            ger.registrar_progresso("livro1", cap, 0)
            if bib.listar_geracoes(estado="gerando"):
                ger._executar_trabalho("livro1", VOZ)

        assert bib.obter_estado_leitura("livro1")["salto_ativo"] is True
        prontos_pos = {b["indice"] for b in bib.listar_blocos_geracao("livro1", VOZ) if b["estado"] == "pronto"}
        assert prontos_ini.issubset(prontos_pos)
        assert "A" not in _estados(bib)
        bib.fechar()


# --- 4. Gerador (B1, B2, B3, B4, A9) ---


def test_b1_put_no_fim_do_trabalho_reconferido_atomicamente(tmp_path: Path):
    bib, sint, ger = _montar(tmp_path / "dados", _cfg_pequena())
    _criar_livro(bib, 8)
    ger.iniciar_ou_retomar("livro1", VOZ)

    orig = bib.atualizar_estado_geracao

    def interceptar(lid: str, voz: str, estado: str, *args, **kwargs):
        if estado == "pronto":
            bib.atualizar_estado_geracao = orig  # type: ignore[method-assign]
            ger.registrar_progresso(lid, 7, 0)
        return orig(lid, voz, estado, *args, **kwargs)

    bib.atualizar_estado_geracao = interceptar  # type: ignore[method-assign]
    ger._executar_trabalho("livro1", VOZ)

    reg = bib.obter_geracao("livro1", VOZ)
    assert reg is not None and reg["estado"] == "pronto"
    blocos = bib.listar_blocos_geracao("livro1", VOZ)
    plano = ger._planejar_para_reg(bib.obter_estado_leitura("livro1"), reg, blocos)
    assert plano.gerar == []
    assert ger.obter_audio_pronto_frase("livro1", 7, 0, VOZ).exists()
    bib.fechar()


def test_b2_frase_falha_nao_para_janela_e_mensagem_fica_visivel(tmp_path: Path):
    bib, sint, ger = _montar(tmp_path / "dados", _cfg_pequena())
    _criar_livro(bib, 8)

    def falhar_cap2(texto: str) -> None:
        if texto.startswith("Frase 2 numero 1"):
            raise RuntimeError("falha persistente na frase")

    sint.gancho = falhar_cap2
    ger.iniciar_ou_retomar("livro1", VOZ)
    ger._executar_trabalho("livro1", VOZ)

    # Avança lendo até o capítulo 5: ao alcançar o cap 2 a frase falha, mas a janela segue andando
    _avancar_contiguo(ger, 5)

    st_fim = ger.obter_status("livro1", VOZ)
    assert "Frase 2 numero 1" in st_fim["mensagem"]
    assert ger.obter_audio_pronto_frase("livro1", 5, 3, VOZ).exists()
    with pytest.raises(AudioIndisponivelError):
        ger.obter_audio_pronto_frase("livro1", 2, 1, VOZ)
    bib.fechar()


def test_b3_pausar_e_retomar_no_meio_do_bloco_sem_erro_falso(tmp_path: Path):
    bib, sint, ger = _montar(tmp_path / "dados", GIGANTE, alvo=100.0)
    _criar_livro(bib, 1)
    ger.iniciar_ou_retomar("livro1", VOZ)

    orig = ger._gerar_bloco_padrao

    def gancho_bloco(*args):
        ger._gerar_bloco_padrao = orig  # type: ignore[method-assign]

        def pausar_uma_vez(_texto: str) -> None:
            sint.gancho = None
            ger.pausar("livro1", VOZ)

        sint.gancho = pausar_uma_vez
        res = orig(*args)
        # Retoma imediatamente antes de _executar_trabalho checar _deve_parar
        ger.iniciar_ou_retomar("livro1", VOZ)
        return res

    ger._atual = ("livro1", VOZ)
    ger._gerar_bloco_padrao = gancho_bloco  # type: ignore[method-assign]
    ger._executar_trabalho("livro1", VOZ)
    ger._atual = None

    reg = bib.obter_geracao("livro1", VOZ)
    assert reg is not None
    assert reg["estado"] == "pronto"
    assert reg["mensagem"] == ""
    assert ger.obter_audio_pronto_frase("livro1", 0, 3, VOZ).exists()
    bib.fechar()


def test_b4_fio_sobrevive_a_erro_sqlite(tmp_path: Path):
    bib, sint, ger = _montar(tmp_path / "dados", manual=False)
    try:
        for lid in ("livro1", "livro2"):
            _criar_livro(bib, 2, lid=lid)
            bib.salvar_geracao(lid, VOZ, "gerando")
            time.sleep(0.01)

        orig = bib.atualizar_estado_geracao
        chamadas = {"n": 0}

        def falhar_duas_vezes(*args, **kwargs):
            chamadas["n"] += 1
            if chamadas["n"] <= 2:
                raise sqlite3.OperationalError("database or disk is full")
            return orig(*args, **kwargs)

        bib.atualizar_estado_geracao = falhar_duas_vezes  # type: ignore[method-assign]
        ger.iniciar()
        _esperar_ocioso(ger, bib, timeout=10.0)

        assert ger._fio is not None and ger._fio.is_alive()
        assert bib.listar_geracoes(estado="gerando") == []
        assert bib.obter_geracao("livro1", VOZ)["estado"] == "pronto"
        assert bib.obter_geracao("livro2", VOZ)["estado"] == "pronto"
    finally:
        ger.fechar()
        bib.fechar()


def test_a9_reconferir_posicao_antes_de_apagar_nunca_apaga_bloco_p(tmp_path: Path):
    bib, sint, ger = _montar(tmp_path / "dados", _cfg_pequena())
    _criar_livro(bib, 8)
    ger.iniciar_ou_retomar("livro1", VOZ)
    ger._executar_trabalho("livro1", VOZ)
    _avancar_contiguo(ger, 3)

    ger.registrar_progresso("livro1", 4, 0)
    orig_apagar = ger._apagar_blocos
    alvo_bloco: list[dict] = []

    def voltar_antes_de_apagar(lid, voz, frases, blocos, apagar, gerar):
        ger._apagar_blocos = orig_apagar  # type: ignore[method-assign]
        b = blocos[apagar[0]]
        alvo_bloco.append(b)
        ger.registrar_progresso(lid, b["capitulo"], b["frase_inicio"])
        orig_apagar(lid, voz, frases, blocos, apagar, gerar)

    ger._apagar_blocos = voltar_antes_de_apagar  # type: ignore[method-assign]
    ger._executar_trabalho("livro1", VOZ)

    assert alvo_bloco
    b = alvo_bloco[0]
    blocos_finais = bib.listar_blocos_geracao("livro1", VOZ)
    assert blocos_finais[b["indice"]]["estado"] == "pronto"
    assert ger.obter_audio_pronto_frase("livro1", b["capitulo"], b["frase_inicio"], VOZ).exists()
    bib.fechar()


# --- 5. A10: download WAV protegido contra apagamento ---


def test_a10_nao_apaga_capitulo_em_download_wav(tmp_path: Path):
    caps = [
        ["Frase compartilhada entre capitulos.", "Unica zero a.", "Unica zero b.", "Unica zero c."],
        ["Frase compartilhada entre capitulos.", "Unica um a.", "Unica um b.", "Unica um c."],
        *[
            [f"Cap {c} frase {f} exclusiva." for f in range(4)]
            for c in range(2, 8)
        ],
    ]
    bib, sint, ger = _montar(tmp_path / "dados", _cfg_pequena())
    _criar_livro(bib, caps)
    ger.iniciar_ou_retomar("livro1", VOZ)
    ger._executar_trabalho("livro1", VOZ)

    tot, caminhos, _ = ger.preparar_stream_capitulo_wav("livro1", 0, VOZ)
    it = ger.stream_capitulo_wav(tot, caminhos)
    cabecalho = next(it)
    assert cabecalho[:4] == b"RIFF"

    # Leitura avança até o cap 4 tentando apagar cap 0 (em download) e cap 1 (compartilha frase com cap 0)
    _avancar_contiguo(ger, 4)

    # Stream termina inteiro e válido com o tamanho exato anunciado no cabeçalho
    conteudo = cabecalho + b"".join(it)
    assert len(conteudo) == 44 + tot * 2
    with wave.open(io.BytesIO(conteudo), "rb") as wf:
        assert wf.getnframes() == tot
        assert wf.getframerate() == audio.TAXA_PADRAO

    # Após encerrar o download, o cap 0 é liberado e pode ser apagado normalmente
    if bib.listar_geracoes(estado="gerando"):
        ger._executar_trabalho("livro1", VOZ)
    blocos = bib.listar_blocos_geracao("livro1", VOZ)
    assert all(b["estado"] == "apagado" for b in blocos if b["capitulo"] == 0)
    bib.fechar()


# --- 6. PUT /progresso rejeita capítulo ou frase inexistente ---


def test_item6_put_progresso_rejeita_capitulo_ou_frase_inexistente(dir_dados: Path):
    sint = SintFalso(dir_dados / "cache", dur=0.4)
    app = criar_app(dir_dados=dir_dados, sintetizador=sint)
    with TestClient(app, base_url="http://127.0.0.1:8756") as c:
        r_imp = c.post(
            "/api/livros/texto",
            json={"titulo": "Validacao", "texto": "Capítulo 1\n\nUm. Dois.\n\nCapítulo 2\n\nTrês."},
        )
        assert r_imp.status_code == 202
        lid = r_imp.json()["id"]
        limite = time.monotonic() + 10.0
        livro = None
        while time.monotonic() < limite:
            livro = c.get(f"/api/livros/{lid}").json()
            if livro["status"] == "pronto":
                break
            time.sleep(0.05)
        assert livro and livro["status"] == "pronto"
        n_frases_cap0 = livro["capitulos"][0]["frases"]

        assert c.put(f"/api/livros/{lid}/progresso", json={"capitulo": 0, "frase": 1}).status_code == 204

        # Capítulo inexistente -> 400 e não sobrescreve posição
        r_cap = c.put(f"/api/livros/{lid}/progresso", json={"capitulo": 9999, "frase": 0})
        assert r_cap.status_code == 400
        assert c.get(f"/api/livros/{lid}").json()["capitulo"] == 0

        # Frase inexistente (exatamente igual a frases_count e muito acima) -> 400
        r_fr1 = c.put(f"/api/livros/{lid}/progresso", json={"capitulo": 0, "frase": n_frases_cap0})
        assert r_fr1.status_code == 400
        r_fr2 = c.put(f"/api/livros/{lid}/progresso", json={"capitulo": 0, "frase": 999})
        assert r_fr2.status_code == 400
        assert c.get(f"/api/livros/{lid}").json()["frase"] == 1

        # Última frase válida do capítulo -> 204
        assert c.put(f"/api/livros/{lid}/progresso", json={"capitulo": 0, "frase": n_frases_cap0 - 1}).status_code == 204


# --- Estabilidade: cenário de 720 posições (srv_cenarios4) ---


def test_estabilidade_720_posicoes_saltos_e_tamanhos_reais_diferentes(tmp_path: Path):
    """60 livros aleatórios x 12 posições = 720 posições com tamanhos reais diferentes e saltos: sem laço."""
    com_apagados = 0
    posicoes = 0
    instaveis: list[tuple[int, int]] = []

    for seed in range(60):
        r = random.Random(seed)
        rel = RelogioFalso()
        bib, sint, ger = _montar(
            tmp_path / f"s_{seed}",
            _cfg_pequena(r.randrange(3000, 40000), r.randrange(0, 3)),
            alvo=r.choice([1.0, 4.0, 8.0]),
            relogio=rel,
            tempo_salto=0.5,
        )
        _criar_livro(bib, 6)

        def variar_duracao(texto: str) -> None:
            sint.dur = 0.3 + (sum(map(ord, texto)) % 7) * 0.5

        sint.gancho = variar_duracao
        ger.iniciar_ou_retomar("livro1", VOZ)
        ger._executar_trabalho("livro1", VOZ)
        apagou = False

        def passo() -> None:
            ger.replanejar("livro1")
            if bib.listar_geracoes(estado="gerando"):
                ger._executar_trabalho("livro1", VOZ)

        for c in (0, 1, 2, 3, 4, 5, 2, 1, 4, 5, 0, 3):
            f_alvo = r.randrange(3)
            ger.registrar_progresso("livro1", c, f_alvo)
            # Confirma a posição ouvindo uma frase contígua para exercitar também apagamentos
            rel.t += 2.0
            ger.registrar_progresso("livro1", c, f_alvo + 1)
            passo()
            passo()  # primeira passada já estabilizada
            antes = (sint.n, _estados(bib), _arquivos_opus(sint))
            passo()
            passo()
            posicoes += 1
            if (sint.n, _estados(bib), _arquivos_opus(sint)) != antes:
                instaveis.append((seed, c))
            apagou |= "A" in _estados(bib)

        com_apagados += int(apagou)
        bib.fechar()

    assert posicoes == 720
    assert com_apagados == 60
    assert instaveis == []
