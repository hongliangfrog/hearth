#!/usr/bin/env bash
# 交叉编译 llama.cpp 的 llama-server（arm64-v8a，只开 CPU 后端，静态链接），
# 产物拷进 App：apps/android/app/src/main/jniLibs/arm64-v8a/libllama-server.so
#
# 用法：scripts/ondevice/build-llama-android.sh [llama.cpp 源码目录]
# 方案：docs/shengji/ONDEVICE_VL_RAG_AGENT.md §5.1（不开 Vulkan / Hexagon：Qwen3.5 在这些后端上有乱码报告）
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
SRC="${1:-/data/family_ai/ondevice/llama.cpp}"
NDK="${ANDROID_NDK:-$ROOT/.toolchain/sdk/ndk/27.2.12479018}"
OUT="$ROOT/apps/android/app/src/main/jniLibs/arm64-v8a"
BUILD="$SRC/build-android"
PIN="$(cat "$ROOT/scripts/ondevice/LLAMA_CPP_COMMIT")"

[ -d "$NDK" ] || { echo "找不到 NDK：$NDK" >&2; exit 1; }
HEAD="$(git -C "$SRC" rev-parse --short HEAD)"
if [ "$HEAD" != "$PIN" ]; then
  echo "llama.cpp 提交号 $HEAD 与锁定的 $PIN 不一致；升级须重跑评测后再改 LLAMA_CPP_COMMIT" >&2
  exit 1
fi

cmake -S "$SRC" -B "$BUILD" -G "Unix Makefiles" \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-28 -DANDROID_STL=c++_static \
  -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_C_FLAGS="-march=armv8.2-a+dotprod+i8mm" -DCMAKE_CXX_FLAGS="-march=armv8.2-a+dotprod+i8mm" \
  -DBUILD_SHARED_LIBS=OFF -DGGML_OPENMP=OFF -DGGML_NATIVE=OFF -DGGML_LLAMAFILE=ON \
  -DGGML_VULKAN=OFF -DGGML_OPENCL=OFF \
  -DLLAMA_CURL=OFF -DLLAMA_OPENSSL=OFF -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_EXAMPLES=OFF -DLLAMA_BUILD_SERVER=ON
cmake --build "$BUILD" --target llama-server -j"$(nproc)"

mkdir -p "$OUT"
"$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip" -o "$OUT/libllama-server.so" "$BUILD/bin/llama-server"
file "$OUT/libllama-server.so"
ls -la "$OUT"
