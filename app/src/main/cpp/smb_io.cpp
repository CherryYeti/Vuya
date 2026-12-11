#include "smb_io.h"

#include <algorithm>
#include <cstdio>

#include "common.h"

extern "C" {
#include <libavformat/avio.h>
#include <libavutil/error.h>
#include <libavutil/mem.h>
}

namespace {
constexpr int kBufferSize = 256 * 1024;
}

AVIOContext *SmbIo::Open(JNIEnv *env, jobject source) {
    jclass cls = env->GetObjectClass(source);
    readMethod_ = env->GetMethodID(cls, "read", "(J[BI)I");
    jmethodID sizeMethod = env->GetMethodID(cls, "size", "()J");
    env->DeleteLocalRef(cls);
    size_ = env->CallLongMethod(source, sizeMethod);
    if (CheckJavaException(env, "SmbSource.size")) return nullptr;

    jbyteArray local = env->NewByteArray(kBufferSize);
    buffer_ = static_cast<jbyteArray>(env->NewGlobalRef(local));
    env->DeleteLocalRef(local);
    env_ = env;
    source_ = source;
    pos_ = 0;

    auto *ioBuffer = static_cast<uint8_t *>(av_malloc(kBufferSize));
    io_ = avio_alloc_context(ioBuffer, kBufferSize, 0, this, Read, nullptr, Seek);
    return io_;
}

void SmbIo::Close() {
    if (io_) {
        av_freep(&io_->buffer);
        avio_context_free(&io_);
    }
    if (buffer_) env_->DeleteGlobalRef(buffer_);
    buffer_ = nullptr;
}

int SmbIo::Read(void *opaque, uint8_t *buf, int size) {
    auto *self = static_cast<SmbIo *>(opaque);
    JNIEnv *env = self->env_;
    const int len = std::min(size, kBufferSize);
    const jint n = env->CallIntMethod(self->source_, self->readMethod_, (jlong) self->pos_, self->buffer_, len);
    if (CheckJavaException(env, "SmbSource.read")) return AVERROR(EIO);
    // Nothing before the end of the file is a failed read (connection lost), not the end.
    if (n <= 0) return self->pos_ < self->size_ ? AVERROR(EIO) : AVERROR_EOF;
    env->GetByteArrayRegion(self->buffer_, 0, n, reinterpret_cast<jbyte *>(buf));
    self->pos_ += n;
    return n;
}

int64_t SmbIo::Seek(void *opaque, int64_t offset, int whence) {
    auto *self = static_cast<SmbIo *>(opaque);
    if (whence & AVSEEK_SIZE) return self->size_;
    switch (whence & ~AVSEEK_FORCE) {
        case SEEK_SET: self->pos_ = offset; break;
        case SEEK_CUR: self->pos_ += offset; break;
        case SEEK_END: self->pos_ = self->size_ + offset; break;
        default: return AVERROR(EINVAL);
    }
    return self->pos_;
}
