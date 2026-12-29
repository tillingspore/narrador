"""Voz com emoção no processador, sem PyTorch.

É o Chatterbox pt-BR (Resemble AI, MIT) convertido para ONNX e comprimido. São três etapas:
um modelo de linguagem escreve a fala em símbolos (25 por segundo), um decodificador os
transforma em espectro e um vocoder produz a onda. O sorteio, o acompanhamento do texto e a
correção de falhas ficam aqui, em numpy.
"""

from __future__ import annotations

import json
import os
import re
from dataclasses import dataclass
from pathlib import Path
from unicodedata import normalize

import numpy as np
import onnxruntime as ort

TAXA = 24000
TOKENS_POR_SEGUNDO = 25
MAX_TRECHO = 180  # frases maiores são divididas em pausas naturais
PASSOS_DECODIFICADOR = 2  # decodificador destilado: 1 ou 2 bastam
LOTE_MAXIMO = 4
AJUSTES = {"suspense": (0.6, 0.7)}  # (guia, temperatura): mais fiel ao texto, menos solta

CAMADAS = 30
INICIO_TEXTO, FIM_TEXTO = 255, 0
INICIO_FALA, FIM_FALA, FALA_VALIDA = 6561, 6562, 6561


def dividir_trecho(texto: str, limite: int = MAX_TRECHO) -> list[str]:
    """Divide uma frase longa em vírgulas e afins, sem perder nenhuma palavra."""
    texto = texto.strip()
    if len(texto) <= limite:
        return [texto]
    meio = len(texto) / 2
    cortes = [m.end() for m in re.finditer(r"[;:,—–](?=\s)", texto)] or [
        m.start() for m in re.finditer(r"\s", texto)
    ]
    cortes = [c for c in cortes if 0 < c < len(texto)]
    if not cortes:
        return [texto]
    corte = min(cortes, key=lambda c: abs(c - meio))
    return dividir_trecho(texto[:corte], limite) + dividir_trecho(texto[corte:], limite)


def normalizar(texto: str) -> str:
    """Pontuação como o modelo viu no treino."""
    texto = re.sub(r"R\$\s*(\d[\d.]*(?:,\d+)?)", r"\1 reais", texto)
    texto = " ".join(texto.split())
    texto = texto[:1].upper() + texto[1:]
    for de, para in (("...", ", "), ("…", ", "), (":", ","), (" - ", ", "), (";", ", "), ("—", "-"),
                     ("–", "-"), (" ,", ","), ("“", '"'), ("”", '"'), ("‘", "'"), ("’", "'")):
        texto = texto.replace(de, para)
    texto = texto.rstrip(" ")
    return texto if texto.endswith((".", "!", "?", "-", ",")) else texto + "."


class Vocabulario:
    """BPE do arquivo grapheme_mtl_merged_expanded_v1.json."""

    def __init__(self, arquivo: Path) -> None:
        dados = json.loads(arquivo.read_text(encoding="utf-8"))
        self.ids: dict[str, int] = dados["model"]["vocab"]
        self.ordem = {tuple(m.split(" ") if isinstance(m, str) else m): i
                      for i, m in enumerate(dados["model"]["merges"])}
        especiais = {t["content"]: t["id"] for t in dados["added_tokens"]}
        self.ids = {**self.ids, **especiais}
        self.desconhecido = self.ids["[UNK]"]
        self.especiais = re.compile("(" + "|".join(
            re.escape(e) for e in sorted(especiais, key=len, reverse=True)) + ")")
        self._especiais = especiais

    def _palavra(self, palavra: str) -> list[int]:
        partes = list(palavra)
        while len(partes) > 1:
            pares = [(self.ordem.get((a, b), 1 << 30), i) for i, (a, b) in enumerate(zip(partes, partes[1:]))]
            melhor, i = min(pares)
            if melhor == 1 << 30:
                break
            partes[i: i + 2] = [partes[i] + partes[i + 1]]
        return [self.ids.get(p, self.desconhecido) for p in partes]

    def codificar(self, texto: str) -> list[int]:
        texto = "[pt]" + normalize("NFKD", texto.lower())
        saida: list[int] = []
        for parte in self.especiais.split(texto.replace(" ", "[SPACE]")):
            if parte in self._especiais:
                saida.append(self._especiais[parte])
            else:
                for palavra in re.findall(r"\w+|[^\w\s]+", parte):
                    saida += self._palavra(palavra)
        return saida


