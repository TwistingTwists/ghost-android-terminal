cmake_minimum_required(VERSION 3.22)
project(ghostterm LANGUAGES C CXX)
set(CMAKE_CXX_STANDARD 17)
add_library(ghostty STATIC IMPORTED)
set_target_properties(ghostty PROPERTIES IMPORTED_LOCATION "${GHOSTTY_HOME}/${ANDROID_ABI}/libghostty-vt.a")
if(NOT EXISTS "${PHONON25_HOME}/csrc/phonon25.h")
    message(FATAL_ERROR "Phonon-2.5 runtime sources are missing. Run ./tools/prepare-native.py.")
endif()
set(PHONON25_SRC "${PHONON25_HOME}/csrc")
set(PHONON25_SOURCES
    "${PHONON25_SRC}/blas.c"
    "${PHONON25_SRC}/threadpool.c"
    "${PHONON25_SRC}/tensor_ops.c"
    "${PHONON25_SRC}/encoder.c"
    "${PHONON25_SRC}/decoder.c"
    "${PHONON25_SRC}/mel.c"
    "${PHONON25_SRC}/weights.c"
    "${PHONON25_SRC}/tokens.c"
    "${PHONON25_SRC}/resample.c"
    "${PHONON25_SRC}/segment.c"
    "${PHONON25_SRC}/engine.c"
    "${PHONON25_SRC}/json.c"
)
add_library(phonon25 STATIC ${PHONON25_SOURCES})
add_library(phonon25_dotprod SHARED ${PHONON25_SOURCES} phonon_android.cpp phonon_english.cpp)
set_source_files_properties("${PHONON25_SRC}/blas.c" PROPERTIES
    COMPILE_OPTIONS "-include;${CMAKE_CURRENT_SOURCE_DIR}/phonon_android_alloc.h")
foreach(runtime phonon25 phonon25_dotprod)
    set_target_properties(${runtime} PROPERTIES C_STANDARD 11 POSITION_INDEPENDENT_CODE ON)
    target_include_directories(${runtime} PUBLIC "${PHONON25_SRC}")
    target_compile_definitions(${runtime} PRIVATE _GNU_SOURCE)
    target_compile_options(${runtime} PRIVATE -O3 -ffast-math -funroll-loops -fvisibility=hidden)
    target_link_libraries(${runtime} PUBLIC m)
endforeach()
target_compile_definitions(phonon25_dotprod PRIVATE GHOSTTERM_PHONON_DOTPROD)
target_compile_options(phonon25_dotprod PRIVATE -march=armv8-a+dotprod)
add_library(miskal STATIC IMPORTED)
set_target_properties(miskal PROPERTIES
    IMPORTED_LOCATION "${MISKAL_HOME}/build/aarch64-linux-android/release/liblct_engine.a"
    INTERFACE_INCLUDE_DIRECTORIES "${MISKAL_HOME}/include")
add_library(ghostterm SHARED
    bridge.cpp
    command_selection.cpp
    miskal_android.cpp
    phonon_android.cpp
    phonon_english.cpp
)
target_include_directories(ghostterm PRIVATE "${GHOSTTY_HOME}/include")
target_link_libraries(ghostterm PRIVATE ghostty phonon25 miskal dl log)
target_link_options(ghostterm PRIVATE -Wl,--exclude-libs,liblct_engine.a)
target_compile_options(ghostterm PRIVATE -Wall -Wextra)

# Isolate TinyASR's Rust runtime from the one linked into ghostterm for Miskal.
add_library(tinyasr STATIC IMPORTED)
set_target_properties(tinyasr PROPERTIES
    IMPORTED_LOCATION "${TINYASR_HOME}/build/aarch64-linux-android/release/libtinyasr.a"
    INTERFACE_INCLUDE_DIRECTORIES "${TINYASR_HOME}/include")
add_library(ghosttinyasr SHARED tinyasr_android.cpp)
target_link_libraries(ghosttinyasr PRIVATE tinyasr dl log m)
target_link_options(ghosttinyasr PRIVATE -Wl,--exclude-libs,libtinyasr.a)
target_compile_options(ghosttinyasr PRIVATE -Wall -Wextra -fvisibility=hidden)
