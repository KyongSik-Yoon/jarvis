cmake_minimum_required(VERSION 3.22.1)

project(micro_frontend LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(THIRD_PARTY_DIR ${CMAKE_CURRENT_SOURCE_DIR}/third_party)
set(FRONTEND_LIB_DIR ${THIRD_PARTY_DIR}/tensorflow/lite/experimental/microfrontend/lib)
set(KISSFFT_DIR ${THIRD_PARTY_DIR}/kissfft)

set(MICRO_FRONTEND_SOURCES
    ${CMAKE_CURRENT_SOURCE_DIR}/micro_frontend_jni.cpp
    ${CMAKE_CURRENT_SOURCE_DIR}/speech_cleaner_jni.cpp
    ${CMAKE_CURRENT_SOURCE_DIR}/gtcrn.cpp
    ${FRONTEND_LIB_DIR}/fft.cc
    ${FRONTEND_LIB_DIR}/fft_util.cc
    ${FRONTEND_LIB_DIR}/filterbank.cc
    ${FRONTEND_LIB_DIR}/filterbank_util.cc
    ${FRONTEND_LIB_DIR}/frontend.cc
    ${FRONTEND_LIB_DIR}/frontend_util.cc
    ${FRONTEND_LIB_DIR}/kiss_fft_int16.cc
    ${FRONTEND_LIB_DIR}/log_lut.cc
    ${FRONTEND_LIB_DIR}/log_scale.cc
    ${FRONTEND_LIB_DIR}/log_scale_util.cc
    ${FRONTEND_LIB_DIR}/noise_reduction.cc
    ${FRONTEND_LIB_DIR}/noise_reduction_util.cc
    ${FRONTEND_LIB_DIR}/pcan_gain_control.cc
    ${FRONTEND_LIB_DIR}/pcan_gain_control_util.cc
    ${FRONTEND_LIB_DIR}/window.cc
    ${FRONTEND_LIB_DIR}/window_util.cc
    ${KISSFFT_DIR}/kiss_fft.cc
    ${KISSFFT_DIR}/tools/kiss_fftr.cc
)

add_library(micro_frontend SHARED ${MICRO_FRONTEND_SOURCES})

target_include_directories(micro_frontend PRIVATE
    ${THIRD_PARTY_DIR}
    ${KISSFFT_DIR}
)

# pymicro-features / TFLite Micro 공식 고정소수점 16비트 FFT 규격과 일치시킨다.
target_compile_definitions(micro_frontend PRIVATE FIXED_POINT=16)

if (NOT CMAKE_BUILD_TYPE STREQUAL "Debug")
    target_compile_options(micro_frontend PRIVATE
        -O3
        -fvisibility=hidden
        -fvisibility-inlines-hidden
        -ffunction-sections
        -fdata-sections
    )
    target_link_options(micro_frontend PRIVATE
        -Wl,--gc-sections
        -Wl,--exclude-libs,ALL
    )
endif()

find_library(LOG_LIB log)
target_link_libraries(micro_frontend PRIVATE ${LOG_LIB} m)
