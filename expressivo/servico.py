"""Processo da voz com emoção. Lê um pedido JSON por linha e responde na mesma ordem.

Pedido:   {"itens": [{"texto", "voz", "emocao", "pausa", "destino"}]}
Resposta: uma linha por item, assim que ele fica pronto: {"i": n, "ok": true} ou {"i": n, "ok": false, "erro": "..."}
Termina sozinho quando o Narrador fecha a entrada.
"""

import json
import os
import sys
from pathlib import Path

# A saída padrão é só do protocolo. O que as bibliotecas imprimirem vai para o erro padrão.
resposta = os.fdopen(os.dup(1), "w", encoding="utf-8")
os.dup2(2, 1)

RAIZ = Path(__file__).resolve().parent.parent


def responder(obj: dict) -> None:
    resposta.write(json.dumps(obj, ensure_ascii=False) + "\n")
    resposta.flush()


def main() -> None:
    try:
        os.nice(10)  # o resto do computador tem preferência
        import numpy as np

        sys.path.insert(0, str(RAIZ))
        from servidor.audio import gravar

        from motor import TAXA, Motor

        motor = Motor(RAIZ / "modelos/emocao")
    except Exception as exc:  # noqa: BLE001
        responder({"pronto": False, "erro": f"{type(exc).__name__}: {exc}"})
        return
    responder({"pronto": True})

    def gerar(itens: list[dict], numeros: list[int]) -> None:
        feitos: set[int] = set()

        def pronto(k: int, onda) -> None:
            item = itens[k]
            pausa = np.zeros(int(item.get("pausa", 0) * TAXA), np.float32)
            gravar(Path(item["destino"]), np.concatenate([onda, pausa]), TAXA)
            responder({"i": numeros[k], "ok": True})
            feitos.add(k)

        try:
            motor.falar_lote(itens, pronto)
            return
        except BrokenPipeError:
            raise
        except Exception as exc:  # noqa: BLE001
            erro = f"{type(exc).__name__}: {exc}"
        resto = [k for k in range(len(itens)) if k not in feitos]
        if len(itens) == 1:
            responder({"i": numeros[0], "ok": False, "erro": erro})
            return
        for k in resto:  # uma falha não derruba o lote
            gerar([itens[k]], [numeros[k]])

    for linha in sys.stdin:
        if linha.strip():
            itens = json.loads(linha)["itens"]
            gerar(itens, list(range(len(itens))))

if __name__ == "__main__":
    try:
        main()
    except BrokenPipeError:  # o Narrador fechou no meio de um lote
        os._exit(0)
