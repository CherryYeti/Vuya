#include "renderer.h"

#include <EGL/egl.h>
#include <GLES2/gl2ext.h>

#include <cmath>
#include <cstring>
#include <vector>

#include "common.h"

namespace {

// Eye buffers slightly above the suggested size: video detail matters more than fill rate here.
constexpr float kEyeResolutionScale = 1.25f;
constexpr int kMultisamples = 4;

constexpr float kSphereRadius = 50.0f;
constexpr float kEnvironmentRadius = 60.0f;
constexpr int kGlassSize = 160;  // blur buffer edge in pixels; small = cheap and soft

const char *kTexturedVertexShader = R"(
uniform mat4 uMvp;
uniform mat4 uTexMatrix;
uniform vec4 uUvTransform;
attribute vec3 aPosition;
attribute vec2 aUv;
varying highp vec2 vUv;
void main() {
    gl_Position = uMvp * vec4(aPosition, 1.0);
    vec2 uv = aUv * uUvTransform.xy + uUvTransform.zw;
    vUv = (uTexMatrix * vec4(uv, 0.0, 1.0)).xy;
}
)";

const char *kTexturedFragmentShader = R"(
#extension GL_OES_EGL_image_external : require
precision highp float;
uniform samplerExternalOES uTexture;
uniform float uBrightness;
varying highp vec2 vUv;
void main() {
    vec4 color = texture2D(uTexture, vUv);
    gl_FragColor = vec4(color.rgb * uBrightness, color.a);
}
)";

// Backdrop when no 360° video covers everything: a soft dusk gradient with a glow straight ahead,
// so the glass windows have something to frost.
const char *kEnvironmentVertexShader = R"(
uniform mat4 uMvp;
attribute vec3 aPosition;
attribute vec2 aUv;
varying vec3 vDirection;
void main() {
    gl_Position = uMvp * vec4(aPosition, 1.0);
    vDirection = aPosition;
}
)";

const char *kEnvironmentFragmentShader = R"(
precision mediump float;
uniform float uBrightness;
varying vec3 vDirection;
void main() {
    vec3 d = normalize(vDirection);
    vec3 top = vec3(0.10, 0.13, 0.25);
    vec3 horizon = vec3(0.27, 0.22, 0.34);
    vec3 bottom = vec3(0.05, 0.05, 0.08);
    vec3 color = d.y > 0.0 ? mix(horizon, top, smoothstep(0.0, 0.7, d.y))
                           : mix(horizon, bottom, smoothstep(0.0, 0.35, -d.y));
    float glow = pow(max(0.0, -d.z), 6.0) * 0.18;
    color += vec3(0.9, 0.75, 1.0) * glow;
    gl_FragColor = vec4(color * uBrightness, 1.0);
}
)";

// Separable 9-tap Gaussian (5 bilinear samples).
const char *kBlurVertexShader = R"(
attribute vec3 aPosition;
attribute vec2 aUv;
varying vec2 vUv;
void main() {
    gl_Position = vec4(aPosition.xy, 0.0, 1.0);
    vUv = aUv;
}
)";

const char *kBlurFragmentShader = R"(
precision mediump float;
uniform sampler2D uTexture;
uniform vec2 uStep;
varying vec2 vUv;
void main() {
    vec4 c = texture2D(uTexture, vUv) * 0.227;
    c += (texture2D(uTexture, vUv + uStep * 1.385) + texture2D(uTexture, vUv - uStep * 1.385)) * 0.316;
    c += (texture2D(uTexture, vUv + uStep * 3.231) + texture2D(uTexture, vUv - uStep * 3.231)) * 0.070;
    gl_FragColor = c;
}
)";

// Panel content (premultiplied) over a frosted, slightly brightened view of what is behind it.
// Fully transparent panel pixels leave the scene untouched.
const char *kGlassFragmentShader = R"(
#extension GL_OES_EGL_image_external : require
precision highp float;
uniform samplerExternalOES uTexture;
uniform sampler2D uBlur;
uniform vec2 uInvViewport;
uniform float uOpacity;
varying highp vec2 vUv;
void main() {
    vec4 panel = texture2D(uTexture, vUv);
    float glass = smoothstep(0.0, 0.03, panel.a);
    vec3 behind = texture2D(uBlur, gl_FragCoord.xy * uInvViewport).rgb * 1.15 + 0.035;
    // Premultiplied output, so scaling everything by the opacity fades the glass out evenly.
    gl_FragColor = vec4(panel.rgb + behind * (1.0 - panel.a) * glass, glass) * uOpacity;
}
)";

const char *kCursorVertexShader = R"(
uniform mat4 uMvp;
attribute vec3 aPosition;
attribute vec2 aUv;
varying vec2 vUv;
void main() {
    gl_Position = uMvp * vec4(aPosition, 1.0);
    vUv = aUv;
}
)";

