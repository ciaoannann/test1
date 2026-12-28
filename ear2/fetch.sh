#!/usr/bin/env bash
# 練習口令用的第二個模型：打包前下載辨識的程式庫，對過指紋才用。
#  sherpa-onnx 2.0.4（Apache 2.0，https://github.com/k2-fsa/sherpa-onnx），跟小幫手用的是同一份
# 模型本身（82 MB）不放進安裝檔，由手機自己下載一次，見 Ear2.kt。
set -euo pipefail
cd "$(dirname "$0")/.."
A=sherpa-onnx-static-link-onnxruntime-2.0.4.aar
mkdir -p ear2/dl app/libs app/src/main/jniLibs/arm64-v8a
[ -f "ear2/dl/$A" ] || curl -fsSL --retry 3 -o "ear2/dl/$A" "https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/$A"
echo "0a8a733aeec4da28f0a22375606ee1c7d8b9c7125babd707a9a0d4e3a3975087  ear2/dl/$A" | sha256sum -c -
unzip -p "ear2/dl/$A" classes.jar > app/libs/sherpa-onnx.jar
unzip -p "ear2/dl/$A" jni/arm64-v8a/libsherpa-onnx-jni.so > app/src/main/jniLibs/arm64-v8a/libsherpa-onnx-jni.so
ls -la app/libs app/src/main/jniLibs/arm64-v8a
