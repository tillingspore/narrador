"""Converte o Chatterbox pt-BR para o formato compacto usado pelo Narrador (modelos/emocao).

Só é preciso para refazer o modelo ou criar outra voz. Precisa de um ambiente à parte:

    uv venv -p 3.12 /tmp/conversor
    uv pip install -p /tmp/conversor/bin/python chatterbox-tts==0.1.7 setuptools onnx onnx-ir onnxruntime
    /tmp/conversor/bin/python expressivo/converter.py PASTA_DOS_PESOS modelos/emocao

PASTA_DOS_PESOS tem os arquivos de huggingface.co/ResembleAI/Chatterbox-Multilingual-pt-br
(t3_pt_br.safetensors, s3gen_v3.safetensors), de ResembleAI/chatterbox, ve.safetensors e
grapheme_mtl_merged_expanded_v1.json, e, de ResembleAI/chatterbox-turbo, s3gen_meanflow.safetensors
(o decodificador destilado, que precisa de 2 passos em vez de 6). As vozes saem dos WAVs de expressivo/vozes.
Com `--so-vozes`, refaz apenas as vozes.
"""
import os
import shutil
import sys
import tempfile
import types
from pathlib import Path

os.environ["CUDA_VISIBLE_DEVICES"] = ""
import librosa
import numpy as np
import torch
import torch.nn.functional as F
from safetensors.torch import load_file

import chatterbox.models.s3gen.transformer.attention as atencao
import chatterbox.models.s3gen.transformer.embedding as posicoes
import chatterbox.models.s3gen.transformer.upsample_encoder as codificador
import chatterbox.mtl_tts as ct
from chatterbox.models.t3.inference.alignment_stream_analyzer import LLAMA_ALIGNED_HEADS

SEGUNDOS_REFERENCIA = 5  # trecho da voz que o decodificador recebe; menos é mais rápido
H, D = 16, 64


