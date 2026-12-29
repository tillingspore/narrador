"""Testes de contrato e propriedades para servidor/janela.py."""

from __future__ import annotations

import json
import random
from dataclasses import replace
from pathlib import Path

import pytest

from servidor.janela import MIB, Bloco, Config, Plano, planejar

PASTA_CASOS = Path(__file__).resolve().parent.parent / "contrato" / "casos-janela"
ARQUIVOS_CASOS = sorted(PASTA_CASOS.glob("*.json"))


def aplicar_plano(blocos: list[Bloco], plano: Plano) -> list[Bloco]:
    apagar = set(plano.apagar)
    gerar = set(plano.gerar)
    resultado: list[Bloco] = []
    for bloco in blocos:
        if bloco.indice in apagar:
            resultado.append(replace(bloco, pronto=False))
        elif bloco.indice in gerar:
            resultado.append(replace(bloco, pronto=True))
        else:
            resultado.append(bloco)
    return resultado


def carregar_caso(caminho: Path) -> tuple[str, list[Bloco], dict, Config, Plano]:
    dados = json.loads(caminho.read_text(encoding="utf-8"))
    cfg = Config(**dados["cfg"])
    entrada = dados["entrada"]
    blocos = [Bloco(**b) for b in entrada["blocos"]]
    esperado = Plano(**dados["esperado"])
    return dados["nome"], blocos, entrada, cfg, esperado


def test_existem_casos_de_contrato() -> None:
    assert len(ARQUIVOS_CASOS) >= 10


@pytest.mark.parametrize("caminho", ARQUIVOS_CASOS, ids=lambda p: p.stem)
def test_casos_contrato_json(caminho: Path) -> None:
    nome, blocos, entrada, cfg, esperado = carregar_caso(caminho)
    assert "preservar" in entrada
    preservar = entrada["preservar"]

    plano = planejar(
        blocos=blocos,
        posicao=entrada["posicao"],
        modo=entrada["modo"],
        ja_pronto=entrada["ja_pronto"],
        confirmada=entrada["confirmada"],
        cfg=cfg,
        preservar=preservar,
    )

    assert plano == esperado, f"Falha no caso {nome}: obtido={plano}, esperado={esperado}"
    assert set(plano.apagar).isdisjoint(plano.gerar)

    blocos_pos = aplicar_plano(blocos, plano)
    replanejado = planejar(
        blocos=blocos_pos,
        posicao=entrada["posicao"],
        modo=plano.modo,
        ja_pronto=plano.pronto,
        confirmada=entrada["confirmada"],
        cfg=cfg,
        preservar=preservar,
    )
    assert replanejado.apagar == []
    assert replanejado.gerar == []
    assert replanejado.modo == plano.modo


def test_config_padrao() -> None:
    cfg = Config()
    assert cfg.limite == 100 * 1024 * 1024
    assert cfg.teto == 150 * 1024 * 1024
    assert cfg.minimo_segundos == 3600
    assert cfg.capitulos_atras == 2
    assert cfg.blocos_ouvidos_minimos == 2


def test_convergencia_caso_revisao_cap0_cap1_real_11mib() -> None:
    """Config padrão, cap0=8 e cap1=6 blocos de 900s, est 10 MiB, real 11 MiB, p=0."""
    cfg = Config()
    blocos = [
        Bloco(i, 0 if i < 8 else 1, 10 * MIB, 900, False)
        for i in range(14)
    ]
    modo = "inteiro"
    ja_pronto = False

    passos = 0
    for _ in range(30):
        plano = planejar(blocos, 0, modo=modo, ja_pronto=ja_pronto, cfg=cfg)
        assert set(plano.apagar).isdisjoint(plano.gerar)
        if not plano.apagar and not plano.gerar:
            break
        passos += 1
        apagar = set(plano.apagar)
        # Ao apagar, o chamador guarda o último tamanho real (não volta para 10 MiB).
        blocos = [
            replace(b, pronto=False) if b.indice in apagar else b
            for b in blocos
        ]
        if plano.gerar:
            idx = plano.gerar[0]
            blocos[idx] = replace(blocos[idx], bytes=11 * MIB, pronto=True)
        modo = plano.modo
        ja_pronto = ja_pronto or plano.pronto
    else:
        pytest.fail("Não convergiu ao aplicar um bloco por vez")

    assert passos <= 20
    assert plano.modo == "janela"
    assert plano.pronto is True
    assert [b.indice for b in blocos if b.pronto] == list(range(13))
    assert sum(b.bytes for b in blocos if b.pronto) == 13 * 11 * MIB


