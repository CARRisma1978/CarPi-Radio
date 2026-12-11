# Native part of CarPi Radio: the DAB/DAB+ decoder from welle.io
# (src/main/cpp/welle, GPL-2.0-or-later, commit in welle/WELLE_COMMIT.txt)
# plus the JNI bridge (carpi_dab.cpp).
cmake_minimum_required(VERSION 3.22)
project(carpidab C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Built-in SDR driver (libcarpisdr.so), Android only; added before welle.io's
# include paths and definitions so they don't apply to it.
if(ANDROID)
    add_subdirectory(rtlsdr)
endif()
set(W ${CMAKE_CURRENT_SOURCE_DIR}/welle)

file(STRINGS ${W}/WELLE_COMMIT.txt WELLE_COMMIT LIMIT_COUNT 1)
string(SUBSTRING "${WELLE_COMMIT}" 0 10 WELLE_SHORT)

add_definitions(-DKISSFFT -DOPT_GENERIC -DDABLIN_AAC_FAAD2 -DHAVE_CONFIG_H
                -DGITHASH="${WELLE_SHORT}")

include_directories(
    ${W} ${W}/backend ${W}/various ${W}/input
    ${W}/libs/fec ${W}/libs/kiss_fft ${W}/libs/mpg123
    ${W}/libs/faad2 ${W}/libs/faad2/include ${W}/libs/faad2/libfaad ${W}/libs/faad2/libfaad/codebook)

set(MPG123_FILES compat compat_str parse frame format dct64 equalizer id3 icy
    icy2utf8 optimize readers tabinit libmpg123 index layer1 layer2 layer3
    dither feature synth synth_real ntom synth_8bit synth_s32 stringbuf)
list(TRANSFORM MPG123_FILES PREPEND ${W}/libs/mpg123/)
list(TRANSFORM MPG123_FILES APPEND .c)

file(GLOB FAAD_FILES ${W}/libs/faad2/libfaad/*.c)
file(GLOB BACKEND_FILES ${W}/backend/*.cpp)

add_library(carpidab SHARED
    carpi_dab.cpp
    ${BACKEND_FILES}
    ${W}/various/Socket.cpp ${W}/various/channels.cpp ${W}/various/fft.cpp
    ${W}/various/profiling.cpp ${W}/various/wavfile.c
    ${W}/input/rtl_tcp.cpp ${W}/input/software_agc.cpp
    ${W}/libs/fec/decode_rs_char.c ${W}/libs/fec/encode_rs_char.c ${W}/libs/fec/init_rs_char.c
    ${W}/libs/kiss_fft/kiss_fft.c
    ${MPG123_FILES} ${FAAD_FILES})

# Optimise even in debug builds: the decoder is too slow for real time at -O0.
target_compile_options(carpidab PRIVATE -O2 -w)

# 16 KB page alignment (Android 15+ warns about debuggable apps without it).
target_link_options(carpidab PRIVATE -Wl,-z,max-page-size=16384)

find_package(Threads REQUIRED)
target_link_libraries(carpidab Threads::Threads)
if(ANDROID)
    target_link_libraries(carpidab log)
endif()
