"""Gerador em segundo plano guiado pela regra da janela, fila única e exportação de capítulo em WAV."""

from __future__ import annotations

import logging
import os
import threading
import time
from collections.abc import Callable, Iterator
from pathlib import Path

import numpy as np
import soundfile as sf

from . import audio
from .biblioteca import Biblioteca
from .config import (
    BLOCO_ALVO_SEG_PADRAO,
    SALTO_CONFIRMACAO_SEG_PADRAO,
)
from .expressivo import Descartado, MotorIndisponivel
from .janela import Bloco, Config as ConfigJanela, Plano, planejar
from .vozes import VOZ_PADRAO, InfoVoz, Sintetizador, estimar_frase, validar_voz

logger = logging.getLogger(__name__)

JANELA_CEDER_SEG = 3.0
TAMANHO_LOTE_EXPRESSIVO = 8  # frase atual + 7 seguintes que faltam


class CapituloIncompletoError(Exception):
    """Capítulo ainda não possui todas as frases prontas no cache."""


class AudioIndisponivelError(Exception):
    """Áudio solicitado ainda não está pronto para reprodução."""


class _CaminhosWav(list):
    """Lista de caminhos de um capítulo WAV que mantém o capítulo protegido até o fim do stream."""

    def __init__(self, itens: list[Path], ao_liberar: Callable[[bool], None]) -> None:
        super().__init__(itens)
        self._ao_liberar = ao_liberar
        self._liberado = False

    def liberar(self, replanejar: bool = False) -> None:
        if not self._liberado:
            self._liberado = True
            self._ao_liberar(replanejar)

    def __del__(self) -> None:
        try:
            self.liberar(replanejar=False)
        except Exception:
            pass


def _escanear_pasta_cache(pasta: Path) -> tuple[set[str], int]:
    """Retorna (nomes_de_arquivos_prontos, total_bytes) sem fazer stat individual por frase."""
    prontos: set[str] = set()
    total_bytes = 0
    if not pasta.is_dir():
        return prontos, 0
    try:
        with os.scandir(pasta) as it:
            for entry in it:
                if entry.name.startswith("."):
                    continue
                try:
                    if not entry.is_file():
                        continue
                    st = entry.stat()
                except OSError:
                    continue
                total_bytes += st.st_size
                if st.st_size > 44:
                    prontos.add(entry.name)
    except OSError:
        pass
    return prontos, total_bytes


def _medir_arquivo_audio(caminho: Path) -> tuple[int, float] | None:
    """Retorna (bytes, duracao_seg) se o arquivo existe, é legível e tem duração > 0; senão None."""
    try:
        st = caminho.stat()
        if not caminho.is_file() or st.st_size <= 44:
            return None
        info = sf.info(str(caminho))
        if info.frames <= 0 or info.samplerate <= 0:
            return None
        dur = float(info.frames) / float(info.samplerate)
        if dur <= 0.0:
            return None
        return int(st.st_size), dur
    except (OSError, RuntimeError):
        return None


def dividir_capitulos_em_blocos(
    frases_por_cap: list[list[tuple[int, str]]],
    motor: str,
    alvo_bloco_seg: float = BLOCO_ALVO_SEG_PADRAO,
) -> list[dict]:
    """Divide cada capítulo em blocos de cerca de 15 min, sempre entre frases."""
    alvo = max(1.0, float(alvo_bloco_seg))
    blocos: list[dict] = []
    indice = 0

    for cap_idx, frases_cap in enumerate(frases_por_cap):
        if not frases_cap:
            continue
        inicio = frases_cap[0][0]
        fim = inicio
        seg_acc = 0.0
        bytes_acc = 0
        qtd = 0

        for frase_idx, texto in frases_cap:
            f_seg, f_bytes = estimar_frase(texto, motor)
            if qtd > 0 and seg_acc + f_seg > alvo:
                blocos.append({
                    "indice": indice,
                    "capitulo": cap_idx,
                    "frase_inicio": inicio,
                    "frase_fim": fim,
                    "estado": "pendente",
                    "bytes_estimado": max(1, bytes_acc),
                    "segundos_estimado": round(seg_acc, 3),
                    "bytes_real": None,
                    "segundos_real": None,
                })
                indice += 1
                inicio = frase_idx
                fim = frase_idx
                seg_acc = f_seg
                bytes_acc = f_bytes
                qtd = 1
            else:
                fim = frase_idx
                seg_acc += f_seg
                bytes_acc += f_bytes
                qtd += 1

        if qtd > 0:
            blocos.append({
                "indice": indice,
                "capitulo": cap_idx,
                "frase_inicio": inicio,
                "frase_fim": fim,
                "estado": "pendente",
                "bytes_estimado": max(1, bytes_acc),
                "segundos_estimado": round(seg_acc, 3),
                "bytes_real": None,
                "segundos_real": None,
            })
            indice += 1

    return blocos


def _bloco_para_posicao(blocos: list[dict], capitulo: int, frase: int) -> int:
    """Encontra o índice do bloco que contém (capitulo, frase)."""
    if not blocos:
        return 0
    for b in blocos:
        if b["capitulo"] == capitulo and b["frase_inicio"] <= frase <= b["frase_fim"]:
            return int(b["indice"])
    do_cap = [int(b["indice"]) for b in blocos if b["capitulo"] == capitulo]
    if do_cap:
        return do_cap[-1]
    depois = [int(b["indice"]) for b in blocos if b["capitulo"] > capitulo]
    if depois:
        return depois[0]
    return int(blocos[-1]["indice"])


def _eh_primeiro_bloco_do_capitulo(blocos: list[dict], capitulo: int, frase: int) -> bool:
    if not blocos:
        return True
    do_cap = [b for b in blocos if b["capitulo"] == capitulo]
    if not do_cap:
        return True
    bloco_pos = _bloco_para_posicao(blocos, capitulo, frase)
    return bloco_pos == int(do_cap[0]["indice"])


def _frases_do_bloco(
    frases_por_cap: list[list[tuple[int, str]]], bloco: dict
) -> list[tuple[int, int, str]]:
    cap_idx = int(bloco["capitulo"])
    if cap_idx < 0 or cap_idx >= len(frases_por_cap):
        return []
    f_ini = int(bloco["frase_inicio"])
    f_fim = int(bloco["frase_fim"])
    return [
        (cap_idx, frase_idx, texto)
        for frase_idx, texto in frases_por_cap[cap_idx]
        if f_ini <= frase_idx <= f_fim
    ]


def _blocos_para_janela(blocos_db: list[dict]) -> list[Bloco]:
    return [
        Bloco(
            indice=int(b["indice"]),
            capitulo=int(b["capitulo"]),
            bytes=int(b["bytes_real"]) if b["bytes_real"] is not None else int(b["bytes_estimado"]),
            segundos=float(b["segundos_real"]) if b["segundos_real"] is not None else float(b["segundos_estimado"]),
            pronto=(b["estado"] == "pronto"),
        )
        for b in blocos_db
    ]


def _formatar_mensagem_falhas(frases_falhas: list[tuple[int, int, str]]) -> str:
    n = len(frases_falhas)
    cap_idx, frase_idx, texto = frases_falhas[0]
    trecho = texto.strip()
    if len(trecho) > 80:
        trecho = trecho[:77].rstrip() + "..."
    if n == 1:
        return f'1 frase falhou ao preparar (capítulo {cap_idx + 1}, frase {frase_idx + 1}): "{trecho}"'
    return (
        f'{n} frases falharam ao preparar, incluindo '
        f'(capítulo {cap_idx + 1}, frase {frase_idx + 1}): "{trecho}"'
    )


