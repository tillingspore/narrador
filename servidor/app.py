"""Aplicação FastAPI do Narrador."""

from __future__ import annotations

import asyncio
import re
import threading
import unicodedata
from collections.abc import Callable
from concurrent.futures import ThreadPoolExecutor
from contextlib import asynccontextmanager
from pathlib import Path
from urllib.parse import urlparse

from fastapi import Body, FastAPI, File, HTTPException, Query, Request, Response, UploadFile
from fastapi.responses import FileResponse, JSONResponse, StreamingResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel, Field

from .biblioteca import Biblioteca, gerar_id_livro
from .config import (
    DIR_WEB,
    LIMITE_TEXTO_CARACTERES,
    LIMITE_UPLOAD_BYTES,
    obter_alvo_bloco_seg,
    obter_config_janela,
    obter_dir_dados,
    obter_tempo_confirmacao_salto_seg,
)
from .extratores import extrair_livro, listar_formatos
from .extratores.comum import (
    dividir_blocos_em_capitulos,
    eh_titulo_capitulo,
    juntar_linhas_paragrafo,
)
from .extratores.modelos import BlocoExtraido, ErroExtracao, LivroExtraido
from .geracao import AudioIndisponivelError, CapituloIncompletoError, GeradorLivros
from .janela import Config as ConfigJanela
from .texto import limpar_linha
from .vozes import (
    VOZ_PADRAO,
    ErroVoz,
    Sintetizador,
    listar_vozes,
    migrar_cache_wav_para_opus,
)

HOSTS_PERMITIDOS = frozenset({"127.0.0.1", "localhost", "::1"})
METODOS_MUTACAO = frozenset({"POST", "PUT", "DELETE"})


def _host_e_porta(valor: str) -> tuple[str, int | None]:
    """Extrai (hostname, porta) de um cabeçalho Host (ex: '127.0.0.1:8756' -> ('127.0.0.1', 8756))."""
    v = (valor or "").strip().lower()
    if not v:
        return "", None
    try:
        parsed = urlparse(f"//{v}")
        return (parsed.hostname or "").lower(), parsed.port
    except ValueError:
        return "", None


def _origin_e_porta(valor: str) -> tuple[str, int | None]:
    """Extrai (hostname, porta) de um cabeçalho Origin."""
    v = (valor or "").strip()
    if not v or v.lower() == "null":
        return "", None
    try:
        parsed = urlparse(v)
        if parsed.scheme not in ("http", "https"):
            return "", None
        porta = parsed.port
        if porta is None:
            porta = 443 if parsed.scheme == "https" else 80
        return (parsed.hostname or "").lower(), porta
    except ValueError:
        return "", None


def _titulo_seguro_de_nome(nome_original: str) -> str:
    """Gera um título legível sem nunca usar o nome como caminho no disco."""
    base = nome_original.replace("\\", "/").split("/")[-1]
    base = base.replace("\x00", "").strip()
    if base.lower().endswith(".fb2.zip"):
        base = base[:-8]
    elif "." in base:
        base = base.rsplit(".", 1)[0]
    base = re.sub(r"[_]+", " ", base)
    base = limpar_linha(base)
    return base[:160] if base else "Sem título"


def _extensao_segura(nome_original: str) -> str:
    base = nome_original.replace("\\", "/").split("/")[-1].lower()
    if base.endswith(".fb2.zip"):
        return ".fb2.zip"
    ext = Path(base).suffix
    if re.fullmatch(r"\.[a-z0-9]{1,8}", ext or ""):
        return ext
    return ""


def _nome_download_wav(titulo: str, cap_idx: int) -> str:
    norm = unicodedata.normalize("NFKD", titulo or "").encode("ascii", "ignore").decode("ascii")
    slug = re.sub(r"[^a-zA-Z0-9]+", "-", norm).strip("-").lower()[:64]
    if not slug:
        slug = f"capitulo-{cap_idx + 1}"
    return f"{slug}.wav"


