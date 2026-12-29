"""Voz do Narrador no PC. Lê um pedido JSON por linha e grava o áudio em OGG/Opus.

Uso: ajudante_voz.py {emocao|kokoro} PASTA_DO_MODELO
Pedido:   {"voz": "contadora", "texto": "...", "destino": "/caminho.ogg"}
Resposta: {"ok": true, "ms": 1234} ou {"ok": false, "erro": "..."}

Os dois motores rodam em processos separados porque cada um traz o seu próprio ONNX Runtime.
"""

import json
import os
import sys
from pathlib import Path

# A saída padrão é só do protocolo. O que as bibliotecas imprimirem vai para o erro padrão.
resposta = os.fdopen(os.dup(1), "w", encoding="utf-8")
os.dup2(2, 1)

RAIZ = Path(__file__).resolve().parents[2]
FALANTES_KOKORO = {"pf_dora": 42, "pm_alex": 43, "pm_santa": 44}


def responder(obj: dict) -> None:
    resposta.write(json.dumps(obj, ensure_ascii=False) + "\n")
    resposta.flush()


def motor_kokoro(modelo: Path):
    import sherpa_onnx

    tts = sherpa_onnx.OfflineTts(sherpa_onnx.OfflineTtsConfig(model=sherpa_onnx.OfflineTtsModelConfig(
        kokoro=sherpa_onnx.OfflineTtsKokoroModelConfig(
            model=str(modelo / "model.onnx"), voices=str(modelo / "voices.bin"), tokens=str(modelo / "tokens.txt"),
            data_dir=str(modelo / "espeak-ng-data"), lexicon="", lang="pt-br"),
        num_threads=4)))

    def falar(voz: str, texto: str):
        audio = tts.generate(texto, sid=FALANTES_KOKORO[voz], speed=1.0)
        return audio.samples, audio.sample_rate

    return falar


def motor_emocao(modelo: Path):
    import numpy as np
    import onnxruntime as ort

    sys.path[:0] = [str(RAIZ / "expressivo"), str(RAIZ)]
    import motor as m
    from servidor.emocao import interpretar

    na_gpu = False
    if "CUDAExecutionProvider" in ort.get_available_providers():
        ort.preload_dlls()
        na_gpu = True

    class Motor(m.Motor):
        def _sessao(self, nome):
            nonlocal na_gpu
            cuda = [("CUDAExecutionProvider", {"arena_extend_strategy": "kSameAsRequested"})] if na_gpu else []
            self._opcoes.log_severity_level = 3  # sem os avisos internos do ONNX
            sessao = ort.InferenceSession(str(self.dir / nome), self._opcoes, providers=cuda + ["CPUExecutionProvider"])
            na_gpu = na_gpu and sessao.get_providers()[0] == "CUDAExecutionProvider"
            return sessao

        def _passo(self, emb, kv, vazios):
            if not na_gpu:
                return super()._passo(emb, kv, vazios)
            # Igual ao original, mas o cache do modelo fica na placa em vez de ir e voltar a cada símbolo.
            b, n = emb.shape[:2]
            if kv is None:
                kv = [ort.OrtValue.ortvalue_from_numpy(np.zeros((b, 16, 0, 64), np.float32))] * (2 * m.CAMADAS)
            antes = kv[0].shape()[2]
            col = np.arange(antes + n)
            visivel = np.broadcast_to(col[None, None] >= vazios[:, None, None], (b, n, antes + n))
            if n > 1:
                visivel = (visivel & (col[None, None] <= col[antes:][None, :, None])) | np.eye(n, dtype=bool)[None]
            masc = np.where(visivel, np.float32(0), np.float32(-1e30))[:, None]
            pos = np.maximum(col[antes:][None] - vazios[:, None], 0)
            ligacao = self.t3.io_binding()
            ligacao.bind_cpu_input("emb", emb.astype(np.float32))
            ligacao.bind_cpu_input("pos", pos.astype(np.int64))
            ligacao.bind_cpu_input("masc", np.ascontiguousarray(masc))
            for nome, valor in zip(self._entradas_kv, kv):
                ligacao.bind_ortvalue_input(nome, valor)
            for i, nome in enumerate(self._saidas):
                ligacao.bind_output(nome, "cpu" if i < 2 else "cuda")
            self.t3.run_with_iobinding(ligacao)
            s = ligacao.get_outputs()
            return s[0].numpy(), s[1].numpy(), s[2:]

    motor = Motor(modelo)
    print("voz com emoção na", "GPU" if na_gpu else "CPU", file=sys.stderr)

    def falar(voz: str, texto: str):
        # A pausa entre frases é do protocolo; aqui só a intensidade sai da escrita.
        emocao, _ = interpretar(texto)
        return motor.falar_lote([{"texto": texto, "voz": voz, "emocao": emocao}])[0], m.TAXA

    return falar


def main() -> None:
    try:
        import numpy as np
        import soundfile as sf

        falar = {"emocao": motor_emocao, "kokoro": motor_kokoro}[sys.argv[1]](Path(sys.argv[2]))
    except Exception as exc:  # noqa: BLE001
        responder({"pronto": False, "erro": f"{type(exc).__name__}: {exc}"})
        return
    responder({"pronto": True})
    for linha in sys.stdin:
        if not linha.strip():
            continue
        try:
            pedido = json.loads(linha)
            texto = pedido["texto"]
            if any(c.isalnum() for c in texto):
                onda, taxa = falar(pedido["voz"], texto)
            else:  # nada a pronunciar: só um silêncio curto
                onda, taxa = [], 24000
            onda = np.clip(np.asarray(onda, dtype=np.float32), -1.0, 1.0)
            if not len(onda):
                onda = np.zeros(taxa // 4, np.float32)
            sf.write(pedido["destino"], onda, taxa, format="OGG", subtype="OPUS")
            responder({"ok": True, "ms": max(1, round(len(onda) * 1000 / taxa))})
        except Exception as exc:  # noqa: BLE001
            responder({"ok": False, "erro": f"{type(exc).__name__}: {exc}"})


if __name__ == "__main__":
    main()
