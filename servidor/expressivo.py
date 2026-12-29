"""Fila da voz com emoção.

O modelo vive em outro processo, só no processador, e leva cerca de três segundos por segundo
de áudio. Por isso esta fila adianta as próximas frases do livro, sempre a partir do ponto em
que a leitura está, e aceita o livro inteiro como trabalho de fundo.
"""

from __future__ import annotations

import json
import os
import subprocess
import sys
import threading
import time
from concurrent.futures import Future
from dataclasses import dataclass, field
from pathlib import Path

import soundfile as sf

from .config import DIR_EMOCAO, DIR_EXPRESSIVO

LOTE = 4  # juntas, cada frase custa menos
RITMO_INICIAL = 1.7  # segundos de trabalho por segundo de áudio, até medir nesta máquina
ADIANTAR = 12  # frases preparadas à frente da leitura
OCIOSO_SEG = 600  # sem pedidos por esse tempo, devolve a memória
PRIMEIRO_LOTE = 1

Posicao = tuple[int, int]


ARQUIVOS = ("fala.onnx", "codificador.onnx", "espectro.onnx", "onda.onnx", "tabelas.npz", "vocabulario.json")


def disponivel(voz: str) -> bool:
    return all((DIR_EMOCAO / a).exists() for a in (*ARQUIVOS, f"vozes/{voz}.npz"))


class Descartado(Exception):
    """A leitura foi para outro ponto antes de esta frase ser gerada."""


class MotorIndisponivel(RuntimeError):
    """O modelo não abre: insistir com as próximas frases não adianta."""


@dataclass
class Item:
    caminho: Path
    contexto: tuple[str, str]  # (livro, voz)
    posicao: Posicao
    texto: str
    voz: str
    emocao: float
    pausa: float
    fundo: bool = False  # geração do livro inteiro: só anda quando ninguém está esperando
    cancelado: bool = False
    futuro: Future = field(default_factory=Future)


