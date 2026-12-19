# Librería nativa de TOFF: decodificador FLAC bit-exacto (dr_flac) + motor USB
# audio exclusivo (usbdevfs isócrono UAC1/UAC2). ARM64 (arm64-v8a).
cmake_minimum_required(VERSION 3.22.1)
project(toff_usb_audio CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

add_library(toff_usb_audio SHARED
        flac_decoder.cpp
        usb_audio_engine.cpp
        toff_pure.cpp)

target_include_directories(toff_usb_audio PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}
        ${CMAKE_CURRENT_SOURCE_DIR}/third_party)

# dr_flac se compila como C++ (flac_decoder.cpp define DR_FLAC_IMPLEMENTATION en
# un único traducción). El resto es C++ puro + JNI.
find_library(log-lib log)

target_link_libraries(toff_usb_audio
        ${log-lib})