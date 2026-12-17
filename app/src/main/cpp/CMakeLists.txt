cmake_minimum_required(VERSION 3.22.1)
project(silverlab_vk LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Locate glslc bundled inside Android NDK
file(GLOB GLSLC_CANDIDATES
    "${ANDROID_NDK}/shader-tools/*/glslc"
    "${ANDROID_NDK}/shader-tools/*/glslc.exe"
)
list(GET GLSLC_CANDIDATES 0 GLSLC_EXECUTABLE)
if(NOT GLSLC_EXECUTABLE)
    find_program(GLSLC_EXECUTABLE glslc REQUIRED)
endif()
message(STATUS "SilverLab Vulkan: using glslc = ${GLSLC_EXECUTABLE}")

set(GEN_DIR "${CMAKE_CURRENT_BINARY_DIR}/generated_spv")
file(MAKE_DIRECTORY "${GEN_DIR}")

function(compile_spv_header SHADER_SRC OUT_BASE VAR_NAME EXTRA_FLAGS)
    set(SPV_OUT "${GEN_DIR}/${OUT_BASE}.spv")
    set(HDR_OUT "${GEN_DIR}/${OUT_BASE}_spv.h")
    add_custom_command(
        OUTPUT "${SPV_OUT}"
        COMMAND "${GLSLC_EXECUTABLE}" --target-env=vulkan1.1 -O ${EXTRA_FLAGS} "${SHADER_SRC}" -o "${SPV_OUT}"
        DEPENDS "${SHADER_SRC}" "${CMAKE_CURRENT_SOURCE_DIR}/../resources/silverlab/grain.glsl"
        COMMENT "Compiling SPIR-V: ${OUT_BASE}.spv"
    )
    add_custom_command(
        OUTPUT "${HDR_OUT}"
        COMMAND "${CMAKE_COMMAND}"
            -DIN_FILE="${SPV_OUT}"
            -DOUT_FILE="${HDR_OUT}"
            -DVAR_NAME="${VAR_NAME}"
            -P "${CMAKE_CURRENT_SOURCE_DIR}/bin2h.cmake"
        DEPENDS "${SPV_OUT}" "${CMAKE_CURRENT_SOURCE_DIR}/bin2h.cmake"
        COMMENT "Generating C++ header: ${OUT_BASE}_spv.h"
    )
    set(GENERATED_SPV_HEADERS ${GENERATED_SPV_HEADERS} "${HDR_OUT}" PARENT_SCOPE)
endfunction()

set(SHADER_DIR "${CMAKE_CURRENT_SOURCE_DIR}/shaders")
compile_spv_header("${SHADER_DIR}/fft_radix2.comp"       "fft_radix2"             "kFftRadix2Spv"            "")
compile_spv_header("${SHADER_DIR}/halation_psf_mul.comp" "halation_psf_mul_fp32"  "kHalationPsfMulFp32Spv"   "")
compile_spv_header("${SHADER_DIR}/halation_psf_mul.comp" "halation_psf_mul_fp16"  "kHalationPsfMulFp16Spv"   "-DUSE_FP16")
compile_spv_header("${SHADER_DIR}/ultra_emulsion.comp"   "ultra_emulsion_fp32"    "kUltraEmulsionFp32Spv"    "")
compile_spv_header("${SHADER_DIR}/ultra_emulsion.comp"   "ultra_emulsion_fp16"    "kUltraEmulsionFp16Spv"    "-DUSE_FP16")
compile_spv_header("${SHADER_DIR}/ultra_grain_dir.comp"  "ultra_grain_dir_fp32"   "kUltraGrainDirFp32Spv"    "")
compile_spv_header("${SHADER_DIR}/ultra_grain_dir.comp"  "ultra_grain_dir_fp16"   "kUltraGrainDirFp16Spv"    "-DUSE_FP16")

add_library(silverlab_vk SHARED
    vulkan_engine.cpp
    vulkan_jni.cpp
    ${GENERATED_SPV_HEADERS}
)

target_include_directories(silverlab_vk PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}"
    "${GEN_DIR}"
)

# Use VK_NO_PROTOTYPES so libvulkan.so is loaded dynamically via dlopen() with safe fallback
target_compile_definitions(silverlab_vk PRIVATE VK_NO_PROTOTYPES)

target_link_libraries(silverlab_vk
    android
    jnigraphics
    log
    dl
)
