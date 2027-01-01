cmake_minimum_required(VERSION 3.22.1)
project(pcsx_rearmed C ASM)

set(ROOT_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../vendor/pcsx_rearmed)
# 上游 include/revision.h 是 .gitignore 里的生成文件，CI 浅克隆拿不到；
# 在构建目录生成一份，保证 misc.c 的 #include "revision.h" 始终可解析。
file(WRITE ${CMAKE_CURRENT_BINARY_DIR}/revision.h "#define REV \"GIT-xbw\"\n")
set(CORE_DIR ${ROOT_DIR}/libpcsxcore)
set(SPU_DIR ${ROOT_DIR}/plugins/dfsound)
set(GPU_DIR ${ROOT_DIR}/plugins/gpulib)
set(CDR_DIR ${ROOT_DIR}/plugins/cdrcimg)
set(FRONTEND_DIR ${ROOT_DIR}/frontend)
set(NEON_DIR ${ROOT_DIR}/plugins/gpu_neon)
set(DYNAREC_DIR ${CORE_DIR}/new_dynarec)
set(DEPS_DIR ${ROOT_DIR}/deps)
set(LIBRETRO_COMMON ${DEPS_DIR}/libretro-common)
set(LCHDR ${DEPS_DIR}/libchdr)
set(LCHDR_LZMA ${LCHDR}/deps/lzma-26.02)
set(LCHDR_ZSTD ${LCHDR}/deps/zstd-1.5.7)

set(PCSX_SOURCES
  ${CORE_DIR}/cdriso.c
  ${CORE_DIR}/cdrom.c
  ${CORE_DIR}/cdrom-async.c
  ${CORE_DIR}/cheat.c
  ${CORE_DIR}/database.c
  ${CORE_DIR}/decode_xa.c
  ${CORE_DIR}/mdec.c
  ${CORE_DIR}/misc.c
  ${CORE_DIR}/pad.c
  ${CORE_DIR}/plugins.c
  ${CORE_DIR}/ppf.c
  ${CORE_DIR}/psxbios.c
  ${CORE_DIR}/psxcommon.c
  ${CORE_DIR}/psxcounters.c
  ${CORE_DIR}/psxdma.c
  ${CORE_DIR}/psxevents.c
  ${CORE_DIR}/psxhw.c
  ${CORE_DIR}/psxinterpreter.c
  ${CORE_DIR}/psxmem.c
  ${CORE_DIR}/r3000a.c
  ${CORE_DIR}/sio.c
  ${CORE_DIR}/spu.c
  ${CORE_DIR}/gpu.c
  ${CORE_DIR}/gte.c
  ${CORE_DIR}/gte_nf.c
  ${CORE_DIR}/gte_divider.c
  ${SPU_DIR}/dma.c
  ${SPU_DIR}/freeze.c
  ${SPU_DIR}/registers.c
  ${SPU_DIR}/spu.c
  ${SPU_DIR}/out.c
  ${SPU_DIR}/nullsnd.c
  ${GPU_DIR}/gpu.c
  ${GPU_DIR}/prim.c
  ${GPU_DIR}/vout_pl.c
  ${CDR_DIR}/cdrcimg.c
  ${FRONTEND_DIR}/main.c
  ${FRONTEND_DIR}/plugin.c
  ${FRONTEND_DIR}/cspace.c
  ${FRONTEND_DIR}/libretro.c
  ${LCHDR}/src/libchdr_bitstream.c
  ${LCHDR}/src/libchdr_cdrom.c
  ${LCHDR}/src/libchdr_chd.c
  ${LCHDR}/src/libchdr_codec_cdfl.c
  ${LCHDR}/src/libchdr_codec_cdlz.c
  ${LCHDR}/src/libchdr_codec_cdzl.c
  ${LCHDR}/src/libchdr_codec_cdzs.c
  ${LCHDR}/src/libchdr_codec_flac.c
  ${LCHDR}/src/libchdr_codec_huff.c
  ${LCHDR}/src/libchdr_codec_lzma.c
  ${LCHDR}/src/libchdr_codec_zlib.c
  ${LCHDR}/src/libchdr_codec_zstd.c
  ${LCHDR}/src/libchdr_flac.c
  ${LCHDR}/src/libchdr_huffman.c
  ${LCHDR_LZMA}/src/LzmaDec.c
  ${LCHDR_ZSTD}/zstddeclib.c
  ${LIBRETRO_COMMON}/compat/compat_posix_string.c
  ${LIBRETRO_COMMON}/compat/fopen_utf8.c
  ${LIBRETRO_COMMON}/compat/compat_strl.c
  ${LIBRETRO_COMMON}/encodings/encoding_utf.c
  ${LIBRETRO_COMMON}/file/file_path.c
  ${LIBRETRO_COMMON}/file/file_path_io.c
  ${LIBRETRO_COMMON}/file/retro_dirent.c
  ${LIBRETRO_COMMON}/streams/file_stream.c
  ${LIBRETRO_COMMON}/streams/file_stream_transforms.c
  ${LIBRETRO_COMMON}/string/stdstring.c
  ${LIBRETRO_COMMON}/string/rstrtod.c
  ${LIBRETRO_COMMON}/time/rtime.c
  ${LIBRETRO_COMMON}/vfs/vfs_implementation.c
  ${DYNAREC_DIR}/new_dynarec.c
  ${DYNAREC_DIR}/pcsxmem.c
  ${DYNAREC_DIR}/emu_if.c
  ${NEON_DIR}/psx_gpu_if.c
  ${GPU_DIR}/gpu_async.c
  ${FRONTEND_DIR}/pcsxr-threads.c
  ${LIBRETRO_COMMON}/features/features_cpu.c
)

