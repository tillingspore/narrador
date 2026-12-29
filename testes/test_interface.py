"""Testes de interface (C3, C4 e C5) com Playwright síncrono contra o servidor real."""

from __future__ import annotations

import os
import socket
import subprocess
import sys
import time
from pathlib import Path

import httpx
import pytest
from playwright.sync_api import sync_playwright

RAIZ = Path(__file__).resolve().parent.parent
CHROMIUM = "/usr/bin/chromium"


def _porta_livre() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def _subir_servidor(dir_dados: Path, porta: int) -> subprocess.Popen:
    env = os.environ.copy()
    env["NARRADOR_DADOS"] = str(dir_dados)
    env["PYTHONPATH"] = str(RAIZ)
    proc = subprocess.Popen(
        [
            sys.executable,
            "-m",
            "uvicorn",
            "servidor.app:app",
            "--host",
            "127.0.0.1",
            "--port",
            str(porta),
            "--log-level",
            "warning",
        ],
        cwd=str(RAIZ),
        env=env,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    )
    url = f"http://127.0.0.1:{porta}/api/livros"
    limite = time.monotonic() + 20
    while time.monotonic() < limite:
        try:
            r = httpx.get(url, timeout=1.0)
            if r.status_code == 200:
                return proc
        except Exception:
            pass
        time.sleep(0.15)
    proc.terminate()
    out, err = proc.communicate(timeout=5)
    raise RuntimeError(f"Servidor não subiu: {out.decode()} {err.decode()}")


def _sem_rolagem_horizontal(page) -> bool:
    return page.evaluate(
        "() => document.documentElement.scrollWidth <= window.innerWidth + 1"
    )


def _esperar_estado(page, condicao_js: str, timeout_s: float = 25.0) -> dict:
    limite = time.monotonic() + timeout_s
    ultimo = None
    while time.monotonic() < limite:
        ultimo = page.evaluate("() => window.__narrador")
        if page.evaluate(f"() => {{ const s = window.__narrador; return Boolean({condicao_js}); }}"):
            return ultimo
        time.sleep(0.12)
    raise AssertionError(f"Tempo esgotado esperando '{condicao_js}'. Último estado: {ultimo}")


def _luminancia_relativa(hex_cor: str) -> float:
    h = hex_cor.lstrip("#")
    r, g, b = (int(h[i : i + 2], 16) / 255.0 for i in (0, 2, 4))
    def lin(c: float) -> float:
        return c / 12.92 if c <= 0.03928 else ((c + 0.055) / 1.055) ** 2.4
    return 0.2126 * lin(r) + 0.7152 * lin(g) + 0.0722 * lin(b)


def _contraste(hex1: str, hex2: str) -> float:
    l1 = _luminancia_relativa(hex1)
    l2 = _luminancia_relativa(hex2)
    claro, escuro = max(l1, l2), min(l1, l2)
    return (claro + 0.05) / (escuro + 0.05)


def test_contraste_cores_livros():
    import re
    js = (RAIZ / "web" / "biblioteca.js").read_text(encoding="utf-8")
    pares = re.findall(r'fundo:\s*"(#[0-9A-Fa-f]{6})",\s*texto:\s*"(#[0-9A-Fa-f]{6})"', js)
    assert len(pares) == 8, f"Esperado 8 cores, encontrei {len(pares)}"
    for fundo, texto in pares:
        ratio = _contraste(fundo, texto)
        assert ratio >= 4.5, f"Contraste insuficiente {ratio:.2f}:1 em {texto} sobre {fundo}"


