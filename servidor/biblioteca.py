"""Persistência da biblioteca de livros em SQLite e gerenciamento de arquivos."""

from __future__ import annotations

import hashlib
import json
import os
import shutil
import sqlite3
import threading
import time
import uuid
from collections.abc import Callable
from datetime import datetime, timezone
from pathlib import Path

from .config import SALTO_CONFIRMACAO_SEG_PADRAO
from .extratores.modelos import CapituloExtraido, LivroExtraido
from .texto import dividir_em_frases, limpar_linha

MAX_PASSO_CONTIGUO_FRASES = 3


def _agora_iso() -> str:
    return datetime.now(timezone.utc).isoformat()


def derivar_cor(livro_id: str) -> int:
    """Deriva um inteiro estável de 0 a 7 a partir do id do livro."""
    digest = hashlib.sha256(livro_id.encode("utf-8")).digest()
    return digest[0] % 8


def gerar_id_livro() -> str:
    return uuid.uuid4().hex[:16]


def calcular_progresso_pct(capitulo: int, frase: int, frases_por_capitulo: list[int]) -> float:
    """Percentual de 0 a 100 do livro lido até a frase atual, somando os capítulos anteriores."""
    total = sum(frases_por_capitulo)
    if total <= 0:
        return 0.0
    cap = min(max(0, int(capitulo)), len(frases_por_capitulo))
    anteriores = sum(frases_por_capitulo[:cap])
    dentro = 0
    if cap < len(frases_por_capitulo):
        dentro = min(max(0, int(frase)), frases_por_capitulo[cap])
    return round(100.0 * (anteriores + dentro) / total, 2)


