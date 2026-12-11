// Video thumbnails: decodes one frame ~15% into the file and scales it into an Android Bitmap.
// Also reports the duration, which the browser uses for display and sorting.

#include <android/bitmap.h>

#include <algorithm>
#include <string>

#include "common.h"
#include "smb_io.h"

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libswscale/swscale.h>
}

namespace {

constexpr double kTimeoutSeconds = 20;
constexpr int kMaxPackets = 600;

struct Deadline {
    double end;
};

int DeadlineCallback(void *opaque) { return NowSeconds() > static_cast<Deadline *>(opaque)->end ? 1 : 0; }

// Decodes the first video frame at or after the current read position.
AVFrame *DecodeFrame(AVFormatContext *format, AVCodecContext *codec, int streamIndex) {
    AVPacket *packet = av_packet_alloc();
    AVFrame *frame = av_frame_alloc();
    bool got = false;
    for (int i = 0; i < kMaxPackets && !got; i++) {
        const int read = av_read_frame(format, packet);
        if (read < 0) {
            avcodec_send_packet(codec, nullptr);  // drain whatever is buffered
        } else if (packet->stream_index != streamIndex) {
            av_packet_unref(packet);
            continue;
        } else {
            avcodec_send_packet(codec, packet);
            av_packet_unref(packet);
        }
        got = avcodec_receive_frame(codec, frame) == 0;
        if (read < 0) break;
    }
    av_packet_free(&packet);
    if (!got) av_frame_free(&frame);
    return frame;
}

jobject CreateBitmap(JNIEnv *env, int width, int height) {
    jclass configClass = env->FindClass("android/graphics/Bitmap$Config");
    jfieldID argbField = env->GetStaticFieldID(configClass, "ARGB_8888", "Landroid/graphics/Bitmap$Config;");
    jobject argb = env->GetStaticObjectField(configClass, argbField);
    jclass bitmapClass = env->FindClass("android/graphics/Bitmap");
    jmethodID create = env->GetStaticMethodID(bitmapClass, "createBitmap",
                                              "(IILandroid/graphics/Bitmap$Config;)Landroid/graphics/Bitmap;");
    jobject bitmap = env->CallStaticObjectMethod(bitmapClass, create, width, height, argb);
    env->DeleteLocalRef(configClass);
    env->DeleteLocalRef(argb);
    env->DeleteLocalRef(bitmapClass);
    return CheckJavaException(env, "createBitmap") ? nullptr : bitmap;
}

jobject FrameToBitmap(JNIEnv *env, AVFrame *frame, AVRational sampleAspect, int maxSize) {
    const double pixelAspect = sampleAspect.num > 0 && sampleAspect.den > 0 ? av_q2d(sampleAspect) : 1.0;
    const double aspect = pixelAspect * frame->width / std::max(1, frame->height);
    const int width = aspect >= 1 ? maxSize : std::max(1, (int) (maxSize * aspect));
    const int height = aspect >= 1 ? std::max(1, (int) (maxSize / aspect)) : maxSize;

    jobject bitmap = CreateBitmap(env, width, height);
    if (!bitmap) return nullptr;
    SwsContext *sws = sws_getContext(frame->width, frame->height, (AVPixelFormat) frame->format, width, height,
                                     AV_PIX_FMT_RGBA, SWS_AREA, nullptr, nullptr, nullptr);
    void *pixels = nullptr;
    AndroidBitmapInfo info;
    if (!sws || AndroidBitmap_getInfo(env, bitmap, &info) < 0 || AndroidBitmap_lockPixels(env, bitmap, &pixels) < 0) {
        sws_freeContext(sws);
        env->DeleteLocalRef(bitmap);
        return nullptr;
    }
    uint8_t *dst[4] = {static_cast<uint8_t *>(pixels), nullptr, nullptr, nullptr};
    int dstStride[4] = {(int) info.stride, 0, 0, 0};
    sws_scale(sws, frame->data, frame->linesize, 0, frame->height, dst, dstStride);
    AndroidBitmap_unlockPixels(env, bitmap);
    sws_freeContext(sws);
    return bitmap;
}

}  // namespace

