#pragma once

#include <GLES3/gl3.h>
#include <jni.h>

#include "VrApi.h"
#include "VrApi_Helpers.h"

// android.graphics.SurfaceTexture bound to a GL_TEXTURE_EXTERNAL_OES texture, plus its Surface.
// Must be created, updated and destroyed on the GL thread.
struct SurfaceTextureJ {
    GLuint texture = 0;
    jobject surfaceTexture = nullptr;
    jobject surface = nullptr;
    float transform[16] = {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1};

    bool Create(JNIEnv *env, int width, int height);
    void Update(JNIEnv *env);  // latches the newest frame
    void Destroy(JNIEnv *env);
    bool Valid() const { return surfaceTexture != nullptr; }

private:
    jmethodID updateMethod_ = nullptr;
    jmethodID transformMethod_ = nullptr;
    jfloatArray transformArray_ = nullptr;
};

struct Mesh {
    GLuint vao = 0, vbo = 0, ibo = 0;
    GLsizei indexCount = 0;
};

struct EyeFramebuffer {
    int width = 0, height = 0;
    int length = 0, index = 0;
    ovrTextureSwapChain *swapChain = nullptr;
    GLuint *depthBuffers = nullptr;
    GLuint *framebuffers = nullptr;
};

// Panel placement, shared with pointer hit testing.
// About 70 x 47 degrees: most of the Gear VR field of view.
constexpr float kPanelDistance = 2.4f;
constexpr float kPanelWidth = 3.36f;
// The bottom 96 pixels hold the clock / battery pane below the window, so the height is the
// window's 2.1 m scaled by 1376 / 1280.
constexpr float kPanelHeight = 2.1f * 1376 / 1280;
constexpr int kPanelPixelsWide = 2048;
constexpr int kPanelPixelsHigh = 1376;
// Subtitle surface (must match VrMenu's subtitle drawing).
constexpr int kSubtitlePixelsWide = 2048;
constexpr int kSubtitlePixelsHigh = 320;
// Raised (hovered) elements are drawn into a strip below the visible panel area of the same
// surface, one slot per element, so their pixels always arrive in the same frame as the panel.
// Must match VrMenu.LIFT_SIZE / LIFT_SLOTS.
constexpr int kLiftPixels = 512;
constexpr int kLiftSlots = 2;  // one rising, one settling back
constexpr int kPanelSurfaceHigh = kPanelPixelsHigh + kLiftPixels;
constexpr float kLiftDepth = 0.06f;  // meters at full lift
constexpr float kLiftGrow = 0.06f;   // extra scale at full lift
ovrMatrix4f PanelModelMatrix(float yaw, float pitch);

// What to draw this frame.
struct Scene {
    const SurfaceTextureJ *video = nullptr;  // null hides the video
    float videoAspect = 16.0f / 9.0f;
    int mode = 0;
    float videoYaw = 0;
    float videoPitch = 0;  // user tilt offset, radians (positive raises the video)
    // Flat screen: width and distance in meters; curve 0 (flat) to 1 (centered on the viewer).
    float screenWidth = 4.0f;
    float screenDistance = 4.0f;
    float screenCurve = 0;
    float fisheyeFov = 180;  // fisheye lens field of view, degrees
    const SurfaceTextureJ *subtitles = nullptr;  // null hides subtitles
    const SurfaceTextureJ *panel = nullptr;  // null hides the panel
    float panelAppear = 1;                   // 0..1 fade in / out as the panel is shown or hidden
    struct Lift {
        bool active = false;
        float rect[4] = {0, 0, 0, 0};  // panel pixels: left, top, right, bottom (incl. padding)
        float amount = 0;              // 0..1
    } lifts[kLiftSlots];
    float panelYaw = 0;
    float panelPitch = 0;
    // While the overlay covers 180/360 video: dim it, and show both eyes the left-eye picture.
    // Stereo footage puts subjects at depths that disagree with the overlay's, so with both eyes
    // open the overlay would not line up; flattening the video removes the conflict.
    float videoBrightness = 1;
    bool videoMonoscopic = false;
    bool cursorVisible = false;
    ovrVector3f cursor = {0, 0, 0};
};



class Renderer {
public:
    bool Create(const ovrJava *java);
    void Destroy();
    ovrLayerProjection2 RenderFrame(const ovrTracking2 &tracking, const Scene &scene);

private:
    void DrawTextured(const Mesh &mesh, const ovrMatrix4f &mvp, const SurfaceTextureJ &texture, const float uvTransform[4],
                      float brightness);
    // Draws a panel-like texture as frosted glass over the blurred background (glassTextures_[0]).
    void DrawGlass(const Mesh &mesh, const ovrMatrix4f &mvp, const SurfaceTextureJ &texture, const float uvTransform[4],
                   float opacity, int viewportWidth, int viewportHeight);
    void DrawEnvironment(const ovrMatrix4f &viewProjection, float yaw, float brightness);
    void BlurGlass();

    EyeFramebuffer eyes_[2];
    GLuint texturedProgram_ = 0;
    GLint texMvp_ = -1, texMatrix_ = -1, texUvTransform_ = -1, texSampler_ = -1, texBrightness_ = -1;
    GLuint cursorProgram_ = 0;
    GLint cursorMvp_ = -1;
    GLuint environmentProgram_ = 0;
    GLint envMvp_ = -1, envBrightness_ = -1;
    GLuint blurProgram_ = 0;
    GLint blurStep_ = -1, blurSampler_ = -1;
    GLuint glassProgram_ = 0;
    GLint glassMvp_ = -1, glassMatrix_ = -1, glassUvTransform_ = -1, glassSampler_ = -1, glassBlur_ = -1,
          glassInvViewport_ = -1, glassOpacity_ = -1;
    // Small offscreen copies of what is behind the panel, blurred for the glass look (ping-pong).
    GLuint glassTextures_[2] = {0, 0};
    GLuint glassFramebuffers_[2] = {0, 0};
    Mesh quad_, sphere360_, sphere180_, fisheye_;
    float fisheyeFov_ = 180;  // what fisheye_ was built for
    // Curved flat screen, rebuilt when its shape changes.
    Mesh curvedScreen_;
    float curvedKey_[3] = {0, 0, 0};  // width, distance, curve it was built for
    bool borderClamp_ = false;
};
