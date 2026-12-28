// One HEVC keyframe to a small picture for seek previews (top.rootu.dddplayer.player.HevcKeyframeJni).
// Android has no software decoder for 10 bits, and a second hardware one does not always fit into the memory of a TV box.
#include <jni.h>
#include <libavcodec/avcodec.h>
#include <libavutil/frame.h>
#include <libavutil/mem.h>
#include <string.h>

static int clip(int v) { return v < 0 ? 0 : v > 255 ? 255 : v; }

static int at(const AVFrame *f, int plane, int x, int y, int shift) {
    const uint8_t *row = f->data[plane] + (ptrdiff_t) y * f->linesize[plane];
    return shift ? ((const uint16_t *) row)[x] >> shift : row[x];
}

static int min(int a, int b) { return a < b ? a : b; }

// The same as KeyframeDecoder.toBitmap: a neighbour is mixed in, so that thin lines do not turn into dots
static void shrink(const AVFrame *f, int shift, int width, int height, jint *out) {
    for (int row = 0; row < height; row++) {
        int y = (int) ((int64_t) row * f->height / height), y2 = min(y + 2, f->height - 1);
        for (int col = 0; col < width; col++) {
            int x = (int) ((int64_t) col * f->width / width), x2 = min(x + 2, f->width - 1);
            int luma = (at(f, 0, x, y, shift) + at(f, 0, x2, y, shift) + at(f, 0, x, y2, shift) + at(f, 0, x2, y2, shift)) >> 2;
            int cb = at(f, 1, x / 2, y / 2, shift) - 128, cr = at(f, 2, x / 2, y / 2, shift) - 128;
            // BT.709, limited range
            int c = 1192 * (luma - 16);
            int r = clip((c + 1836 * cr) >> 10), g = clip((c - 546 * cr - 218 * cb) >> 10), b = clip((c + 2163 * cb) >> 10);
            *out++ = (jint) (0xFF000000u | (unsigned) r << 16 | (unsigned) g << 8 | (unsigned) b);
        }
    }
}

// data: the parameter sets and the frame, Annex B. Returns width, height and the pixels (ARGB), or null
JNIEXPORT jintArray JNICALL Java_top_rootu_dddplayer_player_HevcKeyframeJni_decode(
        JNIEnv *env, jobject thiz, jbyteArray data, jint maxWidth, jint maxHeight, jint threads) {
    jintArray result = NULL;
    jint *pixels = NULL;
    const AVCodec *codec = avcodec_find_decoder(AV_CODEC_ID_HEVC);
    AVCodecContext *context = codec ? avcodec_alloc_context3(codec) : NULL;
    AVPacket *packet = av_packet_alloc();
    AVFrame *frame = av_frame_alloc();
    jsize size = (*env)->GetArrayLength(env, data);
    if (!context || !packet || !frame || av_new_packet(packet, size) < 0) goto end;
    (*env)->GetByteArrayRegion(env, data, 0, size, (jbyte *) packet->data);
    packet->flags |= AV_PKT_FLAG_KEY;
    // Rows of blocks are decoded side by side if the encoder allows it (x265 does)
    context->thread_type = FF_THREAD_SLICE;
    context->thread_count = threads;
    // The headers of a broken file may ask for any size
    context->max_pixels = 8192LL * 4320;
    // The blocks it smooths are smaller than a pixel of the preview
    context->skip_loop_filter = AVDISCARD_ALL;
    if (avcodec_open2(context, codec, NULL) < 0) goto end;
    if (avcodec_send_packet(context, packet) < 0) goto end;
    avcodec_send_packet(context, NULL);
    if (avcodec_receive_frame(context, frame) < 0) goto end;
    int shift;
    switch (frame->format) {
        case AV_PIX_FMT_YUV420P: case AV_PIX_FMT_YUVJ420P: shift = 0; break;
        case AV_PIX_FMT_YUV420P10: shift = 2; break;
        case AV_PIX_FMT_YUV420P12: shift = 4; break;
        default: goto end;
    }
    if (frame->width <= 0 || frame->height <= 0 || maxWidth <= 0 || maxHeight <= 0) goto end;
    int width = min(frame->width, maxWidth), height = (int) ((int64_t) width * frame->height / frame->width);
    if (height > maxHeight) {
        height = maxHeight;
        width = (int) ((int64_t) height * frame->width / frame->height);
    }
    if (width < 1) width = 1;
    if (height < 1) height = 1;
    size_t count = (size_t) width * height + 2;
    pixels = av_malloc_array(count, sizeof(jint));
    if (!pixels) goto end;
    pixels[0] = width;
    pixels[1] = height;
    shrink(frame, shift, width, height, pixels + 2);
    result = (*env)->NewIntArray(env, (jsize) count);
    if (result) (*env)->SetIntArrayRegion(env, result, 0, (jsize) count, pixels);
end:
    av_free(pixels);
    av_frame_free(&frame);
    av_packet_free(&packet);
    avcodec_free_context(&context);
    return result;
}
