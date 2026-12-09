#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ANDROID_SDK="${ANDROID_HOME:-$HOME/Android/Sdk}"
NDK_DIR="${ANDROID_NDK_HOME:-$ANDROID_SDK/ndk/28.2.13676358}"
CMAKE_BIN_DIR="$ANDROID_SDK/cmake/3.22.1/bin"
export PATH="$CMAKE_BIN_DIR:$PATH"

CMAKE_BIN="$(command -v cmake)"
NINJA_BIN="$(command -v ninja)"
CACHE_ROOT="${MILOCO_NATIVE_CACHE:-$HOME/.cache/miloco-tools}"
DEPS_DIR="$CACHE_ROOT/native-src"
LLAMA_SRC="$DEPS_DIR/llama.cpp"
SHERPA_TAR="$DEPS_DIR/sherpa-onnx-v2.0.3-android.tar.bz2"
SHERPA_DIR="$DEPS_DIR/sherpa-onnx-android"
SNAPDRAGON_IMAGE="ghcr.io/snapdragon-toolchain/arm64-android:v0.8"

mkdir -p "$DEPS_DIR"

# 1. Ensure llama.cpp, Sherpa-ONNX v2.0.3 Android SDK & Vulkan/SPIR-V headers are cached
if [ ! -d "$LLAMA_SRC/.git" ]; then
  git clone --depth 1 https://github.com/ggml-org/llama.cpp.git "$LLAMA_SRC"
fi
HEX_PIPE_PATCH="$REPO_ROOT/patches/llama-hexagon-speculative-hmx-pipeline.patch"
if [ -f "$HEX_PIPE_PATCH" ]; then
  if git -C "$LLAMA_SRC" apply --check "$HEX_PIPE_PATCH" 2>/dev/null; then
    echo "Applying Hexagon speculative HMX pipeline patch to llama.cpp..."
    git -C "$LLAMA_SRC" apply "$HEX_PIPE_PATCH"
  elif git -C "$LLAMA_SRC" apply --reverse --check "$HEX_PIPE_PATCH" 2>/dev/null; then
    echo "Hexagon speculative HMX pipeline patch already applied."
  else
    echo "Warning: $HEX_PIPE_PATCH did not apply cleanly against cached llama.cpp; continuing with current source."
  fi
fi
if [ ! -f "$REPO_ROOT/app/src/main/cpp/sherpa-onnx-c-api.h" ]; then
  if [ ! -f "$DEPS_DIR/sherpa-onnx-c-api.h" ]; then
    curl -sL --fail -o "$DEPS_DIR/sherpa-onnx-c-api.h" \
      "https://raw.githubusercontent.com/k2-fsa/sherpa-onnx/v2.0.3/sherpa-onnx/c-api/c-api.h"
  fi
  cp "$DEPS_DIR/sherpa-onnx-c-api.h" "$REPO_ROOT/app/src/main/cpp/sherpa-onnx-c-api.h"
fi
if [ ! -d "$SHERPA_DIR/jniLibs/arm64-v8a" ]; then
  if [ ! -f "$SHERPA_TAR" ]; then
    curl -L --fail -o "$SHERPA_TAR" \
      "https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.3/sherpa-onnx-v2.0.3-android.tar.bz2"
  fi
  mkdir -p "$SHERPA_DIR"
  tar -xjf "$SHERPA_TAR" -C "$SHERPA_DIR"
fi

if [ ! -d "$DEPS_DIR/Vulkan-Headers/.git" ]; then
  git clone --depth 1 https://github.com/KhronosGroup/Vulkan-Headers.git "$DEPS_DIR/Vulkan-Headers"
fi
if [ ! -d "$DEPS_DIR/SPIRV-Headers/.git" ]; then
  git clone --depth 1 https://github.com/KhronosGroup/SPIRV-Headers.git "$DEPS_DIR/SPIRV-Headers"
fi
if [ ! -f "$DEPS_DIR/vk-sdk-stage/include/vulkan/vulkan.hpp" ]; then
  "$CMAKE_BIN" -S "$DEPS_DIR/Vulkan-Headers" -B "$DEPS_DIR/vk-headers-build" -DCMAKE_INSTALL_PREFIX="$DEPS_DIR/vk-sdk-stage"
  "$CMAKE_BIN" --install "$DEPS_DIR/vk-headers-build"
  "$CMAKE_BIN" -S "$DEPS_DIR/SPIRV-Headers" -B "$DEPS_DIR/spirv-headers-build" -DCMAKE_INSTALL_PREFIX="$DEPS_DIR/vk-sdk-stage"
  "$CMAKE_BIN" --install "$DEPS_DIR/spirv-headers-build"