const char *kCursorFragmentShader = R"(
precision mediump float;
varying vec2 vUv;
void main() {
    float d = length(vUv - 0.5) * 2.0;
    if (d > 1.0) discard;
    gl_FragColor = d > 0.6 ? vec4(0.0, 0.0, 0.0, 1.0) : vec4(1.0);
}
)";

GLuint CompileShader(GLenum type, const char *source) {
    GLuint shader = glCreateShader(type);
    glShaderSource(shader, 1, &source, nullptr);
    glCompileShader(shader);
    GLint ok = 0;
    glGetShaderiv(shader, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        char log[1024];
        glGetShaderInfoLog(shader, sizeof(log), nullptr, log);
        LOGE("Shader compile failed: %s", log);
    }
    return shader;
}

GLuint LinkProgram(const char *vertex, const char *fragment) {
    GLuint program = glCreateProgram();
    GLuint vs = CompileShader(GL_VERTEX_SHADER, vertex);
    GLuint fs = CompileShader(GL_FRAGMENT_SHADER, fragment);
    glAttachShader(program, vs);
    glAttachShader(program, fs);
    glBindAttribLocation(program, 0, "aPosition");
    glBindAttribLocation(program, 1, "aUv");
    glLinkProgram(program);
    glDeleteShader(vs);
    glDeleteShader(fs);
    GLint ok = 0;
    glGetProgramiv(program, GL_LINK_STATUS, &ok);
    if (!ok) {
        char log[1024];
        glGetProgramInfoLog(program, sizeof(log), nullptr, log);
        LOGE("Program link failed: %s", log);
    }
    return program;
}

// Vertices are {x, y, z, u, v}; v = 0 is the bottom of the image.
Mesh CreateMesh(const std::vector<float> &vertices, const std::vector<uint16_t> &indices) {
    Mesh mesh;
    glGenVertexArrays(1, &mesh.vao);
    glBindVertexArray(mesh.vao);
    glGenBuffers(1, &mesh.vbo);
    glBindBuffer(GL_ARRAY_BUFFER, mesh.vbo);
    glBufferData(GL_ARRAY_BUFFER, vertices.size() * sizeof(float), vertices.data(), GL_STATIC_DRAW);
    glGenBuffers(1, &mesh.ibo);
    glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, mesh.ibo);
    glBufferData(GL_ELEMENT_ARRAY_BUFFER, indices.size() * sizeof(uint16_t), indices.data(), GL_STATIC_DRAW);
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(0, 3, GL_FLOAT, GL_FALSE, 5 * sizeof(float), nullptr);
    glEnableVertexAttribArray(1);
    glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 5 * sizeof(float), reinterpret_cast<void *>(3 * sizeof(float)));
    glBindVertexArray(0);
    mesh.indexCount = (GLsizei) indices.size();
    return mesh;
}

void DestroyMesh(Mesh &mesh) {
    glDeleteVertexArrays(1, &mesh.vao);
    glDeleteBuffers(1, &mesh.vbo);
    glDeleteBuffers(1, &mesh.ibo);
    mesh = Mesh();
}

Mesh CreateQuad() {
    return CreateMesh({-1, -1, 0, 0, 0, 1, -1, 0, 1, 0, 1, 1, 0, 1, 1, -1, 1, 0, 0, 1}, {0, 1, 2, 0, 2, 3});
}

// Unit sphere (or front hemisphere) seen from inside, equirectangular texture coordinates.
// The image center (u = 0.5) faces -Z.
Mesh CreateSphere(float longitudeSpan, int slices, int stacks) {
    std::vector<float> vertices;
    std::vector<uint16_t> indices;
    for (int y = 0; y <= stacks; y++) {
        const float v = (float) y / stacks;
        const float lat = (v - 0.5f) * (float) M_PI;
        for (int x = 0; x <= slices; x++) {
            const float u = (float) x / slices;
            const float lon = (u - 0.5f) * longitudeSpan;
            vertices.insert(vertices.end(), {sinf(lon) * cosf(lat), sinf(lat), -cosf(lon) * cosf(lat), u, v});
        }
    }
    for (int y = 0; y < stacks; y++) {
        for (int x = 0; x < slices; x++) {
            const uint16_t a = (uint16_t) (y * (slices + 1) + x);
            const uint16_t b = (uint16_t) (a + slices + 1);
            indices.insert(indices.end(), {a, b, (uint16_t) (a + 1), (uint16_t) (a + 1), b, (uint16_t) (b + 1)});
        }
    }
    return CreateMesh(vertices, indices);
}