def test_interface_completa(tmp_path: Path):
    dir_dados = tmp_path / "dados"
    dir_dados.mkdir(parents=True, exist_ok=True)
    porta = _porta_livre()
    base = f"http://127.0.0.1:{porta}"
    proc = _subir_servidor(dir_dados, porta)

    try:
        # Importa um texto curto com 2 capítulos e 3 frases curtas cada
        texto = (
            "Capítulo 1\n\n"
            "Sol claro. Dia bom. Vamos ler.\n\n"
            "Capítulo 2\n\n"
            "Noite calma. Céu limpo. Fim aqui."
        )
        resp = httpx.post(
            f"{base}/api/livros/texto",
            json={"titulo": "Teste Curto", "texto": texto},
            timeout=10.0,
        )
        assert resp.status_code == 202
        livro_id = resp.json()["id"]

        # Aguarda processamento
        limite = time.monotonic() + 20
        livro = None
        while time.monotonic() < limite:
            r = httpx.get(f"{base}/api/livros/{livro_id}", timeout=5.0)
            livro = r.json()
            if livro["status"] == "pronto":
                break
            assert livro["status"] != "erro", f"Erro ao importar: {livro.get('erro')}"
            time.sleep(0.1)
        assert livro and livro["status"] == "pronto"
        assert len(livro["capitulos"]) == 2, f"Esperado 2 capítulos, obteve {livro['capitulos']}"

        # Prepara o livro antes de ouvir (GET audio não sintetiza sob demanda)
        assert httpx.post(f"{base}/api/livros/{livro_id}/geracao", json={"voz": "piper:faber"}, timeout=10.0).status_code == 200
        limite_ger = time.monotonic() + 30
        while time.monotonic() < limite_ger:
            g = httpx.get(f"{base}/api/livros/{livro_id}/geracao", params={"voz": "piper:faber"}, timeout=5.0).json()
            if g["pronto"]:
                break
            time.sleep(0.1)
        assert g["pronto"] is True

        erros_console: list[str] = []
        erros_pagina: list[str] = []

        with sync_playwright() as p:
            browser = p.chromium.launch(
                executable_path=CHROMIUM,
                args=["--autoplay-policy=no-user-gesture-required"],
            )
            context = browser.new_context(viewport={"width": 1440, "height": 900})
            page = context.new_page()
            page.on("console", lambda m: erros_console.append(m.text) if m.type == "error" else None)
            page.on("pageerror", lambda e: erros_pagina.append(str(e)))

            # Biblioteca em 1440x900
            page.goto(base, wait_until="networkidle")
            page.wait_for_selector(".hero-livro", timeout=10000)
            assert _sem_rolagem_horizontal(page), "Rolagem horizontal na biblioteca (1440)"

            # Biblioteca em 390x844
            page.set_viewport_size({"width": 390, "height": 844})
            page.wait_for_timeout(150)
            assert _sem_rolagem_horizontal(page), "Rolagem horizontal na biblioteca (390)"
            page.set_viewport_size({"width": 1440, "height": 900})

            # Abre o livro sem tocar sozinho
            page.click(".btn-hero-secundario")
            page.wait_for_selector("#tela-leitor:not([hidden])", timeout=10000)
            page.wait_for_selector(".frase", timeout=10000)
            assert _sem_rolagem_horizontal(page), "Rolagem horizontal no leitor (1440)"

            # Verifica 390x844 no leitor
            page.set_viewport_size({"width": 390, "height": 844})
            page.wait_for_timeout(150)
            assert _sem_rolagem_horizontal(page), "Rolagem horizontal no leitor (390)"
            page.set_viewport_size({"width": 1440, "height": 900})

            # Usa velocidade 2.5x para concluir o avanço de capítulo rapidamente
            page.evaluate("() => { for (let i = 0; i < 15; i++) document.getElementById('btn-vel-mais').click(); }")

            # Atalho de espaço para iniciar reprodução
            page.click("#area-leitura")
            page.keyboard.press("Space")

            # Verifica que o áudio toca e acompanha destaque até chegar ao capítulo 2
            viu_cap_2 = False
            visto_pares: set[tuple[int, int]] = set()
            limite_play = time.monotonic() + 45.0
            while time.monotonic() < limite_play:
                s = page.evaluate("() => window.__narrador")
                if s["tocando"] and s["audioFrase"] is not None:
                    assert s["capitulo"] == s["audioCapitulo"], f"Divergência de capítulo: {s}"
                    assert s["frase"] == s["audioFrase"], f"Divergência de frase: {s}"
                    visto_pares.add((s["capitulo"], s["frase"]))
                    if s["capitulo"] == 1:
                        viu_cap_2 = True
                        break
                time.sleep(0.08)

            assert viu_cap_2, f"Não avançou automaticamente para o capítulo 2. Pares vistos: {sorted(visto_pares)}"
            assert len(visto_pares) >= 2, f"Não avançou entre frases. Pares: {sorted(visto_pares)}"

            # Atalho de espaço para pausar
            page.keyboard.press("Space")
            _esperar_estado(page, "!s.tocando", timeout_s=5.0)

            # Clicar numa frase específica toca aquela frase
            page.click('.frase[data-frase="1"]')
            est = _esperar_estado(
                page,
                "s.tocando && s.capitulo === 1 && s.frase === 1 && s.audioFrase === 1",
                timeout_s=15.0,
            )
            assert est["audioCapitulo"] == 1 and est["audioFrase"] == 1

            # Cliques rápidos em 5 frases acabam só na última
            total_frases = page.locator(".frase").count()
            sequencia = [0, 2, 1, 0, min(2, total_frases - 1)]
            ultimo_idx = sequencia[-1]
            for idx in sequencia:
                page.click(f'.frase[data-frase="{idx}"]')
                time.sleep(0.03)

            est_final = _esperar_estado(
                page,
                f"s.tocando && s.frase === {ultimo_idx} && s.audioFrase === {ultimo_idx}",
                timeout_s=15.0,
            )
            assert est_final["frase"] == ultimo_idx
            time.sleep(0.4)
            est_estavel = page.evaluate("() => window.__narrador")
            assert est_estavel["audioFrase"] == est_estavel["frase"], f"Instável após cliques rápidos: {est_estavel}"

            # Pausa, espera o debounce de progresso (1s) e recarrega a página
            page.keyboard.press("Space")
            _esperar_estado(page, "!s.tocando", timeout_s=5.0)
            est_antes_reload = page.evaluate("() => window.__narrador")
            page.wait_for_timeout(1300)
            esperado_cap = est_antes_reload["capitulo"]
            esperado_frase = est_antes_reload["frase"]

            page.reload(wait_until="networkidle")
            page.wait_for_selector("#tela-leitor:not([hidden])", timeout=10000)
            page.wait_for_selector(".frase.atual", timeout=10000)
            est_reload = page.evaluate("() => window.__narrador")
            assert est_reload["capitulo"] == esperado_cap, f"Cap após reload {est_reload} != {esperado_cap}"
            assert est_reload["frase"] == esperado_frase, f"Frase após reload {est_reload} != {esperado_frase}"
            assert not est_reload["tocando"], "Não deve tocar sozinho ao recarregar"

            # Verifica cabeçalho em y=0 e frase atual visível em capítulo longo (1440 e 390)
            paragrafos_longos = [
                f"Parágrafo número {i} com uma frase um pouco mais comprida para forçar rolagem real na tela."
                for i in range(1, 36)
            ]
            resp_longo = httpx.post(
                f"{base}/api/livros/texto",
                json={"titulo": "Capítulo Longo", "texto": "Capítulo Único\n\n" + "\n\n".join(paragrafos_longos)},
                timeout=10.0,
            )
            assert resp_longo.status_code == 202
            id_longo = resp_longo.json()["id"]
            limite_l = time.monotonic() + 20
            while time.monotonic() < limite_l:
                rl = httpx.get(f"{base}/api/livros/{id_longo}", timeout=5.0).json()
                if rl["status"] == "pronto":
                    break
                time.sleep(0.1)
            r_put = httpx.put(
                f"{base}/api/livros/{id_longo}/progresso",
                json={"capitulo": 0, "frase": 18},
                timeout=5.0,
            )
            assert r_put.status_code == 204

            for largura, altura in ((1440, 900), (390, 844)):
                page.set_viewport_size({"width": largura, "height": altura})
                page.goto(f"{base}/#/livro/{id_longo}", wait_until="networkidle")
                page.wait_for_selector(".frase.atual", timeout=10000)
                page.wait_for_timeout(250)
                topo_header = page.evaluate("() => document.querySelector('.topo-leitor').getBoundingClientRect().top")
                assert abs(topo_header) <= 1, f"Cabeçalho deslocado em {largura}x{altura}: top={topo_header}"
                visivel = page.evaluate("""() => {
                    const area = document.getElementById('area-leitura').getBoundingClientRect();
                    const frase = document.querySelector('.frase.atual').getBoundingClientRect();
                    return {
                        ok: frase.top >= area.top - 1 && frase.bottom <= area.bottom + 1,
                        areaTop: area.top, areaBottom: area.bottom,
                        fraseTop: frase.top, fraseBottom: frase.bottom,
                    };
                }""")
                assert visivel["ok"], f"Frase atual fora da área visível em {largura}x{altura}: {visivel}"

            # Também confirma que redimensionar de 1440 para 390 recentraliza a frase
            page.set_viewport_size({"width": 1440, "height": 900})
            page.goto(f"{base}/#/livro/{id_longo}", wait_until="networkidle")
            page.wait_for_selector(".frase.atual", timeout=10000)
            page.wait_for_timeout(200)
            page.set_viewport_size({"width": 390, "height": 844})
            page.wait_for_timeout(250)
            visivel_resize = page.evaluate("""() => {
                const area = document.getElementById('area-leitura').getBoundingClientRect();
                const frase = document.querySelector('.frase.atual').getBoundingClientRect();
                return frase.top >= area.top - 1 && frase.bottom <= area.bottom + 1;
            }""")
            assert visivel_resize, "Frase atual fora da vista após redimensionar para 390x844"

            browser.close()

        assert not erros_console, f"Erros no console: {erros_console}"
        assert not erros_pagina, f"Erros na página: {erros_pagina}"
    finally:
        proc.terminate()
        try:
            proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            proc.kill()