class _Alinhamento:
    """Acompanha em que ponto do texto a fala está, para barrar sobras e repetições."""

    def __init__(self, n_texto: int) -> None:
        self.s = n_texto
        self.posicao = 0
        self.passo = 0
        self.completo = False
        self.cauda = np.zeros(3)
        self.volta = 0.0

    def observar(self, linha: np.ndarray) -> tuple[bool, bool]:
        """Devolve (impedir_fim, forcar_fim)."""
        linha = linha.copy()
        linha[self.passo + 1:] = 0
        self.passo += 1
        atual = int(linha.argmax())
        if -4 < atual - self.posicao < 7:
            self.posicao = atual
        if self.completo or self.posicao >= self.s - 3:
            self.completo = True
            self.cauda += linha[-3:]
            if self.s > 5:
                self.volta += float(linha[:-5].max())
        forcar = self.completo and (self.cauda.max() >= 5 or self.volta > 5)
        return (atual < self.s - 3 and self.s > 5), forcar


@dataclass
class Fala:
    texto: str
    voz: str
    emocao: float = 0.6
    guia: float = 0.4
    temperatura: float = 0.8
    semente: int = 7


class Motor:
    def __init__(self, dir_modelos: Path, fios: int | None = None) -> None:
        m = Path(dir_modelos)
        opcoes = ort.SessionOptions()
        opcoes.intra_op_num_threads = fios or max(1, (os.cpu_count() or 2) // 2)
        opcoes.inter_op_num_threads = 1
        self._opcoes = opcoes
        self.dir = m
        self.t3 = self._sessao("fala.onnx")
        self.enc = self._sessao("codificador.onnx")
        self.est = self._sessao("espectro.onnx")
        self.voc = self._sessao("onda.onnx")
        self.vocab = Vocabulario(m / "vocabulario.json")
        with np.load(m / "tabelas.npz") as t:
            self.emb = {k: t[k].astype(np.float32) for k in t.files}
        self.vozes: dict[str, dict[str, np.ndarray]] = {}
        for arq in (m / "vozes").glob("*.npz"):
            with np.load(arq) as v:
                self.vozes[arq.stem] = {
                    k: v[k].astype(np.float32) if v[k].dtype == np.float16 else v[k] for k in v.files
                }
        self._saidas = [s.name for s in self.t3.get_outputs()]
        self._entradas_kv = [f"p_{k}{i}" for i in range(CAMADAS) for k in "kv"]

    def _sessao(self, nome: str) -> ort.InferenceSession:
        return ort.InferenceSession(str(self.dir / nome), self._opcoes, providers=["CPUExecutionProvider"])

    # --- fala em símbolos ---

    def _entrada(self, f: Fala) -> tuple[np.ndarray, int, int]:
        ids = [INICIO_TEXTO, *self.vocab.codificar(normalizar(f.texto)), FIM_TEXTO]
        voz = self.vozes[f.voz]
        cond = voz["base"] + f.emocao * voz["emocao"]
        pos = self.emb["pos_texto"][: len(ids)]
        inicio = (self.emb["fala"][INICIO_FALA] + self.emb["pos_fala"][0])[None]
        com = np.concatenate([cond, self.emb["texto"][ids] + pos, inicio, inicio])
        sem = np.concatenate([cond, pos, inicio, inicio])  # sem o texto, para a guia
        return np.stack([com, sem]), len(cond), len(ids)

    def _passo(self, emb: np.ndarray, kv: list | None, vazios: np.ndarray) -> tuple[np.ndarray, np.ndarray, list]:
        b, n = emb.shape[:2]
        if kv is None:
            kv = [ort.OrtValue.ortvalue_from_numpy(np.zeros((b, 16, 0, 64), np.float32))] * (2 * CAMADAS)
        antes = kv[0].shape()[2]
        col = np.arange(antes + n)
        visivel = np.broadcast_to(col[None, None] >= vazios[:, None, None], (b, n, antes + n))
        if n > 1:
            visivel = (visivel & (col[None, None] <= col[antes:][None, :, None])) | np.eye(n, dtype=bool)[None]
        masc = np.where(visivel, np.float32(0), np.float32(-1e30))[:, None]
        pos = np.maximum(col[antes:][None] - vazios[:, None], 0)
        ov = ort.OrtValue.ortvalue_from_numpy
        ent = {"emb": ov(emb.astype(np.float32)), "pos": ov(pos.astype(np.int64)), "masc": ov(masc)}
        ent.update(zip(self._entradas_kv, kv))
        s = self.t3.run_with_ort_values(self._saidas, ent)
        return s[0].numpy(), s[1].numpy(), s[2:]

    def gerar_tokens(self, falas: list[Fala]) -> list[tuple[np.ndarray, bool]]:
        """Gera várias falas ao mesmo tempo. Devolve (tokens, terminou_bem) de cada uma."""
        # Sem guia cada fala ocupa uma linha do lote em vez de duas, quase o dobro de velocidade.
        linhas_por_fala = 2 if any(f.guia for f in falas) else 1
        n = linhas_por_fala
        entradas = [self._entrada(f) for f in falas]
        entradas = [(e[:n], nc, nt) for e, nc, nt in entradas]
        maior = max(e.shape[1] for e, _, _ in entradas)
        emb = np.concatenate([np.pad(e, ((0, 0), (maior - e.shape[1], 0), (0, 0))) for e, _, _ in entradas])
        vazios = np.repeat([maior - e.shape[1] for e, _, _ in entradas], n)
        inicio = [maior - e.shape[1] + nc for e, nc, _ in entradas]
        n_txt = [n for _, _, n in entradas]
        alinha = [_Alinhamento(n) for n in n_txt]
        sorteio = [np.random.default_rng(f.semente) for f in falas]
        limite = [min(1000, 50 + int(3.2 * len(f.texto))) for f in falas]
        ditos: list[list[int]] = [[] for _ in falas]
        vistos = np.zeros((len(falas), self.emb["fala"].shape[0]), bool)
        vistos[:, INICIO_FALA] = True
        bem = [False] * len(falas)
        vivos = list(range(len(falas)))
        guia = np.array([[f.guia] for f in falas], np.float32)
        kv = None
        for passo in range(max(limite)):
            bruto, linhas, kv = self._passo(emb, kv, vazios)
            logits = bruto if n == 1 else bruto[0::2] + guia[vivos] * (bruto[0::2] - bruto[1::2])
            seguem, tokens = [], []
            for k, v in enumerate(vivos):
                impedir, forcar = alinha[v].observar(linhas[n * k, inicio[v]: inicio[v] + n_txt[v]])
                if forcar or passo >= limite[v] or (len(ditos[v]) >= 6 and len(set(ditos[v][-6:])) == 1):
                    bem[v] = alinha[v].completo and passo < limite[v]
                    continue
                lg = logits[k].astype(np.float64)
                if impedir:
                    lg[FIM_FALA] = -2.0**15
                lg = np.where(vistos[v], np.where(lg > 0, lg / 2.0, lg * 2.0), lg) / falas[v].temperatura
                probs = np.exp(lg - lg.max())
                probs[probs < 0.05] = 0
                t = int(sorteio[v].choice(len(probs), p=probs / probs.sum()))
                if t == FIM_FALA:
                    bem[v] = True
                    continue
                ditos[v].append(t)
                vistos[v, t] = True
                seguem.append(k)
                tokens.append(t)
            if not seguem:
                break
            if len(seguem) < len(vivos):
                idx = [n * k + j for k in seguem for j in range(n)]
                kv = [ort.OrtValue.ortvalue_from_numpy(x.numpy()[idx]) for x in kv]
                vazios = vazios[idx]
                vivos = [vivos[k] for k in seguem]
            novo = self.emb["fala"][tokens] + self.emb["pos_fala"][passo + 1]
            emb = np.repeat(novo[:, None], n, axis=0)
        return [(np.array([x for x in d if x < FALA_VALIDA], np.int64), b) for d, b in zip(ditos, bem)]

    # --- símbolos em onda ---

    def _onda(self, tokens: np.ndarray, nome_voz: str) -> np.ndarray:
        voz = self.vozes[nome_voz]
        mu, spk = self.enc.run(None, {"tokens": np.concatenate([voz["s3_tokens"], tokens[None]], 1),
                                      "voz": voz["s3_voz"]})
        ref = voz["s3_mel"].shape[1]
        cond = np.zeros_like(mu)
        cond[:, :, :ref] = voz["s3_mel"].transpose(0, 2, 1)
        x = np.random.default_rng(7).standard_normal(mu.shape, np.float32)
        tempos = np.linspace(0, 1, PASSOS_DECODIFICADOR + 1, dtype=np.float32)
        for t, r in zip(tempos[:-1], tempos[1:]):
            x = x + (r - t) * self.est.run(None, {"x": x, "mu": mu, "t": np.array([t]), "r": np.array([r]),
                                                  "spks": spk, "cond": cond})[0]
        espectro = self.voc.run(None, {"mel": x[:, :, ref:]})[0][0]
        onda = _istft(espectro[:9] + 1j * espectro[9:])
        # O começo pode trazer um resto da voz de referência.
        n = TAXA // 50
        onda[:n] = 0
        onda[n: 2 * n] *= (np.cos(np.linspace(np.pi, 0, n)) + 1) / 2
        return _aparar_fim(np.clip(onda, -0.99, 0.99))

    def falar_lote(self, pedidos: list[dict], pronto=None) -> list[np.ndarray]:
        """Cada pedido tem texto, voz e emocao. `pronto(n, onda)` é chamado assim que o pedido n termina."""
        falas: list[Fala] = []
        dono: list[int] = []
        for n, p in enumerate(pedidos):
            for trecho in dividir_trecho(p["texto"]):
                falas.append(Fala(trecho, p["voz"], p["emocao"], *AJUSTES.get(p["voz"], (0.4, 0.8))))
                dono.append(n)
        melhor: list[np.ndarray | None] = [None] * len(falas)
        ondas: list[np.ndarray | None] = [None] * len(falas)
        saida: list[np.ndarray | None] = [None] * len(pedidos)
        pendentes = list(range(len(falas)))
        for tentativa in range(3):
            refazer = []
            for i in range(0, len(pendentes), LOTE_MAXIMO):
                grupo = pendentes[i: i + LOTE_MAXIMO]
                for f, (tokens, ok) in zip(grupo, self.gerar_tokens([falas[g] for g in grupo])):
                    # Rápido demais para o tamanho do texto: engoliu palavras.
                    ok = ok and len(tokens) > 3 and len(tokens) / TOKENS_POR_SEGUNDO >= len(falas[f].texto) / 32
                    if len(tokens) > 3 and (melhor[f] is None or ok):
                        melhor[f] = tokens
                    if not ok and tentativa < 2:
                        refazer.append(f)
                        falas[f].semente += 1
                        falas[f].emocao = max(0.4, falas[f].emocao - 0.15)
                        continue
                    if melhor[f] is None:
                        raise RuntimeError("O modelo não conseguiu falar este trecho.")
                    ondas[f] = self._onda(melhor[f], falas[f].voz)
                    self._juntar(dono[f], dono, ondas, saida, pronto)
            pendentes = refazer
            if not pendentes:
                break
        return saida

    @staticmethod
    def _juntar(n: int, dono: list[int], ondas: list, saida: list, pronto) -> None:
        """Monta o pedido n quando todos os seus trechos já têm onda."""
        partes = [o for o, d in zip(ondas, dono) if d == n]
        if any(o is None for o in partes):
            return
        pausa = np.zeros(int(0.12 * TAXA), np.float32)
        audio = np.concatenate([x for o in partes for x in (o, pausa)][:-1])
        pico = float(np.abs(audio).max())
        saida[n] = audio * (0.97 / pico) if pico > 0.97 else audio
        if pronto:
            pronto(n, saida[n])


def _istft(espectro: np.ndarray, n: int = 16, salto: int = 4) -> np.ndarray:
    janela = (0.5 - 0.5 * np.cos(2 * np.pi * np.arange(n) / n)).astype(np.float32)
    quadros = np.fft.irfft(espectro, n, axis=0).astype(np.float32) * janela[:, None]
    q = quadros.shape[1]
    onda = np.zeros(n + salto * (q - 1), np.float32)
    peso = np.zeros_like(onda)
    for i in range(n):  # soma por posição dentro do quadro, sem laço por quadro
        onda[i: i + salto * q: salto][:q] += quadros[i]
        peso[i: i + salto * q: salto][:q] += janela[i] ** 2
    return (onda / np.maximum(peso, 1e-8))[n // 2: -(n // 2)]


def _aparar_fim(onda: np.ndarray, folga: float = 0.08) -> np.ndarray:
    """Tira o silêncio do fim (45 dB abaixo do pico), para a pausa ser controlada."""
    bloco = 512
    n = len(onda) // bloco
    if n < 2:
        return onda
    rms = np.sqrt((onda[: n * bloco].reshape(n, bloco) ** 2).mean(1))
    fortes = np.nonzero(rms > rms.max() * 10 ** (-45 / 20))[0]
    return onda[: min(len(onda), (int(fortes[-1]) + 1) * bloco + int(folga * TAXA))]