def test_convergencia_bloco_estoura_teto_e_chamador_guarda_tamanho_real() -> None:
    """Se um bloco real estoura o teto, ele é apagado e, com o tamanho real guardado, não regenera."""
    cfg = Config()
    reais = [11 * MIB] * 12 + [20 * MIB, 11 * MIB]
    blocos = [
        Bloco(i, 0 if i < 8 else 1, 10 * MIB, 900, False)
        for i in range(14)
    ]
    modo = "inteiro"
    ja_pronto = False

    apagou_12 = False
    for _ in range(30):
        plano = planejar(blocos, 0, modo=modo, ja_pronto=ja_pronto, cfg=cfg)
        assert set(plano.apagar).isdisjoint(plano.gerar)
        if not plano.apagar and not plano.gerar:
            break
        apagar = set(plano.apagar)
        if 12 in apagar:
            apagou_12 = True
        blocos = [
            replace(b, pronto=False) if b.indice in apagar else b
            for b in blocos
        ]
        if plano.gerar:
            idx = plano.gerar[0]
            blocos[idx] = replace(blocos[idx], bytes=reais[idx], pronto=True)
        modo = plano.modo
        ja_pronto = ja_pronto or plano.pronto
    else:
        pytest.fail("Não convergiu após bloco real ultrapassar o teto")

    assert apagou_12 is True
    assert [b.indice for b in blocos if b.pronto] == list(range(12))
    assert blocos[12].bytes == 20 * MIB
    assert plano.pronto is True


def test_preservar_true_sobrescreve_janela() -> None:
    cfg = Config(limite=100, teto=150, minimo_segundos=20)
    blocos = [
        Bloco(0, 0, 60, 20, True),
        Bloco(1, 1, 60, 20, False),
        Bloco(2, 2, 60, 20, True),
    ]
    plano = planejar(blocos, 2, modo="janela", ja_pronto=True, cfg=cfg, preservar=True)
    assert plano == Plano(modo="inteiro", apagar=[], gerar=[1], pronto=False)

    blocos_pos = aplicar_plano(blocos, plano)
    replanejado = planejar(
        blocos_pos, 2, modo=plano.modo, ja_pronto=plano.pronto, cfg=cfg, preservar=True
    )
    assert replanejado == Plano(modo="inteiro", apagar=[], gerar=[], pronto=True)


def test_avanco_sem_apagar_e_regerar_bloco_do_capitulo_atual() -> None:
    """Ao avançar de p=0 até p=3, o fechamento do capítulo 2 não é apagado em p=3."""
    cfg = Config(
        limite=100,
        teto=150,
        minimo_segundos=40,
        capitulos_atras=2,
        blocos_ouvidos_minimos=2,
    )
    blocos = [
        Bloco(0, 0, 20, 20, False),
        Bloco(1, 0, 20, 20, False),
        Bloco(2, 1, 20, 20, False),
        Bloco(3, 2, 20, 20, False),
        Bloco(4, 2, 20, 20, False),
        Bloco(5, 2, 20, 20, False),
        Bloco(6, 3, 20, 20, False),
    ]
    modo = "inteiro"
    ja_pronto = False

    plano0 = planejar(blocos, 0, modo=modo, ja_pronto=ja_pronto, cfg=cfg)
    assert plano0 == Plano(modo="janela", apagar=[], gerar=[0, 1, 2, 3, 4, 5], pronto=False)
    blocos = aplicar_plano(blocos, plano0)
    modo = plano0.modo
    ja_pronto = True

    for pos in (1, 2, 3):
        plano = planejar(blocos, pos, modo=modo, ja_pronto=ja_pronto, cfg=cfg)
        assert plano.apagar == []
        assert plano.gerar == []
        assert plano.pronto is True