// Equidistant fisheye footage: the image is a circle whose radius grows linearly with the angle
// from straight ahead, its edge at half the lens's field of view (90° for 180° lenses, more for
// the 190°-220° lenses many VR cameras use).
Mesh CreateFisheye(float fieldOfViewDegrees, int rings, int segments) {
    std::vector<float> vertices;
    std::vector<uint16_t> indices;
    for (int r = 0; r <= rings; r++) {
        const float fraction = (float) r / rings;  // 0 at the center, 1 at the edge of the circle
        const float theta = fraction * fieldOfViewDegrees / 2 * (float) M_PI / 180;
        for (int s = 0; s <= segments; s++) {
            const float phi = 2.0f * (float) M_PI * s / segments;
            vertices.insert(vertices.end(), {sinf(theta) * cosf(phi), sinf(theta) * sinf(phi), -cosf(theta),
                                             0.5f + 0.5f * fraction * cosf(phi), 0.5f + 0.5f * fraction * sinf(phi)});
        }
    }
    for (int r = 0; r < rings; r++) {
        for (int s = 0; s < segments; s++) {
            const uint16_t a = (uint16_t) (r * (segments + 1) + s);
            const uint16_t b = (uint16_t) (a + segments + 1);
            indices.insert(indices.end(), {a, b, (uint16_t) (a + 1), (uint16_t) (a + 1), b, (uint16_t) (b + 1)});
        }
    }
    return CreateMesh(vertices, indices);
}

// A cylinder segment for a curved flat screen, in meters around the viewer: `width` of arc length,
// its middle `distance` ahead on -Z, curving toward the viewer with radius distance / curve. Spans
// y -1..1 (scaled to the screen height by the model matrix).
Mesh CreateCurvedScreen(float width, float distance, float curve) {
    constexpr int kColumns = 64;
    const float radius = distance / curve;
    std::vector<float> vertices;
    std::vector<uint16_t> indices;
    for (int x = 0; x <= kColumns; x++) {
        const float u = (float) x / kColumns;
        const float angle = (u - 0.5f) * width / radius;
        const float px = radius * sinf(angle), pz = -distance + radius * (1 - cosf(angle));
        vertices.insert(vertices.end(), {px, -1, pz, u, 0, px, 1, pz, u, 1});
    }
    for (int x = 0; x < kColumns; x++) {
        const uint16_t a = (uint16_t) (x * 2);
        indices.insert(indices.end(), {a, (uint16_t) (a + 2), (uint16_t) (a + 3), a, (uint16_t) (a + 3), (uint16_t) (a + 1)});
    }
    return CreateMesh(vertices, indices);
}

bool CreateEyeFramebuffer(EyeFramebuffer &fb, int width, int height, bool borderClamp) {
    auto renderbufferStorageMultisample = reinterpret_cast<PFNGLRENDERBUFFERSTORAGEMULTISAMPLEEXTPROC>(
        eglGetProcAddress("glRenderbufferStorageMultisampleEXT"));
    auto framebufferTexture2DMultisample = reinterpret_cast<PFNGLFRAMEBUFFERTEXTURE2DMULTISAMPLEEXTPROC>(
        eglGetProcAddress("glFramebufferTexture2DMultisampleEXT"));
    const bool msaa = renderbufferStorageMultisample && framebufferTexture2DMultisample;

    fb.width = width;
    fb.height = height;
    fb.swapChain = vrapi_CreateTextureSwapChain3(VRAPI_TEXTURE_TYPE_2D, GL_RGBA8, width, height, 1, 3);
    fb.length = vrapi_GetTextureSwapChainLength(fb.swapChain);
    fb.depthBuffers = new GLuint[fb.length];
    fb.framebuffers = new GLuint[fb.length];
    for (int i = 0; i < fb.length; i++) {
        const GLuint color = vrapi_GetTextureSwapChainHandle(fb.swapChain, i);
        glBindTexture(GL_TEXTURE_2D, color);
        if (borderClamp) {
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_BORDER_EXT);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_BORDER_EXT);
            const GLfloat border[] = {0, 0, 0, 0};
            glTexParameterfv(GL_TEXTURE_2D, GL_TEXTURE_BORDER_COLOR_EXT, border);
        } else {
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        }
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glBindTexture(GL_TEXTURE_2D, 0);

        glGenRenderbuffers(1, &fb.depthBuffers[i]);
        glBindRenderbuffer(GL_RENDERBUFFER, fb.depthBuffers[i]);
        if (msaa) {
            renderbufferStorageMultisample(GL_RENDERBUFFER, kMultisamples, GL_DEPTH_COMPONENT24, width, height);
        } else {
            glRenderbufferStorage(GL_RENDERBUFFER, GL_DEPTH_COMPONENT24, width, height);
        }
        glBindRenderbuffer(GL_RENDERBUFFER, 0);

        glGenFramebuffers(1, &fb.framebuffers[i]);
        glBindFramebuffer(GL_FRAMEBUFFER, fb.framebuffers[i]);
        if (msaa) {
            framebufferTexture2DMultisample(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, color, 0, kMultisamples);
        } else {
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, color, 0);
        }
        glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_RENDERBUFFER, fb.depthBuffers[i]);
        const GLenum status = glCheckFramebufferStatus(GL_FRAMEBUFFER);
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        if (status != GL_FRAMEBUFFER_COMPLETE) {
            LOGE("Incomplete eye framebuffer: 0x%x", status);
            return false;
        }
    }
    return true;
}

