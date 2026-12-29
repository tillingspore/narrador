"""Gravação e leitura de áudio mono em OGG/Opus e conversão para WAV PCM16."""

from __future__ import annotations

import struct
from pathlib import Path

import numpy as np
import soundfile as sf

TAXAS_OPUS: frozenset[int] = frozenset({8000, 12000, 16000, 24000, 48000})
TAXA_PADRAO = 24000
COMPRESSAO_OPUS = 0.85


def _para_mono_float32(amostras: np.ndarray) -> np.ndarray:
    arr = np.asarray(amostras)
    if arr.ndim > 1:
        arr = arr.mean(axis=1)
    if np.issubdtype(arr.dtype, np.integer):
        if arr.dtype == np.uint8:
            arr = (arr.astype(np.float32) - 128.0) / 128.0
        else:
            info = np.iinfo(arr.dtype)
            escala = float(max(abs(info.min), info.max))
            arr = arr.astype(np.float32) / escala
    else:
        arr = arr.astype(np.float32, copy=False)
    return np.clip(arr, -1.0, 1.0)


def reamostrar(amostras: np.ndarray, taxa_origem: int, taxa_destino: int) -> np.ndarray:
    """Reamostra sinal mono usando filtro band-limited via FFT (numpy)."""
    sinal = _para_mono_float32(amostras)
    if taxa_origem <= 0 or taxa_destino <= 0:
        raise ValueError(f"Taxas inválidas para reamostragem: {taxa_origem} -> {taxa_destino}")
    if taxa_origem == taxa_destino or sinal.size == 0:
        return sinal

    n_orig = sinal.size
    n_dest = max(1, int(round(n_orig * taxa_destino / taxa_origem)))
    if n_orig == 1:
        return np.full(n_dest, sinal[0], dtype=np.float32)
    if n_dest == n_orig:
        return sinal

    espectro = np.fft.rfft(sinal.astype(np.float64, copy=False))
    n_dest_freq = n_dest // 2 + 1
    novo_espectro = np.zeros(n_dest_freq, dtype=np.complex128)
    n_copiar = min(espectro.size, n_dest_freq)
    novo_espectro[:n_copiar] = espectro[:n_copiar]

    if n_orig % 2 == 0 and n_dest > n_orig and n_copiar == espectro.size:
        novo_espectro[n_copiar - 1] *= 0.5
    elif n_dest % 2 == 0 and n_dest < n_orig:
        novo_espectro[-1] = novo_espectro[-1].real * 2.0

    saida = np.fft.irfft(novo_espectro, n=n_dest) * (n_dest / n_orig)
    return np.clip(saida, -1.0, 1.0).astype(np.float32)


def gravar(destino: Path, amostras: np.ndarray, taxa: int) -> None:
    """Grava áudio mono em OGG/Opus (compression_level=0.85), reamostrando se necessário."""
    sinal = _para_mono_float32(amostras)
    taxa_final = int(taxa)
    if taxa_final not in TAXAS_OPUS:
        sinal = reamostrar(sinal, taxa_final, TAXA_PADRAO)
        taxa_final = TAXA_PADRAO
    if sinal.size == 0:
        sinal = np.zeros(1, dtype=np.float32)

    sf.write(
        str(destino),
        sinal,
        taxa_final,
        format="OGG",
        subtype="OPUS",
        compression_level=COMPRESSAO_OPUS,
    )


def gravar_silencio(destino: Path, duracao_seg: float = 0.25, taxa: int = TAXA_PADRAO) -> None:
    """Grava um trecho curto de silêncio em OGG/Opus."""
    taxa_final = int(taxa) if int(taxa) in TAXAS_OPUS else TAXA_PADRAO
    num_amostras = max(1, int(round(taxa_final * duracao_seg)))
    gravar(destino, np.zeros(num_amostras, dtype=np.float32), taxa_final)


def ler(caminho: Path) -> tuple[np.ndarray, int]:
    """Lê um arquivo de áudio (OGG/Opus, WAV, etc.) e retorna (amostras_mono_float32, taxa)."""
    amostras, taxa = sf.read(str(caminho), dtype="float32", always_2d=False)
    return _para_mono_float32(amostras), int(taxa)


def frames_em_taxa(caminho: Path, taxa_destino: int = TAXA_PADRAO) -> int:
    """Retorna o número exato de amostras que o arquivo terá quando lido em `taxa_destino`."""
    info = sf.info(str(caminho))
    if info.samplerate == taxa_destino:
        return int(info.frames)
    if info.frames <= 0:
        return 0
    return max(1, int(round(info.frames * taxa_destino / info.samplerate)))


def para_pcm16_bytes(amostras: np.ndarray) -> bytes:
    """Converte float32 [-1, 1] para bytes PCM 16-bit little-endian."""
    sinal = np.clip(_para_mono_float32(amostras), -1.0, 1.0)
    pcm = np.round(sinal * 32767.0).astype("<i2")
    return pcm.tobytes()


def cabecalho_wav_pcm16(total_amostras: int, taxa: int = TAXA_PADRAO, canais: int = 1) -> bytes:
    """Monta cabeçalho RIFF/WAVE PCM 16-bit de 44 bytes com tamanho exato."""
    bytes_por_amostra = 2
    tamanho_dados = int(total_amostras) * canais * bytes_por_amostra
    tamanho_riff = 36 + tamanho_dados
    byte_rate = int(taxa) * canais * bytes_por_amostra
    block_align = canais * bytes_por_amostra
    return struct.pack(
        "<4sI4s4sIHHIIHH4sI",
        b"RIFF",
        tamanho_riff,
        b"WAVE",
        b"fmt ",
        16,
        1,  # PCM
        canais,
        int(taxa),
        byte_rate,
        block_align,
        16,  # bits por amostra
        b"data",
        tamanho_dados,
    )


def eh_ogg(caminho: Path) -> bool:
    """Verifica se o arquivo começa com assinatura OggS."""
    try:
        with open(caminho, "rb") as f:
            return f.read(4) == b"OggS"
    except OSError:
        return False
