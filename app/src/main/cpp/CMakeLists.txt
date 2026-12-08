cmake_minimum_required(VERSION 3.22)
project(ghostterm LANGUAGES C CXX)
set(CMAKE_CXX_STANDARD 17)
add_library(ghostty STATIC IMPORTED)
set_target_properties(ghostty PROPERTIES IMPORTED_LOCATION "${GHOSTTY_HOME}/${ANDROID_ABI}/libghostty-vt.a")
if(NOT EXISTS "${PHONON25_HOME}/csrc/phonon25.h")
    message(FATAL_ERROR "Phonon-2.5 runtime sources are missing. Run ./tools/prepare-native.py.")
endif()
set(PHONON25_SRC "${PHONON25_HOME}/csrc")
add_library(phonon25 STATIC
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
set_target_properties(phonon25 PROPERTIES C_STANDARD 11 POSITION_INDEPENDENT_CODE ON)
set_source_files_properties("${PHONON25_SRC}/blas.c" PROPERTIES
    COMPILE_OPTIONS "-include;${CMAKE_CURRENT_SOURCE_DIR}/phonon_android_alloc.h")
target_include_directories(phonon25 PUBLIC "${PHONON25_SRC}")
target_compile_definitions(phonon25 PRIVATE _GNU_SOURCE)
target_compile_options(phonon25 PRIVATE -O3 -ffast-math -funroll-loops)
target_link_libraries(phonon25 PUBLIC m)
add_library(ghostterm SHARED bridge.cpp command_selection.cpp phonon_android.cpp)
target_include_directories(ghostterm PRIVATE "${GHOSTTY_HOME}/include")
target_link_libraries(ghostterm PRIVATE ghostty phonon25)
target_compile_options(ghostterm PRIVATE -Wall -Wextra)