class Biblioteca:
    """Gerencia metadados, capítulos, capas, progresso e limpeza de cache."""

    def __init__(self, dir_dados: Path) -> None:
        self.dir_dados = dir_dados
        self.dir_uploads = dir_dados / "uploads"
        self.dir_capas = dir_dados / "capas"
        self.dir_cache = dir_dados / "cache"
        self.db_path = dir_dados / "narrador.db"

        for d in (self.dir_dados, self.dir_uploads, self.dir_capas, self.dir_cache):
            d.mkdir(parents=True, exist_ok=True)

        self._lock = threading.Lock()
        self._ultimo_progresso_em: dict[str, float] = {}
        self._conn = sqlite3.connect(str(self.db_path), check_same_thread=False)
        self._conn.row_factory = sqlite3.Row
        with self._lock:
            self._conn.execute("PRAGMA journal_mode=WAL;")
            self._conn.execute("PRAGMA foreign_keys=ON;")
            self._criar_tabelas()
            self._recuperar_interrompidos()

    def fechar(self) -> None:
        with self._lock:
            self._conn.close()

    def _pasta_tem_audio_antigo(self, pasta: Path) -> bool:
        if not pasta.is_dir():
            return False
        try:
            with os.scandir(pasta) as it:
                for entry in it:
                    if entry.name.startswith("."):
                        continue
                    nome = entry.name.lower()
                    if not (nome.endswith(".opus") or nome.endswith(".wav")):
                        continue
                    try:
                        if entry.is_file() and entry.stat().st_size > 44:
                            return True
                    except OSError:
                        continue
        except OSError:
            return False
        return False

    def _preservar_cache_antigo_sem_geracao(self) -> None:
        """Na migração única de banco antigo, preserva cache existente sem linha em geracoes."""
        from .vozes import VOZES_DISPONIVEIS, _RE_ID_SEGURO

        livros_rows = self._conn.execute("SELECT id FROM livros").fetchall()
        if not livros_rows:
            return
        existentes = {
            (row["livro_id"], row["voz"])
            for row in self._conn.execute("SELECT livro_id, voz FROM geracoes").fetchall()
        }
        agora = _agora_iso()
        for row in livros_rows:
            livro_id = row["id"]
            pasta_livro = self.dir_cache / _RE_ID_SEGURO.sub("_", livro_id)
            if not pasta_livro.is_dir():
                continue
            for v in VOZES_DISPONIVEIS:
                if (livro_id, v.id) in existentes:
                    continue
                pasta_voz = pasta_livro / _RE_ID_SEGURO.sub("_", v.id)
                if self._pasta_tem_audio_antigo(pasta_voz):
                    self._conn.execute(
                        """
                        INSERT OR IGNORE INTO geracoes (
                            livro_id, voz, estado, mensagem, modo, ja_pronto, preservar, criado_em, atualizado_em
                        ) VALUES (?, ?, 'pausado', '', 'inteiro', 0, 1, ?, ?)
                        """,
                        (livro_id, v.id, agora, agora),
                    )

    def _criar_tabelas(self) -> None:
        tabelas_existentes = {
            row["name"]
            for row in self._conn.execute(
                "SELECT name FROM sqlite_master WHERE type = 'table'"
            ).fetchall()
        }
        livros_existia = "livros" in tabelas_existentes
        geracoes_existia = "geracoes" in tabelas_existentes
        colunas_livros = (
            {row["name"] for row in self._conn.execute("PRAGMA table_info(livros)").fetchall()}
            if livros_existia
            else set()
        )
        colunas_geracoes = (
            {row["name"] for row in self._conn.execute("PRAGMA table_info(geracoes)").fetchall()}
            if geracoes_existia
            else set()
        )
        migrando_antigo = (
            (geracoes_existia and "preservar" not in colunas_geracoes)
            or (livros_existia and not geracoes_existia)
        )
        adicionando_salto = livros_existia and "salto_ativo" not in colunas_livros

        # Transação explícita com isolation_level=None garante DDL (ALTER/CREATE) e DML (UPDATE/INSERT) atômicos.
        orig_iso = self._conn.isolation_level
        self._conn.isolation_level = None
        try:
            self._conn.execute("BEGIN IMMEDIATE")
            self._conn.execute("""
                CREATE TABLE IF NOT EXISTS livros (
                    id TEXT PRIMARY KEY,
                    titulo TEXT NOT NULL,
                    autor TEXT NOT NULL DEFAULT '',
                    formato TEXT NOT NULL,
                    status TEXT NOT NULL,
                    etapa TEXT NOT NULL DEFAULT '',
                    fracao REAL NOT NULL DEFAULT 0.0,
                    erro TEXT,
                    tem_capa INTEGER NOT NULL DEFAULT 0,
                    cor INTEGER NOT NULL DEFAULT 0,
                    capitulo INTEGER NOT NULL DEFAULT 0,
                    frase INTEGER NOT NULL DEFAULT 0,
                    salto_ativo INTEGER NOT NULL DEFAULT 0,
                    salto_cap_confirmado INTEGER NOT NULL DEFAULT 0,
                    salto_ouvido_seg REAL NOT NULL DEFAULT 0.0,
                    total_caracteres INTEGER NOT NULL DEFAULT 0,
                    criado_em TEXT NOT NULL,
                    aberto_em TEXT
                )
            """)
            self._conn.execute("""
                CREATE TABLE IF NOT EXISTS capitulos (
                    livro_id TEXT NOT NULL,
                    indice INTEGER NOT NULL,
                    titulo TEXT NOT NULL,
                    frases_count INTEGER NOT NULL,
                    caracteres INTEGER NOT NULL,
                    blocos_json TEXT NOT NULL,
                    PRIMARY KEY (livro_id, indice),
                    FOREIGN KEY (livro_id) REFERENCES livros(id) ON DELETE CASCADE
                )
            """)
            self._conn.execute("""
                CREATE TABLE IF NOT EXISTS geracoes (
                    livro_id TEXT NOT NULL,
                    voz TEXT NOT NULL,
                    estado TEXT NOT NULL,
                    mensagem TEXT NOT NULL DEFAULT '',
                    modo TEXT NOT NULL DEFAULT 'inteiro',
                    ja_pronto INTEGER NOT NULL DEFAULT 0,
                    preservar INTEGER NOT NULL DEFAULT 0,
                    criado_em TEXT NOT NULL,
                    atualizado_em TEXT NOT NULL,
                    PRIMARY KEY (livro_id, voz),
                    FOREIGN KEY (livro_id) REFERENCES livros(id) ON DELETE CASCADE
                )
            """)
            self._conn.execute("""
                CREATE TABLE IF NOT EXISTS blocos_geracao (
                    livro_id TEXT NOT NULL,
                    voz TEXT NOT NULL,
                    indice INTEGER NOT NULL,
                    capitulo INTEGER NOT NULL,
                    frase_inicio INTEGER NOT NULL,
                    frase_fim INTEGER NOT NULL,
                    estado TEXT NOT NULL DEFAULT 'pendente',
                    bytes_estimado INTEGER NOT NULL,
                    segundos_estimado REAL NOT NULL,
                    bytes_real INTEGER,
                    segundos_real REAL,
                    PRIMARY KEY (livro_id, voz, indice),
                    FOREIGN KEY (livro_id, voz) REFERENCES geracoes(livro_id, voz) ON DELETE CASCADE
                )
            """)

            if livros_existia:
                if "salto_ativo" not in colunas_livros:
                    self._conn.execute(
                        "ALTER TABLE livros ADD COLUMN salto_ativo INTEGER NOT NULL DEFAULT 0"
                    )
                if "salto_cap_confirmado" not in colunas_livros:
                    self._conn.execute(
                        "ALTER TABLE livros ADD COLUMN salto_cap_confirmado INTEGER NOT NULL DEFAULT 0"
                    )
                if "salto_ouvido_seg" not in colunas_livros:
                    self._conn.execute(
                        "ALTER TABLE livros ADD COLUMN salto_ouvido_seg REAL NOT NULL DEFAULT 0.0"
                    )
                if adicionando_salto:
                    self._conn.execute(
                        "UPDATE livros SET salto_cap_confirmado = capitulo, salto_ativo = 0, salto_ouvido_seg = 0.0"
                    )

            if geracoes_existia:
                if "modo" not in colunas_geracoes:
                    self._conn.execute(
                        "ALTER TABLE geracoes ADD COLUMN modo TEXT NOT NULL DEFAULT 'inteiro'"
                    )
                if "ja_pronto" not in colunas_geracoes:
                    self._conn.execute(
                        "ALTER TABLE geracoes ADD COLUMN ja_pronto INTEGER NOT NULL DEFAULT 0"
                    )
                if "preservar" not in colunas_geracoes:
                    self._conn.execute(
                        "ALTER TABLE geracoes ADD COLUMN preservar INTEGER NOT NULL DEFAULT 0"
                    )

            if migrando_antigo:
                # Toda geração que já existia antes desta versão é preservada em modo inteiro.
                self._conn.execute(
                    """
                    UPDATE geracoes
                    SET preservar = 1,
                        modo = 'inteiro',
                        ja_pronto = CASE WHEN estado = 'pronto' THEN 1 ELSE ja_pronto END
                    """
                )
                # Cache antigo ouvido sob demanda (sem linha em geracoes) também é preservado uma única vez.
                self._preservar_cache_antigo_sem_geracao()

            self._conn.execute("COMMIT")
        except BaseException:
            if self._conn.in_transaction:
                try:
                    self._conn.execute("ROLLBACK")
                except Exception:
                    pass
            raise
        finally:
            self._conn.isolation_level = orig_iso

    def _recuperar_interrompidos(self) -> None:
        """Se o servidor caiu durante uma importação ou no meio de um bloco, recupera o estado."""
        self._conn.execute(
            """
            UPDATE livros
            SET status = 'erro',
                etapa = 'erro',
                erro = 'Importação interrompida porque o servidor foi reiniciado. Tente importar novamente.'
            WHERE status = 'processando'
            """
        )
        self._conn.execute(
            """
            UPDATE blocos_geracao
            SET estado = 'pendente'
            WHERE estado = 'gerando'
            """
        )
        self._conn.commit()

    @staticmethod
    def _row_para_livro(row: sqlite3.Row, frases_por_capitulo: list[int] | None = None) -> dict:
        return {
            "id": row["id"],
            "titulo": row["titulo"],
            "autor": row["autor"],
            "formato": row["formato"],
            "status": row["status"],
            "etapa": row["etapa"],
            "fracao": float(row["fracao"]),
            "erro": row["erro"],
            "tem_capa": bool(row["tem_capa"]),
            "cor": int(row["cor"]),
            "capitulo": int(row["capitulo"]),
            "frase": int(row["frase"]),
            "progresso_pct": calcular_progresso_pct(
                int(row["capitulo"]), int(row["frase"]), frases_por_capitulo or []
            ),
            "total_caracteres": int(row["total_caracteres"]),
            "criado_em": row["criado_em"],
            "aberto_em": row["aberto_em"],
        }

    def _frases_por_livro(self, livro_id: str | None = None) -> dict[str, list[int]]:
        """Contagem de frases de cada capítulo, sem ler os blocos. Chamar com o lock preso."""
        clausula = "WHERE livro_id = ?" if livro_id is not None else ""
        rows = self._conn.execute(
            f"SELECT livro_id, frases_count FROM capitulos {clausula} ORDER BY livro_id, indice ASC",
            (livro_id,) if livro_id is not None else (),
        ).fetchall()
        por_livro: dict[str, list[int]] = {}
        for r in rows:
            por_livro.setdefault(r["livro_id"], []).append(int(r["frases_count"]))
        return por_livro

    def criar_livro_processando(
        self,
        livro_id: str,
        titulo: str,
        formato: str,
        autor: str = "",
        etapa: str = "Recebendo arquivo",
    ) -> dict:
        agora = _agora_iso()
        cor = derivar_cor(livro_id)
        with self._lock:
            self._conn.execute(
                """
                INSERT INTO livros (
                    id, titulo, autor, formato, status, etapa, fracao, erro,
                    tem_capa, cor, capitulo, frase, total_caracteres, criado_em, aberto_em
                ) VALUES (?, ?, ?, ?, 'processando', ?, 0.0, NULL, 0, ?, 0, 0, 0, ?, NULL)
                """,
                (livro_id, titulo, autor, formato, etapa, cor, agora),
            )
            self._conn.commit()
            row = self._conn.execute("SELECT * FROM livros WHERE id = ?", (livro_id,)).fetchone()
        return self._row_para_livro(row)

    def atualizar_progresso_importacao(self, livro_id: str, etapa: str, fracao: float) -> None:
        fracao_clamped = max(0.0, min(1.0, float(fracao)))
        with self._lock:
            self._conn.execute(
                "UPDATE livros SET etapa = ?, fracao = ? WHERE id = ? AND status = 'processando'",
                (etapa, fracao_clamped, livro_id),
            )
            self._conn.commit()

    def marcar_erro(self, livro_id: str, mensagem: str) -> None:
        with self._lock:
            self._conn.execute(
                "UPDATE livros SET status = 'erro', etapa = 'erro', erro = ? WHERE id = ?",
                (mensagem, livro_id),
            )
            self._conn.commit()

    def concluir_importacao(self, livro_id: str, extraido: LivroExtraido, formato_final: str | None = None) -> None:
        """Persiste capítulos, blocos, frases e capa, marcando o livro como pronto."""
        capitulos_preparados: list[tuple[int, str, int, int, str]] = []
        total_caracteres = 0

        for idx, cap in enumerate(extraido.capitulos):
            blocos_out: list[dict] = []
            frase_idx = 0
            cap_chars = 0

            for bloco in cap.blocos:
                texto_limpo = limpar_linha(bloco.texto)
                if not texto_limpo:
                    continue
                frases = dividir_em_frases(texto_limpo)
                if not frases:
                    continue
                frases_obj = []
                for f in frases:
                    frases_obj.append({"i": frase_idx, "texto": f})
                    frase_idx += 1
                    cap_chars += len(f)
                blocos_out.append({"tipo": bloco.tipo, "frases": frases_obj})

            if not blocos_out:
                continue

            cap_titulo = limpar_linha(cap.titulo) or f"Capítulo {len(capitulos_preparados) + 1}"
            capitulos_preparados.append((
                len(capitulos_preparados),
                cap_titulo,
                frase_idx,
                cap_chars,
                json.dumps(blocos_out, ensure_ascii=False),
            ))
            total_caracteres += cap_chars

        if not capitulos_preparados:
            self.marcar_erro(
                livro_id,
                "Nenhum texto legível foi encontrado neste arquivo. Se for uma imagem ou PDF digitalizado, tente um arquivo com melhor nitidez.",
            )
            return

        tem_capa = 0
        if extraido.capa_bytes:
            self._salvar_capa(livro_id, extraido.capa_bytes, extraido.capa_mime)
            tem_capa = 1

        titulo_final = limpar_linha(extraido.titulo) or "Sem título"
        autor_final = limpar_linha(extraido.autor)

        with self._lock:
            self._conn.execute("DELETE FROM capitulos WHERE livro_id = ?", (livro_id,))
            self._conn.executemany(
                """
                INSERT INTO capitulos (livro_id, indice, titulo, frases_count, caracteres, blocos_json)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                [(livro_id, idx, tit, fc, cc, bj) for idx, tit, fc, cc, bj in capitulos_preparados],
            )
            if formato_final:
                self._conn.execute(
                    """
                    UPDATE livros
                    SET titulo = ?, autor = ?, formato = ?, status = 'pronto', etapa = 'pronto',
                        fracao = 1.0, erro = NULL, tem_capa = ?, total_caracteres = ?
                    WHERE id = ?
                    """,
                    (titulo_final, autor_final, formato_final, tem_capa, total_caracteres, livro_id),
                )
            else:
                self._conn.execute(
                    """
                    UPDATE livros
                    SET titulo = ?, autor = ?, status = 'pronto', etapa = 'pronto',
                        fracao = 1.0, erro = NULL, tem_capa = ?, total_caracteres = ?
                    WHERE id = ?
                    """,
                    (titulo_final, autor_final, tem_capa, total_caracteres, livro_id),
                )
            self._conn.commit()

    def _salvar_capa(self, livro_id: str, data: bytes, mime: str | None) -> None:
        ext = "jpg"
        if mime:
            m = mime.lower()
            if "png" in m:
                ext = "png"
            elif "webp" in m:
                ext = "webp"
            elif "gif" in m:
                ext = "gif"
        elif data.startswith(b"\x89PNG"):
            ext = "png"
        elif data.startswith(b"RIFF") and b"WEBP" in data[:16]:
            ext = "webp"

        # Remove capas anteriores deste id, se houver
        for antiga in self.dir_capas.glob(f"{livro_id}.*"):
            try:
                antiga.unlink()
            except OSError:
                pass
        destino = self.dir_capas / f"{livro_id}.{ext}"
        destino.write_bytes(data)

    def obter_caminho_capa(self, livro_id: str) -> tuple[Path, str] | None:
        for caminho in self.dir_capas.glob(f"{livro_id}.*"):
            if caminho.is_file():
                sufixo = caminho.suffix.lower()
                mime = {
                    ".png": "image/png",
                    ".jpg": "image/jpeg",
                    ".jpeg": "image/jpeg",
                    ".webp": "image/webp",
                    ".gif": "image/gif",
                }.get(sufixo, "application/octet-stream")
                return caminho, mime
        return None

    def listar_livros(self) -> list[dict]:
        with self._lock:
            rows = self._conn.execute(
                """
                SELECT * FROM livros
                ORDER BY
                    CASE WHEN aberto_em IS NULL THEN 1 ELSE 0 END ASC,
                    aberto_em DESC,
                    criado_em DESC
                """
            ).fetchall()
            frases_por_livro = self._frases_por_livro()
        return [
            self._row_para_livro(r, frases_por_livro.get(r["id"], []))
            for r in rows
        ]

    def obter_livro(self, livro_id: str, com_capitulos: bool = False) -> dict | None:
        with self._lock:
            row = self._conn.execute("SELECT * FROM livros WHERE id = ?", (livro_id,)).fetchone()
            if not row:
                return None
            frases = self._frases_por_livro(livro_id).get(livro_id, [])
            livro = self._row_para_livro(row, frases)
            if com_capitulos:
                caps = self._conn.execute(
                    """
                    SELECT indice, titulo, frases_count, caracteres
                    FROM capitulos
                    WHERE livro_id = ?
                    ORDER BY indice ASC
                    """,
                    (livro_id,),
                ).fetchall()
                livro["capitulos"] = [
                    {
                        "indice": int(c["indice"]),
                        "titulo": c["titulo"],
                        "frases": int(c["frases_count"]),
                        "caracteres": int(c["caracteres"]),
                    }
                    for c in caps
                ]
        return livro

    def obter_capitulo(self, livro_id: str, indice: int) -> dict | None:
        with self._lock:
            row = self._conn.execute(
                """
                SELECT indice, titulo, blocos_json
                FROM capitulos
                WHERE livro_id = ? AND indice = ?
                """,
                (livro_id, indice),
            ).fetchone()
        if not row:
            return None
        return {
            "indice": int(row["indice"]),
            "titulo": row["titulo"],
            "blocos": json.loads(row["blocos_json"]),
        }

    def obter_texto_frase(self, livro_id: str, capitulo: int, frase_idx: int) -> str | None:
        cap = self.obter_capitulo(livro_id, capitulo)
        if not cap:
            return None
        for bloco in cap["blocos"]:
            for f in bloco["frases"]:
                if f["i"] == frase_idx:
                    return f["texto"]
        return None

    def proximas_frases(self, livro_id: str, capitulo: int, frase_idx: int, quantas: int) -> list[tuple[int, int, str]]:
        """As `quantas` frases depois desta, como (capítulo, frase, texto), entrando no capítulo seguinte."""
        achadas: list[tuple[int, int, str]] = []
        while len(achadas) < quantas:
            cap = self.obter_capitulo(livro_id, capitulo)
            if not cap:
                break
            achadas += [
                (capitulo, f["i"], f["texto"])
                for bloco in cap["blocos"] for f in bloco["frases"] if f["i"] > frase_idx
            ]
            capitulo, frase_idx = capitulo + 1, -1
        return achadas[:quantas]

    def obter_estado_leitura(self, livro_id: str) -> dict | None:
        """Lê posição de leitura e estado de salto na mesma consulta."""
        with self._lock:
            row = self._conn.execute(
                """
                SELECT id, status, capitulo, frase, salto_ativo, salto_cap_confirmado, salto_ouvido_seg
                FROM livros
                WHERE id = ?
                """,
                (livro_id,),
            ).fetchone()
        if not row:
            return None
        return {
            "id": row["id"],
            "status": row["status"],
            "capitulo": int(row["capitulo"]),
            "frase": int(row["frase"]),
            "salto_ativo": bool(row["salto_ativo"]),
            "salto_cap_confirmado": int(row["salto_cap_confirmado"]),
            "salto_ouvido_seg": float(row["salto_ouvido_seg"]),
        }

    def atualizar_progresso_leitura(
        self,
        livro_id: str,
        capitulo: int,
        frase: int,
        *,
        tempo_confirmacao_salto_seg: float = SALTO_CONFIRMACAO_SEG_PADRAO,
        agora: float | None = None,
        duracao_frase_fn: Callable[[int, int, str], float] | None = None,
    ) -> bool:
        """Valida capítulo/frase e grava posição + estado de salto na mesma transação."""
        cap_novo = int(capitulo)
        frase_novo = int(frase)
        if cap_novo < 0 or frase_novo < 0:
            raise ValueError("Capítulo e frase devem ser maiores ou iguais a zero.")

        agora_iso = _agora_iso()
        ts_agora = float(agora) if agora is not None else time.monotonic()

        with self._lock:
            row = self._conn.execute(
                """
                SELECT capitulo, frase, salto_ativo, salto_cap_confirmado, salto_ouvido_seg
                FROM livros
                WHERE id = ?
                """,
                (livro_id,),
            ).fetchone()
            if row is None:
                return False

            caps_rows = self._conn.execute(
                """
                SELECT indice, frases_count, blocos_json
                FROM capitulos
                WHERE livro_id = ?
                ORDER BY indice ASC
                """,
                (livro_id,),
            ).fetchall()
            por_indice = {int(c["indice"]): c for c in caps_rows}
            cap_dest_row = por_indice.get(cap_novo)
            if cap_dest_row is None:
                raise ValueError(f"Capítulo {cap_novo} não existe neste livro.")
            frases_dest = int(cap_dest_row["frases_count"])
            if frase_novo >= frases_dest:
                raise ValueError(
                    f"Frase {frase_novo} não existe no capítulo {cap_novo}."
                )

            cap_ant = int(row["capitulo"])
            frase_ant = int(row["frase"])
            salto_ativo = bool(row["salto_ativo"])
            cap_conf = int(row["salto_cap_confirmado"])
            ouvido_seg = float(row["salto_ouvido_seg"])

            indices_ordenados = [int(c["indice"]) for c in caps_rows]
            contagens = [int(c["frases_count"]) for c in caps_rows]
            pos_cap = {idx: pos for pos, idx in enumerate(indices_ordenados)}

            def _indice_linear(c_idx: int, f_idx: int) -> int:
                p = pos_cap.get(c_idx)
                if p is None:
                    return -1
                return sum(contagens[:p]) + min(max(0, f_idx), max(0, contagens[p] - 1))

            lin_ant = _indice_linear(cap_ant, frase_ant)
            lin_novo = _indice_linear(cap_novo, frase_novo)
            delta = (lin_novo - lin_ant) if lin_ant >= 0 else 0

            eh_avanco_contiguo = False
            if 1 <= delta <= MAX_PASSO_CONTIGUO_FRASES:
                if cap_novo == cap_ant:
                    eh_avanco_contiguo = True
                elif cap_novo == cap_ant + 1:
                    cap_ant_row = por_indice.get(cap_ant)
                    frases_ant = int(cap_ant_row["frases_count"]) if cap_ant_row is not None else 0
                    # Pular do começo de um capítulo (com mais de 1 frase) para o seguinte é salto.
                    if not (frase_ant == 0 and frases_ant > 1):
                        eh_avanco_contiguo = True

            ultimo_em = self._ultimo_progresso_em.get(livro_id)

            if cap_novo == cap_ant and frase_novo == frase_ant:
                novo_salto = salto_ativo
                novo_cap_conf = cap_conf
                novo_ouvido = ouvido_seg
            elif not salto_ativo:
                if cap_novo == cap_ant or eh_avanco_contiguo:
                    novo_salto = False
                    novo_cap_conf = cap_novo
                    novo_ouvido = 0.0
                else:
                    if tempo_confirmacao_salto_seg <= 0:
                        novo_salto = False
                        novo_cap_conf = cap_novo
                        novo_ouvido = 0.0
                    else:
                        novo_salto = True
                        novo_cap_conf = cap_ant
                        novo_ouvido = 0.0
            else:
                if cap_novo == cap_conf:
                    novo_salto = False
                    novo_cap_conf = cap_novo
                    novo_ouvido = 0.0
                elif eh_avanco_contiguo:
                    # Soma apenas tempo limitado pela duração do áudio percorrido e pelo tempo decorrido.
                    if ultimo_em is not None:
                        dt = max(0.0, ts_agora - ultimo_em)
                        dur_percorrida = self._duracao_trecho_percorrido(
                            caps_rows, pos_cap, lin_ant, delta, duracao_frase_fn
                        )
                        incremento = min(dt, dur_percorrida)
                    else:
                        incremento = 0.0
                    novo_ouvido = ouvido_seg + incremento
                    if novo_ouvido >= tempo_confirmacao_salto_seg:
                        novo_salto = False
                        novo_cap_conf = cap_novo
                        novo_ouvido = 0.0
                    else:
                        novo_salto = True
                        novo_cap_conf = cap_conf
                elif cap_novo == cap_ant:
                    # Pulo ou volta dentro do capítulo destino não soma tempo.
                    novo_salto = True
                    novo_cap_conf = cap_conf
                    novo_ouvido = ouvido_seg
                else:
                    # Novo salto para outro capítulo: reinicia contador de escuta, mantém cap confirmado original.
                    novo_salto = True
                    novo_cap_conf = cap_conf
                    novo_ouvido = 0.0

            self._conn.execute(
                """
                UPDATE livros
                SET capitulo = ?,
                    frase = ?,
                    aberto_em = ?,
                    salto_ativo = ?,
                    salto_cap_confirmado = ?,
                    salto_ouvido_seg = ?
                WHERE id = ?
                """,
                (
                    cap_novo,
                    frase_novo,
                    agora_iso,
                    int(novo_salto),
                    novo_cap_conf,
                    round(novo_ouvido, 6),
                    livro_id,
                ),
            )
            self._conn.commit()
            self._ultimo_progresso_em[livro_id] = ts_agora
            return True

    @staticmethod
    def _duracao_trecho_percorrido(
        caps_rows: list[sqlite3.Row],
        pos_cap: dict[int, int],
        lin_inicio: int,
        quantidade: int,
        duracao_frase_fn: Callable[[int, int, str], float] | None,
    ) -> float:
        """Soma a duração (real se fornecida, senão estimada) das `quantidade` frases a partir de `lin_inicio`."""
        from .vozes import estimar_frase

        del pos_cap
        alvo_fim = lin_inicio + quantidade
        pos_atual = 0
        total_seg = 0.0
        for cap_row in caps_rows:
            n_cap = int(cap_row["frases_count"])
            cap_fim = pos_atual + n_cap
            if cap_fim <= lin_inicio:
                pos_atual = cap_fim
                continue
            if pos_atual >= alvo_fim:
                break
            cap_idx = int(cap_row["indice"])
            blocos = json.loads(cap_row["blocos_json"])
            frases_cap: list[tuple[int, str]] = [
                (int(f["i"]), f["texto"])
                for bloco in blocos
                for f in bloco["frases"]
            ]
            ini_local = max(0, lin_inicio - pos_atual)
            fim_local = min(len(frases_cap), alvo_fim - pos_atual)
            for frase_idx, texto in frases_cap[ini_local:fim_local]:
                if duracao_frase_fn is not None:
                    dur = float(duracao_frase_fn(cap_idx, frase_idx, texto))
                else:
                    dur, _ = estimar_frase(texto, "piper")
                total_seg += max(0.0, dur)
            pos_atual = cap_fim
        return total_seg

    def obter_frases_capitulo(self, livro_id: str, indice: int) -> list[tuple[int, str]] | None:
        cap = self.obter_capitulo(livro_id, indice)
        if not cap:
            return None
        frases: list[tuple[int, str]] = []
        for bloco in cap["blocos"]:
            for f in bloco["frases"]:
                frases.append((int(f["i"]), f["texto"]))
        return frases

    def obter_frases_livro(self, livro_id: str) -> list[list[tuple[int, str]]] | None:
        with self._lock:
            existe = self._conn.execute("SELECT 1 FROM livros WHERE id = ?", (livro_id,)).fetchone()
            if not existe:
                return None
            rows = self._conn.execute(
                """
                SELECT indice, blocos_json
                FROM capitulos
                WHERE livro_id = ?
                ORDER BY indice ASC
                """,
                (livro_id,),
            ).fetchall()
        capitulos: list[list[tuple[int, str]]] = []
        for row in rows:
            blocos = json.loads(row["blocos_json"])
            frases: list[tuple[int, str]] = []
            for bloco in blocos:
                for f in bloco["frases"]:
                    frases.append((int(f["i"]), f["texto"]))
            capitulos.append(frases)
        return capitulos

    @staticmethod
    def _row_para_geracao(row: sqlite3.Row) -> dict:
        return {
            "livro_id": row["livro_id"],
            "voz": row["voz"],
            "estado": row["estado"],
            "mensagem": row["mensagem"],
            "modo": row["modo"],
            "ja_pronto": bool(row["ja_pronto"]),
            "preservar": bool(row["preservar"]),
            "criado_em": row["criado_em"],
            "atualizado_em": row["atualizado_em"],
        }

    @staticmethod
    def _row_para_bloco_geracao(row: sqlite3.Row) -> dict:
        return {
            "livro_id": row["livro_id"],
            "voz": row["voz"],
            "indice": int(row["indice"]),
            "capitulo": int(row["capitulo"]),
            "frase_inicio": int(row["frase_inicio"]),
            "frase_fim": int(row["frase_fim"]),
            "estado": row["estado"],
            "bytes_estimado": int(row["bytes_estimado"]),
            "segundos_estimado": float(row["segundos_estimado"]),
            "bytes_real": int(row["bytes_real"]) if row["bytes_real"] is not None else None,
            "segundos_real": float(row["segundos_real"]) if row["segundos_real"] is not None else None,
        }

    def obter_geracao(self, livro_id: str, voz: str) -> dict | None:
        with self._lock:
            row = self._conn.execute(
                "SELECT * FROM geracoes WHERE livro_id = ? AND voz = ?",
                (livro_id, voz),
            ).fetchone()
        return self._row_para_geracao(row) if row else None

    def listar_geracoes(self, livro_id: str | None = None, estado: str | None = None) -> list[dict]:
        clausulas: list[str] = []
        params: list[object] = []
        if livro_id is not None:
            clausulas.append("livro_id = ?")
            params.append(livro_id)
        if estado is not None:
            clausulas.append("estado = ?")
            params.append(estado)
        where = f"WHERE {' AND '.join(clausulas)}" if clausulas else ""
        with self._lock:
            rows = self._conn.execute(
                f"SELECT * FROM geracoes {where} ORDER BY criado_em ASC, atualizado_em ASC",
                params,
            ).fetchall()
        return [self._row_para_geracao(r) for r in rows]

    def salvar_geracao(
        self,
        livro_id: str,
        voz: str,
        estado: str,
        mensagem: str = "",
        renovar_fila: bool = False,
        modo: str | None = None,
        ja_pronto: bool | None = None,
        preservar: bool | None = None,
    ) -> bool:
        agora = _agora_iso()
        with self._lock:
            existe = self._conn.execute("SELECT 1 FROM livros WHERE id = ?", (livro_id,)).fetchone()
            if not existe:
                return False
            atual = self._conn.execute(
                "SELECT estado, modo, ja_pronto, preservar, criado_em FROM geracoes WHERE livro_id = ? AND voz = ?",
                (livro_id, voz),
            ).fetchone()
            if atual is None:
                self._conn.execute(
                    """
                    INSERT INTO geracoes (
                        livro_id, voz, estado, mensagem, modo, ja_pronto, preservar, criado_em, atualizado_em
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    (
                        livro_id,
                        voz,
                        estado,
                        mensagem,
                        modo or "inteiro",
                        int(bool(ja_pronto)) if ja_pronto is not None else 0,
                        int(bool(preservar)) if preservar is not None else 0,
                        agora,
                        agora,
                    ),
                )
            else:
                criado_em = agora if (renovar_fila and atual["estado"] != "gerando") else atual["criado_em"]
                novo_modo = modo if modo is not None else atual["modo"]
                novo_ja_pronto = int(bool(ja_pronto)) if ja_pronto is not None else int(atual["ja_pronto"])
                novo_preservar = int(bool(preservar)) if preservar is not None else int(atual["preservar"])
                self._conn.execute(
                    """
                    UPDATE geracoes
                    SET estado = ?, mensagem = ?, modo = ?, ja_pronto = ?, preservar = ?,
                        criado_em = ?, atualizado_em = ?
                    WHERE livro_id = ? AND voz = ?
                    """,
                    (
                        estado,
                        mensagem,
                        novo_modo,
                        novo_ja_pronto,
                        novo_preservar,
                        criado_em,
                        agora,
                        livro_id,
                        voz,
                    ),
                )
            self._conn.commit()
            return True

    def atualizar_estado_geracao(
        self,
        livro_id: str,
        voz: str,
        estado: str,
        mensagem: str = "",
        *,
        modo: str | None = None,
        ja_pronto: bool | None = None,
        estado_esperado: str | None = None,
        posicao_esperada: tuple[int, int, bool] | None = None,
    ) -> bool:
        agora = _agora_iso()
        campos = ["estado = ?", "mensagem = ?", "atualizado_em = ?"]
        params: list[object] = [estado, mensagem, agora]
        if modo is not None:
            campos.append("modo = ?")
            params.append(modo)
        if ja_pronto is not None:
            campos.append("ja_pronto = ?")
            params.append(int(bool(ja_pronto)))
        params.extend([livro_id, voz])
        with self._lock:
            if posicao_esperada is not None:
                row_l = self._conn.execute(
                    "SELECT capitulo, frase, salto_ativo FROM livros WHERE id = ?",
                    (livro_id,),
                ).fetchone()
                if row_l is None:
                    return False
                pos_atual = (
                    int(row_l["capitulo"]),
                    int(row_l["frase"]),
                    bool(row_l["salto_ativo"]),
                )
                if pos_atual != posicao_esperada:
                    return False
            where = "livro_id = ? AND voz = ?"
            if estado_esperado is not None:
                where += " AND estado = ?"
                params.append(estado_esperado)
            cur = self._conn.execute(
                f"UPDATE geracoes SET {', '.join(campos)} WHERE {where}",
                params,
            )
            self._conn.commit()
            return cur.rowcount > 0

    def atualizar_metadados_geracao(
        self,
        livro_id: str,
        voz: str,
        *,
        modo: str | None = None,
        ja_pronto: bool | None = None,
        preservar: bool | None = None,
    ) -> bool:
        campos: list[str] = []
        params: list[object] = []
        if modo is not None:
            campos.append("modo = ?")
            params.append(modo)
        if ja_pronto is not None:
            campos.append("ja_pronto = ?")
            params.append(int(bool(ja_pronto)))
        if preservar is not None:
            campos.append("preservar = ?")
            params.append(int(bool(preservar)))
        if not campos:
            return False
        campos.append("atualizado_em = ?")
        params.append(_agora_iso())
        params.extend([livro_id, voz])
        with self._lock:
            cur = self._conn.execute(
                f"UPDATE geracoes SET {', '.join(campos)} WHERE livro_id = ? AND voz = ?",
                params,
            )
            self._conn.commit()
            return cur.rowcount > 0

    def listar_blocos_geracao(self, livro_id: str, voz: str) -> list[dict]:
        with self._lock:
            rows = self._conn.execute(
                """
                SELECT * FROM blocos_geracao
                WHERE livro_id = ? AND voz = ?
                ORDER BY indice ASC
                """,
                (livro_id, voz),
            ).fetchall()
        return [self._row_para_bloco_geracao(r) for r in rows]

    def salvar_blocos_geracao_se_vazio(
        self, livro_id: str, voz: str, blocos: list[dict]
    ) -> list[dict]:
        """Grava a divisão de blocos apenas na primeira vez (estável depois de gravada)."""
        with self._lock:
            existentes = self._conn.execute(
                """
                SELECT * FROM blocos_geracao
                WHERE livro_id = ? AND voz = ?
                ORDER BY indice ASC
                """,
                (livro_id, voz),
            ).fetchall()
            if existentes:
                return [self._row_para_bloco_geracao(r) for r in existentes]
            if not blocos:
                return []
            self._conn.executemany(
                """
                INSERT INTO blocos_geracao (
                    livro_id, voz, indice, capitulo, frase_inicio, frase_fim,
                    estado, bytes_estimado, segundos_estimado, bytes_real, segundos_real
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                [
                    (
                        livro_id,
                        voz,
                        int(b["indice"]),
                        int(b["capitulo"]),
                        int(b["frase_inicio"]),
                        int(b["frase_fim"]),
                        b.get("estado", "pendente"),
                        int(b["bytes_estimado"]),
                        float(b["segundos_estimado"]),
                        int(b["bytes_real"]) if b.get("bytes_real") is not None else None,
                        float(b["segundos_real"]) if b.get("segundos_real") is not None else None,
                    )
                    for b in blocos
                ],
            )
            self._conn.commit()
            rows = self._conn.execute(
                """
                SELECT * FROM blocos_geracao
                WHERE livro_id = ? AND voz = ?
                ORDER BY indice ASC
                """,
                (livro_id, voz),
            ).fetchall()
        return [self._row_para_bloco_geracao(r) for r in rows]

    def atualizar_bloco_estado(
        self,
        livro_id: str,
        voz: str,
        indice: int,
        estado: str,
        *,
        bytes_real: int | None = None,
        segundos_real: float | None = None,
    ) -> bool:
        """Atualiza o estado do bloco. Ao apagar, preserva o último tamanho e duração reais."""
        with self._lock:
            if bytes_real is not None and segundos_real is not None:
                cur = self._conn.execute(
                    """
                    UPDATE blocos_geracao
                    SET estado = ?, bytes_real = ?, segundos_real = ?
                    WHERE livro_id = ? AND voz = ? AND indice = ?
                    """,
                    (estado, int(bytes_real), float(segundos_real), livro_id, voz, int(indice)),
                )
            else:
                cur = self._conn.execute(
                    """
                    UPDATE blocos_geracao
                    SET estado = ?
                    WHERE livro_id = ? AND voz = ? AND indice = ?
                    """,
                    (estado, livro_id, voz, int(indice)),
                )
            self._conn.commit()
            return cur.rowcount > 0

    def excluir_geracao(self, livro_id: str, voz: str) -> bool:
        with self._lock:
            cur = self._conn.execute(
                "DELETE FROM geracoes WHERE livro_id = ? AND voz = ?",
                (livro_id, voz),
            )
            self._conn.commit()
            return cur.rowcount > 0

    def excluir_geracoes_livro(self, livro_id: str) -> int:
        with self._lock:
            cur = self._conn.execute("DELETE FROM geracoes WHERE livro_id = ?", (livro_id,))
            self._conn.commit()
            return cur.rowcount

    def excluir_livro(self, livro_id: str) -> bool:
        with self._lock:
            self._ultimo_progresso_em.pop(livro_id, None)
            cur = self._conn.execute("DELETE FROM livros WHERE id = ?", (livro_id,))
            self._conn.commit()
            apagou = cur.rowcount > 0

        if not apagou:
            return False

        # Apaga capa, upload e cache de áudio do livro
        for p in self.dir_capas.glob(f"{livro_id}.*"):
            try:
                p.unlink()
            except OSError:
                pass
        for p in self.dir_uploads.glob(f"{livro_id}*"):
            if p.is_dir():
                shutil.rmtree(p, ignore_errors=True)
            else:
                try:
                    p.unlink()
                except OSError:
                    pass
        cache_livro = self.dir_cache / livro_id
        if cache_livro.exists():
            shutil.rmtree(cache_livro, ignore_errors=True)
        return True