class TextoInput(BaseModel):
    titulo: str = Field(default="Texto colado", max_length=300)
    texto: str = Field(min_length=1)


class ProgressoInput(BaseModel):
    capitulo: int = Field(ge=0)
    frase: int = Field(ge=0)


class GeracaoInput(BaseModel):
    voz: str = Field(default=VOZ_PADRAO, max_length=120)


class PausarGeracaoInput(BaseModel):
    voz: str | None = Field(default=None, max_length=120)


def criar_app(
    dir_dados: Path | None = None,
    *,
    cfg_janela: ConfigJanela | None = None,
    alvo_bloco_seg: float | None = None,
    tempo_confirmacao_salto_seg: float | None = None,
    relogio: Callable[[], float] | None = None,
    sintetizador: Sintetizador | None = None,
) -> FastAPI:
    dados_path = (dir_dados or obter_dir_dados()).resolve()
    biblioteca = Biblioteca(dados_path)
    sint = sintetizador if sintetizador is not None else Sintetizador(biblioteca.dir_cache)
    cfg = cfg_janela if cfg_janela is not None else obter_config_janela()
    bloco_seg = alvo_bloco_seg if alvo_bloco_seg is not None else obter_alvo_bloco_seg()
    salto_seg = (
        tempo_confirmacao_salto_seg
        if tempo_confirmacao_salto_seg is not None
        else obter_tempo_confirmacao_salto_seg()
    )
    gerador = GeradorLivros(
        biblioteca,
        sint,
        cfg_janela=cfg,
        alvo_bloco_seg=bloco_seg,
        tempo_confirmacao_salto_seg=salto_seg,
        relogio=relogio,
    )
    executor = ThreadPoolExecutor(max_workers=2, thread_name_prefix="narrador_imp")
    parar_migracao = threading.Event()

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        fio_migracao = threading.Thread(
            target=migrar_cache_wav_para_opus,
            args=(biblioteca.dir_cache, parar_migracao),
            daemon=True,
            name="narrador_migracao_opus",
        )
        fio_migracao.start()
        gerador.iniciar()
        yield
        parar_migracao.set()
        gerador.avisar_fim()
        sint.fila.fechar()
        gerador.fechar()
        executor.shutdown(wait=False, cancel_futures=False)
        fio_migracao.join(timeout=3.0)
        biblioteca.fechar()

    app = FastAPI(title="Narrador", lifespan=lifespan)
    app.state.biblioteca = biblioteca
    app.state.sintetizador = sint
    app.state.gerador = gerador

    @app.middleware("http")
    async def seguranca_local(request: Request, call_next):
        host, host_porta = _host_e_porta(request.headers.get("host", ""))
        if host not in HOSTS_PERMITIDOS:
            return JSONResponse(
                status_code=403,
                content={"detail": "Acesso negado: cabeçalho Host não permitido. Acesse apenas via localhost ou 127.0.0.1."},
            )
        if request.method in METODOS_MUTACAO:
            origin = request.headers.get("origin")
            if origin is not None:
                origin_host, origin_porta = _origin_e_porta(origin)
                porta_esperada = host_porta if host_porta is not None else (
                    443 if request.url.scheme == "https" else 80
                )
                if origin_host not in HOSTS_PERMITIDOS or origin_porta != porta_esperada:
                    return JSONResponse(
                        status_code=403,
                        content={"detail": "Acesso negado: origem (Origin) não autorizada para esta operação."},
                    )
        return await call_next(request)

    def _processar_arquivo(
        livro_id: str,
        caminho_upload: Path,
        nome_original: str,
        titulo_padrao: str,
    ) -> None:
        try:
            def prog(etapa: str, fracao: float) -> None:
                biblioteca.atualizar_progresso_importacao(livro_id, etapa, fracao)

            extraido, formato_detectado = extrair_livro(
                caminho_upload,
                nome_original=nome_original,
                titulo_padrao=titulo_padrao,
                progresso=prog,
            )
            biblioteca.concluir_importacao(livro_id, extraido, formato_final=formato_detectado)
        except ErroExtracao as exc:
            biblioteca.marcar_erro(livro_id, str(exc))
        except Exception as exc:
            biblioteca.marcar_erro(
                livro_id,
                f"Erro inesperado ao processar o livro: {exc}. Verifique se o arquivo não está corrompido.",
            )
        finally:
            try:
                if caminho_upload.exists():
                    caminho_upload.unlink()
            except OSError:
                pass

    def _processar_texto(livro_id: str, titulo: str, texto: str) -> None:
        try:
            biblioteca.atualizar_progresso_importacao(livro_id, "Organizando texto", 0.3)
            paragrafos = juntar_linhas_paragrafo(texto)
            blocos = [
                BlocoExtraido(tipo="titulo" if eh_titulo_capitulo(p) else "paragrafo", texto=p)
                for p in paragrafos
            ]
            capitulos = dividir_blocos_em_capitulos(blocos, titulo_padrao=titulo)
            extraido = LivroExtraido(titulo=titulo, capitulos=capitulos)
            biblioteca.concluir_importacao(livro_id, extraido, formato_final=".txt")
        except Exception as exc:
            biblioteca.marcar_erro(livro_id, f"Erro ao processar texto: {exc}")

    @app.get("/api/formatos")
    async def api_formatos():
        return listar_formatos()

    @app.get("/api/vozes")
    async def api_vozes():
        return listar_vozes()

    @app.get("/api/vozes/amostra")
    async def api_amostra_voz(voz: str = Query(default=VOZ_PADRAO)):
        try:
            caminho_audio, cache_hit = await asyncio.to_thread(sint.obter_amostra, voz)
        except ErroVoz as exc:
            raise HTTPException(status_code=400, detail=str(exc))
        except Exception as exc:
            raise HTTPException(
                status_code=500,
                detail=f"Falha ao gerar amostra desta voz: {exc}",
            )
        headers = {"X-Cache": "hit" if cache_hit else "miss"}
        return FileResponse(path=str(caminho_audio), media_type="audio/ogg", headers=headers)

    @app.post("/api/livros", status_code=202)
    async def api_importar_livro(arquivo: UploadFile = File(...)):
        nome_original = arquivo.filename or "livro"
        ext = _extensao_segura(nome_original)
        titulo_padrao = _titulo_seguro_de_nome(nome_original)
        livro_id = gerar_id_livro()

        # Nome em disco é sempre gerado a partir do UUID interno, nunca do nome enviado
        caminho_upload = biblioteca.dir_uploads / f"{livro_id}{ext or '.bin'}"
        tamanho_total = 0

        try:
            with open(caminho_upload, "wb") as saida:
                while True:
                    bloco = await arquivo.read(1024 * 1024)
                    if not bloco:
                        break
                    tamanho_total += len(bloco)
                    if tamanho_total > LIMITE_UPLOAD_BYTES:
                        raise HTTPException(
                            status_code=413,
                            detail="O arquivo excede o limite de 500 MB. Envie um arquivo menor.",
                        )
                    saida.write(bloco)
        except HTTPException:
            if caminho_upload.exists():
                caminho_upload.unlink(missing_ok=True)
            raise
        except Exception as exc:
            if caminho_upload.exists():
                caminho_upload.unlink(missing_ok=True)
            raise HTTPException(
                status_code=500,
                detail=f"Não foi possível salvar o arquivo enviado: {exc}",
            )
        finally:
            await arquivo.close()

        if tamanho_total == 0:
            caminho_upload.unlink(missing_ok=True)
            raise HTTPException(
                status_code=400,
                detail="O arquivo enviado está vazio. Selecione um livro válido.",
            )

        livro = biblioteca.criar_livro_processando(
            livro_id=livro_id,
            titulo=titulo_padrao,
            formato=ext or ".bin",
            etapa="Na fila de importação",
        )
        executor.submit(_processar_arquivo, livro_id, caminho_upload, nome_original, titulo_padrao)
        return livro

    @app.post("/api/livros/texto", status_code=202)
    async def api_importar_texto(corpo: TextoInput):
        titulo = limpar_linha(corpo.titulo) or "Texto colado"
        if len(corpo.texto) > LIMITE_TEXTO_CARACTERES:
            raise HTTPException(
                status_code=413,
                detail="O texto colado excede o limite de 10 milhões de caracteres. Envie um texto menor.",
            )
        if not corpo.texto.strip():
            raise HTTPException(
                status_code=400,
                detail="O texto enviado está vazio. Cole algum conteúdo antes de importar.",
            )
        livro_id = gerar_id_livro()
        livro = biblioteca.criar_livro_processando(
            livro_id=livro_id,
            titulo=titulo,
            formato=".txt",
            etapa="Organizando texto",
        )
        executor.submit(_processar_texto, livro_id, titulo, corpo.texto)
        return livro

    @app.get("/api/livros")
    async def api_listar_livros():
        return await asyncio.to_thread(lambda: gerador.enriquecer_livros(biblioteca.listar_livros()))

    @app.get("/api/livros/{livro_id}")
    async def api_obter_livro(livro_id: str):
        livro = biblioteca.obter_livro(livro_id, com_capitulos=True)
        if not livro:
            raise HTTPException(status_code=404, detail="Livro não encontrado.")
        return livro

    @app.get("/api/livros/{livro_id}/capitulos/{n}")
    async def api_obter_capitulo(livro_id: str, n: int):
        cap = biblioteca.obter_capitulo(livro_id, n)
        if not cap:
            raise HTTPException(status_code=404, detail="Capítulo não encontrado.")
        return cap

    @app.get("/api/livros/{livro_id}/capa")
    async def api_obter_capa(livro_id: str):
        info = biblioteca.obter_caminho_capa(livro_id)
        if not info:
            raise HTTPException(status_code=404, detail="Este livro não possui capa.")
        caminho, mime = info
        return FileResponse(path=str(caminho), media_type=mime)

    @app.get("/api/livros/{livro_id}/audio/{cap}.wav")
    async def api_baixar_capitulo_wav(
        livro_id: str,
        cap: int,
        voz: str = Query(default=VOZ_PADRAO),
    ):
        try:
            total_amostras, caminhos, titulo_cap = await asyncio.to_thread(
                gerador.preparar_stream_capitulo_wav, livro_id, cap, voz
            )
        except LookupError as exc:
            raise HTTPException(status_code=404, detail=str(exc))
        except ErroVoz as exc:
            raise HTTPException(status_code=400, detail=str(exc))
        except CapituloIncompletoError as exc:
            raise HTTPException(status_code=409, detail=str(exc))

        tamanho_bytes = 44 + total_amostras * 2
        nome_arq = _nome_download_wav(titulo_cap, cap)
        headers = {
            "Content-Length": str(tamanho_bytes),
            "Content-Disposition": f'attachment; filename="{nome_arq}"',
        }
        return StreamingResponse(
            gerador.stream_capitulo_wav(total_amostras, caminhos),
            media_type="audio/wav",
            headers=headers,
        )

    @app.get("/api/livros/{livro_id}/audio/{n}/{i}")
    async def api_obter_audio(
        livro_id: str,
        n: int,
        i: int,
        voz: str = Query(default=VOZ_PADRAO),
        previa: bool = Query(default=False),
    ):
        del previa  # mantido na assinatura por compatibilidade; nunca sintetiza sob demanda
        try:
            caminho_audio = await asyncio.to_thread(
                gerador.obter_audio_pronto_frase, livro_id, n, i, voz
            )
        except LookupError as exc:
            raise HTTPException(status_code=404, detail=str(exc))
        except ErroVoz as exc:
            raise HTTPException(status_code=400, detail=str(exc))
        except AudioIndisponivelError as exc:
            raise HTTPException(status_code=409, detail=str(exc))
        return FileResponse(path=str(caminho_audio), media_type="audio/ogg", headers={"X-Cache": "hit"})

    @app.get("/api/livros/{livro_id}/reserva/{n}/{i}")
    async def api_reserva(
        livro_id: str,
        n: int,
        i: int,
        voz: str = Query(...),
        velocidade: float = Query(default=1.0, ge=0.5, le=3.0),
    ):
        try:
            return await asyncio.to_thread(
                gerador.obter_reserva_existente, livro_id, n, i, voz, velocidade
            )
        except LookupError as exc:
            raise HTTPException(status_code=404, detail=str(exc))
        except ErroVoz as exc:
            raise HTTPException(status_code=400, detail=str(exc))
        except AudioIndisponivelError as exc:
            raise HTTPException(status_code=409, detail=str(exc))

    @app.post("/api/livros/{livro_id}/geracao")
    async def api_iniciar_geracao(livro_id: str, corpo: GeracaoInput = Body(default_factory=GeracaoInput)):
        try:
            return await asyncio.to_thread(gerador.iniciar_ou_retomar, livro_id, corpo.voz)
        except LookupError as exc:
            raise HTTPException(status_code=404, detail=str(exc))
        except ValueError as exc:
            raise HTTPException(status_code=409, detail=str(exc))
        except ErroVoz as exc:
            raise HTTPException(status_code=400, detail=str(exc))

    @app.post("/api/livros/{livro_id}/geracao/pausar")
    async def api_pausar_geracao(
        livro_id: str,
        voz: str | None = Query(default=None),
        corpo: PausarGeracaoInput | None = Body(default=None),
    ):
        voz_alvo = corpo.voz if (corpo and corpo.voz) else voz
        try:
            return await asyncio.to_thread(gerador.pausar, livro_id, voz_alvo)
        except LookupError as exc:
            raise HTTPException(status_code=404, detail=str(exc))
        except ErroVoz as exc:
            raise HTTPException(status_code=400, detail=str(exc))

    @app.get("/api/livros/{livro_id}/geracao")
    async def api_obter_geracao(livro_id: str, voz: str = Query(default=VOZ_PADRAO)):
        try:
            return await asyncio.to_thread(gerador.obter_status, livro_id, voz)
        except LookupError as exc:
            raise HTTPException(status_code=404, detail=str(exc))
        except ErroVoz as exc:
            raise HTTPException(status_code=400, detail=str(exc))

    @app.delete("/api/livros/{livro_id}/geracao", status_code=204)
    async def api_excluir_geracao(livro_id: str, voz: str = Query(default=VOZ_PADRAO)):
        try:
            await asyncio.to_thread(gerador.cancelar_e_apagar, livro_id, voz)
        except LookupError as exc:
            raise HTTPException(status_code=404, detail=str(exc))
        except ErroVoz as exc:
            raise HTTPException(status_code=400, detail=str(exc))
        return Response(status_code=204)

    @app.put("/api/livros/{livro_id}/progresso", status_code=204)
    async def api_salvar_progresso(livro_id: str, corpo: ProgressoInput):
        try:
            ok = await asyncio.to_thread(
                gerador.registrar_progresso,
                livro_id,
                corpo.capitulo,
                corpo.frase,
            )
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc))
        if not ok:
            raise HTTPException(status_code=404, detail="Livro não encontrado.")
        return Response(status_code=204)

    @app.delete("/api/livros/{livro_id}", status_code=204)
    async def api_excluir_livro(livro_id: str):
        await asyncio.to_thread(gerador.cancelar_livro, livro_id)
        ok = biblioteca.excluir_livro(livro_id)
        if not ok:
            raise HTTPException(status_code=404, detail="Livro não encontrado.")
        return Response(status_code=204)

    # Servir interface estática web/ em /
    if DIR_WEB.exists():
        app.mount("/", StaticFiles(directory=str(DIR_WEB), html=True), name="web")

    return app


# Instância padrão para uso com uvicorn servidor.app:app
app = criar_app()
