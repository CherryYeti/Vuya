#pragma once

#include <jni.h>

#include <cstdint>

struct AVIOContext;

// FFmpeg custom IO that reads through a Java SmbSource (size(), read(long, byte[], int)).
// Must be opened, used and closed on one JNI-attached thread.
class SmbIo {
public:
    ~SmbIo() { Close(); }

    // Returns the IO context to assign to AVFormatContext::pb (with AVFMT_FLAG_CUSTOM_IO), or null.
    AVIOContext *Open(JNIEnv *env, jobject source);
    // Call after avformat_close_input(); the format context does not own custom IO.
    void Close();

private:
    static int Read(void *opaque, uint8_t *buf, int size);
    static int64_t Seek(void *opaque, int64_t offset, int whence);

    JNIEnv *env_ = nullptr;
    jobject source_ = nullptr;
    jmethodID readMethod_ = nullptr;
    jbyteArray buffer_ = nullptr;
    AVIOContext *io_ = nullptr;
    int64_t pos_ = 0;
    int64_t size_ = 0;
};
