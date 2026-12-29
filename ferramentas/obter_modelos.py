#!/usr/bin/env python3
"""Verifica e obtém os arquivos de modelos/ usando apenas a biblioteca padrão."""

from __future__ import annotations

import argparse
import hashlib
import os
import sys
import tempfile
import urllib.error
import urllib.request
from pathlib import Path

RAIZ_PROJETO = Path(__file__).resolve().parent.parent
DIR_MODELOS_PADRAO = RAIZ_PROJETO / "modelos"

_COMO_PIPER = (
    "Baixe o arquivo .onnx e o .onnx.json correspondente da voz Piper pt-BR "
    "e salve em modelos/piper/ (nenhuma URL direta confirmada está registrada no repositório)."
)
_COMO_KOKORO = (
    "Baixe kokoro-v1.0.onnx e voices-v1.0.bin do motor Kokoro ONNX "
    "e salve em modelos/kokoro/ (nenhuma URL direta confirmada está registrada no repositório)."
)
_COMO_TESSDATA = (
    "Baixe por.traineddata e eng.traineddata do Tesseract "
    "e salve em modelos/tessdata/ (nenhuma URL direta confirmada está registrada no repositório)."
)
_COMO_EMOCAO = (
    "Gere com expressivo/converter.py a partir dos pesos de "
    "huggingface.co/ResembleAI/Chatterbox-Multilingual-pt-br (t3_pt_br.safetensors, "
    "s3gen_v3.safetensors), ResembleAI/chatterbox (ve.safetensors, "
    "grapheme_mtl_merged_expanded_v1.json) e ResembleAI/chatterbox-turbo "
    "(s3gen_meanflow.safetensors), mais os WAVs em expressivo/vozes/. "
    "Veja o cabeçalho de expressivo/converter.py."
)