extern "C" JNIEXPORT jobject JNICALL Java_com_vuya_Thumbnails_nativeExtract(JNIEnv *env, jclass, jstring url,
                                                                           jobject smbSource, jint maxSize,
                                                                           jdoubleArray durationOut) {
    const char *chars = env->GetStringUTFChars(url, nullptr);
    const std::string urlString(chars);
    env->ReleaseStringUTFChars(url, chars);

    Deadline deadline{NowSeconds() + kTimeoutSeconds};
    SmbIo smbIo;
    AVFormatContext *format = avformat_alloc_context();
    format->interrupt_callback.callback = DeadlineCallback;
    format->interrupt_callback.opaque = &deadline;
    AVDictionary *options = nullptr;
    if (smbSource) {
        format->pb = smbIo.Open(env, smbSource);
        format->flags |= AVFMT_FLAG_CUSTOM_IO;
    } else {
        av_dict_set(&options, "rw_timeout", "10000000", 0);
        av_dict_set(&options, "user_agent", "Vuya/1.0", 0);
    }

    jobject bitmap = nullptr;
    AVCodecContext *codec = nullptr;
    AVFrame *frame = nullptr;
    int streamIndex = -1;
    if ((smbSource && !format->pb) || avformat_open_input(&format, urlString.c_str(), nullptr, &options) < 0) {
        LOGE("Thumbnail: cannot open %s", urlString.c_str());
        goto done;
    }
    // Probe lightly: thumbnails only need the video stream's parameters.
    format->max_analyze_duration = 2 * AV_TIME_BASE;
    format->probesize = 2 * 1024 * 1024;
    if (avformat_find_stream_info(format, nullptr) < 0) goto done;
    if (format->duration > 0) {
        const jdouble seconds = format->duration / (double) AV_TIME_BASE;
        env->SetDoubleArrayRegion(durationOut, 0, 1, &seconds);
    }
    streamIndex = av_find_best_stream(format, AVMEDIA_TYPE_VIDEO, -1, -1, nullptr, 0);
    if (streamIndex < 0) goto done;

    {
        AVStream *stream = format->streams[streamIndex];
        // Embedded cover art (MP4/MKV attachments) makes the best thumbnail.
        const bool coverArt = stream->disposition & AV_DISPOSITION_ATTACHED_PIC;
        const AVCodec *decoder = avcodec_find_decoder(stream->codecpar->codec_id);
        if (!decoder) goto done;
        codec = avcodec_alloc_context3(decoder);
        avcodec_parameters_to_context(codec, stream->codecpar);
        // One thread and no deblocking: a single frame for a small preview does not need either,
        // and decoding on every core starves the VR thread (and heats the phone) while scrolling.
        codec->thread_count = 1;
        codec->skip_loop_filter = AVDISCARD_ALL;
        if (avcodec_open2(codec, decoder, nullptr) < 0) goto done;

        if (coverArt) {
            avcodec_send_packet(codec, &stream->attached_pic);
            avcodec_send_packet(codec, nullptr);
            frame = av_frame_alloc();
            if (avcodec_receive_frame(codec, frame) < 0) av_frame_free(&frame);
        } else {
            if (format->duration > 0) {
                const int64_t target = (format->start_time != AV_NOPTS_VALUE ? format->start_time : 0) +
                                       format->duration * 15 / 100;
                avformat_seek_file(format, -1, INT64_MIN, target, target, 0);
            }
            frame = DecodeFrame(format, codec, streamIndex);
        }
        if (frame) {
            const AVRational sar = av_guess_sample_aspect_ratio(format, stream, frame);
            bitmap = FrameToBitmap(env, frame, sar, maxSize);
        }
    }

done:
    av_frame_free(&frame);
    avcodec_free_context(&codec);
    avformat_close_input(&format);
    av_dict_free(&options);
    smbIo.Close();
    return bitmap;
}