def test_comandos_durante_a_carga_e_timer(tmp_path: Path):
    """Áudio lento: a intenção do usuário vale, mesmo antes de o áudio chegar."""
    dir_dados = tmp_path / "dados"
    dir_dados.mkdir()
    porta = _porta_livre()
    base = f"http://127.0.0.1:{porta}"
    proc = _subir_servidor(dir_dados, porta)
    try:
        frases = " ".join(f"Frase curta {i}." for i in range(30))
        texto = f"Capítulo 1\n\n{frases}\n\nCapítulo 2\n\nFim aqui."
        r = httpx.post(f"{base}/api/livros/texto", json={"titulo": "Lento", "texto": texto})
        livro_id = r.json()["id"]
        while httpx.get(f"{base}/api/livros/{livro_id}").json()["status"] == "processando":
            time.sleep(0.05)

        # Prepara o livro nas duas vozes usadas no teste (GET audio não sintetiza sob demanda)
        for voz_t in ("piper:faber", "piper:cadu"):
            assert httpx.post(f"{base}/api/livros/{livro_id}/geracao", json={"voz": voz_t}, timeout=10.0).status_code == 200
            limite_v = time.monotonic() + 45
            while time.monotonic() < limite_v:
                if httpx.get(f"{base}/api/livros/{livro_id}/geracao", params={"voz": voz_t}, timeout=5.0).json()["pronto"]:
                    break
                time.sleep(0.1)

        with sync_playwright() as p:
            browser = p.chromium.launch(
                executable_path=CHROMIUM, args=["--autoplay-policy=no-user-gesture-required"]
            )
            page = browser.new_page()
            page.add_init_script("""
                const original = window.fetch; window.__lento = 700;
                window.fetch = async (u, o) => {
                  if (String(u).includes('/audio/')) await new Promise(r => setTimeout(r, window.__lento));
                  return original(u, o);
                };""")
            page.goto(f"{base}/#/livro/{livro_id}")
            page.wait_for_selector(".frase")

            # Três "próxima" durante a carga avançam três e continuam tocando
            page.locator(".frase").nth(10).click()
            for _ in range(3):
                page.keyboard.press("ArrowRight")
            _esperar_estado(page, "s.tocando && s.audioFrase === 13", 5)

            # Espaço durante a carga pausa na frase pedida
            page.locator(".frase").nth(20).click()
            page.keyboard.press("Space")
            page.wait_for_timeout(1500)
            est = page.evaluate("() => window.__narrador")
            assert not est["tocando"] and est["frase"] == 20

            # Voz trocada em pausa vale ao retomar
            page.evaluate("() => { window.__lento = 0; }")
            page.select_option("#select-voz", "piper:cadu")
            page.wait_for_function(
                "() => !document.getElementById('btn-tocar-pausar').disabled",
                timeout=10000,
            )
            page.evaluate("() => document.activeElement.blur()")
            with page.expect_request(lambda q: "/audio/0/20?voz=piper%3Acadu" in q.url, timeout=5000):
                page.keyboard.press("Space")

            # Timer "fim do capítulo" para no fim e não entra no próximo
            page.locator(".frase").nth(30).click()
            _esperar_estado(page, "s.tocando && s.audioFrase === 30", 5)
            page.select_option("#select-timer", "fim_capitulo")
            _esperar_estado(page, "!s.tocando", 8)
            page.wait_for_timeout(1200)
            est = page.evaluate("() => window.__narrador")
            assert not est["tocando"] and est["capitulo"] == 0
            browser.close()
    finally:
        proc.terminate()
        proc.wait(timeout=5)