void DestroyEyeFramebuffer(EyeFramebuffer &fb) {
    if (!fb.swapChain) return;
    glDeleteFramebuffers(fb.length, fb.framebuffers);
    glDeleteRenderbuffers(fb.length, fb.depthBuffers);
    vrapi_DestroyTextureSwapChain(fb.swapChain);
    delete[] fb.depthBuffers;
    delete[] fb.framebuffers;
    fb = EyeFramebuffer();
}

ovrMatrix4f Mul(const ovrMatrix4f &a, const ovrMatrix4f &b) { return ovrMatrix4f_Multiply(&a, &b); }

// Model matrix for a quad of the given size, `distance` meters ahead along `yaw` / `pitch`,
// facing the viewer.
ovrMatrix4f BillboardMatrix(float yaw, float pitch, float distance, float width, float height) {
    const ovrMatrix4f translation = ovrMatrix4f_CreateTranslation(-sinf(yaw) * cosf(pitch) * distance,
                                                                  sinf(pitch) * distance,
                                                                  -cosf(yaw) * cosf(pitch) * distance);
    const ovrMatrix4f rotation = Mul(ovrMatrix4f_CreateRotation(0, yaw, 0), ovrMatrix4f_CreateRotation(pitch, 0, 0));
    const ovrMatrix4f scale = ovrMatrix4f_CreateScale(width / 2, height / 2, 1);
    return Mul(translation, Mul(rotation, scale));
}

// Per-eye texture sub-rectangle (scale.xy, offset.zw) for a stereo layout. Left eye is left / top.
void EyeUvTransform(int stereo, int eye, float out[4]) {
    out[0] = 1, out[1] = 1, out[2] = 0, out[3] = 0;
    if (stereo == STEREO_SBS) {
        out[0] = 0.5f;
        out[2] = eye == 0 ? 0.0f : 0.5f;
    } else if (stereo == STEREO_TB) {
        out[1] = 0.5f;
        out[3] = eye == 0 ? 0.5f : 0.0f;
    }
}

// Aspect of one eye's picture, recognising half-width / half-height packed stereo.
float EyeAspect(float frameAspect, int stereo) {
    if (stereo == STEREO_SBS) {
        const float aspect = frameAspect / 2;
        return aspect < 1.2f ? frameAspect : aspect;
    }
    if (stereo == STEREO_TB) {
        const float aspect = frameAspect * 2;
        return aspect > 2.5f ? frameAspect : aspect;
    }
    return frameAspect;
}

}  // namespace

ovrMatrix4f PanelModelMatrix(float yaw, float pitch) {
    return BillboardMatrix(yaw, pitch, kPanelDistance, kPanelWidth, kPanelHeight);
}

// ---------------------------------------------------------------------------------------------
// SurfaceTextureJ

bool SurfaceTextureJ::Create(JNIEnv *env, int width, int height) {
    glGenTextures(1, &texture);
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, texture);
    glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);

    jclass stClass = env->FindClass("android/graphics/SurfaceTexture");
    jobject st = env->NewObject(stClass, env->GetMethodID(stClass, "<init>", "(I)V"), (jint) texture);
    if (CheckJavaException(env, "new SurfaceTexture")) return false;
    if (width > 0 && height > 0) {
        env->CallVoidMethod(st, env->GetMethodID(stClass, "setDefaultBufferSize", "(II)V"), width, height);
    }
    updateMethod_ = env->GetMethodID(stClass, "updateTexImage", "()V");
    transformMethod_ = env->GetMethodID(stClass, "getTransformMatrix", "([F)V");

    jclass surfaceClass = env->FindClass("android/view/Surface");
    jobject surf = env->NewObject(surfaceClass,
                                  env->GetMethodID(surfaceClass, "<init>", "(Landroid/graphics/SurfaceTexture;)V"), st);
    jfloatArray array = env->NewFloatArray(16);

    surfaceTexture = env->NewGlobalRef(st);
    surface = env->NewGlobalRef(surf);
    transformArray_ = static_cast<jfloatArray>(env->NewGlobalRef(array));
    env->DeleteLocalRef(st);
    env->DeleteLocalRef(surf);
    env->DeleteLocalRef(array);
    env->DeleteLocalRef(stClass);
    env->DeleteLocalRef(surfaceClass);
    return true;
}

void SurfaceTextureJ::Update(JNIEnv *env) {
    if (!surfaceTexture) return;
    env->CallVoidMethod(surfaceTexture, updateMethod_);
    if (CheckJavaException(env, "updateTexImage")) return;
    env->CallVoidMethod(surfaceTexture, transformMethod_, transformArray_);
    env->GetFloatArrayRegion(transformArray_, 0, 16, transform);
}

void SurfaceTextureJ::Destroy(JNIEnv *env) {
    if (!surfaceTexture) return;
    jclass surfaceClass = env->GetObjectClass(surface);
    env->CallVoidMethod(surface, env->GetMethodID(surfaceClass, "release", "()V"));
    jclass stClass = env->GetObjectClass(surfaceTexture);
    env->CallVoidMethod(surfaceTexture, env->GetMethodID(stClass, "release", "()V"));
    CheckJavaException(env, "SurfaceTexture.release");
    env->DeleteLocalRef(surfaceClass);
    env->DeleteLocalRef(stClass);
    env->DeleteGlobalRef(surface);
    env->DeleteGlobalRef(surfaceTexture);
    env->DeleteGlobalRef(transformArray_);
    glDeleteTextures(1, &texture);
    *this = SurfaceTextureJ();
}