fi

STAGE_ANDR="$CACHE_ROOT/stage-snapdragon-arm64"
JNI_OUT="$REPO_ROOT/app/src/main/jniLibs/arm64-v8a"
rm -rf "$STAGE_ANDR" "$JNI_OUT"
mkdir -p "$STAGE_ANDR" "$JNI_OUT"

# 2. Cross-compile llama.cpp + JNI for Redmi K90 Pro Max (Snapdragon 8 Elite Gen 5:
#    Qualcomm Hexagon HTP v73..v85 NPU + Adreno 840 OpenCL GPU + Vulkan 1.3 GPU + 7 dynamic Arm64 CPU backends)
if command -v docker >/dev/null 2>&1 && docker image inspect "$SNAPDRAGON_IMAGE" >/dev/null 2>&1; then
  echo "=== Building full Snapdragon Hexagon HTP + Adreno OpenCL + Vulkan + Arm64 CPU via $SNAPDRAGON_IMAGE ==="
  BUILD_SNAP="$CACHE_ROOT/build-llama-snapdragon-arm64"
  BUILD_JNI_SNAP="$CACHE_ROOT/build-miloco-jni-snapdragon"
  mkdir -p "$BUILD_SNAP" "$BUILD_JNI_SNAP"

  docker run --rm \
    -u "$(id -u):$(id -g)" \
    --platform linux/amd64 \
    -v "$LLAMA_SRC:/llama-src:ro" \
    -v "$DEPS_DIR/vk-sdk-stage:/vk-sdk:ro" \
    -v "$REPO_ROOT/app/src/main/cpp:/miloco-cpp:ro" \
    -v "$BUILD_SNAP:/build-llama" \
    -v "$BUILD_JNI_SNAP:/build-jni" \
    -v "$STAGE_ANDR:/stage" \
    "$SNAPDRAGON_IMAGE" \
    bash -euo pipefail -c '
      echo "Container env: ANDROID_NDK_ROOT=${ANDROID_NDK_ROOT:-} HEXAGON_SDK_ROOT=${HEXAGON_SDK_ROOT:-} HEXAGON_TOOLS_ROOT=${HEXAGON_TOOLS_ROOT:-}"
      NDK_SYSROOT="${ANDROID_NDK_ROOT}/toolchains/llvm/prebuilt/linux-x86_64/sysroot"
      GLSLC_BIN="${ANDROID_NDK_ROOT}/shader-tools/linux-x86_64/glslc"

      if [ "${FORCE_REBUILD_LLAMA:-0}" = "1" ] || [ ! -f /build-llama/bin/libllama.so ] || [ ! -f /build-llama/bin/libmtmd.so ] || [ ! -f /build-llama/ggml/src/ggml-hexagon/libggml-htp-v85.so ]; then
        cmake -S /llama-src -B /build-llama -G Ninja \
          -DCMAKE_BUILD_TYPE=Release \
          -DCMAKE_TOOLCHAIN_FILE="${ANDROID_NDK_ROOT}/build/cmake/android.toolchain.cmake" \
          -DANDROID_ABI=arm64-v8a \
          -DANDROID_PLATFORM=android-34 \
          -DCMAKE_FIND_ROOT_PATH="/vk-sdk;${NDK_SYSROOT}" \
          -DCMAKE_PREFIX_PATH="/vk-sdk" \
          -DHEXAGON_SDK_ROOT="${HEXAGON_SDK_ROOT}" \
          -DHEXAGON_TOOLS_ROOT="${HEXAGON_TOOLS_ROOT}" \
          -DPREBUILT_LIB_DIR="android_aarch64" \
          -DVulkan_GLSLC_EXECUTABLE="${GLSLC_BIN}" \
          -DVulkan_INCLUDE_DIR="/vk-sdk/include" \
          -DVulkan_LIBRARY="${NDK_SYSROOT}/usr/lib/aarch64-linux-android/34/libvulkan.so" \
          -DGGML_VULKAN_SPIRV_INCLUDE_DIR="/vk-sdk/include" \
          -DBUILD_SHARED_LIBS=ON \
          -DCMAKE_PLATFORM_NO_VERSIONED_SONAME=ON \
          -DGGML_BACKEND_DL=ON \
          -DGGML_CPU_ALL_VARIANTS=ON \
          -DGGML_CPU_KLEIDIAI=ON \
          -DGGML_HEXAGON=ON \
          -DGGML_OPENCL=ON \
          -DGGML_VULKAN=ON \
          -DGGML_OPENMP=OFF \
          -DGGML_LLAMAFILE=OFF \
          -DLLAMA_OPENSSL=OFF \
          -DLLAMA_BUILD_COMMON=OFF \
          -DLLAMA_BUILD_MTMD=ON \
          -DLLAMA_BUILD_TESTS=OFF \
          -DLLAMA_BUILD_EXAMPLES=OFF \
          -DLLAMA_BUILD_TOOLS=OFF \
          -DLLAMA_BUILD_SERVER=OFF \
          -DLLAMA_CURL=OFF \
          -DCMAKE_SHARED_LINKER_FLAGS="-Wl,-z,max-page-size=16384" \
          -DCMAKE_MODULE_LINKER_FLAGS="-Wl,-z,max-page-size=16384"

        cmake --build /build-llama --target llama mtmd ggml ggml-base ggml-hexagon ggml-opencl ggml-vulkan \
          htp-v73 htp-v75 htp-v79 htp-v81 htp-v85 \
          ggml-cpu-android_armv8.0_1 \
          ggml-cpu-android_armv8.2_1 \
          ggml-cpu-android_armv8.2_2 \
          ggml-cpu-android_armv8.6_1 \
          ggml-cpu-android_armv9.0_1 \
          ggml-cpu-android_armv9.2_1 \
          ggml-cpu-android_armv9.2_2 \
          -j"$(nproc)"
      else
        echo "Reusing prebuilt Snapdragon llama/mtmd/ggml/Hexagon HTP/OpenCL/Vulkan libs in /build-llama"
        if [ /llama-src/ggml/src/ggml-hexagon/htp-kparams.cpp -nt /build-llama/bin/libggml-hexagon.so ]; then
          echo "Detected updated htp-kparams.cpp; incrementally rebuilding libggml-hexagon.so..."
          cmake --build /build-llama --target ggml-hexagon -j"$(nproc)"
        fi
      fi

      find /build-llama -type f -name "lib*.so" -exec cp -f {} /stage/ \;
      find /build-llama -type f -name "lib*.so.*" | while read -r verfile; do
        base="$(basename "$verfile" | sed -E "s/\.so\..*/.so/")"
        if [ ! -f "/stage/$base" ]; then
          cp -f "$verfile" "/stage/$base"
        fi
      done
      rm -rf /build-jni/*
      cmake -S /miloco-cpp -B /build-jni -G Ninja \
        -DCMAKE_BUILD_TYPE=Release \
        -DCMAKE_TOOLCHAIN_FILE="${ANDROID_NDK_ROOT}/build/cmake/android.toolchain.cmake" \
        -DANDROID_ABI=arm64-v8a \
        -DANDROID_PLATFORM=android-34 \
        -DLLAMA_SRC_DIR=/llama-src \
        -DLLAMA_LIB_DIR=/stage
      cmake --build /build-jni -j"$(nproc)"
      cp -f /build-jni/libmiloco_native_inference.so /stage/

      STRIP_BIN="${ANDROID_NDK_ROOT}/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"
      for sofile in /stage/libggml*.so /stage/libllama.so /stage/libmtmd.so /stage/libmiloco_native_inference.so; do
        case "$(basename "$sofile")" in
          libggml-htp-*.so) continue ;; # Keep QDSP6 Hexagon DSP skel ELF intact!
        esac
        "$STRIP_BIN" --strip-unneeded "$sofile"
      done
    '
  cp -f "$STAGE_ANDR"/lib*.so "$JNI_OUT/"
else
  echo "=== Snapdragon Docker toolchain not found locally; falling back to host NDK Vulkan + Arm64 CPU build ==="
  BUILD_LLAMA_ANDR="$CACHE_ROOT/build-llama-xring-arm64"
  mkdir -p "$BUILD_LLAMA_ANDR"
  "$CMAKE_BIN" -S "$LLAMA_SRC" -B "$BUILD_LLAMA_ANDR" -G Ninja \
    -DCMAKE_MAKE_PROGRAM="$NINJA_BIN" \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_TOOLCHAIN_FILE="$NDK_DIR/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a \
    -DANDROID_PLATFORM=android-33 \
    -DCMAKE_FIND_ROOT_PATH="$DEPS_DIR/vk-sdk-stage;$NDK_DIR/toolchains/llvm/prebuilt/linux-x86_64/sysroot" \
    -DCMAKE_PREFIX_PATH="$DEPS_DIR/vk-sdk-stage" \
    -DVulkan_GLSLC_EXECUTABLE="$NDK_DIR/shader-tools/linux-x86_64/glslc" \
    -DVulkan_INCLUDE_DIR="$DEPS_DIR/vk-sdk-stage/include" \
    -DVulkan_LIBRARY="$NDK_DIR/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/aarch64-linux-android/33/libvulkan.so" \
    -DGGML_VULKAN_SPIRV_INCLUDE_DIR="$DEPS_DIR/vk-sdk-stage/include" \
    -DBUILD_SHARED_LIBS=ON \
    -DCMAKE_PLATFORM_NO_VERSIONED_SONAME=ON \
    -DGGML_BACKEND_DL=ON \
    -DGGML_CPU_ALL_VARIANTS=ON \
    -DGGML_CPU_KLEIDIAI=ON \
    -DGGML_VULKAN=ON \
    -DGGML_OPENMP=OFF \
    -DLLAMA_BUILD_COMMON=OFF \
    -DLLAMA_BUILD_MTMD=ON \
    -DLLAMA_BUILD_TESTS=OFF \
    -DLLAMA_BUILD_EXAMPLES=OFF \
    -DLLAMA_BUILD_TOOLS=OFF \
    -DLLAMA_BUILD_SERVER=OFF \
    -DLLAMA_CURL=OFF \
    -DCMAKE_SHARED_LINKER_FLAGS="-Wl,-z,max-page-size=16384" \
    -DCMAKE_MODULE_LINKER_FLAGS="-Wl,-z,max-page-size=16384"

  "$CMAKE_BIN" --build "$BUILD_LLAMA_ANDR" --target llama mtmd ggml ggml-base ggml-vulkan \
    ggml-cpu-android_armv8.0_1 \
    ggml-cpu-android_armv8.2_1 \
    ggml-cpu-android_armv8.2_2 \
    ggml-cpu-android_armv8.6_1 \
    ggml-cpu-android_armv9.0_1 \
    ggml-cpu-android_armv9.2_1 \
    ggml-cpu-android_armv9.2_2 \
    -j"$(nproc)"

  find "$BUILD_LLAMA_ANDR" -type f -name "lib*.so" -exec cp -f {} "$STAGE_ANDR/" \;
  BUILD_JNI_ANDR="$CACHE_ROOT/build-miloco-jni-arm64"
  rm -rf "$BUILD_JNI_ANDR"
  "$CMAKE_BIN" -S "$REPO_ROOT/app/src/main/cpp" -B "$BUILD_JNI_ANDR" -G Ninja \
    -DCMAKE_MAKE_PROGRAM="$NINJA_BIN" \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_TOOLCHAIN_FILE="$NDK_DIR/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a \
    -DANDROID_PLATFORM=android-33 \
    -DLLAMA_SRC_DIR="$LLAMA_SRC" \
    -DLLAMA_LIB_DIR="$STAGE_ANDR"
  "$CMAKE_BIN" --build "$BUILD_JNI_ANDR" -j"$(nproc)"
  cp -f "$STAGE_ANDR"/lib*.so "$JNI_OUT/"
  cp -f "$BUILD_JNI_ANDR/libmiloco_native_inference.so" "$JNI_OUT/"
  STRIP_BIN="$NDK_DIR/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"
  for sofile in "$JNI_OUT"/libggml*.so "$JNI_OUT"/libllama.so "$JNI_OUT"/libmtmd.so "$JNI_OUT"/libmiloco_native_inference.so; do
    "$STRIP_BIN" --strip-unneeded "$sofile"
  done
fi

# 3. Add Sherpa-ONNX v2.0.3 offline ASR runtime (NNAPI -> Oryon CPU fallback)
cp -f "$SHERPA_DIR/jniLibs/arm64-v8a/libonnxruntime.so" "$JNI_OUT/"
cp -f "$SHERPA_DIR/jniLibs/arm64-v8a/libsherpa-onnx-c-api.so" "$JNI_OUT/"

# 4. Also build Linux x86_64 host JNI library (dynamic CPU + optional NVIDIA CUDA plugins)
#    for Linux :server-host runtime AND JVM unit tests (`./gradlew test`).
export JAVA_HOME="${JAVA_HOME:-$HOME/.cache/miloco-tools/jdk21}"
BUILD_LLAMA_HOST="$CACHE_ROOT/build-llama-host-x64-dl"
mkdir -p "$BUILD_LLAMA_HOST"
HOST_CUDA_FLAGS=()
HOST_TARGETS=(llama mtmd ggml ggml-base ggml-cpu)
if [ "${MILOCO_DISABLE_CUDA:-0}" != "1" ] && command -v nvcc >/dev/null 2>&1; then
  echo "=== Building Linux x86_64 host native engine WITH NVIDIA CUDA + x86 CPU dynamic plugins ==="
  HOST_CUDA_FLAGS=(
    -DGGML_CUDA=ON
    -DCMAKE_CUDA_ARCHITECTURES="${MILOCO_CUDA_ARCHS:-86;89}"
  )
  HOST_TARGETS+=(ggml-cuda)
else
  echo "=== Building Linux x86_64 host native engine (x86 CPU dynamic plugin) ==="
  HOST_CUDA_FLAGS=(-DGGML_CUDA=OFF)
  rm -f "$BUILD_LLAMA_HOST/bin/libggml-cuda.so"*
fi

"$CMAKE_BIN" -S "$LLAMA_SRC" -B "$BUILD_LLAMA_HOST" -G Ninja \
  -DCMAKE_MAKE_PROGRAM="$NINJA_BIN" \
  -DCMAKE_BUILD_TYPE=Release \
  -DBUILD_SHARED_LIBS=ON \
  -DCMAKE_PLATFORM_NO_VERSIONED_SONAME=ON \
  -DGGML_BACKEND_DL=ON \
  -DGGML_NATIVE=OFF \
  -DGGML_CPU=ON \
  -DGGML_OPENMP=OFF \
  -DGGML_LLAMAFILE=OFF \
  -DLLAMA_OPENSSL=OFF \
  -DLLAMA_BUILD_COMMON=OFF \
  -DLLAMA_BUILD_MTMD=ON \
  -DLLAMA_BUILD_TESTS=OFF \
  -DLLAMA_BUILD_EXAMPLES=OFF \
  -DLLAMA_BUILD_TOOLS=OFF \
  -DLLAMA_BUILD_SERVER=OFF \
  -DLLAMA_CURL=OFF \
  "${HOST_CUDA_FLAGS[@]}"
"$CMAKE_BIN" --build "$BUILD_LLAMA_HOST" --target "${HOST_TARGETS[@]}" -j"$(nproc)"

HOST_OUT="$REPO_ROOT/build/host-jni"
rm -rf "$HOST_OUT"
mkdir -p "$HOST_OUT"
find "$BUILD_LLAMA_HOST/bin" -maxdepth 1 \( -type f -o -type l \) -name "lib*.so*" -exec cp -P {} "$HOST_OUT/" \;

BUILD_JNI_HOST="$CACHE_ROOT/build-miloco-jni-host"
rm -rf "$BUILD_JNI_HOST"
"$CMAKE_BIN" -S "$REPO_ROOT/app/src/main/cpp" -B "$BUILD_JNI_HOST" -G Ninja \
  -DCMAKE_MAKE_PROGRAM="$NINJA_BIN" \
  -DCMAKE_BUILD_TYPE=Release \
  -DLLAMA_SRC_DIR="$LLAMA_SRC" \
  -DLLAMA_LIB_DIR="$HOST_OUT"
"$CMAKE_BIN" --build "$BUILD_JNI_HOST" -j"$(nproc)"
cp -f "$BUILD_JNI_HOST/libmiloco_native_inference.so" "$HOST_OUT/"

echo "=== Android Snapdragon arm64-v8a jniLibs ==="
ls -lh "$JNI_OUT"
echo "=== Linux Host x86_64 JNI ==="
ls -lh "$HOST_OUT"
