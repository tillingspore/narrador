"""Gerenciamento de vozes locais (Piper, Kokoro e Chatterbox) com cache em OGG/Opus e single-flight."""

from __future__ import annotations

import hashlib
import io
import os
import re
import threading
import wave
from dataclasses import dataclass
from pathlib import Path

import numpy as np

from . import audio, expressivo
from .config import DIR_KOKORO, DIR_PIPER
from .emocao import interpretar
from .texto import tem_conteudo_pronunciavel

TRECHO_SEG = 600  # áudio garantido sem pausas quando a voz é mais lenta que a leitura
FOLGA_SEG = 10.0
SEG_POR_LETRA = 0.07  # duração estimada da fala ainda não gerada
SEG_POR_CARACTERE = SEG_POR_LETRA
BYTES_POR_HORA_MOTOR: dict[str, int] = {
    "piper": 10 * 1024 * 1024,       # ~10 MiB por hora
    "kokoro": 12 * 1024 * 1024,      # ~12 MiB por hora
    "chatterbox": 20 * 1024 * 1024,  # ~20 MiB por hora
}
TEXTO_AMOSTRA_VOZ = "Olá! Esta é uma amostra da minha voz para a leitura dos seus livros."


def estimar_frase(texto: str, motor: str) -> tuple[float, int]:
    """Estima (segundos, bytes) de uma frase a partir dos caracteres e do motor de voz."""
    chars = len((texto or "").strip())
    if chars == 0 or not tem_conteudo_pronunciavel(texto):
        seg = 0.25
    else:
        seg = max(0.25, chars * SEG_POR_CARACTERE)
    bytes_hora = BYTES_POR_HORA_MOTOR.get(motor, BYTES_POR_HORA_MOTOR["piper"])
    tam_bytes = max(1, int(round(seg * bytes_hora / 3600.0)))
    return seg, tam_bytes


@dataclass(frozen=True)
class InfoVoz:
    id: str
    nome: str
    motor: str  # "piper" | "kokoro" | "chatterbox"
    descricao: str
    padrao: bool
    arquivo_modelo: str
    nome_interno: str = ""
    lang: str = "pt-br"


VOZES_DISPONIVEIS: tuple[InfoVoz, ...] = (
    InfoVoz(
        id="piper:faber",
        nome="Faber",
        motor="piper",
        descricao="Masculina, rápida e natural (Piper)",
        padrao=True,
        arquivo_modelo="pt_BR-faber-medium.onnx",
    ),
    InfoVoz(
        id="piper:cadu",
        nome="Cadu",
        motor="piper",
        descricao="Masculina, tom claro (Piper)",
        padrao=False,
        arquivo_modelo="pt_BR-cadu-medium.onnx",
    ),
    InfoVoz(
        id="piper:jeff",
        nome="Jeff",
        motor="piper",
        descricao="Masculina, grave (Piper)",
        padrao=False,
        arquivo_modelo="pt_BR-jeff-medium.onnx",
    ),
    InfoVoz(
        id="kokoro:pf_dora",
        nome="Dora",
        motor="kokoro",
        descricao="Feminina, expressiva (Kokoro)",
        padrao=False,
        arquivo_modelo="kokoro-v1.0.onnx",
        nome_interno="pf_dora",
        lang="pt-br",
    ),
    InfoVoz(
        id="kokoro:pm_alex",
        nome="Alex",
        motor="kokoro",
        descricao="Masculina, expressiva (Kokoro)",
        padrao=False,
        arquivo_modelo="kokoro-v1.0.onnx",
        nome_interno="pm_alex",
        lang="pt-br",
    ),
    InfoVoz(
        id="kokoro:pm_santa",
        nome="Santa",
        motor="kokoro",
        descricao="Masculina, madura (Kokoro)",
        padrao=False,
        arquivo_modelo="kokoro-v1.0.onnx",
        nome_interno="pm_santa",
        lang="pt-br",
    ),
    InfoVoz(
        id="chatterbox:suspense",
        nome="Suspense",
        motor="chatterbox",
        descricao="Masculina, sombria e tensa (com emoção)",
        padrao=False,
        arquivo_modelo="fala.onnx",
        nome_interno="suspense",
    ),
    InfoVoz(
        id="chatterbox:contadora",
        nome="Contadora",
        motor="chatterbox",
        descricao="Feminina, calorosa e viva (com emoção)",
        padrao=False,
        arquivo_modelo="fala.onnx",
        nome_interno="contadora",
    ),
)