// ---------------------------------------------------------------------------------------------
// Renderer

bool Renderer::Create(const ovrJava *java) {
    const char *extensions = reinterpret_cast<const char *>(glGetString(GL_EXTENSIONS));
    borderClamp_ = extensions && (strstr(extensions, "GL_EXT_texture_border_clamp") ||
                                  strstr(extensions, "GL_OES_texture_border_clamp"));
    const int width = (int) (vrapi_GetSystemPropertyInt(java, VRAPI_SYS_PROP_SUGGESTED_EYE_TEXTURE_WIDTH) * kEyeResolutionScale);
    const int height = (int) (vrapi_GetSystemPropertyInt(java, VRAPI_SYS_PROP_SUGGESTED_EYE_TEXTURE_HEIGHT) * kEyeResolutionScale);
    for (EyeFramebuffer &eye : eyes_) {
        if (!CreateEyeFramebuffer(eye, width, height, borderClamp_)) return false;
    }

    texturedProgram_ = LinkProgram(kTexturedVertexShader, kTexturedFragmentShader);
    texMvp_ = glGetUniformLocation(texturedProgram_, "uMvp");
    texMatrix_ = glGetUniformLocation(texturedProgram_, "uTexMatrix");
    texUvTransform_ = glGetUniformLocation(texturedProgram_, "uUvTransform");
    texSampler_ = glGetUniformLocation(texturedProgram_, "uTexture");
    texBrightness_ = glGetUniformLocation(texturedProgram_, "uBrightness");
    cursorProgram_ = LinkProgram(kCursorVertexShader, kCursorFragmentShader);
    cursorMvp_ = glGetUniformLocation(cursorProgram_, "uMvp");
    environmentProgram_ = LinkProgram(kEnvironmentVertexShader, kEnvironmentFragmentShader);
    envMvp_ = glGetUniformLocation(environmentProgram_, "uMvp");
    envBrightness_ = glGetUniformLocation(environmentProgram_, "uBrightness");
    blurProgram_ = LinkProgram(kBlurVertexShader, kBlurFragmentShader);
    blurStep_ = glGetUniformLocation(blurProgram_, "uStep");
    blurSampler_ = glGetUniformLocation(blurProgram_, "uTexture");
    glassProgram_ = LinkProgram(kTexturedVertexShader, kGlassFragmentShader);
    glassMvp_ = glGetUniformLocation(glassProgram_, "uMvp");
    glassMatrix_ = glGetUniformLocation(glassProgram_, "uTexMatrix");
    glassUvTransform_ = glGetUniformLocation(glassProgram_, "uUvTransform");
    glassSampler_ = glGetUniformLocation(glassProgram_, "uTexture");
    glassBlur_ = glGetUniformLocation(glassProgram_, "uBlur");
    glassInvViewport_ = glGetUniformLocation(glassProgram_, "uInvViewport");
    glassOpacity_ = glGetUniformLocation(glassProgram_, "uOpacity");

    glGenTextures(2, glassTextures_);
    glGenFramebuffers(2, glassFramebuffers_);
    for (int i = 0; i < 2; i++) {
        glBindTexture(GL_TEXTURE_2D, glassTextures_[i]);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, kGlassSize, kGlassSize, 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        glBindFramebuffer(GL_FRAMEBUFFER, glassFramebuffers_[i]);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, glassTextures_[i], 0);
    }
    glBindTexture(GL_TEXTURE_2D, 0);
    glBindFramebuffer(GL_FRAMEBUFFER, 0);

    quad_ = CreateQuad();
    sphere360_ = CreateSphere(2.0f * (float) M_PI, 128, 64);
    sphere180_ = CreateSphere((float) M_PI, 64, 64);
    fisheye_ = CreateFisheye(fisheyeFov_, 48, 96);
    return true;
}

void Renderer::Destroy() {
    for (EyeFramebuffer &eye : eyes_) DestroyEyeFramebuffer(eye);
    glDeleteProgram(texturedProgram_);
    glDeleteProgram(cursorProgram_);
    glDeleteProgram(environmentProgram_);
    glDeleteProgram(blurProgram_);
    glDeleteProgram(glassProgram_);
    glDeleteFramebuffers(2, glassFramebuffers_);
    glDeleteTextures(2, glassTextures_);
    DestroyMesh(quad_);
    DestroyMesh(sphere360_);
    DestroyMesh(sphere180_);
    DestroyMesh(fisheye_);
    if (curvedScreen_.vao) DestroyMesh(curvedScreen_);
}