# Manifesto versionado: tamanho (bytes) e SHA-256 conferidos dos arquivos locais.
# `url` fica None enquanto não houver URL direta confirmada no código ou README.
MANIFESTO: tuple[dict[str, str | int | None], ...] = (
    {
        "caminho": "piper/pt_BR-faber-medium.onnx",
        "tamanho": 63221984,
        "sha256": "75e913eb463db0b6ac7ddf68d3e4c9ac19ace36dc3b710a81039b448352b8ffc",
        "url": None,
        "como_obter": _COMO_PIPER,
    },
    {
        "caminho": "piper/pt_BR-faber-medium.onnx.json",
        "tamanho": 6257,
        "sha256": "6b6801319e5a70aa4d75c63343515f55d1cd671ecd1ac511586bc16216812261",
        "url": None,
        "como_obter": _COMO_PIPER,
    },
    {
        "caminho": "piper/pt_BR-cadu-medium.onnx",
        "tamanho": 63221984,
        "sha256": "d5a662e3f606d5a49dd29ba9ce90c304ae45dd9543f8b0c773bcb0de282499de",
        "url": None,
        "como_obter": _COMO_PIPER,
    },
    {
        "caminho": "piper/pt_BR-cadu-medium.onnx.json",
        "tamanho": 6256,
        "sha256": "28c27ae86debf5e304176c5be533bbb3a483e456f42272eeb7dbfede48dae741",
        "url": None,
        "como_obter": _COMO_PIPER,
    },
    {
        "caminho": "piper/pt_BR-jeff-medium.onnx",
        "tamanho": 63221984,
        "sha256": "82ddcdb01a0342f078bd89ce2815eda27185818d15e15f06fb9a72ac3bce94e1",
        "url": None,
        "como_obter": _COMO_PIPER,
    },
    {
        "caminho": "piper/pt_BR-jeff-medium.onnx.json",
        "tamanho": 6256,
        "sha256": "8dc6e33760a02bc217ae83f8a8ede973c08b0e46c240f48f7f9fb9f0dbe45e0b",
        "url": None,
        "como_obter": _COMO_PIPER,
    },
    {
        "caminho": "kokoro/kokoro-v1.0.onnx",
        "tamanho": 325532387,
        "sha256": "7d5df8ecf7d4b1878015a32686053fd0eebe2bc377234608764cc0ef3636a6c5",
        "url": None,
        "como_obter": _COMO_KOKORO,
    },
    {
        "caminho": "kokoro/voices-v1.0.bin",
        "tamanho": 28214398,
        "sha256": "bca610b8308e8d99f32e6fe4197e7ec01679264efed0cac9140fe9c29f1fbf7d",
        "url": None,
        "como_obter": _COMO_KOKORO,
    },
    {
        "caminho": "tessdata/por.traineddata",
        "tamanho": 1982756,
        "sha256": "c4932b937207a9514b7514d518b931a99938c02a28a5a5a553f8599ed58b7deb",
        "url": None,
        "como_obter": _COMO_TESSDATA,
    },
    {
        "caminho": "tessdata/eng.traineddata",
        "tamanho": 23466654,
        "sha256": "daa0c97d651c19fba3b25e81317cd697e9908c8208090c94c3905381c23fc047",
        "url": None,
        "como_obter": _COMO_TESSDATA,
    },
    {
        "caminho": "emocao/codificador.onnx",
        "tamanho": 65697139,
        "sha256": "a06c7a59596edc190081fa5bc59385102b6f0378c16f3a44db525a5ae887bef6",
        "url": None,
        "como_obter": _COMO_EMOCAO,
    },
    {
        "caminho": "emocao/espectro.onnx",
        "tamanho": 119883972,
        "sha256": "bf6837a8569b1b86d64431c79aaf13aa7e1798b7ec539839730d7d56eb33f084",
        "url": None,
        "como_obter": _COMO_EMOCAO,
    },
    {
        "caminho": "emocao/fala.onnx",
        "tamanho": 328470149,
        "sha256": "751d99b326a360da8dd00d1a4bbd290aa935309ad7aaa7ce50f7d38c23dd0846",
        "url": None,
        "como_obter": _COMO_EMOCAO,
    },
    {
        "caminho": "emocao/onda.onnx",
        "tamanho": 83487610,
        "sha256": "5bda8470f00cc3c95dc772c74c090c008bb7bb74bd04fc8a0ac5b9e48b9face3",
        "url": None,
        "como_obter": _COMO_EMOCAO,
    },
    {
        "caminho": "emocao/tabelas.npz",
        "tamanho": 34403306,
        "sha256": "d07c40bad823bfeb989e5b14d01d437337338dae4844f2fced637cb6b5ad6f3f",
        "url": None,
        "como_obter": _COMO_EMOCAO,
    },
    {
        "caminho": "emocao/vocabulario.json",
        "tamanho": 69989,
        "sha256": "69632f47220a788a52ce2661d096453c5655e9bf25289d89a8d832c46ee07dbf",
        "url": None,
        "como_obter": _COMO_EMOCAO,
    },
    {
        "caminho": "emocao/vozes/contadora.npz",
        "tamanho": 164097,
        "sha256": "8adb9e39c21852ca485fa4bf2420c34e0f511f8048b38593705a9236cf35c575",
        "url": None,
        "como_obter": _COMO_EMOCAO,
    },
    {
        "caminho": "emocao/vozes/suspense.npz",
        "tamanho": 164814,
        "sha256": "68ee5088542b8eac8bc7fe4586e57e345899645588a0244789718f8e1582e099",
        "url": None,
        "como_obter": _COMO_EMOCAO,
    },
)


def calcular_sha256(caminho: Path) -> str:
    h = hashlib.sha256()
    with open(caminho, "rb") as f:
        while True:
            bloco = f.read(1024 * 1024)
            if not bloco:
                break
            h.update(bloco)
    return h.hexdigest()