def test_painel_preparar_livro_e_selo_biblioteca(tmp_path: Path):
    """Fluxo completo na interface: abrir Preparar livro, gerar, baixar WAV, ver selo e apagar áudio."""
    dir_dados = tmp_path / "dados"
    dir_dados.mkdir()
    porta = _porta_livre()
    base = f"http://127.0.0.1:{porta}"
    proc = _subir_servidor(dir_dados, porta)
    try:
        texto = "Capítulo 1\n\nSol claro. Dia calmo.\n\nCapítulo 2\n\nFim sereno."
        r = httpx.post(f"{base}/api/livros/texto", json={"titulo": "Preparo UI", "texto": texto})
        assert r.status_code == 202
        livro_id = r.json()["id"]
        while httpx.get(f"{base}/api/livros/{livro_id}").json()["status"] == "processando":
            time.sleep(0.05)

        erros_console: list[str] = []
        erros_pagina: list[str] = []

        with sync_playwright() as p:
            browser = p.chromium.launch(
                executable_path=CHROMIUM,
                args=["--autoplay-policy=no-user-gesture-required"],
            )
            context = browser.new_context(viewport={"width": 1440, "height": 900}, accept_downloads=True)
            page = context.new_page()
            page.on("console", lambda m: erros_console.append(m.text) if m.type == "error" else None)
            page.on("pageerror", lambda e: erros_pagina.append(str(e)))

            page.goto(f"{base}/#/livro/{livro_id}", wait_until="networkidle")
            page.wait_for_selector("#btn-preparar-livro", timeout=10000)

            # Sem rolagem horizontal com painel aberto em 1440 e 390
            page.click("#btn-preparar-livro")
            page.wait_for_selector("#painel-preparar:not([hidden])", timeout=5000)
            assert _sem_rolagem_horizontal(page), "Rolagem horizontal com painel Preparar aberto (1440)"
            page.set_viewport_size({"width": 390, "height": 844})
            page.wait_for_timeout(150)
            assert _sem_rolagem_horizontal(page), "Rolagem horizontal com painel Preparar aberto (390)"
            page.set_viewport_size({"width": 1440, "height": 900})

            # Antes de preparar, baixar WAV está desabilitado
            assert page.locator("#btn-baixar-capitulo").is_disabled()
            assert "Faber" in page.locator("#preparar-voz").text_content()

            # Fecha com Esc e reabre via teclado (Enter no botão focado)
            page.keyboard.press("Escape")
            page.wait_for_selector("#painel-preparar[hidden]", state="attached", timeout=5000)
            page.keyboard.press("Enter")
            page.wait_for_selector("#painel-preparar:not([hidden])", timeout=5000)

            # Inicia preparo
            page.click("#btn-preparar-acao")
            page.wait_for_function(
                "() => document.getElementById('preparar-estado')?.textContent?.includes('Pronto para ouvir')",
                timeout=30000,
            )
            assert not page.locator("#btn-baixar-capitulo").is_disabled()
            assert not page.locator("#btn-apagar-audio").is_hidden()

            # Baixar capítulo (WAV) funciona e gera um WAV válido
            with page.expect_download(timeout=10000) as dl_info:
                page.click("#btn-baixar-capitulo")
            dl_path = tmp_path / "cap0.wav"
            dl_info.value.save_as(str(dl_path))
            assert dl_path.read_bytes()[:4] == b"RIFF"

            # Volta para a biblioteca e verifica o selo "Pronto para ouvir" em 1440 e 390
            page.click("#btn-fechar-preparar")
            page.click("#btn-voltar")
            page.wait_for_selector(".selo-preparo", timeout=10000)
            assert "Pronto para ouvir" in page.locator(".selo-preparo").first.text_content()
            assert _sem_rolagem_horizontal(page), "Rolagem horizontal na biblioteca com selo (1440)"
            page.set_viewport_size({"width": 390, "height": 844})
            page.wait_for_timeout(150)
            assert _sem_rolagem_horizontal(page), "Rolagem horizontal na biblioteca com selo (390)"
            page.set_viewport_size({"width": 1440, "height": 900})

            # Reabre leitor e testa "Apagar áudio" com confirmação
            page.click(".btn-hero-secundario")
            page.wait_for_selector("#tela-leitor:not([hidden])", timeout=10000)
            page.click("#btn-preparar-livro")
            page.wait_for_selector("#btn-apagar-audio:not([hidden])", timeout=5000)
            page.click("#btn-apagar-audio")
            page.wait_for_selector("#modal-apagar-audio[open]", timeout=5000)
            page.click("#btn-confirmar-apagar-audio")
            page.wait_for_function(
                "() => document.getElementById('preparar-estado')?.textContent?.includes('Ainda não preparado')",
                timeout=10000,
            )
            assert page.locator("#btn-baixar-capitulo").is_disabled()

            browser.close()

        assert not erros_console, f"Erros no console: {erros_console}"
        assert not erros_pagina, f"Erros na página: {erros_pagina}"
    finally:
        proc.terminate()
        try:
            proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            proc.kill()