class GeradorLivros:
    """Executa a geração de livros em segundo plano segundo a regra da janela, um trabalho por vez."""

    def __init__(
        self,
        biblioteca: Biblioteca,
        sintetizador: Sintetizador,
        janela_ceder_seg: float = JANELA_CEDER_SEG,
        cfg_janela: ConfigJanela | None = None,
        alvo_bloco_seg: float = BLOCO_ALVO_SEG_PADRAO,
        tempo_confirmacao_salto_seg: float = SALTO_CONFIRMACAO_SEG_PADRAO,
        relogio: Callable[[], float] | None = None,
    ) -> None:
        self.biblioteca = biblioteca
        self.sintetizador = sintetizador
        self.janela_ceder_seg = float(janela_ceder_seg)
        self.cfg_janela = cfg_janela or ConfigJanela()
        self.alvo_bloco_seg = float(alvo_bloco_seg)
        self.tempo_confirmacao_salto_seg = float(tempo_confirmacao_salto_seg)
        self._relogio: Callable[[], float] = relogio or time.monotonic

        self._cond = threading.Condition()
        self._fechado = False
        self._fio: threading.Thread | None = None
        self._atual: tuple[str, str] | None = None
        self._pausar_atual = False
        self._cancelados: set[tuple[str, str]] = set()
        self._livros_excluidos: set[str] = set()
        self._posicoes_alteradas: set[str] = set()
        self._locks_geracao: dict[tuple[str, str], threading.Lock] = {}
        self._blocos_falhos: dict[tuple[str, str], set[int]] = {}
        self._wav_em_uso: dict[tuple[str, str, int], int] = {}
        self._apagando_cap: set[tuple[str, str, int]] = set()
        self._ultimo_interativo = 0.0
        self._metricas: dict[tuple[str, str], dict[str, float]] = {}

        # Na subida, confere arquivos dos blocos marcados 'pronto' contra o disco.
        self._reconciliar_todas_geracoes_disco()

    def _obter_lock_geracao(self, livro_id: str, voz_id: str) -> threading.Lock:
        chave = (livro_id, voz_id)
        with self._cond:
            lock = self._locks_geracao.get(chave)
            if lock is None:
                lock = threading.Lock()
                self._locks_geracao[chave] = lock
            return lock

    def iniciar(self) -> None:
        """Inicia o fio trabalhador e retoma automaticamente trabalhos pendentes do SQLite."""
        with self._cond:
            if self._fechado:
                return
            if self._fio is None or not self._fio.is_alive():
                self._fio = threading.Thread(
                    target=self._trabalhar,
                    daemon=True,
                    name="narrador_geracao",
                )
                self._fio.start()
            self._cond.notify_all()

    def avisar_fim(self) -> None:
        """Primeira parte do encerramento: a falha das frases em curso deixa de contar como erro."""
        with self._cond:
            self._fechado = True
            self._cond.notify_all()

    def fechar(self) -> None:
        """Encerra o fio trabalhador sem alterar trabalhos em 'gerando' (para retomada ao reiniciar)."""
        with self._cond:
            self._fechado = True
            self._cond.notify_all()
            fio = self._fio
        if fio is not None and fio.is_alive():
            fio.join(timeout=5.0)

    def registrar_atividade_interativa(self) -> None:
        """Marca pedido de áudio interativo com voz não-chatterbox para o gerador ceder a vez."""
        with self._cond:
            self._ultimo_interativo = time.monotonic()

    # --- Controle de saltos e confirmação de posição ---

    def _posicao_confirmada(self, livro_id: str) -> bool:
        est = self.biblioteca.obter_estado_leitura(livro_id)
        if est is None:
            return True
        return not est["salto_ativo"]

    def registrar_progresso(self, livro_id: str, capitulo: int, frase: int) -> bool:
        """Valida e persiste posição + estado de salto na mesma transação e replaneja a janela."""
        vozes = [g["voz"] for g in self.biblioteca.listar_geracoes(livro_id=livro_id)]

        def _duracao_frase(cap_idx: int, frase_idx: int, texto: str) -> float:
            del cap_idx, frase_idx
            for voz_id in vozes:
                try:
                    caminho = self.sintetizador.caminho_frase(livro_id, voz_id, texto)
                    dur = self.sintetizador._duracao(caminho)
                    if dur is not None and dur > 0.0:
                        return float(dur)
                except Exception:
                    continue
            seg_est, _ = estimar_frase(texto, "piper")
            return float(seg_est)

        ok = self.biblioteca.atualizar_progresso_leitura(
            livro_id,
            capitulo,
            frase,
            tempo_confirmacao_salto_seg=self.tempo_confirmacao_salto_seg,
            agora=self._relogio(),
            duracao_frase_fn=_duracao_frase,
        )
        if not ok:
            return False
        with self._cond:
            self._posicoes_alteradas.add(livro_id)
        self.replanejar(livro_id)
        return True

    def notificar_progresso(
        self,
        livro_id: str,
        cap_anterior: int,
        frase_anterior: int,
        cap_novo: int,
        frase_novo: int,
    ) -> None:
        """Sinaliza alteração de posição já gravada no banco e dispara replanejamento."""
        del cap_anterior, frase_anterior, cap_novo, frase_novo
        with self._cond:
            self._posicoes_alteradas.add(livro_id)
        self.replanejar(livro_id)

    def _bloco_protegido_wav(self, livro_id: str, voz_id: str, bloco: dict) -> bool:
        cap = int(bloco["capitulo"])
        with self._cond:
            return self._wav_em_uso.get((livro_id, voz_id, cap), 0) > 0

    def replanejar(self, livro_id: str, voz_id: str | None = None) -> None:
        """Replaneja as gerações ativas, prontas ou com erro parcial do livro para a posição atual."""
        est_leitura = self.biblioteca.obter_estado_leitura(livro_id)
        if not est_leitura or est_leitura["status"] != "pronto":
            return
        frases_por_cap = self.biblioteca.obter_frases_livro(livro_id)
        if not frases_por_cap:
            return

        if voz_id is not None:
            reg = self.biblioteca.obter_geracao(livro_id, validar_voz(voz_id).id)
            geracoes = [reg] if reg else []
        else:
            geracoes = self.biblioteca.listar_geracoes(livro_id=livro_id)

        precisa_acordar = False
        for reg in geracoes:
            if reg["estado"] not in ("pronto", "gerando", "erro"):
                continue
            try:
                info = validar_voz(reg["voz"])
            except Exception:
                continue
            blocos_db = self._garantir_blocos(livro_id, info, frases_por_cap)
            if not blocos_db:
                continue
            plano = self._planejar_para_reg(est_leitura, reg, blocos_db)
            novo_ja_pronto = reg["ja_pronto"] or plano.pronto
            if plano.modo != reg["modo"] or novo_ja_pronto != reg["ja_pronto"]:
                self.biblioteca.atualizar_metadados_geracao(
                    livro_id, info.id, modo=plano.modo, ja_pronto=novo_ja_pronto
                )
            with self._cond:
                falhos = set(self._blocos_falhos.get((livro_id, info.id), set()))
            apagar_efetivo = [
                i for i in plano.apagar if not self._bloco_protegido_wav(livro_id, info.id, blocos_db[i])
            ]
            gerar_efetivo = [i for i in plano.gerar if i not in falhos]

            if reg["estado"] in ("pronto", "erro") and (apagar_efetivo or gerar_efetivo):
                # Em 'erro' de modo janela, acorda preservando a mensagem de falha visível.
                msg_manter = reg["mensagem"] if reg["estado"] == "erro" else reg["mensagem"]
                self.biblioteca.atualizar_estado_geracao(
                    livro_id,
                    info.id,
                    "gerando",
                    msg_manter,
                    modo=plano.modo,
                    ja_pronto=novo_ja_pronto,
                )
                precisa_acordar = True
            elif reg["estado"] == "gerando":
                precisa_acordar = True

        if precisa_acordar:
            with self._cond:
                self._posicoes_alteradas.add(livro_id)
                self.iniciar()
                self._cond.notify_all()

    # --- Blocos e planejamento ---

    def _reconciliar_blocos_disco(
        self,
        livro_id: str,
        info: InfoVoz,
        frases_por_cap: list[list[tuple[int, str]]],
        blocos_db: list[dict],
    ) -> list[dict]:
        """Confere que os arquivos de cada bloco 'pronto' existem e não estão vazios; falta volta a 'pendente'."""
        prontos_blocos = [b for b in blocos_db if b["estado"] == "pronto"]
        if not prontos_blocos:
            return blocos_db
        pasta = self.sintetizador.pasta_cache_voz(livro_id, info.id)
        prontos_nomes, _ = _escanear_pasta_cache(pasta)
        for b in prontos_blocos:
            frases_bloco = _frases_do_bloco(frases_por_cap, b)
            faltando = False
            if not frases_bloco:
                faltando = True
            else:
                for _, _, texto in frases_bloco:
                    caminho = self.sintetizador.caminho_frase(livro_id, info.id, texto)
                    if caminho.name not in prontos_nomes:
                        faltando = True
                        self.sintetizador._duracoes.pop(caminho, None)
            if faltando:
                self.biblioteca.atualizar_bloco_estado(livro_id, info.id, int(b["indice"]), "pendente")
                b["estado"] = "pendente"
        return blocos_db

    def _reconciliar_todas_geracoes_disco(self) -> None:
        """Na subida do servidor, reverte blocos 'pronto' com arquivos ausentes ou vazios para 'pendente'."""
        try:
            geracoes = self.biblioteca.listar_geracoes()
        except Exception:
            return
        for reg in geracoes:
            livro_id = reg["livro_id"]
            est_leitura = self.biblioteca.obter_estado_leitura(livro_id)
            if not est_leitura or est_leitura["status"] != "pronto":
                continue
            try:
                info = validar_voz(reg["voz"])
            except Exception:
                continue
            frases_por_cap = self.biblioteca.obter_frases_livro(livro_id)
            if not frases_por_cap:
                continue
            blocos_db = self.biblioteca.listar_blocos_geracao(livro_id, info.id)
            if not blocos_db:
                continue
            antes_prontos = {int(b["indice"]) for b in blocos_db if b["estado"] == "pronto"}
            blocos_db = self._reconciliar_blocos_disco(livro_id, info, frases_por_cap, blocos_db)
            depois_prontos = {int(b["indice"]) for b in blocos_db if b["estado"] == "pronto"}
            if antes_prontos != depois_prontos and reg["estado"] == "pronto":
                plano = self._planejar_para_reg(est_leitura, reg, blocos_db)
                if plano.gerar:
                    novo_ja_pronto = False if plano.modo == "inteiro" else reg["ja_pronto"]
                    self.biblioteca.atualizar_estado_geracao(
                        livro_id,
                        info.id,
                        "gerando",
                        reg["mensagem"],
                        modo=plano.modo,
                        ja_pronto=novo_ja_pronto,
                    )

    def _inspecionar_bloco_em_disco(
        self,
        livro_id: str,
        voz_id: str,
        frases_bloco: list[tuple[int, int, str]],
    ) -> tuple[bool, int, float]:
        """Verifica se todas as frases do bloco existem, são legíveis e têm duração > 0."""
        if not frases_bloco:
            return False, 0, 0.0
        bytes_por_arquivo: dict[Path, int] = {}
        segundos_total = 0.0
        for _, _, texto in frases_bloco:
            caminho = self.sintetizador.caminho_frase(livro_id, voz_id, texto)
            medida = _medir_arquivo_audio(caminho)
            if medida is None:
                return False, 0, 0.0
            tam, dur = medida
            bytes_por_arquivo[caminho] = tam
            segundos_total += dur
        if segundos_total <= 0.0:
            return False, 0, 0.0
        return True, sum(bytes_por_arquivo.values()), round(segundos_total, 3)

    def _garantir_blocos(
        self,
        livro_id: str,
        info: InfoVoz,
        frases_por_cap: list[list[tuple[int, str]]],
    ) -> list[dict]:
        """Retorna os blocos persistidos desta geração, criando-os uma única vez na primeira chamada."""
        existentes = self.biblioteca.listar_blocos_geracao(livro_id, info.id)
        if existentes:
            return existentes

        blocos_init = dividir_capitulos_em_blocos(frases_por_cap, info.motor, self.alvo_bloco_seg)
        for b in blocos_init:
            frases_bloco = _frases_do_bloco(frases_por_cap, b)
            ok, bytes_real, seg_real = self._inspecionar_bloco_em_disco(livro_id, info.id, frases_bloco)
            if ok:
                b["estado"] = "pronto"
                b["bytes_real"] = bytes_real
                b["segundos_real"] = seg_real
        return self.biblioteca.salvar_blocos_geracao_se_vazio(livro_id, info.id, blocos_init)

    def _planejar_para_reg(self, livro: dict, reg: dict, blocos_db: list[dict]) -> Plano:
        posicao = _bloco_para_posicao(blocos_db, livro.get("capitulo", 0), livro.get("frase", 0))
        if "salto_ativo" in livro:
            confirmada = not bool(livro["salto_ativo"])
        else:
            confirmada = self._posicao_confirmada(livro["id"])
        blocos_janela = _blocos_para_janela(blocos_db)
        return planejar(
            blocos=blocos_janela,
            posicao=posicao,
            modo=reg["modo"],
            ja_pronto=reg["ja_pronto"],
            confirmada=confirmada,
            cfg=self.cfg_janela,
            preservar=reg["preservar"],
        )

    def _calcular_porcentagem(
        self,
        livro_id: str,
        voz_id: str,
        frases_por_cap: list[list[tuple[int, str]]],
        blocos_db: list[dict],
        plano: Plano,
        posicao: int,
        ja_pronto: bool,
        prontos_nomes: set[str],
        prontas_total: int,
        total_frases: int,
    ) -> int:
        if plano.pronto:
            return 100
        if total_frases <= 0 or not blocos_db:
            return 100
        if plano.modo == "inteiro":
            pct = int(round((prontas_total / total_frases) * 100))
            return max(0, min(99, pct))

        # Modo janela ainda não pronto: mede o progresso dos blocos necessários para ficar pronto.
        gerar_set = set(plano.gerar)
        if not ja_pronto and gerar_set:
            fim_alvo = max(gerar_set)
            alvo_indices = [
                int(b["indice"])
                for b in blocos_db
                if posicao <= int(b["indice"]) <= fim_alvo
                and (b["estado"] == "pronto" or int(b["indice"]) in gerar_set)
            ]
        else:
            alvo_indices = [posicao] if posicao < len(blocos_db) else []

        alvo_prontas = 0
        alvo_total = 0
        for idx in alvo_indices:
            for _, _, texto in _frases_do_bloco(frases_por_cap, blocos_db[idx]):
                alvo_total += 1
                if self.sintetizador.caminho_frase(livro_id, voz_id, texto).name in prontos_nomes:
                    alvo_prontas += 1

        if alvo_total <= 0:
            return 0
        pct = int(round((alvo_prontas / alvo_total) * 100))
        return max(0, min(99, pct))

    # --- Consultas públicas e controle ---

    def obter_status(self, livro_id: str, voz_id: str | None = None) -> dict:
        info = validar_voz(voz_id)
        est_leitura = self.biblioteca.obter_estado_leitura(livro_id)
        if est_leitura is None:
            raise LookupError("Livro não encontrado.")
        frases_por_cap = self.biblioteca.obter_frases_livro(livro_id)
        if frases_por_cap is None:
            raise LookupError("Livro não encontrado.")

        pasta = self.sintetizador.pasta_cache_voz(livro_id, info.id)
        prontos_nomes, total_bytes = _escanear_pasta_cache(pasta)

        prontas = 0
        total = 0
        prontas_por_capitulo: list[int] = []
        for frases_cap in frases_por_cap:
            cap_prontas = 0
            for _, texto in frases_cap:
                total += 1
                nome = self.sintetizador.caminho_frase(livro_id, info.id, texto).name
                if nome in prontos_nomes:
                    cap_prontas += 1
                    prontas += 1
            prontas_por_capitulo.append(cap_prontas)

        reg = self.biblioteca.obter_geracao(livro_id, info.id)
        estado = reg["estado"] if reg else None
        mensagem = reg["mensagem"] if reg else ""

        if reg is not None:
            blocos_db = self._garantir_blocos(livro_id, info, frases_por_cap)
            if blocos_db:
                plano = self._planejar_para_reg(est_leitura, reg, blocos_db)
                posicao = _bloco_para_posicao(
                    blocos_db, est_leitura.get("capitulo", 0), est_leitura.get("frase", 0)
                )
                modo = plano.modo
                pronto = bool(plano.pronto)
                porcentagem = self._calcular_porcentagem(
                    livro_id,
                    info.id,
                    frases_por_cap,
                    blocos_db,
                    plano,
                    posicao,
                    reg["ja_pronto"],
                    prontos_nomes,
                    prontas,
                    total,
                )
                faltando_frases = 0
                for idx in plano.gerar:
                    for _, _, texto in _frases_do_bloco(frases_por_cap, blocos_db[idx]):
                        if self.sintetizador.caminho_frase(livro_id, info.id, texto).name not in prontos_nomes:
                            faltando_frases += 1
            else:
                modo = reg["modo"]
                pronto = estado == "pronto"
                porcentagem = 100 if pronto else 0
                faltando_frases = 0
        else:
            blocos_virtuais = dividir_capitulos_em_blocos(
                frases_por_cap, info.motor, self.alvo_bloco_seg
            )
            if blocos_virtuais:
                posicao = _bloco_para_posicao(
                    blocos_virtuais, est_leitura.get("capitulo", 0), est_leitura.get("frase", 0)
                )
                plano_prev = planejar(
                    blocos=_blocos_para_janela(blocos_virtuais),
                    posicao=posicao,
                    modo="inteiro",
                    ja_pronto=False,
                    confirmada=True,
                    cfg=self.cfg_janela,
                    preservar=False,
                )
                modo = plano_prev.modo
            else:
                modo = "inteiro"
            pronto = False
            porcentagem = 0
            faltando_frases = max(0, total - prontas)

        segundos_restantes: float | None = None
        if estado == "gerando" and faltando_frases > 0:
            with self._cond:
                m = self._metricas.get((livro_id, info.id))
                if m and m["amostras"] > 0:
                    media = m["tempo_total"] / m["amostras"]
                    segundos_restantes = round(max(0.0, faltando_frases * media), 1)
        elif estado == "gerando" and faltando_frases == 0:
            segundos_restantes = 0.0

        return {
            "estado": estado,
            "voz": info.id,
            "modo": modo,
            "pronto": pronto,
            "porcentagem": porcentagem,
            "prontas": prontas,
            "total": total,
            "bytes": total_bytes,
            "segundos_restantes": segundos_restantes,
            "mensagem": mensagem,
            "prontas_por_capitulo": prontas_por_capitulo,
        }

    def obter_audio_pronto_frase(
        self, livro_id: str, cap_idx: int, frase_idx: int, voz_id: str | None = None
    ) -> Path:
        """Entrega o caminho do áudio existente se o livro estiver pronto nesta voz; senão lança AudioIndisponivelError."""
        info = validar_voz(voz_id)
        texto = self.biblioteca.obter_texto_frase(livro_id, cap_idx, frase_idx)
        if texto is None:
            raise LookupError("Frase não encontrada neste capítulo.")

        est_leitura = self.biblioteca.obter_estado_leitura(livro_id)
        if est_leitura is None:
            raise LookupError("Livro não encontrado.")

        reg = self.biblioteca.obter_geracao(livro_id, info.id)
        if reg is None:
            raise AudioIndisponivelError(
                "Este livro ainda não foi preparado nesta voz. Prepare o livro antes de ouvir."
            )

        frases_por_cap = self.biblioteca.obter_frases_livro(livro_id) or []
        blocos_db = self._garantir_blocos(livro_id, info, frases_por_cap)
        if not blocos_db:
            raise AudioIndisponivelError("Este livro não possui frases prontas para reprodução.")

        plano = self._planejar_para_reg(est_leitura, reg, blocos_db)
        if not plano.pronto:
            raise AudioIndisponivelError(
                "Este livro ainda não está pronto nesta voz. Aguarde o preparo terminar para ouvir."
            )

        bloco_idx = _bloco_para_posicao(blocos_db, cap_idx, frase_idx)
        if blocos_db[bloco_idx]["estado"] != "pronto":
            raise AudioIndisponivelError(
                "O áudio deste trecho ainda não está pronto. Aguarde o preparo para ouvir."
            )

        caminho = self.sintetizador.caminho_frase(livro_id, info.id, texto)
        if _medir_arquivo_audio(caminho) is None:
            raise AudioIndisponivelError(
                "O áudio desta frase não está disponível no cache. Tente preparar o livro novamente."
            )
        return caminho

    def obter_reserva_existente(
        self,
        livro_id: str,
        cap_idx: int,
        frase_idx: int,
        voz_id: str | None,
        velocidade: float = 1.0,
    ) -> dict:
        """Consulta a reserva já existente em disco sem sintetizar sob demanda; 409 se não estiver pronto."""
        info = validar_voz(voz_id)
        # Valida existência da frase, prontidão do livro na voz e presença do áudio da frase.
        self.obter_audio_pronto_frase(livro_id, cap_idx, frase_idx, info.id)
        texto_frase = self.biblioteca.obter_texto_frase(livro_id, cap_idx, frase_idx)
        assert texto_frase is not None

        if info.motor != "chatterbox":
            return {
                "atual_pronta": True,
                "pode_tocar": True,
                "pronto_seg": 0.0,
                "alvo_seg": 0.0,
                "espera_seg": 0,
            }

        frases = [(cap_idx, frase_idx, texto_frase), *self.biblioteca.proximas_frases(livro_id, cap_idx, frase_idx, 400)]
        res = self.sintetizador.reserva(livro_id, info.id, frases, velocidade)
        return {
            "atual_pronta": True,
            "pode_tocar": True,
            "pronto_seg": res["pronto_seg"],
            "alvo_seg": 0.0,
            "espera_seg": 0,
        }

    def enriquecer_livros(self, livros: list[dict]) -> list[dict]:
        """Adiciona resumo das gerações registradas a cada livro da listagem da biblioteca."""
        todas = self.biblioteca.listar_geracoes()
        por_livro: dict[str, list[dict]] = {}
        for g in todas:
            por_livro.setdefault(g["livro_id"], []).append(g)

        for livro in livros:
            regs = por_livro.get(livro["id"], [])
            resumos: list[dict] = []
            if regs and livro.get("status") == "pronto":
                for g in regs:
                    voz_id = g["voz"]
                    try:
                        info = validar_voz(voz_id)
                        st = self.obter_status(livro["id"], info.id)
                    except Exception:
                        continue
                    resumos.append({
                        "voz": info.id,
                        "estado": st["estado"],
                        "modo": st["modo"],
                        "pronto": st["pronto"],
                        "porcentagem": st["porcentagem"],
                        "prontas": st["prontas"],
                        "total": st["total"],
                        "pct": st["porcentagem"],
                        "mensagem": st["mensagem"],
                    })
            livro["geracoes"] = resumos
        return livros

    def iniciar_ou_retomar(self, livro_id: str, voz_id: str | None = None) -> dict:
        info = validar_voz(voz_id)
        with self._obter_lock_geracao(livro_id, info.id):
            est_leitura = self.biblioteca.obter_estado_leitura(livro_id)
            if not est_leitura:
                raise LookupError("Livro não encontrado.")
            if est_leitura["status"] != "pronto":
                raise ValueError("Este livro ainda não terminou de ser importado.")

            frases_por_cap = self.biblioteca.obter_frases_livro(livro_id) or []
            reg_existente = self.biblioteca.obter_geracao(livro_id, info.id)
            if reg_existente is None:
                self.biblioteca.salvar_geracao(
                    livro_id, info.id, "gerando", "", renovar_fila=True, modo="inteiro", ja_pronto=False, preservar=False
                )
                reg_existente = self.biblioteca.obter_geracao(livro_id, info.id)

            blocos_db = self._garantir_blocos(livro_id, info, frases_por_cap)
            if not blocos_db:
                self.biblioteca.salvar_geracao(livro_id, info.id, "pronto", "", modo="inteiro", ja_pronto=True)
                return self.obter_status(livro_id, info.id)

            # Confere que os arquivos de todo bloco 'pronto' existem e não estão vazios (A2).
            blocos_db = self._reconciliar_blocos_disco(livro_id, info, frases_por_cap, blocos_db)

            assert reg_existente is not None
            plano = self._planejar_para_reg(est_leitura, reg_existente, blocos_db)
            novo_ja_pronto = reg_existente["ja_pronto"] or plano.pronto

            if not plano.apagar and not plano.gerar and plano.pronto:
                with self._cond:
                    self._blocos_falhos.pop((livro_id, info.id), None)
                self.biblioteca.salvar_geracao(
                    livro_id, info.id, "pronto", "", modo=plano.modo, ja_pronto=True
                )
                return self.obter_status(livro_id, info.id)

            with self._cond:
                self._livros_excluidos.discard(livro_id)
                self._cancelados.discard((livro_id, info.id))
                self._blocos_falhos.pop((livro_id, info.id), None)
                if self._atual == (livro_id, info.id):
                    self._pausar_atual = False
                self._metricas.pop((livro_id, info.id), None)
                self.biblioteca.salvar_geracao(
                    livro_id,
                    info.id,
                    "gerando",
                    "",
                    renovar_fila=True,
                    modo=plano.modo,
                    ja_pronto=False if plano.modo == "inteiro" else novo_ja_pronto,
                )
                self.iniciar()
                self._cond.notify_all()
        return self.obter_status(livro_id, info.id)

    def pausar(self, livro_id: str, voz_id: str | None = None) -> dict:
        livro = self.biblioteca.obter_livro(livro_id)
        if not livro:
            raise LookupError("Livro não encontrado.")

        alvo_voz: str
        if voz_id:
            alvo_voz = validar_voz(voz_id).id
        else:
            gerando = self.biblioteca.listar_geracoes(livro_id=livro_id, estado="gerando")
            if gerando:
                alvo_voz = gerando[0]["voz"]
            else:
                todas = self.biblioteca.listar_geracoes(livro_id=livro_id)
                alvo_voz = todas[-1]["voz"] if todas else VOZ_PADRAO

        with self._cond:
            reg = self.biblioteca.obter_geracao(livro_id, alvo_voz)
            if reg and reg["estado"] == "gerando":
                self.biblioteca.atualizar_estado_geracao(livro_id, alvo_voz, "pausado", reg["mensagem"])
            if self._atual == (livro_id, alvo_voz):
                self._pausar_atual = True
            self._cond.notify_all()
        self.sintetizador.fila.descartar_fundo(livro_id, alvo_voz)
        return self.obter_status(livro_id, alvo_voz)

    def _caminhos_protegidos_outras_vozes(
        self,
        livro_id: str,
        voz_excluida: str,
        frases_por_cap: list[list[tuple[int, str]]],
    ) -> set[Path]:
        protegidos: set[Path] = set()
        for outra in self.biblioteca.listar_geracoes(livro_id=livro_id):
            v = outra["voz"]
            if v == voz_excluida:
                continue
            try:
                validar_voz(v)
            except Exception:
                continue
            outros_blocos = self.biblioteca.listar_blocos_geracao(livro_id, v)
            if outros_blocos:
                for b in outros_blocos:
                    if b["estado"] in ("pronto", "gerando"):
                        for _, _, texto in _frases_do_bloco(frases_por_cap, b):
                            protegidos.add(self.sintetizador.caminho_frase(livro_id, v, texto).resolve())
            else:
                for frases_cap in frases_por_cap:
                    for _, texto in frases_cap:
                        protegidos.add(self.sintetizador.caminho_frase(livro_id, v, texto).resolve())
        return protegidos

    def cancelar_e_apagar(self, livro_id: str, voz_id: str | None = None) -> None:
        info = validar_voz(voz_id)
        chave = (livro_id, info.id)
        with self._obter_lock_geracao(livro_id, info.id):
            livro = self.biblioteca.obter_livro(livro_id)
            if not livro:
                raise LookupError("Livro não encontrado.")

            with self._cond:
                self._cancelados.add(chave)
                self._blocos_falhos.pop(chave, None)
                if self._atual == chave:
                    self._pausar_atual = True
                self.biblioteca.excluir_geracao(livro_id, info.id)
                self._metricas.pop(chave, None)
                self._cond.notify_all()
            self.sintetizador.fila.esquecer(livro_id, info.id)
            with self._cond:
                while self._atual == chave:
                    self._cond.wait(timeout=0.5)

            frases_por_cap = self.biblioteca.obter_frases_livro(livro_id) or []
            protegidos = self._caminhos_protegidos_outras_vozes(livro_id, info.id, frases_por_cap)
            raiz_cache_livro = self.sintetizador.pasta_cache_livro(livro_id).resolve()
            pasta = self.sintetizador.pasta_cache_voz(livro_id, info.id)

            if pasta.exists() and not pasta.is_symlink() and pasta.resolve().is_relative_to(raiz_cache_livro):
                for arq in list(pasta.iterdir()):
                    if arq.is_symlink():
                        continue
                    resolvido = arq.resolve()
                    if not resolvido.is_relative_to(raiz_cache_livro):
                        continue
                    if resolvido in protegidos:
                        continue
                    if arq.is_file():
                        arq.unlink(missing_ok=True)
                        self.sintetizador._duracoes.pop(arq, None)
                try:
                    pasta.rmdir()
                except OSError:
                    pass
            try:
                if pasta.parent.exists() and pasta.parent.resolve() == raiz_cache_livro:
                    pasta.parent.rmdir()  # só remove se vazia
            except OSError:
                pass

            with self._cond:
                self._cancelados.discard(chave)

    def cancelar_livro(self, livro_id: str) -> None:
        """Cancela todos os trabalhos do livro e aguarda a interrupção antes da exclusão dos arquivos."""
        with self._cond:
            self._livros_excluidos.add(livro_id)
            self._posicoes_alteradas.discard(livro_id)
            for k in [k for k in self._blocos_falhos if k[0] == livro_id]:
                self._blocos_falhos.pop(k, None)
            if self._atual is not None and self._atual[0] == livro_id:
                self._pausar_atual = True
            self.biblioteca.excluir_geracoes_livro(livro_id)
            for k in [k for k in self._metricas if k[0] == livro_id]:
                self._metricas.pop(k, None)
            self._cond.notify_all()
        self.sintetizador.fila.esquecer(livro_id)
        with self._cond:
            while self._atual is not None and self._atual[0] == livro_id:
                self._cond.wait(timeout=0.5)

    def _liberar_wav(self, livro_id: str, voz_id: str, cap_idx: int, deve_replanejar: bool) -> None:
        chave = (livro_id, voz_id, cap_idx)
        zerou = False
        with self._cond:
            atual = self._wav_em_uso.get(chave, 0)
            if atual <= 1:
                self._wav_em_uso.pop(chave, None)
                zerou = atual >= 1
            else:
                self._wav_em_uso[chave] = atual - 1
            self._cond.notify_all()
        if zerou and deve_replanejar and not self._fechado:
            try:
                self.replanejar(livro_id, voz_id)
            except Exception:
                pass

    def preparar_stream_capitulo_wav(
        self, livro_id: str, cap_idx: int, voz_id: str | None = None
    ) -> tuple[int, list[Path], str]:
        """Valida que o capítulo inteiro está pronto no cache, fixa-o contra apagamento e retorna (amostras, caminhos, titulo)."""
        info = validar_voz(voz_id)
        cap = self.biblioteca.obter_capitulo(livro_id, cap_idx)
        if not cap:
            raise LookupError("Capítulo não encontrado.")

        chave_wav = (livro_id, info.id, cap_idx)
        with self._cond:
            while chave_wav in self._apagando_cap:
                self._cond.wait(timeout=0.1)
            self._wav_em_uso[chave_wav] = self._wav_em_uso.get(chave_wav, 0) + 1

        try:
            caminhos: list[Path] = []
            for bloco in cap["blocos"]:
                for f in bloco["frases"]:
                    caminho = self.sintetizador.caminho_frase(livro_id, info.id, f["texto"])
                    if not caminho.exists() or caminho.stat().st_size <= 44:
                        raise CapituloIncompletoError(
                            "Este capítulo ainda não está completo. Prepare o livro primeiro para poder baixar."
                        )
                    caminhos.append(caminho)

            total_amostras = 0
            for caminho in caminhos:
                total_amostras += audio.frames_em_taxa(caminho, audio.TAXA_PADRAO)
        except BaseException:
            self._liberar_wav(livro_id, info.id, cap_idx, deve_replanejar=False)
            raise

        caminhos_pin = _CaminhosWav(
            caminhos,
            lambda repl: self._liberar_wav(livro_id, info.id, cap_idx, repl),
        )
        return total_amostras, caminhos_pin, cap.get("titulo") or f"capitulo-{cap_idx + 1}"

    @staticmethod
    def stream_capitulo_wav(total_amostras: int, caminhos: list[Path]) -> Iterator[bytes]:
        """Monta e transmite o capítulo inteiro em WAV PCM16 24 kHz sem gravar no disco."""
        try:
            yield audio.cabecalho_wav_pcm16(total_amostras, taxa=audio.TAXA_PADRAO, canais=1)
            emitidas = 0
            for caminho in caminhos:
                amostras, taxa = audio.ler(caminho)
                if taxa != audio.TAXA_PADRAO:
                    amostras = audio.reamostrar(amostras, taxa, audio.TAXA_PADRAO)
                restante = total_amostras - emitidas
                if restante <= 0:
                    break
                if amostras.size > restante:
                    amostras = amostras[:restante]
                emitidas += amostras.size
                yield audio.para_pcm16_bytes(amostras)
            if emitidas < total_amostras:
                yield audio.para_pcm16_bytes(np.zeros(total_amostras - emitidas, dtype=np.float32))
        finally:
            if hasattr(caminhos, "liberar"):
                caminhos.liberar(replanejar=True)

    # --- Loop interno do worker ---

    def _deve_parar(self, livro_id: str, voz_id: str) -> bool:
        with self._cond:
            return (
                self._fechado
                or self._pausar_atual
                or livro_id in self._livros_excluidos
                or (livro_id, voz_id) in self._cancelados
            )

    def _registrar_tempo_frase(self, livro_id: str, voz_id: str, duracao_seg: float, frases: int = 1) -> None:
        with self._cond:
            m = self._metricas.setdefault(
                (livro_id, voz_id), {"tempo_total": 0.0, "amostras": 0.0}
            )
            if m["amostras"] >= 20.0:
                m["tempo_total"] *= 0.85
                m["amostras"] *= 0.85
            m["tempo_total"] += max(0.001, duracao_seg)
            m["amostras"] += frases

    def _esperar_ceder_vez(self, livro_id: str, voz_id: str) -> bool:
        """Espera até passarem `janela_ceder_seg` do último pedido interativo. Retorna False se interrompido."""
        with self._cond:
            while True:
                if (
                    self._fechado
                    or self._pausar_atual
                    or livro_id in self._livros_excluidos
                    or (livro_id, voz_id) in self._cancelados
                ):
                    return False
                decorrido = time.monotonic() - self._ultimo_interativo
                falta = self.janela_ceder_seg - decorrido
                if falta <= 0:
                    return True
                self._cond.wait(timeout=min(falta, 0.5))

    def _trabalhar(self) -> None:
        while True:
            proximo: dict | None = None
            with self._cond:
                while not self._fechado:
                    try:
                        pendentes = self.biblioteca.listar_geracoes(estado="gerando")
                    except Exception as exc:  # noqa: BLE001
                        logger.exception("Erro ao consultar fila de gerações no SQLite: %s", exc)
                        self._cond.wait(timeout=1.0)
                        continue
                    validos = [
                        g for g in pendentes
                        if g["livro_id"] not in self._livros_excluidos
                        and (g["livro_id"], g["voz"]) not in self._cancelados
                    ]
                    if validos:
                        proximo = validos[0]
                        self._atual = (proximo["livro_id"], proximo["voz"])
                        self._pausar_atual = False
                        break
                    self._cond.wait(timeout=5.0)
                if self._fechado or proximo is None:
                    return

            livro_id = proximo["livro_id"]
            voz_id = proximo["voz"]
            esperar_pos_erro = False
            try:
                self._executar_trabalho(livro_id, voz_id)
            except Exception as exc:  # noqa: BLE001
                logger.exception("Erro inesperado na geração de %s (%s): %s", livro_id, voz_id, exc)
                if not self._deve_parar(livro_id, voz_id):
                    try:
                        self.biblioteca.atualizar_estado_geracao(
                            livro_id, voz_id, "erro", f"Erro ao preparar livro: {exc}"
                        )
                    except Exception as exc2:  # noqa: BLE001
                        logger.exception(
                            "Falha ao gravar estado de erro de %s (%s) no SQLite: %s",
                            livro_id, voz_id, exc2,
                        )
                        esperar_pos_erro = True
            finally:
                with self._cond:
                    self._atual = None
                    self._pausar_atual = False
                    self._cond.notify_all()
            if esperar_pos_erro:
                with self._cond:
                    if not self._fechado:
                        self._cond.wait(timeout=0.5)

    def _apagar_blocos(
        self,
        livro_id: str,
        voz_id: str,
        frases_por_cap: list[list[tuple[int, str]]],
        blocos_db: list[dict],
        indices_apagar: list[int],
        indices_gerar: list[int],
    ) -> None:
        """Apaga arquivos dos blocos planejados, reconferindo posição e downloads WAV antes de cada remoção."""
        del indices_gerar
        if not indices_apagar:
            return

        raiz_cache_livro = self.sintetizador.pasta_cache_livro(livro_id).resolve()

        for idx in indices_apagar:
            if self._deve_parar(livro_id, voz_id):
                return
            if idx < 0 or idx >= len(blocos_db):
                continue

            cap_bloco = int(blocos_db[idx]["capitulo"])
            chave_cap = (livro_id, voz_id, cap_bloco)
            with self._cond:
                if self._wav_em_uso.get(chave_cap, 0) > 0:
                    # A10: capítulo sendo baixado em WAV não pode ser apagado.
                    continue
                caps_wav_em_uso = {
                    c for (l, v, c), n in self._wav_em_uso.items()
                    if l == livro_id and v == voz_id and n > 0
                }
                self._apagando_cap.add(chave_cap)

            try:
                # A9: reconferir a posição e o plano atuais antes de marcar apagado ou dar unlink.
                est_leitura = self.biblioteca.obter_estado_leitura(livro_id)
                reg_atual = self.biblioteca.obter_geracao(livro_id, voz_id)
                blocos_atual = self.biblioteca.listar_blocos_geracao(livro_id, voz_id)
                if not est_leitura or not reg_atual or not blocos_atual:
                    return
                plano_atual = self._planejar_para_reg(est_leitura, reg_atual, blocos_atual)
                if idx not in plano_atual.apagar:
                    return

                set_apagar_atual = set(plano_atual.apagar)
                set_gerar_atual = set(plano_atual.gerar)
                protegidos = self._caminhos_protegidos_outras_vozes(livro_id, voz_id, frases_por_cap)
                for b in blocos_atual:
                    idx_b = int(b["indice"])
                    cap_b = int(b["capitulo"])
                    mantido = (
                        (b["estado"] in ("pronto", "gerando") and idx_b not in set_apagar_atual)
                        or (idx_b in set_gerar_atual)
                        or (cap_b in caps_wav_em_uso and b["estado"] in ("pronto", "gerando"))
                    )
                    if not mantido:
                        continue
                    for _, _, texto in _frases_do_bloco(frases_por_cap, b):
                        protegidos.add(self.sintetizador.caminho_frase(livro_id, voz_id, texto).resolve())

                # A3: marca o bloco 'apagado' no banco ANTES de remover os arquivos do disco.
                self.biblioteca.atualizar_bloco_estado(livro_id, voz_id, idx, "apagado")

                bloco = blocos_atual[idx]
                for _, _, texto in _frases_do_bloco(frases_por_cap, bloco):
                    est_agora = self.biblioteca.obter_estado_leitura(livro_id)
                    if est_agora is not None:
                        pos_agora = _bloco_para_posicao(
                            blocos_atual, est_agora["capitulo"], est_agora["frase"]
                        )
                        if pos_agora == idx:
                            return
                    caminho = self.sintetizador.caminho_frase(livro_id, voz_id, texto)
                    if caminho.is_symlink():
                        logger.warning("Recusando apagar link simbólico no cache: %s", caminho)
                        continue
                    resolvido = caminho.resolve()
                    if not resolvido.is_relative_to(raiz_cache_livro):
                        logger.warning("Recusando apagar fora da pasta de cache do livro: %s", resolvido)
                        continue
                    if resolvido in protegidos:
                        continue
                    caminho.unlink(missing_ok=True)
                    self.sintetizador._duracoes.pop(caminho, None)
            finally:
                with self._cond:
                    self._apagando_cap.discard(chave_cap)
                    self._cond.notify_all()

    def _executar_trabalho(self, livro_id: str, voz_id: str) -> None:
        info = validar_voz(voz_id)
        frases_por_cap = self.biblioteca.obter_frases_livro(livro_id)
        if frases_por_cap is None:
            return

        with self._cond:
            blocos_falhos: set[int] = set(self._blocos_falhos.get((livro_id, info.id), set()))
        frases_falhas: list[tuple[int, int, str]] = []

        while True:
            if self._deve_parar(livro_id, info.id):
                return

            with self._cond:
                self._posicoes_alteradas.discard(livro_id)

            est_leitura = self.biblioteca.obter_estado_leitura(livro_id)
            reg = self.biblioteca.obter_geracao(livro_id, info.id)
            if not est_leitura or not reg:
                return
            pos_esperada = (
                est_leitura["capitulo"],
                est_leitura["frase"],
                est_leitura["salto_ativo"],
            )

            blocos_db = self._garantir_blocos(livro_id, info, frases_por_cap)
            if not blocos_db:
                self.biblioteca.atualizar_estado_geracao(
                    livro_id,
                    info.id,
                    "pronto",
                    "",
                    modo="inteiro",
                    ja_pronto=True,
                    estado_esperado="gerando",
                )
                return

            plano = self._planejar_para_reg(est_leitura, reg, blocos_db)
            novo_ja_pronto = reg["ja_pronto"] or plano.pronto
            if plano.modo != reg["modo"] or novo_ja_pronto != reg["ja_pronto"]:
                self.biblioteca.atualizar_metadados_geracao(
                    livro_id, info.id, modo=plano.modo, ja_pronto=novo_ja_pronto
                )

            apagar_efetivo = [
                i for i in plano.apagar if not self._bloco_protegido_wav(livro_id, info.id, blocos_db[i])
            ]
            if apagar_efetivo:
                self._apagar_blocos(
                    livro_id, info.id, frases_por_cap, blocos_db, apagar_efetivo, plano.gerar
                )
                if self._deve_parar(livro_id, info.id):
                    return

            restantes_gerar = [i for i in plano.gerar if i not in blocos_falhos]
            if not restantes_gerar:
                with self._cond:
                    mudou = livro_id in self._posicoes_alteradas
                if mudou:
                    continue

                msg_final = _formatar_mensagem_falhas(frases_falhas) if frases_falhas else reg["mensagem"]
                estado_final = "erro" if plano.gerar else "pronto"
                # B1: confere atomicamente no banco se a posição/salto não mudou antes de concluir.
                gravou = self.biblioteca.atualizar_estado_geracao(
                    livro_id,
                    info.id,
                    estado_final,
                    msg_final,
                    modo=plano.modo,
                    ja_pronto=novo_ja_pronto or plano.pronto,
                    estado_esperado="gerando",
                    posicao_esperada=pos_esperada,
                )
                if not gravou:
                    reg_agora = self.biblioteca.obter_geracao(livro_id, info.id)
                    if not reg_agora or reg_agora["estado"] != "gerando":
                        return
                    continue
                return

            idx_gerar = restantes_gerar[0]
            bloco_alvo = blocos_db[idx_gerar]
            self.biblioteca.atualizar_bloco_estado(livro_id, info.id, idx_gerar, "gerando")

            frases_bloco = _frases_do_bloco(frases_por_cap, bloco_alvo)
            if info.motor == "chatterbox":
                falhas_bloco, interrompido = self._gerar_bloco_expressivo(
                    livro_id, info.id, frases_bloco
                )
            else:
                falhas_bloco, interrompido = self._gerar_bloco_padrao(
                    livro_id, info.id, frases_bloco
                )

            if interrompido or self._deve_parar(livro_id, info.id):
                self.biblioteca.atualizar_bloco_estado(livro_id, info.id, idx_gerar, "pendente")
                if self._deve_parar(livro_id, info.id):
                    return
                # B3: pausado e retomado antes do retorno -> segue o loop sem erro falso.
                continue

            if falhas_bloco:
                self.biblioteca.atualizar_bloco_estado(livro_id, info.id, idx_gerar, "pendente")
                blocos_falhos.add(idx_gerar)
                with self._cond:
                    self._blocos_falhos.setdefault((livro_id, info.id), set()).add(idx_gerar)
                frases_falhas.extend(falhas_bloco)
                self.biblioteca.atualizar_estado_geracao(
                    livro_id,
                    info.id,
                    "gerando",
                    _formatar_mensagem_falhas(frases_falhas),
                    estado_esperado="gerando",
                )
                continue

            # Bloco só fica pronto com todas as frases presentes, legíveis e com duração > 0.
            ok, bytes_real, seg_real = self._inspecionar_bloco_em_disco(
                livro_id, info.id, frases_bloco
            )
            if ok:
                self.biblioteca.atualizar_bloco_estado(
                    livro_id,
                    info.id,
                    idx_gerar,
                    "pronto",
                    bytes_real=bytes_real,
                    segundos_real=seg_real,
                )
            else:
                self.biblioteca.atualizar_bloco_estado(livro_id, info.id, idx_gerar, "pendente")
                blocos_falhos.add(idx_gerar)
                with self._cond:
                    self._blocos_falhos.setdefault((livro_id, info.id), set()).add(idx_gerar)
                # Identifica qual frase ficou inválida/sem duração.
                faltando = [
                    (c, f, t)
                    for c, f, t in frases_bloco
                    if _medir_arquivo_audio(self.sintetizador.caminho_frase(livro_id, info.id, t)) is None
                ]
                frases_falhas.extend(faltando or frases_bloco[:1])
                self.biblioteca.atualizar_estado_geracao(
                    livro_id,
                    info.id,
                    "gerando",
                    _formatar_mensagem_falhas(frases_falhas),
                    estado_esperado="gerando",
                )

    def _gerar_bloco_padrao(
        self, livro_id: str, voz_id: str, frases_bloco: list[tuple[int, int, str]]
    ) -> tuple[list[tuple[int, int, str]], bool]:
        falhas: list[tuple[int, int, str]] = []
        for cap_idx, frase_idx, texto in frases_bloco:
            if self._deve_parar(livro_id, voz_id):
                return falhas, True
            caminho = self.sintetizador.caminho_frase(livro_id, voz_id, texto)
            if _medir_arquivo_audio(caminho) is not None:
                continue
            if not self._esperar_ceder_vez(livro_id, voz_id):
                return falhas, True

            sucesso = False
            for tentativa in range(2):
                if self._deve_parar(livro_id, voz_id):
                    return falhas, True
                t0 = time.monotonic()
                try:
                    _, hit = self.sintetizador.obter_audio(livro_id, voz_id, texto)
                    if _medir_arquivo_audio(caminho) is None:
                        caminho.unlink(missing_ok=True)
                        raise RuntimeError("Áudio gerado está vazio ou sem duração.")
                    sucesso = True
                    if not hit:
                        self._registrar_tempo_frase(livro_id, voz_id, time.monotonic() - t0)
                    break
                except Exception as exc:  # noqa: BLE001
                    logger.warning(
                        "Falha (%d/2) ao gerar %s cap=%d frase=%d voz=%s: %s",
                        tentativa + 1, livro_id, cap_idx, frase_idx, voz_id, exc,
                    )
                    if tentativa == 0:
                        time.sleep(0.05)

            if self._deve_parar(livro_id, voz_id):
                return falhas, True
            if not sucesso:
                falhas.append((cap_idx, frase_idx, texto))
        return falhas, False

    def _gerar_bloco_expressivo(
        self, livro_id: str, voz_id: str, frases_bloco: list[tuple[int, int, str]]
    ) -> tuple[list[tuple[int, int, str]], bool]:
        falhas: list[tuple[int, int, str]] = []
        n = len(frases_bloco)
        idx = 0
        while idx < n:
            if self._deve_parar(livro_id, voz_id):
                return falhas, True

            cap_idx, frase_idx, texto = frases_bloco[idx]
            caminho = self.sintetizador.caminho_frase(livro_id, voz_id, texto)
            if _medir_arquivo_audio(caminho) is not None:
                idx += 1
                continue

            lote: list[tuple[int, int, str]] = [(cap_idx, frase_idx, texto)]
            vistos_nomes = {caminho.name}
            j = idx + 1
            while j < n and len(lote) < TAMANHO_LOTE_EXPRESSIVO:
                c2, f2, t2 = frases_bloco[j]
                cam2 = self.sintetizador.caminho_frase(livro_id, voz_id, t2)
                if cam2.name not in vistos_nomes and _medir_arquivo_audio(cam2) is None:
                    lote.append((c2, f2, t2))
                    vistos_nomes.add(cam2.name)
                j += 1

            sucesso = descartado = False
            for tentativa in range(2):
                if self._deve_parar(livro_id, voz_id):
                    return falhas, True
                t0 = time.monotonic()
                try:
                    _, hit = self.sintetizador.obter_audio_expressivo(
                        livro_id, voz_id, lote, urgente=False, fundo=True
                    )
                    if _medir_arquivo_audio(caminho) is None:
                        caminho.unlink(missing_ok=True)
                        raise RuntimeError("Áudio expressivo gerado está vazio ou sem duração.")
                    sucesso = True
                    if not hit:
                        prontas = sum(
                            _medir_arquivo_audio(self.sintetizador.caminho_frase(livro_id, voz_id, t)) is not None
                            for _, _, t in lote
                        )
                        self._registrar_tempo_frase(livro_id, voz_id, time.monotonic() - t0, max(1, prontas))
                    break
                except MotorIndisponivel:
                    raise
                except Descartado:
                    descartado = True
                    break
                except Exception as exc:  # noqa: BLE001
                    logger.warning(
                        "Falha expressiva (%d/2) ao gerar %s cap=%d frase=%d voz=%s: %s",
                        tentativa + 1, livro_id, cap_idx, frase_idx, voz_id, exc,
                    )
                    if tentativa == 0:
                        time.sleep(0.05)

            if self._deve_parar(livro_id, voz_id):
                return falhas, True
            if descartado:
                time.sleep(0.05)
                continue
            if not sucesso:
                falhas.append((cap_idx, frase_idx, texto))
            idx += 1
        return falhas, False
