#!/usr/bin/env bash
set -euo pipefail

# ---------------------------------------------------------------------------
# RawCine Native Dependency Builder (arm64-v8a, Android API 24+, 16 KB aligned)
#
# Builds:
#   1. motioncam-decoder (C++ static library via Android NDK CMake)
#   2. gyroflow_core     (Optional Rust library via cargo-ndk; set BUILD_GYROFLOW=1)
#
# Prerequisites:
#   - ANDROID_NDK_HOME set to your NDK root (r26b+ recommended for 16 KB alignment)
#   - cmake >= 3.22.1, ninja, git
#   - If BUILD_GYROFLOW=1: rustup with target aarch64-linux-android & cargo-ndk
# ---------------------------------------------------------------------------

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"

THIRD_PARTY_DIR="${PROJECT_ROOT}/app/src/main/cpp/third_party"
PREBUILT_DIR="${THIRD_PARTY_DIR}/prebuilt/arm64-v8a"
JNILIBS_DIR="${PROJECT_ROOT}/app/src/main/jniLibs/arm64-v8a"
HEADERS_OUT="${THIRD_PARTY_DIR}/include"

ANDROID_API="${ANDROID_API:-24}"
BUILD_GYROFLOW="${BUILD_GYROFLOW:-1}"

if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
    echo "ERROR: ANDROID_NDK_HOME is not set."
    echo "Example: export ANDROID_NDK_HOME=\$HOME/Android/Sdk/ndk/27.2.12479018"
    exit 1
fi

TOOLCHAIN_FILE="${ANDROID_NDK_HOME}/build/cmake/android.toolchain.cmake"
if [[ ! -f "${TOOLCHAIN_FILE}" ]]; then
    echo "ERROR: CMake toolchain not found at ${TOOLCHAIN_FILE}"
    exit 1
fi

mkdir -p "${THIRD_PARTY_DIR}" "${PREBUILT_DIR}" "${JNILIBS_DIR}" "${HEADERS_OUT}"

# ---------------------------------------------------------------------------
# 1. Build motioncam-decoder (C++ static library for arm64-v8a)
# ---------------------------------------------------------------------------
MOTIONCAM_DIR="${THIRD_PARTY_DIR}/motioncam-decoder"
if [[ ! -d "${MOTIONCAM_DIR}/.git" ]]; then
    git clone --depth 1 --recurse-submodules \
        https://github.com/mirsadm/motioncam-decoder.git "${MOTIONCAM_DIR}"
fi

cmake -S "${MOTIONCAM_DIR}" -B "${MOTIONCAM_DIR}/build-arm64-v8a" \
    -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="${TOOLCHAIN_FILE}" \
    -DANDROID_ABI=arm64-v8a \
    -DANDROID_PLATFORM="android-${ANDROID_API}" \
    -DANDROID_STL=c++_shared \
    -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_POSITION_INDEPENDENT_CODE=ON \
    -DCMAKE_CXX_FLAGS="-Wno-error" \
    -DBUILD_SHARED_LIBS=OFF \
    -DBUILD_TESTING=OFF

cmake --build "${MOTIONCAM_DIR}/build-arm64-v8a" \
    --target motioncam_decoder \
    --config Release -j "$(nproc)"

# Copy built static archive(s) into prebuilt directory
find "${MOTIONCAM_DIR}/build-arm64-v8a" -maxdepth 4 -name "libmotioncam*.a" \
    -exec cp -v {} "${PREBUILT_DIR}/" \;

echo "motioncam-decoder build complete -> ${PREBUILT_DIR}"

# ---------------------------------------------------------------------------
# 2. Build gyroflow_core (Optional Rust crate via cargo-ndk for arm64-v8a)
# ---------------------------------------------------------------------------
if [[ "${BUILD_GYROFLOW}" != "1" ]]; then
    echo "Skipping gyroflow_core (BUILD_GYROFLOW=${BUILD_GYROFLOW}); RawCine will use built-in C++20 SO(3) stabilizer."
    exit 0
fi

GYROFLOW_DIR="${THIRD_PARTY_DIR}/gyroflow"
if [[ ! -d "${GYROFLOW_DIR}/.git" ]]; then
    git clone --depth 1 https://github.com/gyroflow/gyroflow.git "${GYROFLOW_DIR}"
fi

rustup target add aarch64-linux-android

if ! command -v cargo-ndk >/dev/null 2>&1; then
    echo "Installing cargo-ndk..."
    cargo install cargo-ndk
fi

# Build the thin C-ABI cdylib crate (Step 3) directly into jniLibs/arm64-v8a/
GYROFLOW_FFI_DIR="${THIRD_PARTY_DIR}/gyroflow-ffi"
pushd "${GYROFLOW_FFI_DIR}" >/dev/null
RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384" \
    cargo ndk -t arm64-v8a --platform "${ANDROID_API}" \
    -o "${PROJECT_ROOT}/app/src/main/jniLibs" \
    build --release
popd >/dev/null

echo "gyroflow_core C-ABI shared library built -> ${JNILIBS_DIR}/libgyroflow_core.so"
echo "All native dependencies built successfully."