MAPA_VOZES: dict[str, InfoVoz] = {v.id: v for v in VOZES_DISPONIVEIS}
VOZ_PADRAO = "piper:faber"

_RE_ID_SEGURO = re.compile(r"[^a-zA-Z0-9_-]+")


class ErroVoz(Exception):
    """Erro relacionado à voz ou síntese."""


def listar_vozes() -> list[dict]:
    """Retorna a lista de vozes no formato da API."""
    resultado: list[dict] = []
    for v in VOZES_DISPONIVEIS:
        if v.motor == "piper":
            caminho = DIR_PIPER / v.arquivo_modelo
            if not caminho.exists():
                continue
        elif v.motor == "chatterbox":
            if not expressivo.disponivel(v.nome_interno):
                continue
        else:
            caminho_m = DIR_KOKORO / v.arquivo_modelo
            caminho_v = DIR_KOKORO / "voices-v1.0.bin"
            if not (caminho_m.exists() and caminho_v.exists()):
                continue
        resultado.append({
            "id": v.id,
            "nome": v.nome,
            "motor": v.motor,
            "descricao": v.descricao,
            "padrao": v.padrao,
        })
    return resultado


def validar_voz(voz_id: str | None) -> InfoVoz:
    alvo = (voz_id or VOZ_PADRAO).strip()
    if alvo not in MAPA_VOZES:
        raise ErroVoz(f"Voz desconhecida: '{alvo}'. Escolha uma voz listada em /api/vozes.")
    return MAPA_VOZES[alvo]


def _hash_texto_voz(voz_id: str, texto: str) -> str:
    h = hashlib.sha256()
    h.update(voz_id.encode("utf-8"))
    h.update(b"\x00")
    h.update(texto.encode("utf-8"))
    return h.hexdigest()


def _gravar_silencio_atomico(caminho: Path, duracao_seg: float = 0.25) -> None:
    caminho.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = caminho.with_name(f".{caminho.name}.{os.getpid()}.{threading.get_ident()}.tmp")
    try:
        audio.gravar_silencio(tmp_path, duracao_seg=duracao_seg)
        os.replace(tmp_path, caminho)
    finally:
        tmp_path.unlink(missing_ok=True)


def migrar_cache_wav_para_opus(
    dir_cache: Path,
    parar: threading.Event | None = None,
    tolerancia_seg: float = 0.1,
) -> tuple[int, int]:
    """Converte arquivos .wav antigos do cache para .opus e só apaga cada .wav após conferir a duração."""
    convertidos = 0
    ignorados = 0
    if not dir_cache.exists():
        return 0, 0

    try:
        wavs = sorted(dir_cache.rglob("*.wav"))
    except OSError:
        return 0, 0

    for wav_path in wavs:
        if parar is not None and parar.is_set():
            break
        if wav_path.name.startswith("."):
            continue
        try:
            if not wav_path.is_file():
                continue
            amostras_wav, taxa_wav = audio.ler(wav_path)
            if amostras_wav.size == 0 or taxa_wav <= 0:
                ignorados += 1
                continue
            dur_wav = float(amostras_wav.size) / float(taxa_wav)
        except Exception:
            ignorados += 1
            continue

        destino = wav_path.with_suffix(".opus")
        precisa_gravar = True
        if destino.exists():
            try:
                amostras_ex, taxa_ex = audio.ler(destino)
                if amostras_ex.size > 0 and taxa_ex > 0:
                    dur_ex = float(amostras_ex.size) / float(taxa_ex)
                    if abs(dur_ex - dur_wav) <= tolerancia_seg and audio.eh_ogg(destino):
                        precisa_gravar = False
            except Exception:
                precisa_gravar = True

        if precisa_gravar:
            if not wav_path.exists():
                continue
            tmp_path = destino.with_name(
                f".{destino.name}.{os.getpid()}.{threading.get_ident()}.mig.tmp"
            )
            try:
                audio.gravar(tmp_path, amostras_wav, taxa_wav)
                amostras_tmp, taxa_tmp = audio.ler(tmp_path)
                if amostras_tmp.size == 0 or taxa_tmp <= 0:
                    ignorados += 1
                    continue
                dur_tmp = float(amostras_tmp.size) / float(taxa_tmp)
                if abs(dur_tmp - dur_wav) > tolerancia_seg:
                    ignorados += 1
                    continue
                if not wav_path.exists():
                    continue
                os.replace(tmp_path, destino)
            except Exception:
                ignorados += 1
                continue
            finally:
                tmp_path.unlink(missing_ok=True)

        # Relê o .opus final em disco e só apaga o .wav se a duração conferir
        try:
            amostras_op, taxa_op = audio.ler(destino)
            if amostras_op.size > 0 and taxa_op > 0:
                dur_op = float(amostras_op.size) / float(taxa_op)
                if abs(dur_op - dur_wav) <= tolerancia_seg:
                    wav_path.unlink(missing_ok=True)
                    convertidos += 1
                    continue
        except Exception:
            pass
        ignorados += 1

    return convertidos, ignorados


