#!/usr/bin/env bash
# Baixa a biblioteca de voz e o modelo Kokoro (não ficam no git).
set -euo pipefail
cd "$(dirname "$0")"
V=1.13.8
AAR="app/libs/sherpa-onnx-$V.aar"
mkdir -p app/libs app/src/main/assets/kokoro
[ -f "$AAR" ] || curl -fL -o "$AAR" "https://github.com/k2-fsa/sherpa-onnx/releases/download/v$V/sherpa-onnx-$V.aar"
if [ ! -f app/src/main/assets/kokoro/model.onnx ]; then
    PACOTE="${NARRADOR_KOKORO_TAR:-}"
    if [ -z "$PACOTE" ]; then
        PACOTE="$(mktemp -d)/kokoro.tar.bz2"
        curl -fL -o "$PACOTE" https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kokoro-multi-lang-v1_0.tar.bz2
    fi
    echo "60703707bc05ccd48d60e1eb723f38b07d6e474795a0b6a588d7220400e0f7a4  $PACOTE" | sha256sum -c -
    tar -xjf "$PACOTE" -C app/src/main/assets/kokoro --strip-components=1 \
        kokoro-multi-lang-v1_0/model.onnx kokoro-multi-lang-v1_0/voices.bin \
        kokoro-multi-lang-v1_0/tokens.txt kokoro-multi-lang-v1_0/espeak-ng-data kokoro-multi-lang-v1_0/LICENSE
fi
echo "633c24321e06b1fe79feafa03ea16cbc0f8a286641e2da3559bac91bdb13bd96  $AAR" | sha256sum -c -