def test_janela_por_engano_de_estimativa_volta_para_inteiro() -> None:
    """4 capítulos estimados 26 (limite 100) geram reais 20; com p=3 não apaga bloco 0."""
    cfg = Config(limite=100, teto=150, minimo_segundos=20, capitulos_atras=2, blocos_ouvidos_minimos=2)
    blocos = [Bloco(i, i, 26, 20, False) for i in range(4)]
    modo = "inteiro"
    ja_pronto = False

    entrou_janela = False
    voltou_inteiro = False
    for _ in range(15):
        plano = planejar(blocos, 0, modo=modo, ja_pronto=ja_pronto, cfg=cfg)
        if plano.modo == "janela":
            entrou_janela = True
        if entrou_janela and plano.modo == "inteiro":
            voltou_inteiro = True
        if not plano.apagar and not plano.gerar:
            break
        assert plano.apagar == []
        idx = plano.gerar[0]
        blocos[idx] = replace(blocos[idx], bytes=20, pronto=True)
        modo = plano.modo
        ja_pronto = ja_pronto or plano.pronto
    else:
        pytest.fail("Não convergiu no retorno de janela para inteiro")

    assert entrou_janela is True
    assert voltou_inteiro is True
    assert plano == Plano(modo="inteiro", apagar=[], gerar=[], pronto=True)

    # Mesmo consultando em p=3 a partir de modo='janela', volta a inteiro sem apagar bloco 0.
    plano_p3 = planejar(blocos, 3, modo="janela", ja_pronto=True, cfg=cfg)
    assert plano_p3 == Plano(modo="inteiro", apagar=[], gerar=[], pronto=True)


def test_conflito_capitulos_atras_e_blocos_ouvidos_minimos_apaga_menos() -> None:
    """Se bloco imediatamente antes de p cair em capítulo < c-capitulos_atras, é preservado."""
    cfg = Config(
        limite=100,
        teto=150,
        minimo_segundos=20,
        capitulos_atras=1,
        blocos_ouvidos_minimos=2,
    )
    blocos = [
        Bloco(0, 0, 30, 20, True),
        Bloco(1, 1, 30, 20, True),  # p-2, mas cap 1 < 3-1
        Bloco(2, 2, 30, 20, True),  # p-1
        Bloco(3, 3, 30, 20, True),  # p
    ]
    plano = planejar(blocos, 3, modo="janela", ja_pronto=True, cfg=cfg)
    assert plano.apagar == [0]
    assert 1 not in plano.apagar
    assert 2 not in plano.apagar


def test_bloco_nao_obrigatorio_maior_que_teto_nao_apaga_pronto_que_cabe() -> None:
    cfg = Config(
        limite=100,
        teto=150,
        minimo_segundos=20,
        capitulos_atras=2,
        blocos_ouvidos_minimos=2,
    )
    blocos = [
        Bloco(0, 0, 50, 20, True),
        Bloco(1, 1, 120, 20, False),  # 50 + 120 = 170 > teto
        Bloco(2, 2, 20, 20, True),    # 50 + 20 = 70 <= limite
        Bloco(3, 3, 40, 20, True),    # 70 + 40 = 110 > limite
    ]
    plano = planejar(blocos, 0, modo="janela", ja_pronto=True, cfg=cfg)
    assert plano == Plano(modo="janela", apagar=[3], gerar=[], pronto=True)


def test_obrigatorios_gerados_mesmo_acima_de_teto() -> None:
    cfg = Config(
        limite=100,
        teto=150,
        minimo_segundos=60,
        capitulos_atras=2,
        blocos_ouvidos_minimos=2,
    )
    blocos = [
        Bloco(0, 0, 90, 30, True),
        Bloco(1, 0, 90, 30, False),
        Bloco(2, 1, 90, 30, False),
        Bloco(3, 1, 40, 30, False),
    ]
    plano = planejar(blocos, 1, modo="janela", ja_pronto=False, cfg=cfg)
    assert plano == Plano(modo="janela", apagar=[], gerar=[1, 2], pronto=False)


def test_validacao_entradas_invalidas() -> None:
    b0 = Bloco(0, 0, 10, 10, False)
    with pytest.raises(ValueError):
        planejar([], 0)
    with pytest.raises(ValueError):
        planejar([b0], 1)
    with pytest.raises(ValueError):
        planejar([b0], -1)
    with pytest.raises(ValueError):
        planejar([Bloco(1, 0, 10, 10, False)], 0)
    with pytest.raises(ValueError):
        planejar([Bloco(0, 2, 10, 10, False), Bloco(1, 1, 10, 10, False)], 0)
    with pytest.raises(ValueError):
        planejar([Bloco(0, 0, -1, 10, False)], 0)
    with pytest.raises(ValueError):
        planejar([b0], 0, cfg=Config(limite=100, teto=50))
    with pytest.raises(ValueError):
        planejar([b0], 0, modo="outro")  # type: ignore[arg-type]


