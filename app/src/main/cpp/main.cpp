// Gear VR entry point: EGL + VrApi lifecycle, frame loop, controller input, and the JNI bridge to
// MainActivity, which owns the menu UI, DLNA/SMB browsing, and drawing of the panel surface.

#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <android/window.h>
#include <android_native_app_glue.h>
#include <sys/prctl.h>
#include <unistd.h>

#include <algorithm>
#include <cmath>
#include <string>

#include "VrApi.h"
#include "VrApi_Helpers.h"
#include "VrApi_Input.h"
#include "VrApi_SystemUtils.h"
#include "common.h"
#include "player.h"
#include "renderer.h"

extern "C" {
#include <libavcodec/jni.h>
}

namespace {

constexpr float kTapMaxMove = 0.08f;      // fraction of the trackpad; matches VrMenu.SCROLL_SLOP
constexpr double kTapMaxSeconds = 0.4;
constexpr float kSwipeMinMove = 0.25f;

struct Egl {
    EGLDisplay display = EGL_NO_DISPLAY;
    EGLConfig config = nullptr;
    EGLSurface tinySurface = EGL_NO_SURFACE;
    EGLContext context = EGL_NO_CONTEXT;
};

// Trackpad contact being tracked by TrackGesture.
struct TouchGesture {
    bool down = false;
    ovrVector2f start = {0, 0};
    ovrVector2f last = {0, 0};
    double startTime = 0;
};

struct App {
    ovrJava java = {};
    Egl egl;
    ANativeWindow *window = nullptr;
    bool resumed = false;
    ovrMobile *ovr = nullptr;
    long long frameIndex = 1;
    double displayTime = 0;
    bool sceneCreated = false;

    Renderer renderer;
    SurfaceTextureJ panel;
    SurfaceTextureJ video;
    SurfaceTextureJ subtitles;
    // Raised elements (chosen by the menu): each eases toward 1 while raised, back to 0 after.
    struct Lift {
        int id = -1;  // -1: slot unused
        bool raised = false;
        float rect[4] = {0, 0, 0, 0};
        float amount = 0;
    } lifts[kLiftSlots];
    float panelAppear = 1;     // animated toward 1 while visible, toward 0 after hiding
    std::string subtitleText;  // last text sent to Java
    const void *subtitleImage = nullptr;  // last picture subtitle sent to Java
    Player *player = nullptr;
    int mode = 0;
    bool modeLocked = false;  // user's layout is in use, or the automatic one was applied
    float videoYaw = 0;
    float videoPitch = 0;  // user tilt (radians), kept across videos
    float screenWidth = 4.0f, screenDistance = 4.0f, screenCurve = 0;  // flat screen shape
    float fisheyeFov = 180;  // degrees
    bool panelVisible = true;
    bool panelInteractive = true;  // false for passive notices (seek indicator): no pointer, no dimming
    float panelYaw = 0;
    float panelPitch = 0;
    float headYaw = 0;
    float headPitch = 0;

    TouchGesture headsetTouch;
    TouchGesture remoteTouch;
    uint32_t remoteButtons = 0;
    float pointerU = -1, pointerV = -1;
    bool cursorVisible = false;
    ovrVector3f cursor = {0, 0, 0};