def verificar_arquivo(base: Path, item: dict[str, str | int | None]) -> tuple[str, str]:
    """Retorna (estado, detalhe) onde estado é 'ok', 'ausente', 'tamanho' ou 'hash'."""
    destino = base / str(item["caminho"])
    if not destino.is_file():
        return "ausente", "arquivo não encontrado"
    tamanho_esperado = int(item["tamanho"])
    tamanho_real = destino.stat().st_size
    if tamanho_real != tamanho_esperado:
        return "tamanho", f"esperado {tamanho_esperado} bytes, encontrado {tamanho_real}"
    sha_esperado = str(item["sha256"]).lower()
    sha_real = calcular_sha256(destino)
    if sha_real != sha_esperado:
        return "hash", f"sha256 esperado {sha_esperado}, encontrado {sha_real}"
    return "ok", "ok"


def baixar_com_hash(url: str, destino: Path, tamanho_esperado: int, sha_esperado: str) -> None:
    """Baixa para arquivo temporário, confere tamanho e SHA-256, e só então renomeia."""
    destino.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_nome = tempfile.mkstemp(prefix=f".{destino.name}.", suffix=".tmp", dir=destino.parent)
    tmp_path = Path(tmp_nome)
    h = hashlib.sha256()
    total = 0
    try:
        with os.fdopen(fd, "wb") as saida, urllib.request.urlopen(url, timeout=60) as resp:
            while True:
                bloco = resp.read(1024 * 1024)
                if not bloco:
                    break
                total += len(bloco)
                h.update(bloco)
                saida.write(bloco)
        if total != tamanho_esperado:
            raise ValueError(
                f"Tamanho inválido após download: esperado {tamanho_esperado} bytes, obtido {total}."
            )
        sha_real = h.hexdigest()
        if sha_real != sha_esperado.lower():
            raise ValueError(
                f"SHA-256 inválido após download: esperado {sha_esperado}, obtido {sha_real}."
            )
        os.replace(tmp_path, destino)
    except Exception:
        tmp_path.unlink(missing_ok=True)
        raise


def executar(
    base: Path = DIR_MODELOS_PADRAO,
    manifesto: tuple[dict[str, str | int | None], ...] = MANIFESTO,
    somente_verificar: bool = False,
) -> int:
    falhas = 0
    for item in manifesto:
        rel = str(item["caminho"])
        estado, detalhe = verificar_arquivo(base, item)
        if estado == "ok":
            print(f"[OK] {rel}")
            continue

        if somente_verificar:
            print(f"[FALHA] {rel}: {detalhe}", file=sys.stderr)
            falhas += 1
            continue

        url = item.get("url")
        if url:
            print(f"[BAIXANDO] {rel} ({detalhe})")
            try:
                baixar_com_hash(
                    str(url),
                    base / rel,
                    int(item["tamanho"]),
                    str(item["sha256"]),
                )
                print(f"[OK] {rel} (baixado e conferido)")
            except (urllib.error.URLError, OSError, ValueError) as exc:
                print(f"[ERRO] {rel}: falha ao baixar ({exc})", file=sys.stderr)
                falhas += 1
        else:
            print(f"[PENDENTE] {rel}: {detalhe}. {item['como_obter']}", file=sys.stderr)
            falhas += 1

    if falhas:
        print(f"Total com problema: {falhas} de {len(manifesto)}.", file=sys.stderr)
        return 1
    print(f"Todos os {len(manifesto)} arquivos de modelos conferem.")
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Verifica e baixa arquivos de modelos/ com conferência de tamanho e SHA-256."
    )
    parser.add_argument(
        "--verificar",
        action="store_true",
        help="Apenas confere os arquivos existentes, sem baixar nada.",
    )
    parser.add_argument(
        "--dir",
        type=Path,
        default=DIR_MODELOS_PADRAO,
        help="Pasta base de modelos (padrão: modelos/).",
    )
    args = parser.parse_args(argv)
    return executar(base=args.dir, somente_verificar=args.verificar)


if __name__ == "__main__":
    raise SystemExit(main())