void Renderer::DrawTextured(const Mesh &mesh, const ovrMatrix4f &mvp, const SurfaceTextureJ &texture,
                            const float uvTransform[4], float brightness) {
    glUseProgram(texturedProgram_);
    glUniformMatrix4fv(texMvp_, 1, GL_TRUE, &mvp.M[0][0]);
    glUniformMatrix4fv(texMatrix_, 1, GL_FALSE, texture.transform);  // column-major from Java
    glUniform4fv(texUvTransform_, 1, uvTransform);
    glUniform1i(texSampler_, 0);
    glUniform1f(texBrightness_, brightness);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, texture.texture);
    glBindVertexArray(mesh.vao);
    glDrawElements(GL_TRIANGLES, mesh.indexCount, GL_UNSIGNED_SHORT, nullptr);
    glBindVertexArray(0);
}

void Renderer::DrawGlass(const Mesh &mesh, const ovrMatrix4f &mvp, const SurfaceTextureJ &texture,
                         const float uvTransform[4], float opacity, int viewportWidth, int viewportHeight) {
    glUseProgram(glassProgram_);
    glUniformMatrix4fv(glassMvp_, 1, GL_TRUE, &mvp.M[0][0]);
    glUniformMatrix4fv(glassMatrix_, 1, GL_FALSE, texture.transform);
    glUniform4fv(glassUvTransform_, 1, uvTransform);
    glUniform1i(glassSampler_, 0);
    glUniform1i(glassBlur_, 1);
    glUniform2f(glassInvViewport_, 1.0f / viewportWidth, 1.0f / viewportHeight);
    glUniform1f(glassOpacity_, opacity);
    glActiveTexture(GL_TEXTURE1);
    glBindTexture(GL_TEXTURE_2D, glassTextures_[0]);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, texture.texture);
    glBindVertexArray(mesh.vao);
    glDrawElements(GL_TRIANGLES, mesh.indexCount, GL_UNSIGNED_SHORT, nullptr);
    glBindVertexArray(0);
}

void Renderer::DrawEnvironment(const ovrMatrix4f &viewProjection, float yaw, float brightness) {
    const ovrMatrix4f model = Mul(ovrMatrix4f_CreateRotation(0, yaw, 0),
                                  ovrMatrix4f_CreateScale(kEnvironmentRadius, kEnvironmentRadius, kEnvironmentRadius));
    const ovrMatrix4f mvp = Mul(viewProjection, model);
    glUseProgram(environmentProgram_);
    glUniformMatrix4fv(envMvp_, 1, GL_TRUE, &mvp.M[0][0]);
    glUniform1f(envBrightness_, brightness);
    glBindVertexArray(sphere360_.vao);
    glDrawElements(GL_TRIANGLES, sphere360_.indexCount, GL_UNSIGNED_SHORT, nullptr);
    glBindVertexArray(0);
}

// Blurs glassTextures_[0] in place (two horizontal + vertical rounds through glassTextures_[1]).
void Renderer::BlurGlass() {
    glUseProgram(blurProgram_);
    glUniform1i(blurSampler_, 0);
    glActiveTexture(GL_TEXTURE0);
    glBindVertexArray(quad_.vao);
    for (int round = 0; round < 2; round++) {
        for (int pass = 0; pass < 2; pass++) {
            glBindFramebuffer(GL_FRAMEBUFFER, glassFramebuffers_[1 - pass]);
            glBindTexture(GL_TEXTURE_2D, glassTextures_[pass]);
            glUniform2f(blurStep_, pass == 0 ? 1.0f / kGlassSize : 0, pass == 0 ? 0 : 1.0f / kGlassSize);
            glDrawElements(GL_TRIANGLES, quad_.indexCount, GL_UNSIGNED_SHORT, nullptr);
        }
    }
    glBindVertexArray(0);
    glBindTexture(GL_TEXTURE_2D, 0);
}