def test_bloqueio_tocar_antes_de_pronto_e_troca_voz(tmp_path: Path):
    """Req 1 e 7: tocar desabilitado com motivo visível antes de pronto=true; troca de voz atualiza estado."""
    dir_dados = tmp_path / "dados"
    dir_dados.mkdir()
    porta = _porta_livre()
    base = f"http://127.0.0.1:{porta}"
    proc = _subir_servidor(dir_dados, porta)
    try:
        texto = "Capítulo 1\n\nSol claro. Dia bom."
        r = httpx.post(f"{base}/api/livros/texto", json={"titulo": "Bloqueio Play", "texto": texto})
        assert r.status_code == 202
        livro_id = r.json()["id"]
        while httpx.get(f"{base}/api/livros/{livro_id}").json()["status"] == "processando":
            time.sleep(0.05)

        erros_console: list[str] = []
        erros_pagina: list[str] = []
        pedidos_audio: list[str] = []

        with sync_playwright() as p:
            browser = p.chromium.launch(
                executable_path=CHROMIUM,
                args=["--autoplay-policy=no-user-gesture-required"],
            )
            page = browser.new_page(viewport={"width": 1440, "height": 900})
            page.on("console", lambda m: erros_console.append(m.text) if m.type == "error" else None)
            page.on("pageerror", lambda e: erros_pagina.append(str(e)))
            page.on("request", lambda q: pedidos_audio.append(q.url) if "/audio/" in q.url else None)

            page.goto(f"{base}/#/livro/{livro_id}", wait_until="networkidle")
            page.wait_for_selector("#btn-tocar-pausar", timeout=10000)

            # Botão de tocar desabilitado com motivo visível
            assert page.locator("#btn-tocar-pausar").is_disabled()
            motivo = page.locator("#tocador-motivo")
            assert not motivo.is_hidden()
            assert "Prepare o livro" in (motivo.text_content() or "")
            assert _sem_rolagem_horizontal(page), "Rolagem horizontal (1440)"

            # 390px: motivo continua visível e sem rolagem horizontal
            page.set_viewport_size({"width": 390, "height": 844})
            page.wait_for_timeout(150)
            assert not motivo.is_hidden()
            assert _sem_rolagem_horizontal(page), "Rolagem horizontal (390)"
            page.set_viewport_size({"width": 1440, "height": 900})

            # Espaço e clique em frase não pedem áudio
            page.click("#area-leitura")
            page.keyboard.press("Space")
            page.click('.frase[data-frase="0"]')
            page.wait_for_timeout(400)
            assert not pedidos_audio, f"Não deveria pedir áudio antes de pronto=true: {pedidos_audio}"

            # Prepara em piper:faber -> fica habilitado
            assert httpx.post(f"{base}/api/livros/{livro_id}/geracao", json={"voz": "piper:faber"}, timeout=10.0).status_code == 200
            limite = time.monotonic() + 30
            while time.monotonic() < limite:
                if httpx.get(f"{base}/api/livros/{livro_id}/geracao", params={"voz": "piper:faber"}, timeout=5.0).json()["pronto"]:
                    break
                time.sleep(0.1)

            page.click("#btn-preparar-livro")
            page.wait_for_function(
                "() => !document.getElementById('btn-tocar-pausar').disabled",
                timeout=10000,
            )
            assert page.locator("#tocador-motivo").is_hidden()

            # Troca para voz não preparada -> volta a ficar desabilitado com motivo
            page.select_option("#select-voz", "piper:cadu")
            page.wait_for_function(
                "() => document.getElementById('btn-tocar-pausar').disabled && !document.getElementById('tocador-motivo').hidden",
                timeout=10000,
            )
            assert "Ainda não preparado" in (page.locator("#preparar-estado").text_content() or "")

            browser.close()

        assert not erros_console, f"Erros no console: {erros_console}"
        assert not erros_pagina, f"Erros na página: {erros_pagina}"
    finally:
        proc.terminate()
        proc.wait(timeout=5)