class FilaExpressiva:
    def __init__(self, comando: list[str] | None = None) -> None:
        self._comando = comando or [
            sys.executable, str(DIR_EXPRESSIVO / "servico.py"),
        ]
        self._cond = threading.Condition()
        self._fila: dict[Path, Item] = {}
        self._gerando: dict[Path, Item] = {}
        self._proc: subprocess.Popen | None = None
        self._fio: threading.Thread | None = None
        self._fechada = False
        self._embalado = False
        self._tempo, self._audio = RITMO_INICIAL * 30, 30.0

    @property
    def ritmo(self) -> float:
        return self._tempo / self._audio

    def _medir(self, gasto: float, caminhos: list[Path]) -> None:
        try:
            durou = sum(sf.info(str(c)).duration for c in caminhos)
        except (OSError, RuntimeError):
            return
        if durou > 0:  # o passado pesa cada vez menos
            self._tempo, self._audio = self._tempo * 0.9 + gasto, self._audio * 0.9 + durou

    def pedir(self, itens: list[Item], urgente: bool, fundo: bool = False) -> Future:
        """Enfileira `itens` (o primeiro é o pedido, os demais são adiantamento).

        Pedido de `fundo` nunca passa à frente da leitura nem é descartado quando ela muda de lugar.
        """
        alvo = itens[0]
        with self._cond:
            if self._fechada:
                raise Descartado("O Narrador está fechando.")
            if urgente:
                manter = {i.caminho for i in itens}
                for c in [c for c, i in self._fila.items() if c not in manter and not i.fundo]:
                    self._fila.pop(c).futuro.set_exception(Descartado("A leitura mudou de lugar."))
                if alvo.caminho not in self._gerando:
                    self._embalado = False
            futuro = None
            for item in itens:
                atual = self._gerando.get(item.caminho) or self._fila.get(item.caminho)
                if atual is not None and atual.cancelado:
                    atual = None
                if atual is None and not (item is not alvo and item.caminho.exists()):
                    item.fundo = fundo
                    self._fila[item.caminho] = atual = item
                elif atual is not None and not fundo:
                    atual.fundo = False
                    atual.posicao = item.posicao
                if item is alvo:
                    futuro = atual.futuro
            if self._fio is None:
                self._fio = threading.Thread(target=self._trabalhar, daemon=True, name="narrador_emocao")
                self._fio.start()
            self._cond.notify_all()
        return futuro

    def esquecer(self, livro_id: str, voz_id: str | None = None) -> None:
        """Áudio excluído: solta quem espera na hora e nada dele é gravado depois."""
        def e_dele(i: Item) -> bool:
            return i.contexto[0] == livro_id and voz_id in (None, i.contexto[1])

        with self._cond:
            soltos = [self._fila.pop(c) for c in [c for c, i in self._fila.items() if e_dele(i)]]
            for item in self._gerando.values():
                if e_dele(item) and not item.cancelado:
                    item.cancelado = True
                    soltos.append(item)
            for item in soltos:
                item.futuro.set_exception(Descartado("Áudio excluído."))

    def descartar_fundo(self, livro_id: str, voz_id: str) -> None:
        """Preparo pausado: tira da fila o que ainda não começou."""
        with self._cond:
            for c in [c for c, i in self._fila.items() if i.fundo and i.contexto == (livro_id, voz_id)]:
                self._fila.pop(c).futuro.set_exception(Descartado("Preparo pausado."))

    def fechar(self) -> None:
        with self._cond:
            self._fechada = True
            for item in self._fila.values():
                item.futuro.set_exception(Descartado("O Narrador está fechando."))
            self._fila.clear()
            self._cond.notify_all()
        self._encerrar_processo()

    # --- fio de trabalho ---

    def _trabalhar(self) -> None:
        while True:
            with self._cond:
                while not self._fila and not self._fechada:
                    self._embalado = False
                    if not self._cond.wait(timeout=OCIOSO_SEG) and not self._fila:
                        self._encerrar_processo()
                if self._fechada:
                    return
                # O trabalho de fundo já chega na ordem certa, que pode dar a volta no livro.
                ordem = sorted(self._fila.values(), key=lambda i: (i.fundo, (0, 0) if i.fundo else i.posicao))
                # O primeiro lote é menor para a leitura começar antes.
                lote = [i for i in ordem if i.fundo == ordem[0].fundo]  # quem espera não divide o lote
                lote = lote[: LOTE if self._embalado else PRIMEIRO_LOTE]
                for item in lote:
                    self._gerando[item.caminho] = self._fila.pop(item.caminho)
                self._embalado = True
            try:
                self._gerar(lote)
            except Exception as exc:  # noqa: BLE001
                self._encerrar_processo()
                for item in lote:
                    self._concluir(item, exc)

    def _concluir(self, item: Item, erro: Exception | None) -> None:
        with self._cond:
            if self._gerando.get(item.caminho) is item:
                self._gerando.pop(item.caminho)
            if item.cancelado or item.futuro.done():
                return
            if erro is None:
                item.futuro.set_result(item.caminho)
            else:
                item.futuro.set_exception(erro)

    def _gerar(self, lote: list[Item]) -> None:
        """Gera o lote, liberando cada frase assim que o processo avisa que ela ficou pronta."""
        proc = self._garantir_processo()
        pedidos, tmps = [], []
        for item in lote:
            item.caminho.parent.mkdir(parents=True, exist_ok=True)
            tmp = item.caminho.with_name(f".{item.caminho.name}.{os.getpid()}.emo.tmp")
            tmps.append(tmp)
            pedidos.append({"texto": item.texto, "voz": item.voz, "emocao": item.emocao,
                            "pausa": item.pausa, "destino": str(tmp)})
        try:
            proc.stdin.write(json.dumps({"itens": pedidos}, ensure_ascii=False) + "\n")
            proc.stdin.flush()
            inicio, feitas = time.monotonic(), []
            for _ in lote:
                r = self._ler(proc)
                item, tmp = lote[r["i"]], tmps[r["i"]]
                with self._cond:
                    if r["ok"] and not item.cancelado:
                        os.replace(tmp, item.caminho)
                        feitas.append(item.caminho)
                self._limpar(item, tmp)  # antes de a frase sair de "gerando"
                self._concluir(item, None if r["ok"] else RuntimeError(r["erro"]))
            self._medir(time.monotonic() - inicio, feitas)
        finally:
            for item, tmp in zip(lote, tmps):
                self._limpar(item, tmp)

    @staticmethod
    def _limpar(item: Item, tmp: Path) -> None:
        tmp.unlink(missing_ok=True)
        if item.cancelado:
            for pasta in (item.caminho.parent, item.caminho.parent.parent):
                try:
                    pasta.rmdir()  # só remove se estiver vazia
                except OSError:
                    break

    @staticmethod
    def _ler(proc: subprocess.Popen) -> dict:
        linha = proc.stdout.readline()
        if not linha:
            raise RuntimeError("A voz com emoção parou de responder. Tente de novo ou escolha outra voz.")
        return json.loads(linha)

    def _garantir_processo(self) -> subprocess.Popen:
        if self._proc is not None and self._proc.poll() is None:
            return self._proc
        self._proc = subprocess.Popen(
            self._comando, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL, text=True, encoding="utf-8",
        )
        inicio = self._ler(self._proc)
        if not inicio.get("pronto"):
            raise MotorIndisponivel(
                f"Não consegui abrir a voz com emoção. Escolha outra voz. ({inicio.get('erro', '')[:200]})"
            )
        return self._proc

    def _encerrar_processo(self) -> None:
        proc, self._proc = self._proc, None
        if proc is None:
            return
        proc.terminate()
        try:
            proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait()