ovrLayerProjection2 Renderer::RenderFrame(const ovrTracking2 &tracking, const Scene &scene) {
    ovrLayerProjection2 layer = vrapi_DefaultLayerProjection2();
    layer.HeadPose = tracking.HeadPose;
    // Video and panel pixels are already sRGB encoded.
    layer.Header.Flags |= VRAPI_FRAME_LAYER_FLAG_CHROMATIC_ABERRATION_CORRECTION |
                          VRAPI_FRAME_LAYER_FLAG_INHIBIT_SRGB_FRAMEBUFFER;

    const int projection = ModeProjection(scene.mode);
    const int stereo = ModeStereo(scene.mode);
    const float subtitleRatio = (float) kSubtitlePixelsHigh / kSubtitlePixelsWide;
    ovrMatrix4f videoModel;
    ovrMatrix4f subtitleModel;
    const Mesh *videoMesh = &quad_;
    // The video's frame: centered where the user looked when it started, tilted by the user's offset.
    const ovrMatrix4f videoFrame = Mul(ovrMatrix4f_CreateRotation(0, scene.videoYaw, 0),
                                       ovrMatrix4f_CreateRotation(scene.videoPitch, 0, 0));
    if (projection == PROJ_FLAT) {
        const float aspect = EyeAspect(scene.videoAspect, stereo);
        const float screenWidth = scene.screenWidth, distance = scene.screenDistance;
        const float screenHeight = screenWidth / aspect;
        // Subtitles along the bottom of the screen, just in front of it (in front of its curved
        // edges too).
        const float width = screenWidth * 0.9f, height = width * subtitleRatio;
        float subtitleDistance = distance - 0.05f;
        if (scene.screenCurve > 0) {
            const float radius = distance / scene.screenCurve;
            subtitleDistance -= radius * (1 - cosf(width / 2 / radius));
            const float key[3] = {screenWidth, distance, scene.screenCurve};
            if (!curvedScreen_.vao || memcmp(key, curvedKey_, sizeof(key)) != 0) {
                if (curvedScreen_.vao) DestroyMesh(curvedScreen_);
                curvedScreen_ = CreateCurvedScreen(screenWidth, distance, scene.screenCurve);
                memcpy(curvedKey_, key, sizeof(key));
            }
            videoMesh = &curvedScreen_;
            videoModel = Mul(videoFrame, ovrMatrix4f_CreateScale(1, screenHeight / 2, 1));
        } else {
            videoModel = Mul(videoFrame, Mul(ovrMatrix4f_CreateTranslation(0, 0, -distance),
                                             ovrMatrix4f_CreateScale(screenWidth / 2, screenHeight / 2, 1)));
        }
        subtitleModel = Mul(videoFrame, Mul(ovrMatrix4f_CreateTranslation(0, -screenHeight / 2 + height / 2 + 0.05f,
                                                                          -subtitleDistance),
                                            ovrMatrix4f_CreateScale(width / 2, height / 2, 1)));
    } else {
        // Subtitles a little below the video's forward direction.
        subtitleModel = BillboardMatrix(scene.videoYaw, scene.videoPitch - 0.22f, kPanelDistance, 1.9f, 1.9f * subtitleRatio);
        if (projection == PROJ_FISHEYE && scene.fisheyeFov != fisheyeFov_) {
            DestroyMesh(fisheye_);
            fisheyeFov_ = scene.fisheyeFov;
            fisheye_ = CreateFisheye(fisheyeFov_, 48, 96);
        }
        videoMesh = projection == PROJ_360 ? &sphere360_ : projection == PROJ_180 ? &sphere180_ : &fisheye_;
        videoModel = Mul(videoFrame, ovrMatrix4f_CreateScale(kSphereRadius, kSphereRadius, kSphereRadius));
    }

    for (int eye = 0; eye < VRAPI_FRAME_LAYER_EYE_MAX; eye++) {
        EyeFramebuffer &fb = eyes_[eye];
        layer.Textures[eye].ColorSwapChain = fb.swapChain;
        layer.Textures[eye].SwapChainIndex = fb.index;
        layer.Textures[eye].TexCoordsFromTanAngles = ovrMatrix4f_TanAngleMatrixFromProjection(&tracking.Eye[eye].ProjectionMatrix);

        // Rotation-only view: drop the head (neck) model translation so near objects like the panel
        // do not swim against the video, which has no parallax. Eye separation stays.
        const ovrVector3f head = tracking.HeadPose.Pose.Position;
        const ovrMatrix4f view = Mul(tracking.Eye[eye].ViewMatrix, ovrMatrix4f_CreateTranslation(head.x, head.y, head.z));
        const ovrMatrix4f viewProjection = Mul(tracking.Eye[eye].ProjectionMatrix, view);

        // Environment (unless 360° video hides it, dimmed around a video) and video.
        const bool environmentVisible = !(scene.video && projection == PROJ_360);
        auto drawBackground = [&]() {
            if (environmentVisible) DrawEnvironment(viewProjection, scene.videoYaw, scene.video ? 0.45f : 1.0f);
            if (scene.video) {
                float uv[4];
                EyeUvTransform(stereo, scene.videoMonoscopic ? 0 : eye, uv);
                DrawTextured(*videoMesh, Mul(viewProjection, videoModel), *scene.video, uv, scene.videoBrightness);
            }
        };

        glEnable(GL_SCISSOR_TEST);
        glDisable(GL_DEPTH_TEST);
        glDisable(GL_CULL_FACE);
        glClearColor(0.02f, 0.02f, 0.03f, 1.0f);
        if (scene.panel) {
            // Low-resolution copy of the background for the panel's frosted glass, rendered before
            // the eye buffer so the tiled GPU never has to reload it.
            glBindFramebuffer(GL_FRAMEBUFFER, glassFramebuffers_[0]);
            glViewport(0, 0, kGlassSize, kGlassSize);
            glScissor(0, 0, kGlassSize, kGlassSize);
            glClear(GL_COLOR_BUFFER_BIT);
            drawBackground();
            BlurGlass();
        }

        glBindFramebuffer(GL_FRAMEBUFFER, fb.framebuffers[fb.index]);
        glViewport(0, 0, fb.width, fb.height);
        glScissor(0, 0, fb.width, fb.height);
        glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);
        drawBackground();
        const float fullUv[4] = {1, 1, 0, 0};
        if (scene.subtitles && scene.video) {
            glEnable(GL_BLEND);
            glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
            DrawTextured(quad_, Mul(viewProjection, subtitleModel), *scene.subtitles, fullUv, 1);
            glDisable(GL_BLEND);
        }
        if (scene.panel) {
            glEnable(GL_BLEND);
            glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA);  // Canvas output is premultiplied
            // Fade: the panel grows from slightly smaller while fading in, and the reverse out.
            const float appear = 1 - (1 - scene.panelAppear) * (1 - scene.panelAppear);  // ease out
            const float scale = 0.94f + 0.06f * appear;
            const ovrMatrix4f panelModel = Mul(PanelModelMatrix(scene.panelYaw, scene.panelPitch),
                                               ovrMatrix4f_CreateScale(scale, scale, 1));
            // The panel surface is taller than the panel: show only its top kPanelPixelsHigh rows
            // (texture v runs bottom-up, so they are the upper part).
            const float stripV = (float) kLiftPixels / kPanelSurfaceHigh;
            const float panelUv[4] = {1, 1 - stripV, 0, stripV};
            DrawGlass(quad_, Mul(viewProjection, panelModel), *scene.panel, panelUv, appear, fb.width, fb.height);
            for (int slot = 0; slot < kLiftSlots; slot++) {
                const Scene::Lift &lift = scene.lifts[slot];
                // Drawn for as long as the menu keeps the slot, even at ~0 height: it then covers its
                // own shadow exactly, so the element never vanishes for a frame.
                if (!lift.active) continue;
                // A hovered element, raised toward the viewer and slightly enlarged. Panel local
                // units span -1..1 across the panel; local +z faces the viewer.
                const float *r = lift.rect;
                const float cx = (r[0] + r[2]) / kPanelPixelsWide - 1;
                const float cy = 1 - (r[1] + r[3]) / kPanelPixelsHigh;
                const float grow = 1 + kLiftGrow * lift.amount;
                const float hx = (r[2] - r[0]) / kPanelPixelsWide * grow;
                const float hy = (r[3] - r[1]) / kPanelPixelsHigh * grow;
                const ovrMatrix4f liftModel = Mul(panelModel, Mul(ovrMatrix4f_CreateTranslation(cx, cy, kLiftDepth * lift.amount),
                                                                  ovrMatrix4f_CreateScale(hx, hy, 1)));
                // Its pixels sit at the top-left of its slot in the strip under the panel area.
                const float width = r[2] - r[0], height = r[3] - r[1];
                const float liftUv[4] = {width / kPanelPixelsWide, height / kPanelSurfaceHigh,
                                         (float) (slot * kLiftPixels) / kPanelPixelsWide,
                                         (kLiftPixels - height) / kPanelSurfaceHigh};
                DrawGlass(quad_, Mul(viewProjection, liftModel), *scene.panel, liftUv, appear, fb.width, fb.height);
            }
            glDisable(GL_BLEND);
        }
        if (scene.cursorVisible) {
            const float cursorSize = 0.018f;
            const ovrMatrix4f model = Mul(ovrMatrix4f_CreateTranslation(scene.cursor.x, scene.cursor.y, scene.cursor.z),
                                          Mul(Mul(ovrMatrix4f_CreateRotation(0, scene.panelYaw, 0),
                                                  ovrMatrix4f_CreateRotation(scene.panelPitch, 0, 0)),
                                              ovrMatrix4f_CreateScale(cursorSize, cursorSize, 1)));
            const ovrMatrix4f mvp = Mul(viewProjection, model);
            glUseProgram(cursorProgram_);
            glUniformMatrix4fv(cursorMvp_, 1, GL_TRUE, &mvp.M[0][0]);
            glBindVertexArray(quad_.vao);
            glDrawElements(GL_TRIANGLES, quad_.indexCount, GL_UNSIGNED_SHORT, nullptr);
            glBindVertexArray(0);
        }
        glUseProgram(0);

        if (!borderClamp_) {
            // Clear edge texels so the time warp does not smear them.
            glClearColor(0, 0, 0, 1);
            glScissor(0, 0, fb.width, 1);
            glClear(GL_COLOR_BUFFER_BIT);
            glScissor(0, fb.height - 1, fb.width, 1);
            glClear(GL_COLOR_BUFFER_BIT);
            glScissor(0, 0, 1, fb.height);
            glClear(GL_COLOR_BUFFER_BIT);
            glScissor(fb.width - 1, 0, 1, fb.height);
            glClear(GL_COLOR_BUFFER_BIT);
        }
        const GLenum discard[] = {GL_DEPTH_ATTACHMENT};
        glInvalidateFramebuffer(GL_FRAMEBUFFER, 1, discard);
        glFlush();
        fb.index = (fb.index + 1) % fb.length;
    }
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    return layer;
}