set(PCSX_ASM
  ${LCHDR_LZMA}/Asm/arm64/LzmaDecOpt.S
  ${CORE_DIR}/gte_arm64.S
  ${CORE_DIR}/gte_nf_arm64.S
  ${DYNAREC_DIR}/linkage_arm64.S
  ${NEON_DIR}/psx_gpu/psx_gpu_arm64_neon.S
)

add_library(pcsx_rearmed SHARED ${PCSX_SOURCES} ${PCSX_ASM})

target_include_directories(pcsx_rearmed PRIVATE
  ${CMAKE_CURRENT_BINARY_DIR}
  ${ROOT_DIR}/include
  ${DEPS_DIR}/crypto
  ${LCHDR}/include
  ${LCHDR_LZMA}/include
  ${LCHDR_ZSTD}
  ${LIBRETRO_COMMON}/include
)

target_compile_definitions(pcsx_rearmed PRIVATE
  HAVE_LIBRETRO
  NO_FRONTEND
  ANDROID
  REARMED
  P_HAVE_MMAP=1
  P_HAVE_PTHREAD=1
  P_HAVE_POSIX_MEMALIGN=1
  HAVE_CHD
  CHDR_SYSTEM_ZLIB
  Z7_LZMA_DEC_OPT
  USE_LIBRETRO_VFS
  NEON_BUILD
  TEXTURE_CACHE_4BPP
  TEXTURE_CACHE_8BPP
  GPU_NEON
  HAVE_ARI64=1
  NDRC_THREAD
  USE_ASYNC_CDROM
  USE_ASYNC_GPU
  USE_ASYNC_SPU
  HAVE_RTHREADS
  LIGHTREC_CUSTOM_MAP=0
  LIGHTREC_ENABLE_THREADED_COMPILER=0
  LIGHTREC_ENABLE_DISASSEMBLER=0
  LIGHTREC_NO_DEBUG=1
  GIT_VERSION="GIT-xbw"
)

target_compile_options(pcsx_rearmed PRIVATE
  -O2 -ffast-math -w
  -ffunction-sections -fdata-sections
  -fno-strict-aliasing
)

target_link_options(pcsx_rearmed PRIVATE
  "-Wl,-version-script=${FRONTEND_DIR}/libretro-version-script"
  "-Wl,--script=${FRONTEND_DIR}/libretro-extern.T"
  "-Wl,--gc-sections"
  "-Wl,--icf=all"
  "-Wl,--pack-dyn-relocs=android"
  "-Wl,-z,max-page-size=16384"
  "-Wl,--strip-debug"
)

target_link_libraries(pcsx_rearmed PRIVATE z log m)