def _gerar_livro_aleatorio(rng: random.Random) -> tuple[list[Bloco], Config]:
    n = rng.randint(1, 35)
    blocos: list[Bloco] = []
    cap = 0
    for i in range(n):
        if i > 0 and rng.random() < 0.35:
            cap += 1
        tam = rng.choice([0, 5, 10, 15, 20, 25, 30, 45, 70, 110, 160])
        seg = rng.choice([0, 5, 10, 15, 20, 30, 45, 60])
        pronto = rng.random() < 0.45
        blocos.append(Bloco(indice=i, capitulo=cap, bytes=tam, segundos=seg, pronto=pronto))

    limite = rng.choice([0, 40, 80, 100, 150, 250])
    teto = limite + rng.choice([0, 20, 50, 80])
    minimo_segundos = rng.choice([0, 15, 30, 60, 90])
    capitulos_atras = rng.choice([0, 1, 2, 3])
    blocos_ouvidos_minimos = rng.choice([0, 1, 2, 3])
    cfg = Config(
        limite=limite,
        teto=teto,
        minimo_segundos=minimo_segundos,
        capitulos_atras=capitulos_atras,
        blocos_ouvidos_minimos=blocos_ouvidos_minimos,
    )
    return blocos, cfg


def _obrigatorios(blocos: list[Bloco], posicao: int, cfg: Config) -> list[int]:
    fim = posicao
    soma = blocos[posicao].segundos
    while soma < cfg.minimo_segundos and fim + 1 < len(blocos):
        fim += 1
        soma += blocos[fim].segundos
    return list(range(posicao, fim + 1))


def test_propriedades_em_livros_aleatorios_semente_fixa() -> None:
    rng = random.Random(20261223)

    for _ in range(600):
        blocos, cfg = _gerar_livro_aleatorio(rng)
        posicao = rng.randrange(len(blocos))
        modo = rng.choice(["inteiro", "janela"])
        ja_pronto = rng.choice([False, True])
        confirmada = rng.choice([False, True])
        preservar = rng.choice([False, False, True])
        copia_original = list(blocos)

        plano = planejar(
            blocos=blocos,
            posicao=posicao,
            modo=modo,
            ja_pronto=ja_pronto,
            confirmada=confirmada,
            cfg=cfg,
            preservar=preservar,
        )

        # Função pura: não altera entrada.
        assert blocos == copia_original

        # Propriedade 1: nunca gera e apaga o mesmo índice (e sem duplicatas).
        assert len(plano.apagar) == len(set(plano.apagar))
        assert len(plano.gerar) == len(set(plano.gerar))
        assert set(plano.apagar).isdisjoint(plano.gerar)

        # Coerência básica de estado.
        assert all(blocos[i].pronto for i in plano.apagar)
        assert all(not blocos[i].pronto for i in plano.gerar)
        assert posicao not in plano.apagar

        # Semântica de preservar e escolha de modo pela soma total de bytes.
        if preservar or sum(b.bytes for b in blocos) <= cfg.limite:
            assert plano.modo == "inteiro"
            assert plano.apagar == []
            assert plano.gerar == [b.indice for b in blocos if not b.pronto]
            assert plano.pronto == all(b.pronto for b in blocos)
        else:
            assert plano.modo == "janela"

        # Semântica de pronto e ordem.
        if plano.modo == "inteiro":
            assert plano.apagar == []
            assert plano.pronto == all(b.pronto for b in blocos)
            assert plano.gerar == sorted(plano.gerar)
        else:
            assert plano.pronto == (blocos[posicao].pronto and (not plano.gerar or ja_pronto))
            assert all(i >= posicao for i in plano.gerar)
            assert plano.gerar == sorted(plano.gerar)

            obrig = _obrigatorios(blocos, posicao, cfg)
            if not confirmada:
                assert plano.apagar == []
                assert plano.gerar == [i for i in obrig if not blocos[i].pronto]
            else:
                inicio_prot = max(0, posicao - cfg.blocos_ouvidos_minimos)
                for idx_prot in range(inicio_prot, posicao):
                    assert idx_prot not in plano.apagar

        # Propriedade 2: aplicar o plano e planejar de novo na mesma posição devolve vazio.
        blocos_pos = aplicar_plano(blocos, plano)
        if plano.modo == "janela":
            for i in _obrigatorios(blocos_pos, posicao, cfg):
                assert blocos_pos[i].pronto is True

        plano2 = planejar(
            blocos=blocos_pos,
            posicao=posicao,
            modo=plano.modo,
            ja_pronto=plano.pronto,
            confirmada=confirmada,
            cfg=cfg,
            preservar=preservar,
        )
        assert plano2.apagar == []
        assert plano2.gerar == []
        assert plano2.modo == plano.modo
        assert set(plano2.apagar).isdisjoint(plano2.gerar)


