"""Testes de limpeza e divisão em frases para português."""

from __future__ import annotations

from servidor.texto import dividir_em_frases, tem_conteudo_pronunciavel


def test_abreviacoes_iniciais_numeros_reticencias():
    texto = (
        "O Sr. João e a Dra. Maria discutiram, p. ex. o caso de M. Assis, etc. "
        "O valor ficou em 3.14 e não 1.500 reais. Ele hesitou... e depois sorriu. "
        "Tudo terminou bem! — Vamos embora? — perguntou ela."
    )
    frases = dividir_em_frases(texto)
    # Não deve cortar em Sr., Dra., p. ex., M., etc., 3.14, 1.500, reticências
    assert any("Sr. João" in f and "Dra. Maria" in f for f in frases)
    assert any("p. ex." in f and "M. Assis" in f for f in frases)
    assert any("3.14" in f and "1.500" in f for f in frases)
    assert any("hesitou... e depois sorriu." in f for f in frases)
    assert any("— Vamos embora?" in f for f in frases)

    # Concatenação preserva todo o texto
    assert " ".join(frases) == texto


def test_frase_longa_dividida_sem_perder_texto():
    parte = "uma frase muito longa com acentuação e vírgulas bem distribuídas, "
    texto = (parte * 8).rstrip(", ") + "."
    assert len(texto) > 450

    frases = dividir_em_frases(texto, max_chars=350)
    assert len(frases) >= 2
    assert all(len(f) <= 350 for f in frases)
    assert " ".join(frases) == texto


def test_conteudo_pronunciavel():
    assert tem_conteudo_pronunciavel("Olá!")
    assert tem_conteudo_pronunciavel("123")
    assert not tem_conteudo_pronunciavel("...")
    assert not tem_conteudo_pronunciavel("— * * * —")
    assert not tem_conteudo_pronunciavel("   ")


def test_palavras_comuns_nao_sao_abreviacoes():
    assert dividir_em_frases("Ela olhou o mar. Depois foi embora.") == ["Ela olhou o mar.", "Depois foi embora."]
    assert dividir_em_frases("Disse-me. Eu ouvi, etc. Fim.") == ["Disse-me.", "Eu ouvi, etc.", "Fim."]
    assert dividir_em_frases("Ele parou... Depois seguiu.") == ["Ele parou...", "Depois seguiu."]
    assert dividir_em_frases("O Sr. Silva saiu. Veja o cap. 3 e a p. 12.") == ["O Sr. Silva saiu.", "Veja o cap. 3 e a p. 12."]
    assert dividir_em_frases("— Vamos! — disse ele. — Já.") == ["— Vamos! — disse ele.", "— Já."]
