cmake_minimum_required(VERSION 3.22)
project(ghostterm LANGUAGES C CXX)
set(CMAKE_CXX_STANDARD 17)
add_library(ghostty STATIC IMPORTED)
set_target_properties(ghostty PROPERTIES IMPORTED_LOCATION "${GHOSTTY_HOME}/${ANDROID_ABI}/libghostty-vt.a")
if(NOT EXISTS "${PHONON25_HOME}/csrc/phonon25.h")
    message(FATAL_ERROR "Phonon-2.5 runtime sources are missing. Run ./tools/prepare-native.py.")
endif()
if(NOT EXISTS "${CACTUS_HOME}/cactus.h" OR NOT EXISTS "${CACTUS_HOME}/libcactus.a")
    message(FATAL_ERROR "Cactus Whistle runtime is missing. Run ./tools/prepare-native.py.")
endif()
add_library(cactus STATIC IMPORTED)
set_target_properties(cactus PROPERTIES IMPORTED_LOCATION "${CACTUS_HOME}/libcactus.a")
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
add_library(ghostterm SHARED
    bridge.cpp
    command_selection.cpp
    phonon_android.cpp
    phonon_english.cpp
    whistle_android.cpp
    whistle_engine.cpp
)
target_include_directories(ghostterm PRIVATE "${GHOSTTY_HOME}/include" "${CACTUS_HOME}")
target_link_libraries(ghostterm PRIVATE ghostty phonon25 cactus)
target_compile_options(ghostterm PRIVATE -Wall -Wextra)

# Loaded only on CPUs advertising HWCAP_ASIMDDP.
add_library(redux_dotprod SHARED redux.cpp redux_android.cpp)
target_compile_options(redux_dotprod PRIVATE -O3 -march=armv8-a+dotprod -fvisibility=hidden -Wall -Wextra)