def test_convergencia_um_bloco_por_vez_tamanho_real_diferente_semente_fixa() -> None:
    """Aplicar um bloco por vez com tamanho real diferente do estimado sempre converge."""
    rng = random.Random(20261224)
    transicoes_inteiro_para_janela = 0
    transicoes_janela_para_inteiro = 0

    for _ in range(250):
        blocos, cfg = _gerar_livro_aleatorio(rng)
        n = len(blocos)
        reais_bytes = [
            max(0, int(round(b.bytes * rng.choice([0.5, 0.8, 1.0, 1.1, 1.4, 2.0]))) + rng.choice([0, 3, 15]))
            for b in blocos
        ]
        reais_seg = [
            max(0, int(round(b.segundos * rng.choice([0.5, 0.8, 1.0, 1.2, 1.8]))) + rng.choice([0, 5]))
            for b in blocos
        ]
        posicao = rng.randrange(n)
        modo = rng.choice(["inteiro", "janela"])
        ja_pronto = rng.choice([False, True])
        confirmada = rng.choice([False, True])
        preservar = rng.choice([False, False, False, True])

        max_passos = 3 * n + 10
        for _passo in range(max_passos):
            plano = planejar(
                blocos=blocos,
                posicao=posicao,
                modo=modo,
                ja_pronto=ja_pronto,
                confirmada=confirmada,
                cfg=cfg,
                preservar=preservar,
            )
            assert set(plano.apagar).isdisjoint(plano.gerar)
            if not preservar:
                if modo == "inteiro" and plano.modo == "janela":
                    transicoes_inteiro_para_janela += 1
                elif modo == "janela" and plano.modo == "inteiro":
                    transicoes_janela_para_inteiro += 1
            if not plano.apagar and not plano.gerar:
                break

            apagar = set(plano.apagar)
            # Mantém o último tamanho conhecido/real ao apagar.
            blocos = [
                replace(b, pronto=False) if b.indice in apagar else b
                for b in blocos
            ]
            if plano.gerar:
                idx = plano.gerar[0]
                blocos[idx] = replace(
                    blocos[idx],
                    bytes=reais_bytes[idx],
                    segundos=reais_seg[idx],
                    pronto=True,
                )
            modo = plano.modo
            ja_pronto = ja_pronto or plano.pronto
        else:
            pytest.fail("Plano não convergiu aplicando um bloco por vez com tamanho real")

        # Após convergir, replanejar é idempotente.
        final = planejar(
            blocos=blocos,
            posicao=posicao,
            modo=plano.modo,
            ja_pronto=plano.pronto,
            confirmada=confirmada,
            cfg=cfg,
            preservar=preservar,
        )
        assert final.apagar == []
        assert final.gerar == []
        assert final.modo == plano.modo

    assert transicoes_inteiro_para_janela > 0
    assert transicoes_janela_para_inteiro > 0


def test_caminhada_aleatoria_leitura_e_saltos_semente_fixa() -> None:
    rng = random.Random(987654321)

    for _ in range(50):
        blocos, cfg = _gerar_livro_aleatorio(rng)
        blocos = [replace(b, pronto=False) for b in blocos]
        modo = "inteiro"
        ja_pronto = False
        posicao = 0

        for _passo in range(25):
            confirmada = rng.random() < 0.75
            plano = planejar(
                blocos=blocos,
                posicao=posicao,
                modo=modo,
                ja_pronto=ja_pronto,
                confirmada=confirmada,
                cfg=cfg,
                preservar=False,
            )
            assert set(plano.apagar).isdisjoint(plano.gerar)

            blocos = aplicar_plano(blocos, plano)
            modo = plano.modo
            ja_pronto = ja_pronto or plano.pronto

            replanejado = planejar(
                blocos=blocos,
                posicao=posicao,
                modo=modo,
                ja_pronto=ja_pronto,
                confirmada=confirmada,
                cfg=cfg,
                preservar=False,
            )
            assert replanejado.apagar == []
            assert replanejado.gerar == []

            # Avança normalmente ou salta para outra posição.
            if rng.random() < 0.65 and posicao + 1 < len(blocos):
                posicao += 1
            else:
                posicao = rng.randrange(len(blocos))
