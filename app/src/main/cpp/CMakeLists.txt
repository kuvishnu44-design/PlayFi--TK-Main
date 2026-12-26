cmake_minimum_required(VERSION 3.22.1)
project(playfi_reverb_dsp LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

add_library(playfi_reverb_dsp SHARED
    PlayFiReverbDsp.cpp
    playfi_reverb_jni.cpp
)

target_compile_options(playfi_reverb_dsp PRIVATE -O3 -ffast-math -Wall -Wextra -Werror)
target_link_libraries(playfi_reverb_dsp PRIVATE log)

if(PLAYFI_BUILD_TESTS)
    enable_testing()
    add_executable(playfi_reverb_dsp_tests
        PlayFiReverbDsp.cpp
        tests/PlayFiReverbDspTest.cpp
    )
    target_include_directories(playfi_reverb_dsp_tests PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
    target_compile_options(playfi_reverb_dsp_tests PRIVATE -O2 -Wall -Wextra -Werror)
    add_test(NAME PlayFiReverbDspTests COMMAND playfi_reverb_dsp_tests)
endif()
