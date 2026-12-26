cmake_minimum_required(VERSION 3.22.1)

project(rawcine_engine LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

if(NOT ANDROID_ABI STREQUAL "arm64-v8a")
    message(WARNING "RawCine native pipeline is tuned for arm64-v8a; current ABI is ${ANDROID_ABI}")
endif()

# Paths for third-party native dependencies (built via scripts/build_native_deps.sh)
set(THIRD_PARTY_DIR "${CMAKE_CURRENT_SOURCE_DIR}/third_party")
set(PREBUILT_LIB_DIR "${THIRD_PARTY_DIR}/prebuilt/${ANDROID_ABI}")
set(JNILIBS_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}")

# ---------------------------------------------------------------------------
# Engine Source Files
# Step 1 includes native_build_info.cpp only.
# Subsequent steps will append McrawReader.cpp / GyroflowBridge.cpp here.
# ---------------------------------------------------------------------------
set(RAWCINE_SOURCES
    native_build_info.cpp
    McrawReader.cpp
    McrawJni.cpp
    GyroflowBridge.cpp
    GyroflowJni.cpp
    GlInteropJni.cpp
)

add_library(rawcine_engine SHARED ${RAWCINE_SOURCES})

target_include_directories(rawcine_engine PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}"
    "${THIRD_PARTY_DIR}/include"
)

target_compile_options(rawcine_engine PRIVATE
    -O3
    -ffast-math
    -fvisibility=hidden
    -fvisibility-inlines-hidden
    -Wall
    -Wextra
    -Wno-unused-parameter
)

# 16 KB ELF page-size alignment for Android 15/16+ devices
target_link_options(rawcine_engine PRIVATE
    -Wl,-z,max-page-size=16384
    -Wl,-z,common-page-size=16384
    -Wl,--no-undefined
)

# ---------------------------------------------------------------------------
# Dependency 1: motioncam-decoder (C++ static library or source submodule)
# ---------------------------------------------------------------------------
set(MOTIONCAM_SRC_DIR "${THIRD_PARTY_DIR}/motioncam-decoder")
set(MOTIONCAM_PREBUILT_LIB "${PREBUILT_LIB_DIR}/libmotioncam_decoder.a")
set(MOTIONCAM_PREBUILT_ALT "${PREBUILT_LIB_DIR}/libmotioncam-decoder.a")

if(EXISTS "${MOTIONCAM_PREBUILT_LIB}")
    add_library(motioncam_decoder STATIC IMPORTED GLOBAL)
    set_target_properties(motioncam_decoder PROPERTIES
        IMPORTED_LOCATION "${MOTIONCAM_PREBUILT_LIB}"
    )
    target_include_directories(rawcine_engine PRIVATE
        "${MOTIONCAM_SRC_DIR}/lib/include"
        "${MOTIONCAM_SRC_DIR}/include"
        "${MOTIONCAM_SRC_DIR}/thirdparty"
    )
    target_link_libraries(rawcine_engine PRIVATE motioncam_decoder)
    target_compile_definitions(rawcine_engine PRIVATE RAWCINE_HAS_MOTIONCAM_DECODER=1)
    message(STATUS "Linked prebuilt motioncam-decoder: ${MOTIONCAM_PREBUILT_LIB}")
elseif(EXISTS "${MOTIONCAM_PREBUILT_ALT}")
    add_library(motioncam_decoder STATIC IMPORTED GLOBAL)
    set_target_properties(motioncam_decoder PROPERTIES
        IMPORTED_LOCATION "${MOTIONCAM_PREBUILT_ALT}"
    )
    target_include_directories(rawcine_engine PRIVATE
        "${MOTIONCAM_SRC_DIR}/lib/include"
        "${MOTIONCAM_SRC_DIR}/include"
        "${MOTIONCAM_SRC_DIR}/thirdparty"
    )
    target_link_libraries(rawcine_engine PRIVATE motioncam_decoder)
    target_compile_definitions(rawcine_engine PRIVATE RAWCINE_HAS_MOTIONCAM_DECODER=1)
    message(STATUS "Linked prebuilt motioncam-decoder: ${MOTIONCAM_PREBUILT_ALT}")
