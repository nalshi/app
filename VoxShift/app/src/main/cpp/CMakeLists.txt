cmake_minimum_required(VERSION 3.22.1)
project(voxshift_audio LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

find_package(oboe REQUIRED CONFIG)
find_library(log-lib log)
find_library(aaudio-lib aaudio)

add_library(voxshift_audio SHARED
    DspProcessor.cpp
    AudioEngine.cpp
    NativeBridge.cpp
)

target_include_directories(voxshift_audio PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})

target_compile_options(voxshift_audio PRIVATE
    -O3
    -ffast-math
    -fno-exceptions
    -fno-rtti
    -Wall
    -Wextra
)

# Snapdragon 8 Gen 1 supports ARMv8.2-A + FP16 + dotprod
if(ANDROID_ABI STREQUAL "arm64-v8a")
    target_compile_options(voxshift_audio PRIVATE -march=armv8.2-a+fp16)
endif()

# Optional RNNoise hook: place compiled librnnoise.a + rnnoise.h in third_party/rnnoise
if(EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/third_party/rnnoise/rnnoise.h" AND
   EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/third_party/rnnoise/librnnoise.a")
    add_library(rnnoise STATIC IMPORTED)
    set_target_properties(rnnoise PROPERTIES
        IMPORTED_LOCATION "${CMAKE_CURRENT_SOURCE_DIR}/third_party/rnnoise/librnnoise.a"
    )
    target_include_directories(voxshift_audio PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}/third_party/rnnoise")
    target_compile_definitions(voxshift_audio PRIVATE VOXSHIFT_USE_RNNOISE=1)
    set(RNNOISE_LIB rnnoise)
else()
    set(RNNOISE_LIB "")
endif()

target_link_libraries(voxshift_audio
    oboe::oboe
    ${log-lib}
    ${aaudio-lib}
    ${RNNOISE_LIB}
)

# 16KB ELF page-size alignment for Android 15+ compatibility
target_link_options(voxshift_audio PRIVATE "-Wl,-z,max-page-size=16384")
