#!/usr/bin/env bash
# 小幫手「聽一句話」用的兩樣東西，打包前下載，對過指紋才用：
#  sherpa-onnx 2.0.4（Apache 2.0，https://github.com/k2-fsa/sherpa-onnx）
#  中英文小模型 sherpa-onnx-kws-zipformer-zh-en-3M-2025-12-20（同一個專案放出來的）
set -euo pipefail
cd "$(dirname "$0")/.."
B=https://github.com/k2-fsa/sherpa-onnx/releases/download
A=sherpa-onnx-static-link-onnxruntime-2.0.4.aar
M=sherpa-onnx-kws-zipformer-zh-en-3M-2025-12-20
mkdir -p ear/dl glasshelper/libs glasshelper/src/main/jniLibs/arm64-v8a glasshelper/src/main/assets/kws
[ -f "ear/dl/$A" ] || curl -fsSL --retry 3 -o "ear/dl/$A" "$B/v2.0.4/$A"
[ -f "ear/dl/$M.tar.bz2" ] || curl -fsSL --retry 3 -o "ear/dl/$M.tar.bz2" "$B/kws-models/$M.tar.bz2"
( cd ear/dl && sha256sum -c - <<S
0a8a733aeec4da28f0a22375606ee1c7d8b9c7125babd707a9a0d4e3a3975087  $A
68447f4fbc67e70eee3a93961f36e81e98f47aef73ce7e7ca00885c6cd3616a6  $M.tar.bz2
S
)
unzip -p "ear/dl/$A" classes.jar > glasshelper/libs/sherpa-onnx.jar
unzip -p "ear/dl/$A" jni/arm64-v8a/libsherpa-onnx-jni.so > glasshelper/src/main/jniLibs/arm64-v8a/libsherpa-onnx-jni.so
K=glasshelper/src/main/assets/kws; T=epoch-13-avg-2-chunk-16-left-64
tar -xjOf "ear/dl/$M.tar.bz2" "$M/encoder-$T.int8.onnx" > $K/encoder.onnx
tar -xjOf "ear/dl/$M.tar.bz2" "$M/decoder-$T.onnx" > $K/decoder.onnx
tar -xjOf "ear/dl/$M.tar.bz2" "$M/joiner-$T.int8.onnx" > $K/joiner.onnx
tar -xjOf "ear/dl/$M.tar.bz2" "$M/tokens.txt" > $K/tokens.txt
# 0.51.0：分是不是人聲（Silero VAD，MIT，sherpa-onnx 轉好的那一份），0.6 MB
V=glasshelper/src/main/assets/vad; mkdir -p $V
[ -f ear/dl/silero_vad.onnx ] || curl -fsSL --retry 3 -o ear/dl/silero_vad.onnx "$B/asr-models/silero_vad.onnx"
echo "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6  ear/dl/silero_vad.onnx" | sha256sum -c -
cp ear/dl/silero_vad.onnx $V/
ls -la glasshelper/libs $K glasshelper/src/main/jniLibs/arm64-v8a
