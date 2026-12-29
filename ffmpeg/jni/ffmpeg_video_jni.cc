// DDD Player: MPEG-4 Part 2 (XviD/DivX) video decoding for
// top.rootu.dddplayer.player.Mpeg4VideoDecoder. Media3's decoder_ffmpeg has no working video path.
// The YV12 window output follows the dav1d wrapper (av1/jni/dav1d_jni.cc).
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <jni.h>

#include <algorithm>
#include <cstdint>
#include <cstring>

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavutil/mem.h>
}

#define LOGE(...) \
  ((void)__android_log_print(ANDROID_LOG_ERROR, "ffmpeg_video_jni", __VA_ARGS__))

#define VIDEO_FUNC(RETURN_TYPE, NAME, ...)                             \
  extern "C" JNIEXPORT RETURN_TYPE JNICALL                             \
      Java_top_rootu_dddplayer_player_Mpeg4VideoDecoder_##NAME(        \
          JNIEnv* env, jobject thiz, ##__VA_ARGS__)

namespace {

constexpr int kFormatYv12 = 0x32315659;

struct VideoContext {
  AVCodecContext* codec = nullptr;
  AVPacket* packet = nullptr;
  // Used only on the rendering thread.
  ANativeWindow* window = nullptr;
  int window_width = 0;
  int window_height = 0;
};

void FreeContext(VideoContext* context) {
  avcodec_free_context(&context->codec);
  av_packet_free(&context->packet);
  if (context->window) ANativeWindow_release(context->window);
  delete context;
}

void CopyPlane(const uint8_t* src, int src_stride, uint8_t* dst, int dst_stride,
               int width, int height) {
  for (int y = 0; y < height; y++) {
    memcpy(dst, src, width);
    src += src_stride;
    dst += dst_stride;
  }
}

}  // namespace

VIDEO_FUNC(jlong, nativeInit, jbyteArray extra_data) {
  const AVCodec* decoder = avcodec_find_decoder(AV_CODEC_ID_MPEG4);
  if (!decoder) return 0;
  VideoContext* context = new VideoContext();
  context->codec = avcodec_alloc_context3(decoder);
  context->packet = av_packet_alloc();
  if (!context->codec || !context->packet) {
    FreeContext(context);
    return 0;
  }
  if (extra_data) {
    const jsize size = env->GetArrayLength(extra_data);
    context->codec->extradata = static_cast<uint8_t*>(
        av_mallocz(size + AV_INPUT_BUFFER_PADDING_SIZE));
    if (!context->codec->extradata) {
      FreeContext(context);
      return 0;
    }
    context->codec->extradata_size = size;
    env->GetByteArrayRegion(extra_data, 0, size,
                            reinterpret_cast<jbyte*>(context->codec->extradata));
  }
  if (avcodec_open2(context->codec, decoder, nullptr) < 0) {
    FreeContext(context);
    return 0;
  }
  return reinterpret_cast<jlong>(context);
}

// Returns an AVFrame*, or 0 when the packet gave no picture. A damaged packet is
// skipped: the decoder recovers on the next key frame.
VIDEO_FUNC(jlong, nativeDecode, jlong handle, jobject data, jint size) {
  VideoContext* context = reinterpret_cast<VideoContext*>(handle);
  const void* input = env->GetDirectBufferAddress(data);
  // av_new_packet adds the zeroed padding FFmpeg reads past the end.
  if (!input || av_new_packet(context->packet, size) < 0) return 0;
  memcpy(context->packet->data, input, size);
  const int result = avcodec_send_packet(context->codec, context->packet);
  av_packet_unref(context->packet);
  if (result < 0) LOGE("avcodec_send_packet: %d", result);
  AVFrame* frame = av_frame_alloc();
  if (!frame) return 0;
  if (avcodec_receive_frame(context->codec, frame) < 0 ||
      (frame->format != AV_PIX_FMT_YUV420P &&
       frame->format != AV_PIX_FMT_YUVJ420P)) {
    av_frame_free(&frame);
  }
  return reinterpret_cast<jlong>(frame);
}

VIDEO_FUNC(jint, nativeGetDelay, jlong handle) {
  return reinterpret_cast<VideoContext*>(handle)->codec->has_b_frames;
}

VIDEO_FUNC(void, nativeFlush, jlong handle) {
  avcodec_flush_buffers(reinterpret_cast<VideoContext*>(handle)->codec);
}

VIDEO_FUNC(void, nativeRelease, jlong handle) {
  FreeContext(reinterpret_cast<VideoContext*>(handle));
}

VIDEO_FUNC(jint, nativeFrameWidth, jlong frame) {
  return reinterpret_cast<AVFrame*>(frame)->width;
}

VIDEO_FUNC(jint, nativeFrameHeight, jlong frame) {
  return reinterpret_cast<AVFrame*>(frame)->height;
}

VIDEO_FUNC(void, nativeReleaseFrame, jlong frame_handle) {
  AVFrame* frame = reinterpret_cast<AVFrame*>(frame_handle);
  av_frame_free(&frame);
}

VIDEO_FUNC(jboolean, nativeRender, jlong handle, jlong frame_handle,
           jobject surface) {
  VideoContext* context = reinterpret_cast<VideoContext*>(handle);
  const AVFrame* frame = reinterpret_cast<AVFrame*>(frame_handle);

  // A SurfaceView keeps its Surface object when the window is recreated, so
  // windows are compared, not Java objects.
  ANativeWindow* window = ANativeWindow_fromSurface(env, surface);
  if (!window) return JNI_FALSE;
  if (window == context->window) {
    ANativeWindow_release(window);
  } else {
    if (context->window) ANativeWindow_release(context->window);
    context->window = window;
    context->window_width = 0;
    context->window_height = 0;
  }
  if (context->window_width != frame->width ||
      context->window_height != frame->height) {
    if (ANativeWindow_setBuffersGeometry(context->window, frame->width,
                                         frame->height, kFormatYv12)) {
      return JNI_FALSE;
    }
    context->window_width = frame->width;
    context->window_height = frame->height;
  }

  ANativeWindow_Buffer buffer;
  if (ANativeWindow_lock(context->window, &buffer, nullptr)) return JNI_FALSE;
  if (buffer.bits) {
    const int width = std::min(frame->width, buffer.stride);
    const int height = std::min(frame->height, buffer.height);
    const int uv_stride = (buffer.stride / 2 + 15) & ~15;
    uint8_t* y = static_cast<uint8_t*>(buffer.bits);
    // YV12: V goes before U.
    uint8_t* v = y + buffer.stride * buffer.height;
    uint8_t* u = v + uv_stride * ((buffer.height + 1) / 2);
    CopyPlane(frame->data[0], frame->linesize[0], y, buffer.stride, width, height);
    CopyPlane(frame->data[2], frame->linesize[2], v, uv_stride, (width + 1) / 2,
              (height + 1) / 2);
    CopyPlane(frame->data[1], frame->linesize[1], u, uv_stride, (width + 1) / 2,
              (height + 1) / 2);
  }
  return ANativeWindow_unlockAndPost(context->window) == 0;
}