def test_sem_ouvir_assim_mesmo_nem_reserva(tmp_path: Path):
    """Req 3: 'Ouvir assim mesmo' e chamadas à rota /reserva/ não existem mais."""
    dir_dados = tmp_path / "dados"
    dir_dados.mkdir()
    porta = _porta_livre()
    base = f"http://127.0.0.1:{porta}"
    proc = _subir_servidor(dir_dados, porta)
    try:
        texto = "Capítulo 1\n\nSol claro. Dia bom."
        r = httpx.post(f"{base}/api/livros/texto", json={"titulo": "Sem Reserva", "texto": texto})
        livro_id = r.json()["id"]
        while httpx.get(f"{base}/api/livros/{livro_id}").json()["status"] == "processando":
            time.sleep(0.05)

        pedidos_reserva: list[str] = []
        with sync_playwright() as p:
            browser = p.chromium.launch(executable_path=CHROMIUM)
            page = browser.new_page(viewport={"width": 1440, "height": 900})
            page.on("request", lambda q: pedidos_reserva.append(q.url) if "/reserva/" in q.url else None)

            page.goto(f"{base}/#/livro/{livro_id}", wait_until="networkidle")
            page.wait_for_selector("#tela-leitor:not([hidden])", timeout=10000)

            assert page.locator("#btn-ouvir-ja").count() == 0
            assert page.locator("#banner-espera").count() == 0
            assert "Ouvir assim mesmo" not in page.content()
            assert not pedidos_reserva, f"Chamou rota /reserva/: {pedidos_reserva}"

            browser.close()
    finally:
        proc.terminate()
        proc.wait(timeout=5)


def test_amostra_voz_antes_de_preparar(tmp_path: Path):
    """Req 4: botão de amostra usa /api/vozes/amostra antes de preparar o livro."""
    dir_dados = tmp_path / "dados"
    dir_dados.mkdir()
    porta = _porta_livre()
    base = f"http://127.0.0.1:{porta}"
    proc = _subir_servidor(dir_dados, porta)
    try:
        texto = "Capítulo 1\n\nSol claro."
        r = httpx.post(f"{base}/api/livros/texto", json={"titulo": "Amostra Voz", "texto": texto})
        livro_id = r.json()["id"]
        while httpx.get(f"{base}/api/livros/{livro_id}").json()["status"] == "processando":
            time.sleep(0.05)

        erros_console: list[str] = []
        erros_pagina: list[str] = []

        with sync_playwright() as p:
            browser = p.chromium.launch(
                executable_path=CHROMIUM,
                args=["--autoplay-policy=no-user-gesture-required"],
            )
            page = browser.new_page(viewport={"width": 1440, "height": 900})
            page.on("console", lambda m: erros_console.append(m.text) if m.type == "error" else None)
            page.on("pageerror", lambda e: erros_pagina.append(str(e)))

            page.goto(f"{base}/#/livro/{livro_id}", wait_until="networkidle")
            page.wait_for_selector("#btn-preparar-livro", timeout=10000)
            page.click("#btn-preparar-livro")
            page.wait_for_selector("#btn-amostra-voz", timeout=5000)

            assert _sem_rolagem_horizontal(page), "Rolagem horizontal com botão de amostra (1440)"
            page.set_viewport_size({"width": 390, "height": 844})
            page.wait_for_timeout(150)
            assert _sem_rolagem_horizontal(page), "Rolagem horizontal com botão de amostra (390)"
            page.set_viewport_size({"width": 1440, "height": 900})

            with page.expect_response(
                lambda resp: "/api/vozes/amostra" in resp.url and resp.status == 200,
                timeout=30000,
            ) as resp_info:
                page.click("#btn-amostra-voz")
            assert "audio/ogg" in (resp_info.value.headers.get("content-type") or "")
            assert page.locator("#preparar-amostra-erro").is_hidden()

            browser.close()

        assert not erros_console, f"Erros no console: {erros_console}"
        assert not erros_pagina, f"Erros na página: {erros_pagina}"
    finally:
        proc.terminate()
        proc.wait(timeout=5)


