cmake_minimum_required(VERSION 3.22.1)
project(librespot_decoders LANGUAGES C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(THIRD_PARTY_DIR "${CMAKE_CURRENT_SOURCE_DIR}/third_party")

# --- libogg (BSD-3-Clause) ---
add_library(ogg STATIC
    "${THIRD_PARTY_DIR}/ogg/src/bitwise.c"
    "${THIRD_PARTY_DIR}/ogg/src/framing.c"
)
target_include_directories(ogg PUBLIC
    "${THIRD_PARTY_DIR}/ogg/include"
)
target_compile_options(ogg PRIVATE
    -O3
    -fvisibility=hidden
    -ffunction-sections
    -fdata-sections
    -w
)

# --- libvorbis decoder core (BSD-3-Clause, no vorbisenc/vorbisfile) ---
add_library(vorbis STATIC
    "${THIRD_PARTY_DIR}/vorbis/lib/mdct.c"
    "${THIRD_PARTY_DIR}/vorbis/lib/smallft.c"
    "${THIRD_PARTY_DIR}/vorbis/lib/block.c"
    "${THIRD_PARTY_DIR}/vorbis/lib/envelope.c"
    "${THIRD_PARTY_DIR}/vorbis/lib/window.c"
    "${THIRD_PARTY_DIR}/vorbis/lib/lsp.c"
    "${THIRD_PARTY_DIR}/vorbis/lib/lpc.c"
    "${THIRD_PARTY_DIR}/vorbis/lib/analysis.c"
    "${THIRD_PARTY_DIR}/vorbis/lib/synthesis.c"
    "${THIRD_PARTY_DIR}/vorbis/lib/psy.c"
    "${THIRD_PARTY_DIR}/vorbis/lib/info.c"
    "${THIRD_PARTY_DIR}/vorbis/lib/floor1.c"
    "${THIRD_PARTY_DIR}/vorbis/lib/floor0.c"
    "${THIRD_PARTY_DIR}/vorbis/lib/res0.c"
    "${THIRD_PARTY_DIR}/vorbis/lib/mapping0.c"
    "${THIRD_PARTY_DIR}/vorbis/lib/registry.c"
    "${THIRD_PARTY_DIR}/vorbis/lib/codebook.c"
    "${THIRD_PARTY_DIR}/vorbis/lib/sharedbook.c"
    "${THIRD_PARTY_DIR}/vorbis/lib/lookup.c"
    "${THIRD_PARTY_DIR}/vorbis/lib/bitrate.c"
)
target_include_directories(vorbis
    PUBLIC "${THIRD_PARTY_DIR}/vorbis/include"
    PRIVATE "${THIRD_PARTY_DIR}/vorbis/lib"
)
target_compile_definitions(vorbis PRIVATE HAVE_ALLOCA_H=1)
target_compile_options(vorbis PRIVATE
    -O3
    -ffp-contract=fast
    -fno-math-errno
    -fno-trapping-math
    -fvisibility=hidden
    -ffunction-sections
    -fdata-sections
    -w
)
target_link_libraries(vorbis PUBLIC ogg PRIVATE m)

# --- dr_libs (dr_mp3 + dr_flac, Public Domain / MIT-0) ---
add_library(dr_codecs STATIC
    dr_codecs_impl.c
)
target_include_directories(dr_codecs PUBLIC
    "${THIRD_PARTY_DIR}/dr_libs"
)
target_compile_options(dr_codecs PRIVATE
    -O3
    -ffp-contract=fast
    -fno-math-errno
    -fno-trapping-math
    -fvisibility=hidden
    -ffunction-sections
    -fdata-sections
    -w
)

# --- JNI bridge + native decoders + native mixing line + native resampler + native cache/chunk store + native shannon ---
add_library(librespot_decoders SHARED
    jni_bridge.cpp
    stream_reader.cpp
    vorbis_decoder.cpp
    mp3_decoder.cpp
    flac_decoder.cpp
    aac_decoder.cpp
    mixing_line.cpp
    resampler.cpp
    native_cache.cpp
    native_chunk_store.cpp
    native_shannon.cpp
    aes_ctr.cpp
    sha_hash.cpp
    crypto_jni.cpp
)
target_include_directories(librespot_decoders PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}"
)
target_compile_options(librespot_decoders PRIVATE
    -O3
    -Wall
    -Wextra
    -fvisibility=hidden
    -ffunction-sections
    -fdata-sections
    -fno-exceptions
    -fno-rtti
)
target_link_options(librespot_decoders PRIVATE
    -Wl,--gc-sections
    -Wl,-z,max-page-size=16384
)
target_link_libraries(librespot_decoders PRIVATE
    vorbis
    ogg
    dr_codecs
    mediandk
    z
    m
    log
)
