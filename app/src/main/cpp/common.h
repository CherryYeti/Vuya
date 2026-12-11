#pragma once

#include <android/log.h>
#include <jni.h>
#include <time.h>

#define LOG_TAG "Vuya"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

inline double NowSeconds() {
    timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    return now.tv_sec + now.tv_nsec * 1e-9;
}

// Logs and clears a pending Java exception so native code can continue. Returns true if one was pending.
inline bool CheckJavaException(JNIEnv *env, const char *where) {
    if (!env->ExceptionCheck()) return false;
    LOGE("Java exception in %s", where);
    env->ExceptionDescribe();
    env->ExceptionClear();
    return true;
}

// Attaches the calling thread to the JVM for the lifetime of the object.
class ScopedJniThread {
public:
    explicit ScopedJniThread(JavaVM *vm) : vm_(vm) { vm_->AttachCurrentThread(&env_, nullptr); }
    ~ScopedJniThread() { vm_->DetachCurrentThread(); }
    JNIEnv *env() const { return env_; }

private:
    JavaVM *vm_;
    JNIEnv *env_ = nullptr;
};

// Video layout: projection * 3 + stereo. Shared with Java (VideoMode.java).
enum Projection { PROJ_FLAT = 0, PROJ_180 = 1, PROJ_360 = 2, PROJ_FISHEYE = 3 };
enum Stereo { STEREO_MONO = 0, STEREO_SBS = 1, STEREO_TB = 2 };
inline int MakeMode(int projection, int stereo) { return projection * 3 + stereo; }
inline int ModeProjection(int mode) { return mode / 3; }
inline int ModeStereo(int mode) { return mode % 3; }
