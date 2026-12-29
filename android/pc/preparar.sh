#!/usr/bin/env bash
# Cria os ambientes Python da voz, dentro desta pasta (nada é instalado no sistema).
set -euo pipefail
cd "$(dirname "$(readlink -f "$0")")"
uv venv -q --allow-existing -p 3.12 .venv-emocao
if nvidia-smi >/dev/null 2>&1; then ort='onnxruntime-gpu[cuda,cudnn]'; else ort=onnxruntime; fi
uv pip install -q -p .venv-emocao/bin/python "$ort" numpy soundfile
uv venv -q --allow-existing -p 3.12 .venv-kokoro
uv pip install -q -p .venv-kokoro/bin/python 'sherpa-onnx==1.13.8' numpy soundfile
echo "Ambientes prontos."