elseif(EXISTS "${MOTIONCAM_SRC_DIR}/CMakeLists.txt")
    set(BUILD_TESTING OFF CACHE BOOL "" FORCE)
    add_subdirectory("${MOTIONCAM_SRC_DIR}" "${CMAKE_CURRENT_BINARY_DIR}/motioncam-decoder")
    if(TARGET motioncam-decoder)
        target_link_libraries(rawcine_engine PRIVATE motioncam-decoder)
    elseif(TARGET motioncam_decoder)
        target_link_libraries(rawcine_engine PRIVATE motioncam_decoder)
    endif()
    target_include_directories(rawcine_engine PRIVATE
        "${MOTIONCAM_SRC_DIR}/lib/include"
        "${MOTIONCAM_SRC_DIR}/include"
        "${MOTIONCAM_SRC_DIR}/thirdparty"
    )
    target_compile_definitions(rawcine_engine PRIVATE RAWCINE_HAS_MOTIONCAM_DECODER=1)
    message(STATUS "Building motioncam-decoder from source: ${MOTIONCAM_SRC_DIR}")
else()
    target_compile_definitions(rawcine_engine PRIVATE RAWCINE_HAS_MOTIONCAM_DECODER=0)
    message(STATUS
        "motioncam-decoder not found yet. Run scripts/build_native_deps.sh to build "
        "libmotioncam_decoder.a into ${PREBUILT_LIB_DIR}."
    )
endif()

# ---------------------------------------------------------------------------
# Dependency 2: gyroflow-core (Rust crate built via cargo-ndk)
# ---------------------------------------------------------------------------
set(GYROFLOW_SO "${JNILIBS_DIR}/libgyroflow_core.so")
set(GYROFLOW_A "${PREBUILT_LIB_DIR}/libgyroflow_core.a")

if(EXISTS "${GYROFLOW_SO}")
    add_library(gyroflow_core SHARED IMPORTED GLOBAL)
    set_target_properties(gyroflow_core PROPERTIES
        IMPORTED_LOCATION "${GYROFLOW_SO}"
        IMPORTED_SONAME "libgyroflow_core.so"
    )
    target_link_libraries(rawcine_engine PRIVATE gyroflow_core)
    target_compile_definitions(rawcine_engine PRIVATE RAWCINE_HAS_GYROFLOW_CORE=1)
    message(STATUS "Linked prebuilt gyroflow-core (shared): ${GYROFLOW_SO}")
elseif(EXISTS "${GYROFLOW_A}")
    add_library(gyroflow_core STATIC IMPORTED GLOBAL)
    set_target_properties(gyroflow_core PROPERTIES
        IMPORTED_LOCATION "${GYROFLOW_A}"
    )
    target_link_libraries(rawcine_engine PRIVATE gyroflow_core)
    target_compile_definitions(rawcine_engine PRIVATE RAWCINE_HAS_GYROFLOW_CORE=1)
    message(STATUS "Linked prebuilt gyroflow-core (static): ${GYROFLOW_A}")
else()
    target_compile_definitions(rawcine_engine PRIVATE RAWCINE_HAS_GYROFLOW_CORE=0)
    message(STATUS
        "gyroflow-core not found yet. Run scripts/build_native_deps.sh to build "
        "libgyroflow_core.so into ${JNILIBS_DIR}."
    )
endif()

# ---------------------------------------------------------------------------
# Android NDK System Libraries
# ---------------------------------------------------------------------------
find_library(ANDROID_LIB android REQUIRED)
find_library(LOG_LIB log REQUIRED)
find_library(EGL_LIB EGL REQUIRED)
find_library(GLES3_LIB GLESv3 REQUIRED)
find_library(JNIGRAPHICS_LIB jnigraphics REQUIRED)
find_library(MEDIANDK_LIB mediandk REQUIRED)

target_link_libraries(rawcine_engine PRIVATE
    ${ANDROID_LIB}
    ${LOG_LIB}
    ${EGL_LIB}
    ${GLES3_LIB}
    ${JNIGRAPHICS_LIB}
    ${MEDIANDK_LIB}
    m
    dl
)
