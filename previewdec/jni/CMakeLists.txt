# DDD Video Player: libdddpreviewdec.so - кадр HEVC для превью над статическим FFmpeg
# (только libavcodec/libavutil с декодером hevc). Собирается previewdec/build_previewdec.sh.
cmake_minimum_required(VERSION 3.21.0 FATAL_ERROR)
project(dddpreviewdec C)

add_library(dddpreviewdec SHARED ddd_previewdec.c)
target_include_directories(dddpreviewdec PRIVATE "${FFMPEG_DIR}/include")
target_link_libraries(dddpreviewdec
                      PRIVATE "${FFMPEG_DIR}/lib/libavcodec.a"
                      PRIVATE "${FFMPEG_DIR}/lib/libavutil.a"
                      PRIVATE log
                      PRIVATE m)
# Символы FFmpeg не экспортируем: в приложении есть и libffmpegJNI.so со своей копией FFmpeg
target_link_options(dddpreviewdec PRIVATE
                    "-Wl,--exclude-libs,ALL"
                    "-Wl,-Bsymbolic"
                    "-Wl,-z,max-page-size=16384")