def test_409_aguarda_trecho_e_retoma_sem_pular(tmp_path: Path):
    """Req 5: 409 para sem erro no console, mostra 'Preparando este trecho' e retoma na mesma frase."""
    dir_dados = tmp_path / "dados"
    dir_dados.mkdir()
    porta = _porta_livre()
    base = f"http://127.0.0.1:{porta}"
    proc = _subir_servidor(dir_dados, porta)
    try:
        texto = "Capítulo 1\n\nPrimeira frase. Segunda frase. Terceira frase."
        r = httpx.post(f"{base}/api/livros/texto", json={"titulo": "Teste 409", "texto": texto})
        livro_id = r.json()["id"]
        while httpx.get(f"{base}/api/livros/{livro_id}").json()["status"] == "processando":
            time.sleep(0.05)

        assert httpx.post(f"{base}/api/livros/{livro_id}/geracao", json={"voz": "piper:faber"}, timeout=10.0).status_code == 200
        limite = time.monotonic() + 30
        while time.monotonic() < limite:
            if httpx.get(f"{base}/api/livros/{livro_id}/geracao", params={"voz": "piper:faber"}, timeout=5.0).json()["pronto"]:
                break
            time.sleep(0.1)

        erros_console: list[str] = []
        erros_pagina: list[str] = []

        with sync_playwright() as p:
            browser = p.chromium.launch(
                executable_path=CHROMIUM,
                args=["--autoplay-policy=no-user-gesture-required"],
            )
            page = browser.new_page(viewport={"width": 1440, "height": 900})
            page.on("console", lambda m: erros_console.append(m.text) if m.type == "error" else None)
            page.on("pageerror", lambda e: erros_pagina.append(str(e)))

            # Simula 409 na primeira tentativa de /audio/0/0 e status gerando por 1 consulta
            page.add_init_script("""
                const origFetch = window.fetch;
                window.__simula409 = true;
                window.__consultasGeracaoDurante409 = 0;
                window.fetch = async (url, opts) => {
                  const u = String(url);
                  if (window.__simula409 && u.includes('/audio/0/0')) {
                    window.__simula409 = false;
                    return new Response(JSON.stringify({ detail: 'Trecho em preparo.' }), {
                      status: 409,
                      headers: { 'Content-Type': 'application/json' },
                    });
                  }
                  if (u.includes('/geracao?') && window.__consultasGeracaoDurante409 === 0 && !window.__simula409) {
                    window.__consultasGeracaoDurante409 += 1;
                    return new Response(JSON.stringify({
                      estado: 'gerando', voz: 'piper:faber', modo: 'janela', pronto: false,
                      porcentagem: 42, prontas: 1, total: 3, bytes: 1024,
                      segundos_restantes: 5, mensagem: '', prontas_por_capitulo: [1],
                    }), { status: 200, headers: { 'Content-Type': 'application/json' } });
                  }
                  return origFetch(url, opts);
                };
            """)

            page.goto(f"{base}/#/livro/{livro_id}", wait_until="networkidle")
            page.wait_for_function(
                "() => !document.getElementById('btn-tocar-pausar').disabled",
                timeout=10000,
            )

            # Toca frase 0 -> recebe 409 -> para sem erro no console e mostra "Preparando este trecho"
            page.click('.frase[data-frase="0"]')
            page.wait_for_selector("#banner-trecho:not([hidden])", timeout=5000)
            texto_trecho = (page.locator("#texto-trecho").text_content() or "").lower()
            assert "preparando este trecho" in texto_trecho
            assert page.locator("#banner-status-leitor").is_hidden()

            # Acompanha o estado e retoma automaticamente na mesma frase (0) quando pronto
            _esperar_estado(
                page,
                "s.tocando && s.capitulo === 0 && s.audioFrase === 0",
                timeout_s=15.0,
            )
            assert page.locator("#banner-trecho").is_hidden()

            browser.close()

        assert not erros_console, f"Erros no console: {erros_console}"
        assert not erros_pagina, f"Erros na página: {erros_pagina}"
    finally:
        proc.terminate()
        proc.wait(timeout=5)


def test_409_persistente_nao_vira_laco(tmp_path: Path):
    """Com o livro "pronto" e o trecho sempre em 409, a tela insiste devagar, sem laço de pedidos."""
    dir_dados = tmp_path / "dados"
    dir_dados.mkdir()
    porta = _porta_livre()
    base = f"http://127.0.0.1:{porta}"
    proc = _subir_servidor(dir_dados, porta)
    try:
        texto = "Capítulo 1\n\nPrimeira frase. Segunda frase."
        r = httpx.post(f"{base}/api/livros/texto", json={"titulo": "Teste laço", "texto": texto})
        livro_id = r.json()["id"]
        while httpx.get(f"{base}/api/livros/{livro_id}").json()["status"] == "processando":
            time.sleep(0.05)
        httpx.post(f"{base}/api/livros/{livro_id}/geracao", json={"voz": "piper:faber"}, timeout=10.0)
        limite = time.monotonic() + 30
        while time.monotonic() < limite:
            if httpx.get(f"{base}/api/livros/{livro_id}/geracao", params={"voz": "piper:faber"}, timeout=5.0).json()["pronto"]:
                break
            time.sleep(0.1)

        with sync_playwright() as p:
            browser = p.chromium.launch(executable_path=CHROMIUM)
            page = browser.new_page()
            pedidos: list[str] = []

            def responder_409(rota):
                pedidos.append(rota.request.url)
                rota.fulfill(status=409, content_type="application/json", body='{"detail":"Trecho em preparo."}')

            page.route("**/audio/0/0*", responder_409)
            page.goto(f"{base}/#/livro/{livro_id}", wait_until="networkidle")
            page.wait_for_function("() => !document.getElementById('btn-tocar-pausar').disabled", timeout=10000)
            page.click('.frase[data-frase="0"]')
            page.wait_for_selector("#banner-trecho:not([hidden])", timeout=5000)
            page.wait_for_timeout(5000)
            browser.close()

        assert 2 <= len(pedidos) <= 5, f"{len(pedidos)} pedidos de áudio em 5 s"
    finally:
        proc.terminate()
        proc.wait(timeout=5)