class Fala(torch.nn.Module):
    """Um passo do modelo de linguagem, com a memória de cada camada como entrada e saída."""

    def __init__(self, t3):
        super().__init__()
        self.llama, self.saida = t3.tfmr, t3.speech_head
        self.register_buffer("freq", t3.tfmr.rotary_emb.inv_freq.clone())
        self.escala = float(t3.tfmr.rotary_emb.attention_scaling)

    def forward(self, emb, pos, masc, *kv):
        a = pos[:, :, None].float() * self.freq[None, None]
        a = torch.cat([a, a], -1)[:, None]
        cos, sen = a.cos() * self.escala, a.sin() * self.escala

        def girar(x):
            return x * cos + torch.cat([-x[..., D // 2:], x[..., : D // 2]], -1) * sen

        x, novos, alinha = emb, [], []
        for i, camada in enumerate(self.llama.layers):
            at = camada.self_attn
            h = camada.input_layernorm(x)
            b = h.shape[0]
            q, k, v = [p(h).reshape(b, -1, H, D).transpose(1, 2) for p in (at.q_proj, at.k_proj, at.v_proj)]
            k = torch.cat([kv[2 * i], girar(k)], 2)
            v = torch.cat([kv[2 * i + 1], v], 2)
            novos += [k, v]
            pesos = torch.softmax(girar(q) @ k.transpose(-1, -2) / D**0.5 + masc, -1)
            alinha += [pesos[:, c, -1] for n, c in LLAMA_ALIGNED_HEADS if n == i]
            x = x + at.o_proj((pesos @ v).transpose(1, 2).reshape(b, -1, H * D))
            x = x + camada.mlp(camada.post_attention_layernorm(x))
        return self.saida(self.llama.norm(x)[:, -1]), sum(alinha) / len(alinha), *novos


class Codificador(torch.nn.Module):
    def __init__(self, flow):
        super().__init__()
        self.f = flow

    def forward(self, tokens, voz):
        h, _ = self.f.encoder(self.f.input_embedding(tokens), torch._shape_as_tensor(tokens)[1:2])
        return self.f.encoder_proj(h).transpose(1, 2), self.f.spk_embed_affine_layer(F.normalize(voz, dim=1))


class Espectro(torch.nn.Module):
    def __init__(self, flow):
        super().__init__()
        self.e = flow.decoder.estimator

    def forward(self, x, mu, t, r, spks, cond):
        return self.e(x=x, mask=torch.ones_like(x[:, :1]), mu=mu, t=t, spks=spks, cond=cond, r=r)


class Onda(torch.nn.Module):
    def __init__(self, hift):
        super().__init__()
        self.h = hift

    def forward(self, mel):
        return self.h.inference(speech_feat=mel)[0]


def liberar_comprimento() -> None:
    """Troca trechos que a exportação congelaria no comprimento do exemplo. O resultado é o mesmo."""
    codificador.make_pad_mask = lambda n, total=0: torch.zeros((1, total), dtype=torch.bool)
    codificador.add_optional_chunk_mask = lambda xs, masks, *a: masks

    def posicao(self, size, offset=0):
        d = self.d_model
        passo = torch.exp(torch.arange(0, d, 2, dtype=torch.float32) * -(np.log(10000.0) / d))
        q = torch.arange(1 - size, size, dtype=torch.float32).neg()[:, None] * passo
        return torch.stack([torch.sin(q), torch.cos(q)], -1).reshape(1, -1, d)

    def deslocar(self, x):
        n = x.size(2)
        x = torch.cat([torch.zeros_like(x[..., :1]), x], -1).reshape(x.size(0), x.size(1), -1, n)
        return x[:, :, 1:].reshape(x.size(0), x.size(1), n, -1)[..., :n]

    posicoes.EspnetRelPositionalEncoding.position_encoding = posicao
    posicoes.EspnetRelPositionalEncoding.extend_pe = lambda self, x: None
    atencao.RelPositionMultiHeadedAttention.rel_shift = deslocar


def preparar_vocoder(h) -> None:
    for m in h.modules():
        if hasattr(m, "parametrizations"):
            for n in list(m.parametrizations):
                torch.nn.utils.parametrize.remove_parametrizations(m, n)
    k = torch.arange(9.0)[:, None] * torch.arange(16.0) * 2 * np.pi / 16
    base = torch.cat([torch.cos(k) * h.stft_window, -torch.sin(k) * h.stft_window])[:, None]

    def stft(self, x):
        r = F.conv1d(F.pad(x[:, None], (8, 8), mode="reflect"), base, stride=4)
        return r[:, :9], r[:, 9:]

    def partes(self, mag, fase):  # a volta para onda é feita em numpy
        mag = torch.clip(mag, max=1e2)
        return torch.cat([mag * torch.cos(fase), mag * torch.sin(fase)], 1)

    h._stft, h._istft, h.audio_limit = types.MethodType(stft, h), types.MethodType(partes, h), 1e9


def exportar(modulo, exemplo, destino: Path, entradas, saidas, eixos, bits: int | None) -> None:
    import onnx
    from onnxruntime.quantization.matmul_nbits_quantizer import DefaultWeightOnlyQuantConfig, MatMulNBitsQuantizer

    with tempfile.TemporaryDirectory() as tmp, torch.no_grad():
        bruto = Path(tmp) / "m.onnx"
        torch.onnx.export(modulo.eval(), exemplo, str(bruto), input_names=entradas, output_names=saidas,
                          dynamic_axes=eixos, opset_version=17, dynamo=False)
        if bits is None:
            shutil.copy(bruto, destino)
        else:
            q = MatMulNBitsQuantizer(onnx.load(str(bruto)), algo_config=DefaultWeightOnlyQuantConfig(
                block_size=32, is_symmetric=bits == 8, accuracy_level=4, bits=bits))
            q.process()
            q.model.save_model_to_file(str(destino), use_external_data_format=False)
    print(destino.name, round(destino.stat().st_size / 1e6), "MB", flush=True)


def fazer_vozes(t3, s3, ve, destino: Path) -> None:
    (destino / "vozes").mkdir(exist_ok=True)
    for wav in sorted((Path(__file__).resolve().parent / "vozes").glob("*.wav")):
        y, _ = librosa.load(wav, sr=24000)
        y16 = librosa.resample(y, orig_sr=24000, target_sr=16000)
        with torch.inference_mode():
            ref = s3.embed_ref(y[:240000], 24000, device="cpu")
            simbolos, _ = s3.tokenizer.forward([y16[:96000]], max_len=t3.hp.speech_cond_prompt_len)
            timbre = torch.from_numpy(ve.embeds_from_wavs([y16], sample_rate=16000)).mean(0, keepdim=True)
            base, um = [t3.prepare_conditioning(ct.T3Cond(
                speaker_emb=timbre, cond_prompt_speech_tokens=torch.atleast_2d(simbolos),
                emotion_adv=e * torch.ones(1, 1, 1)))[0].numpy() for e in (0.0, 1.0)]
        n = SEGUNDOS_REFERENCIA * 25
        np.savez_compressed(destino / "vozes" / f"{wav.stem}.npz", base=base, emocao=um - base,
                            s3_tokens=ref["prompt_token"][:, -n:].numpy().astype(np.int64),
                            s3_mel=ref["prompt_feat"][:, -2 * n:].numpy().astype(np.float16),
                            s3_voz=ref["embedding"].numpy())
        print("voz", wav.stem, flush=True)


def main() -> None:
    pesos, destino = Path(sys.argv[1]), Path(sys.argv[2])
    destino.mkdir(parents=True, exist_ok=True)
    t3 = ct.T3(ct.T3Config.multilingual())
    t3.load_state_dict(load_file(pesos / "t3_pt_br.safetensors"))
    s3 = ct.S3Gen()
    s3.load_state_dict(load_file(pesos / "s3gen_v3.safetensors"), strict=False)
    ve = ct.VoiceEncoder()
    ve.load_state_dict(load_file(pesos / "ve.safetensors"))
    for m in (t3, s3, ve):
        m.eval()
    fazer_vozes(t3, s3, ve, destino)
    if "--so-vozes" in sys.argv:
        return
    # O áudio em si sai do decodificador destilado; as vozes continuam vindo do original.
    s3 = ct.S3Gen(meanflow=True)
    s3.load_state_dict(load_file(pesos / "s3gen_meanflow.safetensors"), strict=False)
    s3.eval()

    def meia(p):
        return p.detach().numpy().astype(np.float16)

    np.savez(destino / "tabelas.npz", fala=meia(t3.speech_emb.weight), texto=meia(t3.text_emb.weight),
             pos_fala=meia(t3.speech_pos_emb.emb.weight), pos_texto=meia(t3.text_pos_emb.emb.weight))
    shutil.copy(pesos / "grapheme_mtl_merged_expanded_v1.json", destino / "vocabulario.json")

    nomes = [f"{k}{i}" for i in range(len(t3.tfmr.layers)) for k in "kv"]
    eixos = {"emb": {0: "b", 1: "n"}, "pos": {0: "b", 1: "n"}, "masc": {0: "b", 2: "n", 3: "t"},
             "logits": {0: "b"}, "alinha": {0: "b", 1: "t"}}
    for k in nomes:
        eixos["p_" + k], eixos["n_" + k] = {0: "b", 2: "p"}, {0: "b", 2: "t"}
    exportar(Fala(t3), (torch.randn(2, 5, 1024), torch.arange(3, 8)[None].repeat(2, 1), torch.zeros(2, 1, 5, 8),
                        *[torch.zeros(2, H, 3, D) for _ in nomes]), destino / "fala.onnx",
             ["emb", "pos", "masc", *("p_" + k for k in nomes)],
             ["logits", "alinha", *("n_" + k for k in nomes)], eixos, 4)

    liberar_comprimento()
    preparar_vocoder(s3.mel2wav)
    q = 620
    exportar(Codificador(s3.flow), (torch.randint(0, 6561, (1, 310)), torch.randn(1, 192)),
             destino / "codificador.onnx", ["tokens", "voz"], ["mu", "spks"], {"tokens": {1: "t"}, "mu": {2: "m"}}, 8)
    exportar(Espectro(s3.flow), (torch.randn(1, 80, q), torch.randn(1, 80, q), torch.rand(1), torch.rand(1),
                                 torch.randn(1, 80), torch.randn(1, 80, q)), destino / "espectro.onnx",
             ["x", "mu", "t", "r", "spks", "cond"], ["v"], {k: {2: "m"} for k in ("x", "mu", "cond", "v")}, 8)
    exportar(Onda(s3.mel2wav), (torch.randn(1, 80, 200),), destino / "onda.onnx", ["mel"], ["espectro"],
             {"mel": {2: "m"}, "espectro": {2: "q"}}, None)


if __name__ == "__main__":
    main()