class Sintetizador:
    """Carrega as vozes sob demanda e guarda os arquivos OGG/Opus em disco."""

    def __init__(self, dir_cache: Path) -> None:
        self.dir_cache = dir_cache
        self._piper_vozes: dict[str, object] = {}
        self._kokoro_instancia: object | None = None
        self._lock_piper = threading.Lock()
        self._lock_kokoro = threading.Lock()
        self._lock_voos = threading.Lock()
        self._voos: dict[str, threading.Lock] = {}
        self.fila = expressivo.FilaExpressiva()
        self._duracoes: dict[Path, float] = {}

    def pasta_cache_livro(self, livro_id: str) -> Path:
        livro_dir = _RE_ID_SEGURO.sub("_", livro_id)
        return self.dir_cache / livro_dir

    def pasta_cache_voz(self, livro_id: str, voz_id: str) -> Path:
        voz_dir = _RE_ID_SEGURO.sub("_", voz_id)
        return self.pasta_cache_livro(livro_id) / voz_dir

    def _caminho_cache(self, livro_id: str, voz_id: str, texto: str) -> tuple[Path, str]:
        digest = _hash_texto_voz(voz_id, texto)
        caminho = self.pasta_cache_voz(livro_id, voz_id) / f"{digest}.opus"
        return caminho, digest

    def caminho_frase(self, livro_id: str, voz_id: str, texto: str) -> Path:
        """Retorna o caminho esperado no cache para uma frase nesta voz."""
        info = validar_voz(voz_id)
        if info.motor == "chatterbox":
            emocao, pausa = interpretar(texto)
            caminho, _ = self._caminho_cache(livro_id, info.id, f"v1|{emocao}|{pausa}|{texto}")
            return caminho
        caminho, _ = self._caminho_cache(livro_id, info.id, texto)
        return caminho

    def _obter_lock_voo(self, chave: str) -> threading.Lock:
        with self._lock_voos:
            lock = self._voos.get(chave)
            if lock is None:
                lock = threading.Lock()
                self._voos[chave] = lock
            return lock

    def _carregar_piper(self, info: InfoVoz):
        if info.id in self._piper_vozes:
            return self._piper_vozes[info.id]
        from piper_tts import PiperVoice

        modelo = DIR_PIPER / info.arquivo_modelo
        if not modelo.exists():
            raise ErroVoz(
                f"Modelo da voz '{info.id}' não encontrado em {modelo}. "
                "Verifique a pasta modelos/piper."
            )
        config = Path(f"{modelo}.json")
        voz = PiperVoice.load(str(modelo), config_path=str(config) if config.exists() else None)
        self._piper_vozes[info.id] = voz
        return voz

    def _carregar_kokoro(self, info: InfoVoz):
        if self._kokoro_instancia is not None:
            return self._kokoro_instancia
        from kokoro_onnx import Kokoro

        modelo = DIR_KOKORO / info.arquivo_modelo
        vozes = DIR_KOKORO / "voices-v1.0.bin"
        if not modelo.exists() or not vozes.exists():
            raise ErroVoz(
                "Modelos do motor Kokoro não encontrados em modelos/kokoro. "
                "Verifique se kokoro-v1.0.onnx e voices-v1.0.bin estão presentes."
            )
        self._kokoro_instancia = Kokoro(str(modelo), str(vozes))
        return self._kokoro_instancia

    def _sintetizar_para_arquivo(self, info: InfoVoz, texto: str, destino_tmp: Path) -> None:
        if not tem_conteudo_pronunciavel(texto):
            audio.gravar_silencio(destino_tmp, duracao_seg=0.25)
            return

        if info.motor == "piper":
            buf = io.BytesIO()
            with self._lock_piper:
                voz = self._carregar_piper(info)
                with wave.open(buf, "wb") as wf:
                    voz.synthesize_wav(texto, wf)
            buf.seek(0)
            with wave.open(buf, "rb") as wf:
                taxa = wf.getframerate()
                frames = wf.readframes(wf.getnframes())
            amostras = np.frombuffer(frames, dtype=np.int16)
            if amostras.size == 0:
                audio.gravar_silencio(destino_tmp, duracao_seg=0.25)
            else:
                audio.gravar(destino_tmp, amostras, taxa)
        elif info.motor == "kokoro":
            with self._lock_kokoro:
                kokoro = self._carregar_kokoro(info)
                amostras, taxa = kokoro.create(
                    texto,
                    voice=info.nome_interno,
                    speed=1.0,
                    lang=info.lang,
                )
            if len(amostras) == 0:
                audio.gravar_silencio(destino_tmp, duracao_seg=0.25)
            else:
                audio.gravar(destino_tmp, amostras, int(taxa or audio.TAXA_PADRAO))
        else:
            raise ErroVoz(f"Motor de voz desconhecido: {info.motor}")

    def _itens_expressivos(
        self, livro_id: str, voz_id: str, frases: list[tuple[int, int, str]]
    ) -> list[expressivo.Item]:
        info = validar_voz(voz_id)
        itens: list[expressivo.Item] = []
        for cap, i, texto in frases:
            emocao, pausa = interpretar(texto)
            caminho, _ = self._caminho_cache(livro_id, info.id, f"v1|{emocao}|{pausa}|{texto}")
            itens.append(expressivo.Item(
                caminho, (livro_id, info.id), (cap, i), texto,
                info.nome_interno, emocao, pausa,
            ))
        return itens

    def reserva(
        self, livro_id: str, voz_id: str, frases: list[tuple[int, int, str]], velocidade: float
    ) -> dict:
        """Quanto áudio seguido já existe a partir da primeira de `frases`, sem sintetizar sob demanda."""
        total = pronto = 0.0
        seguido = True
        atual_pronta = False
        faltam = False
        for n, item in enumerate(self._itens_expressivos(livro_id, voz_id, frases)):
            if total >= TRECHO_SEG:
                break
            if not tem_conteudo_pronunciavel(item.texto):
                atual_pronta = atual_pronta or n == 0
                continue
            duracao = self._duracao(item.caminho)
            if duracao is None:
                faltam = True
                seguido = False
                total += len(item.texto) * SEG_POR_LETRA
                continue
            atual_pronta = atual_pronta or n == 0
            total += duracao
            pronto += duracao if seguido else 0.0
        ritmo = self.fila.ritmo
        atraso = max(0.0, 1.0 - 1.0 / (ritmo * velocidade))
        alvo = min(total, total * atraso + FOLGA_SEG) if faltam else 0.0
        return {
            "atual_pronta": atual_pronta,
            "pode_tocar": atual_pronta and pronto >= alvo - 0.5,
            "pronto_seg": round(pronto, 1),
            "alvo_seg": round(alvo, 1),
            "espera_seg": round(max(0.0, alvo - pronto) * ritmo),
        }

    def obter_amostra(self, voz_id: str | None = None, texto: str = TEXTO_AMOSTRA_VOZ) -> tuple[Path, bool]:
        """Sintetiza e mantém em cache uma amostra curta da voz escolhida (fora do cache de livros)."""
        info = validar_voz(voz_id)
        voz_dir = _RE_ID_SEGURO.sub("_", info.id)
        chave_texto = texto
        if info.motor == "chatterbox":
            emocao, pausa = interpretar(texto)
            chave_texto = f"v1|{emocao}|{pausa}|{texto}"
        digest = _hash_texto_voz(info.id, chave_texto)
        caminho = self.dir_cache / "_amostras" / f"{voz_dir}_{digest}.opus"
        if caminho.exists() and caminho.stat().st_size > 44:
            return caminho, True

        if info.motor == "chatterbox":
            emocao, pausa = interpretar(texto)
            item = expressivo.Item(
                caminho, ("_amostras", info.id), (0, 0), texto,
                info.nome_interno, emocao, pausa,
            )
            return self.fila.pedir([item], True).result(), False

        chave_voo = f"_amostra:{info.id}:{digest}"
        lock = self._obter_lock_voo(chave_voo)
        with lock:
            if caminho.exists() and caminho.stat().st_size > 44:
                return caminho, True
            caminho.parent.mkdir(parents=True, exist_ok=True)
            tmp_path = caminho.with_name(f".{caminho.name}.{os.getpid()}.{threading.get_ident()}.tmp")
            try:
                self._sintetizar_para_arquivo(info, texto, tmp_path)
                os.replace(tmp_path, caminho)
            finally:
                if tmp_path.exists():
                    try:
                        tmp_path.unlink()
                    except OSError:
                        pass
            return caminho, False

    def _duracao(self, caminho: Path) -> float | None:
        if caminho not in self._duracoes:
            try:
                self._duracoes[caminho] = audio.frames_em_taxa(caminho) / audio.TAXA_PADRAO
            except (OSError, RuntimeError):  # ainda não existe
                return None
        return self._duracoes[caminho] if caminho.exists() else None

    def obter_audio_expressivo(
        self,
        livro_id: str,
        voz_id: str,
        frases: list[tuple[int, int, str]],
        urgente: bool,
        fundo: bool = False,
    ) -> tuple[Path, bool]:
        """Áudio da primeira de `frases` (capítulo, frase, texto), adiantando as demais."""
        itens = self._itens_expressivos(livro_id, voz_id, frases)
        alvo = itens[0]
        falaveis = [x for x in itens if tem_conteudo_pronunciavel(x.texto)]
        alvo_pronto = alvo.caminho.exists() and alvo.caminho.stat().st_size > 44
        if alvo_pronto or alvo not in falaveis:
            pronto = alvo_pronto
            if not pronto:
                _gravar_silencio_atomico(alvo.caminho)
            # Já está pronta, mas a leitura chegou aqui: segue adiantando as próximas.
            faltam = [x for x in falaveis if not (x.caminho.exists() and x.caminho.stat().st_size > 44)]
            if faltam:
                self.fila.pedir(faltam, urgente, fundo)
            return alvo.caminho, pronto
        return self.fila.pedir(falaveis, urgente, fundo).result(), False

    def obter_audio(self, livro_id: str, voz_id: str | None, texto: str) -> tuple[Path, bool]:
        """Retorna (caminho_opus, cache_hit). Garante escrita atômica e síntese única."""
        info = validar_voz(voz_id)
        caminho, digest = self._caminho_cache(livro_id, info.id, texto)
        if caminho.exists() and caminho.stat().st_size > 44:
            return caminho, True

        chave_voo = f"{livro_id}:{info.id}:{digest}"
        lock = self._obter_lock_voo(chave_voo)
        with lock:
            if caminho.exists() and caminho.stat().st_size > 44:
                return caminho, True

            caminho.parent.mkdir(parents=True, exist_ok=True)
            tmp_path = caminho.with_name(f".{caminho.name}.{os.getpid()}.{threading.get_ident()}.tmp")
            try:
                self._sintetizar_para_arquivo(info, texto, tmp_path)
                os.replace(tmp_path, caminho)
            finally:
                if tmp_path.exists():
                    try:
                        tmp_path.unlink()
                    except OSError:
                        pass
            return caminho, False