def test_janela_real_salto_e_leitura_continua(tmp_path: Path, monkeypatch):
    """Sem 409 injetado: livro maior que o limite, salto para longe e leitura contínua além da primeira janela."""
    for nome, valor in {
        "NARRADOR_JANELA_LIMITE_BYTES": "90000",
        "NARRADOR_JANELA_TETO_BYTES": "135000",
        "NARRADOR_JANELA_MINIMO_SEG": "1",
        "NARRADOR_SALTO_CONFIRMACAO_SEG": "3",
        "NARRADOR_BLOCO_ALVO_SEG": "1",
    }.items():
        monkeypatch.setenv(nome, valor)
    dir_dados = tmp_path / "dados"
    dir_dados.mkdir()
    porta = _porta_livre()
    base = f"http://127.0.0.1:{porta}"
    proc = _subir_servidor(dir_dados, porta)
    try:
        texto = "\n\n".join(
            f"Capítulo {c}\n\nO viajante número {c} atravessou a ponte antiga. "
            f"Depois ele descansou perto do rio {c}. A noite {c} chegou sem pressa."
            for c in range(1, 11)
        )
        r = httpx.post(f"{base}/api/livros/texto", json={"titulo": "Janela real", "texto": texto})
        livro_id = r.json()["id"]
        while httpx.get(f"{base}/api/livros/{livro_id}").json()["status"] == "processando":
            time.sleep(0.05)
        total_caps = len(httpx.get(f"{base}/api/livros/{livro_id}").json()["capitulos"])
        assert total_caps >= 8

        def status():
            return httpx.get(f"{base}/api/livros/{livro_id}/geracao", params={"voz": "piper:faber"}, timeout=5.0).json()

        httpx.post(f"{base}/api/livros/{livro_id}/geracao", json={"voz": "piper:faber"}, timeout=10.0)
        limite = time.monotonic() + 60
        while time.monotonic() < limite and not status()["pronto"]:
            time.sleep(0.2)
        inicial = status()
        assert inicial["modo"] == "janela" and inicial["pronto"]
        assert inicial["prontas_por_capitulo"][-1] == 0

        with sync_playwright() as p:
            browser = p.chromium.launch(executable_path=CHROMIUM, args=["--autoplay-policy=no-user-gesture-required"])
            page = browser.new_page(viewport={"width": 1440, "height": 900})
            erros: list[str] = []
            page.on("pageerror", lambda e: erros.append(str(e)))
            page.goto(f"{base}/#/livro/{livro_id}", wait_until="networkidle")
            page.wait_for_function("() => !document.getElementById('btn-tocar-pausar').disabled", timeout=10000)

            # Salto para um capítulo ainda não gerado: a tela espera e toca a frase pedida.
            alvo = total_caps - 3
            for _ in range(alvo):
                page.click("#btn-cap-proximo")
                page.wait_for_timeout(150)
            _esperar_estado(page, f"s.capitulo === {alvo}", timeout_s=10.0)
            page.wait_for_function("() => !document.getElementById('btn-tocar-pausar').disabled", timeout=30000)
            page.click('.frase[data-frase="0"]')
            _esperar_estado(page, f"s.tocando && s.capitulo === {alvo} && s.audioFrase === 0", timeout_s=45.0)

            # Volta ao começo e ouve sem parar até além da primeira janela.
            for _ in range(alvo):
                page.click("#btn-cap-anterior")
                page.wait_for_timeout(150)
            page.wait_for_function("() => !document.getElementById('btn-tocar-pausar').disabled", timeout=30000)
            page.click('.frase[data-frase="0"]')
            _esperar_estado(page, "s.tocando && s.capitulo === 0", timeout_s=45.0)
            _esperar_estado(page, "s.tocando && s.capitulo >= 6", timeout_s=120.0)
            page.wait_for_timeout(1500)
            final = status()
            browser.close()

        assert final["prontas_por_capitulo"][0] == 0, final["prontas_por_capitulo"]
        assert not erros, erros
    finally:
        proc.terminate()
        proc.wait(timeout=5)


def test_frases_curtas_seguidas_ainda_enviam_progresso(tmp_path: Path):
    """Frases de menos de 1 s não podem adiar para sempre o PUT /progresso."""
    dir_dados = tmp_path / "dados"
    dir_dados.mkdir()
    porta = _porta_livre()
    base = f"http://127.0.0.1:{porta}"
    proc = _subir_servidor(dir_dados, porta)
    try:
        texto = "Capítulo 1\n\n" + " ".join(["Sim.", "Não."] * 20)
        r = httpx.post(f"{base}/api/livros/texto", json={"titulo": "Curtas", "texto": texto})
        livro_id = r.json()["id"]
        while httpx.get(f"{base}/api/livros/{livro_id}").json()["status"] == "processando":
            time.sleep(0.05)
        httpx.post(f"{base}/api/livros/{livro_id}/geracao", json={"voz": "piper:faber"}, timeout=10.0)
        limite = time.monotonic() + 40
        while time.monotonic() < limite:
            if httpx.get(f"{base}/api/livros/{livro_id}/geracao", params={"voz": "piper:faber"}, timeout=5.0).json()["pronto"]:
                break
            time.sleep(0.1)

        with sync_playwright() as p:
            browser = p.chromium.launch(executable_path=CHROMIUM, args=["--autoplay-policy=no-user-gesture-required"])
            page = browser.new_page()
            envios: list[float] = []
            page.on("request", lambda q: envios.append(time.monotonic()) if q.method == "PUT" and "/progresso" in q.url else None)
            page.goto(f"{base}/#/livro/{livro_id}", wait_until="networkidle")
            page.wait_for_function("() => !document.getElementById('btn-tocar-pausar').disabled", timeout=10000)
            page.evaluate("() => { const o = HTMLMediaElement.prototype.play; HTMLMediaElement.prototype.play = function () { this.playbackRate = 2; return o.call(this); }; }")
            page.click('.frase[data-frase="0"]')
            _esperar_estado(page, "s.tocando && s.frase >= 14", timeout_s=40.0)
            durante = len(envios)
            browser.close()

        assert durante >= 3, f"{durante} envios de progresso durante 14 frases curtas"
    finally:
        proc.terminate()
        proc.wait(timeout=5)