    jmethodID onFrame = nullptr;
    jmethodID onPointer = nullptr;
    jmethodID onTap = nullptr;
    jmethodID onSwipe = nullptr;
    jmethodID onPress = nullptr;
    jmethodID onRelease = nullptr;
    jmethodID onTouchMove = nullptr;
    jmethodID onTouchEnd = nullptr;
    jmethodID onBack = nullptr;
    jmethodID onPanelSurface = nullptr;
    jmethodID onSubtitleSurface = nullptr;
    jmethodID onSubtitle = nullptr;
    jmethodID onSubtitleImage = nullptr;
};

App *g_app = nullptr;

// ---------------------------------------------------------------------------------------------
// EGL (VrApi needs an ES3 context with a pbuffer surface it can share).

bool CreateEgl(Egl &egl) {
    egl.display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    eglInitialize(egl.display, nullptr, nullptr);
    // eglChooseConfig may add MSAA when the user forces it in developer settings; pick manually.
    EGLConfig configs[1024];
    EGLint count = 0;
    eglGetConfigs(egl.display, configs, 1024, &count);
    const EGLint wanted[] = {EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
                             EGL_DEPTH_SIZE, 0, EGL_STENCIL_SIZE, 0, EGL_SAMPLES, 0, EGL_NONE};
    for (int i = 0; i < count && !egl.config; i++) {
        EGLint value = 0;
        eglGetConfigAttrib(egl.display, configs[i], EGL_RENDERABLE_TYPE, &value);
        if (!(value & EGL_OPENGL_ES3_BIT_KHR)) continue;
        eglGetConfigAttrib(egl.display, configs[i], EGL_SURFACE_TYPE, &value);
        if ((value & (EGL_WINDOW_BIT | EGL_PBUFFER_BIT)) != (EGL_WINDOW_BIT | EGL_PBUFFER_BIT)) continue;
        bool match = true;
        for (int j = 0; wanted[j] != EGL_NONE && match; j += 2) {
            eglGetConfigAttrib(egl.display, configs[i], wanted[j], &value);
            match = value == wanted[j + 1];
        }
        if (match) egl.config = configs[i];
    }
    if (!egl.config) {
        LOGE("No suitable EGL config");
        return false;
    }
    const EGLint contextAttribs[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    egl.context = eglCreateContext(egl.display, egl.config, EGL_NO_CONTEXT, contextAttribs);
    const EGLint surfaceAttribs[] = {EGL_WIDTH, 16, EGL_HEIGHT, 16, EGL_NONE};
    egl.tinySurface = eglCreatePbufferSurface(egl.display, egl.config, surfaceAttribs);
    if (egl.context == EGL_NO_CONTEXT || egl.tinySurface == EGL_NO_SURFACE) return false;
    return eglMakeCurrent(egl.display, egl.tinySurface, egl.tinySurface, egl.context) == EGL_TRUE;
}

void DestroyEgl(Egl &egl) {
    if (egl.display == EGL_NO_DISPLAY) return;
    eglMakeCurrent(egl.display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    if (egl.context != EGL_NO_CONTEXT) eglDestroyContext(egl.display, egl.context);
    if (egl.tinySurface != EGL_NO_SURFACE) eglDestroySurface(egl.display, egl.tinySurface);
    eglTerminate(egl.display);
    egl = Egl();
}

// ---------------------------------------------------------------------------------------------
// Math helpers

ovrVector3f Rotate(const ovrQuatf &q, const ovrVector3f &v) {
    // v' = v + 2w(u x v) + 2u x (u x v), with u = q.xyz
    const ovrVector3f u = {q.x, q.y, q.z};
    const ovrVector3f t = {2 * (u.y * v.z - u.z * v.y), 2 * (u.z * v.x - u.x * v.z), 2 * (u.x * v.y - u.y * v.x)};
    return {v.x + q.w * t.x + (u.y * t.z - u.z * t.y),
            v.y + q.w * t.y + (u.z * t.x - u.x * t.z),
            v.z + q.w * t.z + (u.x * t.y - u.y * t.x)};
}

ovrVector3f Transform(const ovrMatrix4f &m, const ovrVector3f &v, float w) {
    return {m.M[0][0] * v.x + m.M[0][1] * v.y + m.M[0][2] * v.z + m.M[0][3] * w,
            m.M[1][0] * v.x + m.M[1][1] * v.y + m.M[1][2] * v.z + m.M[1][3] * w,
            m.M[2][0] * v.x + m.M[2][1] * v.y + m.M[2][2] * v.z + m.M[2][3] * w};
}

float YawOf(const ovrQuatf &q) {
    const ovrVector3f forward = Rotate(q, {0, 0, -1});
    return atan2f(-forward.x, -forward.z);
}

float PitchOf(const ovrQuatf &q) {
    return asinf(std::max(-1.0f, std::min(1.0f, Rotate(q, {0, 0, -1}).y)));
}

// Puts the panel straight ahead of the user's gaze. The browser stays level; the playback overlay
// follows gaze pitch too, since 180/360 video is often watched looking up or down.
void PlacePanel(App &app) {
    app.panelYaw = app.headYaw;
    app.panelPitch = app.player ? std::max(-0.9f, std::min(0.9f, app.headPitch)) : 0.0f;
}

// ---------------------------------------------------------------------------------------------
// Java callbacks

void CallJava(App &app, jmethodID method, const char *name) {
    app.java.Env->CallVoidMethod(app.java.ActivityObject, method);
    CheckJavaException(app.java.Env, name);
}

void UpdatePointer(App &app, const ovrPosef &pose) {
    float u = -1, v = -1;
    app.cursorVisible = false;
    if (app.panelVisible && app.panelInteractive) {
        const ovrMatrix4f model = PanelModelMatrix(app.panelYaw, app.panelPitch);
        const ovrMatrix4f inverse = ovrMatrix4f_Inverse(&model);
        const ovrVector3f direction = Rotate(pose.Orientation, {0, 0, -1});
        const ovrVector3f origin = Transform(inverse, pose.Position, 1);
        const ovrVector3f localDir = Transform(inverse, direction, 0);
        if (localDir.z < -1e-4f || localDir.z > 1e-4f) {
            const float t = -origin.z / localDir.z;
            const float x = origin.x + localDir.x * t;
            const float y = origin.y + localDir.y * t;
            if (t > 0 && fabsf(x) <= 1 && fabsf(y) <= 1) {
                u = (x + 1) / 2;
                v = (1 - y) / 2;
                // World hit point, nudged toward the viewer so the cursor sits on top of the panel
                // (and on top of a raised element).
                const ovrVector3f hit = Transform(model, {x, y, 0}, 1);
                const float px = u * kPanelPixelsWide, py = v * kPanelPixelsHigh;
                float raisedBy = 0;
                for (const App::Lift &lift : app.lifts) {
                    if (lift.id >= 0 && px >= lift.rect[0] && px <= lift.rect[2] && py >= lift.rect[1] && py <= lift.rect[3]) {
                        raisedBy = std::max(raisedBy, kLiftDepth * lift.amount);
                    }
                }
                const float nudge = 0.01f + raisedBy;
                app.cursor = {hit.x - direction.x * nudge, hit.y - direction.y * nudge, hit.z - direction.z * nudge};
                app.cursorVisible = true;
            }
        }
    }
    if (fabsf(u - app.pointerU) > 1e-3f || fabsf(v - app.pointerV) > 1e-3f) {
        app.pointerU = u;
        app.pointerV = v;
        app.java.Env->CallVoidMethod(app.java.ActivityObject, app.onPointer, u, v);
        CheckJavaException(app.java.Env, "onPointer");
    }
}

struct GestureResult {
    int swipe = 0;      // +1 advance / -1 back, reported on release
    bool tap = false;   // reported on release
    bool began = false;
    bool ended = false;
    float move = 0;     // finger travel this frame in trackpad fractions; positive advances
};

// Turns trackpad contact into continuous movement plus a tap or swipe on release. `allowTap` is
// false for controllers, whose trigger / touchpad click is the select button. On the Gear VR
// headset pad, moving forward also advances; the controller pad only scrolls vertically.
GestureResult TrackGesture(TouchGesture &gesture, bool touching, ovrVector2f position, bool allowTap,
                           bool horizontalAdvances) {
    GestureResult result;
    if (touching && !gesture.down) {
        gesture.down = true;
        gesture.start = gesture.last = position;
        gesture.startTime = NowSeconds();
        result.began = true;
    } else if (touching) {
        result.move = -(position.y - gesture.last.y) + (horizontalAdvances ? position.x - gesture.last.x : 0);
        gesture.last = position;
    } else if (gesture.down) {
        gesture.down = false;
        result.ended = true;
        const float dx = gesture.last.x - gesture.start.x;
        const float dy = gesture.last.y - gesture.start.y;
        if (fabsf(dx) < kTapMaxMove && fabsf(dy) < kTapMaxMove && NowSeconds() - gesture.startTime < kTapMaxSeconds) {
            result.tap = allowTap;
        } else if (fabsf(dy) >= kSwipeMinMove && fabsf(dy) >= fabsf(dx)) {
            result.swipe = dy < 0 ? 1 : -1;  // finger moved up: advance
        } else if (horizontalAdvances && fabsf(dx) >= kSwipeMinMove) {
            result.swipe = dx > 0 ? 1 : -1;  // headset pad: swipe forward advances
        }
    }
    return result;
}

void HandleInput(App &app, const ovrTracking2 &tracking) {
    bool back = false;
    bool tap = false;
    bool press = false;
    bool release = false;
    bool touchEnd = false;
    int swipe = 0;
    float move = 0;
    // Scene rendering ignores head translation (see Renderer::RenderFrame), so rays start from the
    // head-relative origin too.
    const ovrVector3f head = tracking.HeadPose.Pose.Position;
    ovrPosef pointerPose = tracking.HeadPose.Pose;
    pointerPose.Position = {0, 0, 0};

    for (uint32_t i = 0;; i++) {
        ovrInputCapabilityHeader header;
        if (vrapi_EnumerateInputDevices(app.ovr, i, &header) < 0) break;

        if (header.Type == ovrControllerType_Headset) {
            ovrInputHeadsetCapabilities caps;
            caps.Header = header;
            if (vrapi_GetInputDeviceCapabilities(app.ovr, &caps.Header) != ovrSuccess) continue;
            ovrInputStateHeadset state;
            state.Header.ControllerType = ovrControllerType_Headset;
            if (vrapi_GetCurrentInputState(app.ovr, header.DeviceID, &state.Header) != ovrSuccess) continue;
            back |= (state.Buttons & ovrButton_Back) != 0;
            const ovrVector2f pos = {state.TrackpadPosition.x / std::max<float>(1, caps.TrackpadMaxX),
                                     state.TrackpadPosition.y / std::max<float>(1, caps.TrackpadMaxY)};
            const GestureResult g = TrackGesture(app.headsetTouch, state.TrackpadStatus != 0, pos, true, true);
            tap |= g.tap;
            press |= g.began;
            release |= g.ended;
            touchEnd |= g.ended;
            move += g.move;
            if (g.swipe) swipe = g.swipe;
        } else if (header.Type == ovrControllerType_TrackedRemote) {
            ovrInputTrackedRemoteCapabilities caps;
            caps.Header = header;
            if (vrapi_GetInputDeviceCapabilities(app.ovr, &caps.Header) != ovrSuccess) continue;
            ovrInputStateTrackedRemote state;
            state.Header.ControllerType = ovrControllerType_TrackedRemote;
            if (vrapi_GetCurrentInputState(app.ovr, header.DeviceID, &state.Header) != ovrSuccess) continue;
            back |= (state.Buttons & ovrButton_Back) != 0;
            const uint32_t pressed = state.Buttons & ~app.remoteButtons;
            const uint32_t released = app.remoteButtons & ~state.Buttons;
            app.remoteButtons = state.Buttons;
            tap |= (pressed & (ovrButton_A | ovrButton_Enter)) != 0;
            press |= (pressed & ovrButton_A) != 0;
            release |= (released & ovrButton_A) != 0;
            const ovrVector2f pos = {state.TrackpadPosition.x / std::max<float>(1, caps.TrackpadMaxX),
                                     state.TrackpadPosition.y / std::max<float>(1, caps.TrackpadMaxY)};
            const GestureResult g = TrackGesture(app.remoteTouch, state.TrackpadStatus != 0, pos, false, false);
            touchEnd |= g.ended;
            move += g.move;
            if (g.swipe) swipe = g.swipe;

            ovrTracking remote;
            if (vrapi_GetInputTrackingState(app.ovr, header.DeviceID, app.displayTime, &remote) == ovrSuccess) {
                pointerPose = remote.HeadPose.Pose;
                pointerPose.Position = {pointerPose.Position.x - head.x, pointerPose.Position.y - head.y,
                                        pointerPose.Position.z - head.z};
            }
        }
    }

    // Order matters to the menu: press, movement, release / touch end, then the gesture that ended.
    // "Press" is the select input being held (headset pad touch or controller trigger); touch
    // movement and touch end cover either trackpad.
    UpdatePointer(app, pointerPose);
    if (press) CallJava(app, app.onPress, "onPress");
    if (move != 0) {
        app.java.Env->CallVoidMethod(app.java.ActivityObject, app.onTouchMove, move);
        CheckJavaException(app.java.Env, "onTouchMove");
    }
    if (release) CallJava(app, app.onRelease, "onRelease");
    if (touchEnd) CallJava(app, app.onTouchEnd, "onTouchEnd");
    if (swipe) {
        app.java.Env->CallVoidMethod(app.java.ActivityObject, app.onSwipe, swipe);
        CheckJavaException(app.java.Env, "onSwipe");
    }
    if (tap) CallJava(app, app.onTap, "onTap");
    if (back) CallJava(app, app.onBack, "onBack");
}

// ---------------------------------------------------------------------------------------------
// Lifecycle

void HandleVrModeChanges(App &app) {
    if (app.resumed && app.window) {
        if (app.ovr) return;
        ovrModeParms parms = vrapi_DefaultModeParms(&app.java);
        parms.Flags &= ~VRAPI_MODE_FLAG_RESET_WINDOW_FULLSCREEN;
        parms.Flags |= VRAPI_MODE_FLAG_NATIVE_WINDOW;
        parms.Display = (size_t) app.egl.display;
        parms.WindowSurface = (size_t) app.window;
        parms.ShareContext = (size_t) app.egl.context;
        app.ovr = vrapi_EnterVrMode(&parms);
        if (!app.ovr) {
            LOGE("vrapi_EnterVrMode failed");
            app.window = nullptr;
            return;
        }
        vrapi_SetClockLevels(app.ovr, 2, 2);
        vrapi_SetPerfThread(app.ovr, VRAPI_PERF_THREAD_TYPE_MAIN, gettid());
    } else if (app.ovr) {
        vrapi_LeaveVrMode(app.ovr);
        app.ovr = nullptr;
    }
}

void HandleCommand(android_app *androidApp, int32_t cmd) {
    App &app = *static_cast<App *>(androidApp->userData);
    switch (cmd) {
        case APP_CMD_RESUME: app.resumed = true; break;
        case APP_CMD_PAUSE:
            app.resumed = false;
            if (app.player) app.player->SetPaused(true);
            break;
        case APP_CMD_INIT_WINDOW: app.window = androidApp->window; break;
        case APP_CMD_TERM_WINDOW:
        case APP_CMD_DESTROY: app.window = nullptr; break;
        default: break;
    }
}

void SubmitLoadingFrame(App &app) {
    ovrLayerProjection2 black = vrapi_DefaultLayerBlackProjection2();
    black.Header.Flags |= VRAPI_FRAME_LAYER_FLAG_INHIBIT_SRGB_FRAMEBUFFER;
    ovrLayerLoadingIcon2 icon = vrapi_DefaultLayerLoadingIcon2();
    icon.Header.Flags |= VRAPI_FRAME_LAYER_FLAG_INHIBIT_SRGB_FRAMEBUFFER;
    const ovrLayerHeader2 *layers[] = {&black.Header, &icon.Header};
    ovrSubmitFrameDescription2 frame = {};
    frame.Flags = VRAPI_FRAME_FLAG_FLUSH;
    frame.SwapInterval = 1;
    frame.FrameIndex = app.frameIndex;
    frame.DisplayTime = app.displayTime;
    frame.LayerCount = 2;
    frame.Layers = layers;
    vrapi_SubmitFrame2(app.ovr, &frame);
}

bool CreateScene(App &app) {
    SubmitLoadingFrame(app);
    if (!app.renderer.Create(&app.java)) return false;
    JNIEnv *env = app.java.Env;
    if (!app.panel.Create(env, kPanelPixelsWide, kPanelSurfaceHigh)) return false;
    env->CallVoidMethod(app.java.ActivityObject, app.onPanelSurface, app.panel.surface);
    CheckJavaException(env, "onPanelSurface");
    if (!app.subtitles.Create(env, kSubtitlePixelsWide, kSubtitlePixelsHigh)) return false;
    env->CallVoidMethod(app.java.ActivityObject, app.onSubtitleSurface, app.subtitles.surface);
    CheckJavaException(env, "onSubtitleSurface");
    return true;
}

// Tells the menu which subtitle to draw (text, or a picture), when it changes.
void SetSubtitle(App &app, JNIEnv *env, const Player::Subtitle &subtitle) {
    const Player::SubtitleImage *image = subtitle.image.get();
    if (image) {
        if (image == app.subtitleImage) return;
        app.subtitleImage = image;
        app.subtitleText.clear();
        jintArray pixels = env->NewIntArray((jsize) image->pixels.size());
        env->SetIntArrayRegion(pixels, 0, (jsize) image->pixels.size(), reinterpret_cast<const jint *>(image->pixels.data()));
        env->CallVoidMethod(app.java.ActivityObject, app.onSubtitleImage, pixels, image->width, image->height,
                            image->canvasWidth);
        CheckJavaException(env, "onSubtitleImage");
        env->DeleteLocalRef(pixels);
        return;
    }
    if (subtitle.text == app.subtitleText && !app.subtitleImage) return;
    app.subtitleText = subtitle.text;
    app.subtitleImage = nullptr;
    jstring string = env->NewStringUTF(subtitle.text.c_str());
    env->CallVoidMethod(app.java.ActivityObject, app.onSubtitle, string);
    CheckJavaException(env, "onSubtitle");
    env->DeleteLocalRef(string);
}

void StopPlayer(App &app, JNIEnv *env) {
    Player::Release(app.player);
    app.player = nullptr;
    app.video.Destroy(env);
    SetSubtitle(app, env, {});
}

// Rotation from the video's ambisonic frame into the listener's head frame (see
// AudioOut::SetRotation). The sound field turns with the video (recenter, tilt), not the head.
void ListenerRotation(const App &app, const ovrQuatf &head, float out[9]) {
    const ovrMatrix4f headMatrix = ovrMatrix4f_CreateFromQuaternion(&head);
    const ovrMatrix4f yaw = ovrMatrix4f_CreateRotation(0, app.videoYaw, 0);
    const ovrMatrix4f pitch = ovrMatrix4f_CreateRotation(app.videoPitch, 0, 0);
    const ovrMatrix4f videoMatrix = ovrMatrix4f_Multiply(&yaw, &pitch);
    // Ambisonic axes (x front, y left, z up) in GL axes (x right, y up, -z front), and back.
    auto toGl = [](const float a[3], float g[3]) { g[0] = -a[1], g[1] = a[2], g[2] = -a[0]; };
    auto toAmbisonic = [](const float g[3], float a[3]) { a[0] = -g[2], a[1] = -g[0], a[2] = g[1]; };
    for (int column = 0; column < 3; column++) {
        float axis[3] = {0, 0, 0}, gl[3], world[3], local[3], result[3];
        axis[column] = 1;
        toGl(axis, gl);
        for (int i = 0; i < 3; i++) world[i] = videoMatrix.M[i][0] * gl[0] + videoMatrix.M[i][1] * gl[1] + videoMatrix.M[i][2] * gl[2];
        // Into the head frame: the transpose of the head rotation.
        for (int i = 0; i < 3; i++) local[i] = headMatrix.M[0][i] * world[0] + headMatrix.M[1][i] * world[1] + headMatrix.M[2][i] * world[2];
        toAmbisonic(local, result);
        for (int row = 0; row < 3; row++) out[row * 3 + column] = result[row];
    }
}

jobjectArray ToJavaStrings(JNIEnv *env, const std::vector<std::string> &strings) {
    jobjectArray array = env->NewObjectArray((jsize) strings.size(), env->FindClass("java/lang/String"), nullptr);
    for (size_t i = 0; i < strings.size(); i++) {
        jstring string = env->NewStringUTF(strings[i].c_str());
        env->SetObjectArrayElement(array, (jsize) i, string);
        env->DeleteLocalRef(string);
    }
    return array;
}

}  // namespace

void android_main(android_app *androidApp) {
    ANativeActivity_setWindowFlags(androidApp->activity, AWINDOW_FLAG_KEEP_SCREEN_ON, 0);

    App app;
    g_app = &app;
    app.java.Vm = androidApp->activity->vm;
    app.java.Vm->AttachCurrentThread(&app.java.Env, nullptr);
    app.java.ActivityObject = androidApp->activity->clazz;
    prctl(PR_SET_NAME, (long) "Vuya::Main", 0, 0, 0);

    JNIEnv *env = app.java.Env;
    jclass activityClass = env->GetObjectClass(app.java.ActivityObject);
    app.onFrame = env->GetMethodID(activityClass, "onVrFrame", "()V");
    app.onPointer = env->GetMethodID(activityClass, "onPointer", "(FF)V");
    app.onTap = env->GetMethodID(activityClass, "onTap", "()V");
    app.onSwipe = env->GetMethodID(activityClass, "onSwipe", "(I)V");
    app.onPress = env->GetMethodID(activityClass, "onPress", "()V");
    app.onRelease = env->GetMethodID(activityClass, "onRelease", "()V");
    app.onTouchMove = env->GetMethodID(activityClass, "onTouchMove", "(F)V");
    app.onTouchEnd = env->GetMethodID(activityClass, "onTouchEnd", "()V");
    app.onBack = env->GetMethodID(activityClass, "onBack", "()V");
    app.onPanelSurface = env->GetMethodID(activityClass, "onPanelSurface", "(Landroid/view/Surface;)V");
    app.onSubtitleSurface = env->GetMethodID(activityClass, "onSubtitleSurface", "(Landroid/view/Surface;)V");
    app.onSubtitle = env->GetMethodID(activityClass, "onSubtitle", "(Ljava/lang/String;)V");
    app.onSubtitleImage = env->GetMethodID(activityClass, "onSubtitleImage", "([IIII)V");
    env->DeleteLocalRef(activityClass);

    const ovrInitParms initParms = vrapi_DefaultInitParms(&app.java);
    if (vrapi_Initialize(&initParms) != VRAPI_INITIALIZE_SUCCESS) {
        LOGE("vrapi_Initialize failed");
        exit(0);
    }
    if (!CreateEgl(app.egl)) {
        LOGE("EGL setup failed");
        exit(0);
    }

    androidApp->userData = &app;
    androidApp->onAppCmd = HandleCommand;

    while (!androidApp->destroyRequested) {
        for (;;) {
            int events;
            android_poll_source *source;
            const int timeout = (!app.ovr && !androidApp->destroyRequested) ? -1 : 0;
            if (ALooper_pollOnce(timeout, nullptr, &events, reinterpret_cast<void **>(&source)) < 0) break;
            if (source) source->process(androidApp, source);
            HandleVrModeChanges(app);
        }
        if (!app.ovr) continue;

        if (!app.sceneCreated) {
            if (!CreateScene(app)) {
                LOGE("Scene creation failed");
                break;
            }
            app.sceneCreated = true;
        }

        app.frameIndex++;
        app.displayTime = vrapi_GetPredictedDisplayTime(app.ovr, app.frameIndex);
        const ovrTracking2 tracking = vrapi_GetPredictedTracking2(app.ovr, app.displayTime);
        app.headYaw = YawOf(tracking.HeadPose.Pose.Orientation);
        app.headPitch = PitchOf(tracking.HeadPose.Pose.Orientation);
        if (app.frameIndex == 2) PlacePanel(app);

        HandleInput(app, tracking);
        CallJava(app, app.onFrame, "onVrFrame");

        Scene scene;
        if (app.player) {
            if (!app.modeLocked && app.player->DetectedMode() >= 0) {
                app.mode = app.player->DetectedMode();
                app.modeLocked = true;
            }
            app.video.Update(env);
            if (app.player->HasPresented()) {
                scene.video = &app.video;
                scene.videoAspect = app.player->DisplayAspect();
            }
            if (app.player->SubtitleTrack() >= 0) {
                SetSubtitle(app, env, app.player->CurrentSubtitle());
                app.subtitles.Update(env);
                scene.subtitles = &app.subtitles;
            } else {
                SetSubtitle(app, env, {});
            }
            float rotation[9];
            ListenerRotation(app, tracking.HeadPose.Pose.Orientation, rotation);
            app.player->SetListenerRotation(rotation);
        }
        scene.mode = app.mode;
        scene.videoYaw = app.videoYaw;
        scene.videoPitch = app.videoPitch;
        scene.screenWidth = app.screenWidth;
        scene.screenDistance = app.screenDistance;
        scene.screenCurve = app.screenCurve;
        scene.fisheyeFov = app.fisheyeFov;
        app.panel.Update(env);
        // Fade in when shown and out when hidden (~140 ms); the panel stays drawn while fading out.
        app.panelAppear = app.panelVisible ? std::min(1.0f, app.panelAppear + 0.12f)
                                           : std::max(0.0f, app.panelAppear - 0.12f);
        if (app.panelAppear > 0) scene.panel = &app.panel;
        scene.panelAppear = app.panelAppear;
        for (int slot = 0; slot < kLiftSlots; slot++) {
            App::Lift &lift = app.lifts[slot];
            if (lift.id < 0) continue;
            lift.amount += ((lift.raised ? 1.0f : 0.0f) - lift.amount) * 0.22f;
            scene.lifts[slot].active = app.panelAppear > 0;
            std::copy(lift.rect, lift.rect + 4, scene.lifts[slot].rect);
            scene.lifts[slot].amount = lift.amount;
        }
        scene.panelYaw = app.panelYaw;
        scene.panelPitch = app.panelPitch;
        // The dimming follows the panel's fade; flattening to one eye cannot blend, so it lasts
        // for the whole fade.
        const bool sphereOverlay = app.player && app.panelInteractive && app.panelAppear > 0 &&
                                   ModeProjection(app.mode) != PROJ_FLAT;
        scene.videoBrightness = sphereOverlay ? 1.0f - 0.55f * app.panelAppear : 1.0f;
        scene.videoMonoscopic = sphereOverlay;
        scene.cursorVisible = app.cursorVisible;
        scene.cursor = app.cursor;

        const ovrLayerProjection2 layer = app.renderer.RenderFrame(tracking, scene);
        const ovrLayerHeader2 *layers[] = {&layer.Header};
        ovrSubmitFrameDescription2 frame = {};
        frame.SwapInterval = 1;
        frame.FrameIndex = app.frameIndex;
        frame.DisplayTime = app.displayTime;
        frame.LayerCount = 1;
        frame.Layers = layers;
        vrapi_SubmitFrame2(app.ovr, &frame);
    }

    StopPlayer(app, env);
    app.panel.Destroy(env);
    app.subtitles.Destroy(env);
    if (app.sceneCreated) app.renderer.Destroy();
    if (app.ovr) vrapi_LeaveVrMode(app.ovr);
    DestroyEgl(app.egl);
    vrapi_Shutdown();
    g_app = nullptr;
    app.java.Vm->DetachCurrentThread();
}

// ---------------------------------------------------------------------------------------------
// JNI: called by MainActivity on the VR thread (from onVrFrame).

extern "C" {

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *) {
    av_jni_set_java_vm(vm, nullptr);
    return JNI_VERSION_1_6;
}

JNIEXPORT void JNICALL Java_com_vuya_MainActivity_nativePlay(JNIEnv *env, jobject, jstring url, jobject smbSource,
                                                             jint nameHint, jint savedMode, jobjectArray subtitleNames,
                                                             jobjectArray subtitleData) {
    App &app = *g_app;
    StopPlayer(app, env);
    if (!app.video.Create(env, 0, 0)) return;
    auto toString = [env](jstring string) {
        const char *chars = env->GetStringUTFChars(string, nullptr);
        std::string result(chars);
        env->ReleaseStringUTFChars(string, chars);
        return result;
    };
    std::vector<Player::ExternalSubtitle> subtitles;
    for (jsize i = 0; i < env->GetArrayLength(subtitleNames); i++) {
        auto name = static_cast<jstring>(env->GetObjectArrayElement(subtitleNames, i));
        auto data = static_cast<jbyteArray>(env->GetObjectArrayElement(subtitleData, i));
        Player::ExternalSubtitle subtitle{toString(name), std::string((size_t) env->GetArrayLength(data), '\0')};
        env->GetByteArrayRegion(data, 0, env->GetArrayLength(data), reinterpret_cast<jbyte *>(&subtitle.data[0]));
        subtitles.push_back(std::move(subtitle));
        env->DeleteLocalRef(name);
        env->DeleteLocalRef(data);
    }
    app.player = new Player(app.java.Vm, env->NewGlobalRef(app.video.surface), toString(url),
                            smbSource ? env->NewGlobalRef(smbSource) : nullptr, nameHint, std::move(subtitles));
    app.player->Start();
    // A layout the user picked for this video before wins over the automatic one.
    app.mode = savedMode >= 0 ? savedMode : std::max(0, (int) nameHint);
    app.modeLocked = savedMode >= 0;
    app.videoYaw = app.headYaw;
    PlacePanel(app);  // the overlay starts out centered on the video
}

JNIEXPORT void JNICALL Java_com_vuya_MainActivity_nativeStop(JNIEnv *env, jobject) {
    StopPlayer(*g_app, env);
    PlacePanel(*g_app);  // back to a level browser in front of the user
}

JNIEXPORT jint JNICALL Java_com_vuya_MainActivity_nativeState(JNIEnv *, jobject) {
    return g_app->player ? g_app->player->GetState() : -1;
}

JNIEXPORT jstring JNICALL Java_com_vuya_MainActivity_nativeErrorMessage(JNIEnv *env, jobject) {
    return g_app->player ? env->NewStringUTF(g_app->player->ErrorMessage().c_str()) : nullptr;
}

// A new notice from the player, or null.
JNIEXPORT jstring JNICALL Java_com_vuya_MainActivity_nativeTakeNotice(JNIEnv *env, jobject) {
    if (!g_app->player) return nullptr;
    const std::string notice = g_app->player->TakeNotice();
    return notice.empty() ? nullptr : env->NewStringUTF(notice.c_str());
}

JNIEXPORT jboolean JNICALL Java_com_vuya_MainActivity_nativeIsReconnecting(JNIEnv *, jobject) {
    return g_app->player && g_app->player->Reconnecting();
}

JNIEXPORT jboolean JNICALL Java_com_vuya_MainActivity_nativeIsPaused(JNIEnv *, jobject) {
    return g_app->player && g_app->player->Paused();
}

JNIEXPORT void JNICALL Java_com_vuya_MainActivity_nativeSetPaused(JNIEnv *, jobject, jboolean paused) {
    if (g_app->player) g_app->player->SetPaused(paused);
}

JNIEXPORT void JNICALL Java_com_vuya_MainActivity_nativeSeek(JNIEnv *, jobject, jdouble seconds) {
    if (g_app->player) g_app->player->Seek(seconds);
}

JNIEXPORT jdouble JNICALL Java_com_vuya_MainActivity_nativePosition(JNIEnv *, jobject) {
    return g_app->player ? g_app->player->Position() : 0;
}

JNIEXPORT jdouble JNICALL Java_com_vuya_MainActivity_nativeDuration(JNIEnv *, jobject) {
    return g_app->player ? g_app->player->Duration() : 0;
}

JNIEXPORT jint JNICALL Java_com_vuya_MainActivity_nativeGetMode(JNIEnv *, jobject) { return g_app->mode; }

JNIEXPORT jint JNICALL Java_com_vuya_MainActivity_nativeAutoMode(JNIEnv *, jobject) {
    return g_app->player ? g_app->player->DetectedMode() : -1;
}

JNIEXPORT void JNICALL Java_com_vuya_MainActivity_nativeSetMode(JNIEnv *, jobject, jint mode) {
    g_app->mode = mode;
    g_app->modeLocked = true;
}

JNIEXPORT void JNICALL Java_com_vuya_MainActivity_nativeSetPanelVisible(JNIEnv *, jobject, jboolean visible,
                                                                        jboolean interactive) {
    App &app = *g_app;
    // Re-place only when it was fully gone; one shown again mid-fade stays where it is.
    if (visible && !app.panelVisible && app.panelAppear <= 0) PlacePanel(app);
    app.panelVisible = visible;
    app.panelInteractive = interactive;
}

JNIEXPORT jobjectArray JNICALL Java_com_vuya_MainActivity_nativeAudioTracks(JNIEnv *env, jobject) {
    return ToJavaStrings(env, g_app->player ? g_app->player->AudioTrackLabels() : std::vector<std::string>());
}

JNIEXPORT jobjectArray JNICALL Java_com_vuya_MainActivity_nativeSubtitleTracks(JNIEnv *env, jobject) {
    return ToJavaStrings(env, g_app->player ? g_app->player->SubtitleTrackLabels() : std::vector<std::string>());
}

JNIEXPORT jint JNICALL Java_com_vuya_MainActivity_nativeAudioTrack(JNIEnv *, jobject) {
    return g_app->player ? g_app->player->AudioTrack() : -1;
}

JNIEXPORT jint JNICALL Java_com_vuya_MainActivity_nativeSubtitleTrack(JNIEnv *, jobject) {
    return g_app->player ? g_app->player->SubtitleTrack() : -1;
}

JNIEXPORT void JNICALL Java_com_vuya_MainActivity_nativeSelectAudioTrack(JNIEnv *, jobject, jint index) {
    if (g_app->player) g_app->player->SelectAudioTrack(index);
}

JNIEXPORT void JNICALL Java_com_vuya_MainActivity_nativeSelectSubtitleTrack(JNIEnv *, jobject, jint index) {
    if (g_app->player) g_app->player->SelectSubtitleTrack(index);
}

// Raised elements, drawn by the menu into slot `slot` of the panel surface's lift strip. A new id
// in a slot starts from the panel; `raised` false lets it settle back down (the menu keeps
// drawing it until then); id < 0 empties the slot.
JNIEXPORT void JNICALL Java_com_vuya_MainActivity_nativeSetLift(JNIEnv *, jobject, jint slot, jint id, jboolean raised,
                                                                jfloat left, jfloat top, jfloat right, jfloat bottom) {
    if (slot < 0 || slot >= kLiftSlots) return;
    App::Lift &lift = g_app->lifts[slot];
    if (id != lift.id) lift.amount = 0;
    lift.id = id;
    lift.raised = raised;
    lift.rect[0] = left;
    lift.rect[1] = top;
    lift.rect[2] = right;
    lift.rect[3] = bottom;
}

JNIEXPORT void JNICALL Java_com_vuya_MainActivity_nativeSetSpeed(JNIEnv *, jobject, jdouble speed) {
    if (g_app->player) g_app->player->SetSpeed(speed);
}

JNIEXPORT void JNICALL Java_com_vuya_MainActivity_nativeSetAudioDelay(JNIEnv *, jobject, jdouble seconds) {
    if (g_app->player) g_app->player->SetAudioDelay(seconds);
}

JNIEXPORT void JNICALL Java_com_vuya_MainActivity_nativeSetScreen(JNIEnv *, jobject, jfloat width, jfloat distance,
                                                                  jfloat curve) {
    g_app->screenWidth = width;
    g_app->screenDistance = distance;
    g_app->screenCurve = curve;
}

JNIEXPORT void JNICALL Java_com_vuya_MainActivity_nativeSetFisheyeFov(JNIEnv *, jobject, jfloat degrees) {
    g_app->fisheyeFov = degrees;
}

JNIEXPORT void JNICALL Java_com_vuya_MainActivity_nativeSetTilt(JNIEnv *, jobject, jfloat degrees) {
    g_app->videoPitch = degrees * (float) M_PI / 180.0f;
}

JNIEXPORT void JNICALL Java_com_vuya_MainActivity_nativeShowQuitMenu(JNIEnv *, jobject) {
    vrapi_ShowSystemUI(&g_app->java, VRAPI_SYS_UI_CONFIRM_QUIT_MENU);
}

JNIEXPORT void JNICALL Java_com_vuya_MainActivity_nativeRecenter(JNIEnv *, jobject) {
    App &app = *g_app;
    app.videoYaw = app.headYaw;
    PlacePanel(app);
}

}  // extern "C"
