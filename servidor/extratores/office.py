"""Extrator de documentos Office (DOCX, DOC, ODT, RTF, PPTX, PPT, ODP) via LibreOffice headless."""

from __future__ import annotations

import tempfile
from pathlib import Path

from .comum import comando_disponivel, executar_subprocesso
from .modelos import ErroExtracao, LivroExtraido, ProgressoCallback
from .pdf import extrair_pdf
from .texto_simples import extrair_html

EXTENSOES_TEXTO = {".docx", ".doc", ".odt", ".rtf"}
EXTENSOES_APRESENTACAO = {".pptx", ".ppt", ".odp"}


def extrair_office(
    caminho: Path,
    titulo_padrao: str,
    formato: str,
    progresso: ProgressoCallback | None = None,
) -> LivroExtraido:
    if not comando_disponivel("libreoffice"):
        raise ErroExtracao(
            "O LibreOffice não está instalado nesta máquina. "
            "Instale o LibreOffice para importar arquivos do Office (.docx, .doc, .odt, .rtf, .pptx, .ppt, .odp)."
        )

    if progresso:
        progresso("Convertendo documento com LibreOffice", 0.15)

    eh_apresentacao = formato in EXTENSOES_APRESENTACAO
    alvo_ext = "pdf" if eh_apresentacao else "html"

    with tempfile.TemporaryDirectory(prefix="narrador_lo_") as tmp:
        pasta_tmp = Path(tmp)
        perfil = pasta_tmp / "perfil"
        saida_dir = pasta_tmp / "saida"
        perfil.mkdir(parents=True, exist_ok=True)
        saida_dir.mkdir(parents=True, exist_ok=True)

        args = [
            "libreoffice",
            "--headless",
            "--norestore",
            "--nolockcheck",
            f"-env:UserInstallation={perfil.as_uri()}",
            "--convert-to",
            alvo_ext,
            "--outdir",
            str(saida_dir),
            str(caminho),
        ]
        proc = executar_subprocesso(args, prazo=180)
        if proc.returncode != 0:
            detalhe = (proc.stderr or proc.stdout or "").strip()
            raise ErroExtracao(
                f"O LibreOffice não conseguiu converter este arquivo: {detalhe or 'erro desconhecido'}"
            )

        convertidos = sorted(saida_dir.glob(f"*.{alvo_ext}"))
        if not convertidos:
            raise ErroExtracao(
                "A conversão do LibreOffice não gerou arquivo de saída. O documento pode estar corrompido."
            )

        if progresso:
            progresso("Lendo texto convertido", 0.55)

        if eh_apresentacao:
            livro = extrair_pdf(convertidos[0], titulo_padrao=titulo_padrao, progresso=progresso)
        else:
            livro = extrair_html(convertidos[0], titulo_padrao=titulo_padrao, progresso=progresso)

        # LibreOffice às vezes coloca o nome do arquivo temporário como <title>
        if not livro.titulo or livro.titulo == convertidos[0].stem:
            livro.titulo = titulo_padrao
        return livro
