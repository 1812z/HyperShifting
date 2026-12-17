#include "genie_renderer.h"
#include "open_diagnostics.h"

#include "genie_capture_quality.h"
#include "opening_render_match.h"
#include "overlay_buffer_fence.h"
#include "overlay_buffer_pool.h"

#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>
#include <android/data_space.h>
#include <android/hardware_buffer.h>
#include <android/log.h>
#include <android/rect.h>
#include <android/surface_control.h>
#include <jni.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstddef>
#include <cstring>
#include <dlfcn.h>
#include <memory>
#include <mutex>
#include <poll.h>
#include <utility>
#include <thread>
#include <unistd.h>

#include "lsposed_hook_backend.h"

namespace island {
namespace {

constexpr char kLogTag[] = "IslandAnim";
constexpr char kUiLibrary[] = "libhyper_os_ui_public.so";
constexpr char kAidlLibrary[] = "libhyper_os_aidl.dylib.so";
constexpr char kNativeTxMutPattern[] =
        "_RNvMs1_NtNtNtNtNtCs*_13hyper_os_aidl3src3ext7android4view19surface_control_ext"
        "NtNtNtNtNtBd_7android4view14SurfaceControl11Transaction11Transaction"
        "30native_surface_transaction_mut";
constexpr size_t kNativeTxMutSize = 0x1c;
constexpr uint32_t kNativeTxMutLoadInstr = 0xf9400000u;  // ldr x0, [x0]
constexpr uint32_t kOverlayFlags = 0x40004u;             // eFXSurfaceBufferState | eHidden
constexpr int32_t kRgba8888Format = 1;
constexpr float kCaptureScale = 0.75f;
constexpr int kLegacySlotCount = 3;
constexpr int kSlotCount = kMaxOpeningOverlaySlots;
constexpr auto kRenderTimeout = std::chrono::milliseconds(4);
constexpr auto kIdleReleaseDelay = std::chrono::milliseconds(2000);
constexpr auto kTransitionHostMaxAge = std::chrono::milliseconds(4000);

struct SpOut {
    void* ptr{};
    // Non-trivial destructor forces AArch64 ABI indirect return via x8, matching android::sp<T>.
    ~SpOut() {}
};

struct String8 {
    const char* string{};
};

struct BinderStatus {
    int32_t exception{};
    int32_t error{};
    String8 message{};
    uint64_t reserved{};
    // Non-trivial destructor forces AArch64 ABI indirect return via x8, matching binder::Status.
    ~BinderStatus() {}
};

struct alignas(8) LayerCaptureArgsRaw {
    uint8_t data[0xd8]{};
};

struct alignas(8) ScreenCaptureResultsRaw {
    uint8_t data[0x60]{};
};

struct MainSurfaceResult {
    int32_t tag{};
    int32_t error{};
    void* surface{};
};

struct BuildResult {
    uint8_t tag{};
    uint8_t pad[7]{};
    union {
        void* surface{};
        uint8_t error[32];
    };
};

struct DirtyRect {
    int x{}, y{}, w{}, h{};
};

bool fenceSignaled(int fd) {
    pollfd pfd{fd, POLLIN, 0};
    return poll(&pfd, 1, 0) == 1 && (pfd.revents & POLLIN) != 0 &&
           (pfd.revents & (POLLERR | POLLNVAL)) == 0;
}

struct BufferAccess {
    BufferAccess(AHardwareBuffer* b, void (*acquire)(AHardwareBuffer*),
                 void (*release)(AHardwareBuffer*)) : buffer(b), releaseBuffer(release) {
        acquire(buffer);
    }
    ~BufferAccess() {
        fence.dispose([](int fd) { close(fd); });
        releaseBuffer(buffer);
    }
    AHardwareBuffer* const buffer;
    void (*const releaseBuffer)(AHardwareBuffer*);
    OverlayBufferFence fence;
};

struct BufferLease {
    explicit BufferLease(const std::shared_ptr<BufferAccess>& buffer) : access(buffer) {}
    ~BufferLease() { if (access) access->fence.release(); }
    static void released(void* context, int fd) {
        std::unique_ptr<BufferLease> self(static_cast<BufferLease*>(context));
        self->access->fence.release(fd);
        self->access.reset();
    }
    std::shared_ptr<BufferAccess> access;
};

struct SlotBuffer {
    std::shared_ptr<BufferAccess> access;
    AHardwareBuffer* ahb{};
    EGLImageKHR image{EGL_NO_IMAGE_KHR};
    GLuint tex{};
    GLuint fbo{};
    DirtyRect dirty{};
    bool needsFullClear{true};
};

struct GuiCaptureApi {
    using GetComposerFn = SpOut (*)();
    using GetHandleFn = SpOut (*)(const void*);
    using CaptureLayersSyncFn = BinderStatus (*)(void*, const void*, void*);
    using DecStrongFn = void (*)(void*, const void*);
    using DestroyString8Fn = void (*)(String8*);
    using ToAhbFn = AHardwareBuffer* (*)(void*);
    using FenceDupFn = int (*)(void*);

    GetComposerFn getComposer{};
    GetHandleFn getHandle{};
    CaptureLayersSyncFn captureLayersSync{};
    DecStrongFn decStrong{};
    DestroyString8Fn destroyString8{};
    ToAhbFn toAhb{};
    FenceDupFn fenceDup{};
    const void* layerArgsVtbl{};
    const void* captureArgsVtbl{};
    const void* rectVtbl{};
    const void* resultsVtbl{};
};

struct DisplayOverlayApi {
    using BuilderDefaultFn = void* (*)();
    using BuilderDestructFn = void (*)(void*);
    using BuilderSetParentFn = void (*)(void*, const void*);
    using BuilderSetFlagsFn = void (*)(void*, uint32_t);
    using BuilderSetFormatFn = void (*)(void*, int32_t);
    using BuilderSetHiddenFn = void (*)(void*, bool);
    using BuilderSetOpaqueFn = void (*)(void*, bool);
    using BuilderSetNameFn = void (*)(void*, void*);
    using BuilderBuildFn = BuildResult (*)(void*);
    using SurfaceDestructFn = void (*)(void*);
    using SurfaceValidFn = bool (*)(const void*);
    using GetMainSurfaceFn = MainSurfaceResult (*)();
    using AsNativeSurfaceFn = ASurfaceControl* (*)(const void*);
    using TxSetRelativeLayerFn = void (*)(void*, const void*, const void*, int32_t);
    using TxSetWindowCropFn = void (*)(void*, const void*, int32_t, int32_t, int32_t, int32_t);
    using TxFn = void (*)(void*, const void*);
    using NativeTxMutFn = ASurfaceTransaction* (*)(void*);

    using AhbAllocFn = int (*)(const AHardwareBuffer_Desc*, AHardwareBuffer**);
    using AhbAcquireFn = void (*)(AHardwareBuffer*);
    using AhbReleaseFn = void (*)(AHardwareBuffer*);
    using AhbDescribeFn = void (*)(const AHardwareBuffer*, AHardwareBuffer_Desc*);
    using TxCreateFn = ASurfaceTransaction* (*)();
    using TxDeleteFn = void (*)(ASurfaceTransaction*);
    using TxApplyFn = void (*)(ASurfaceTransaction*);
    using TxSetBufferFn = void (*)(ASurfaceTransaction*, ASurfaceControl*, AHardwareBuffer*, int);
    using TxSetOnCompleteFn = void (*)(ASurfaceTransaction*, void*, ASurfaceTransaction_OnComplete);
    using TxLatchTimeFn = int64_t (*)(ASurfaceTransactionStats*);
    using TxSetBufferWithReleaseFn = void (*)(ASurfaceTransaction*, ASurfaceControl*,
            AHardwareBuffer*, int, void*, void (*)(void*, int));
    using TxSetVisibilityFn = void (*)(ASurfaceTransaction*, ASurfaceControl*,
                                       enum ASurfaceTransactionVisibility);
    using TxSetTransparencyFn = void (*)(ASurfaceTransaction*, ASurfaceControl*,
                                         enum ASurfaceTransactionTransparency);
    using JniGetCreatedJavaVMsFn = jint (*)(JavaVM**, jsize, jsize*);
    using ScFromJavaFn = ASurfaceControl* (*)(JNIEnv*, jobject);
    using ScAcquireFn = void (*)(ASurfaceControl*);
    using ScReleaseFn = void (*)(ASurfaceControl*);
    using RootLeashFn = const void* (*)(const void* root);
    using SurfaceLayerIdFn = int32_t (*)(const void* surface);
    using TxReparentFn = void (*)(ASurfaceTransaction*, ASurfaceControl*, ASurfaceControl*);
    using TxSetPositionFn = void (*)(ASurfaceTransaction*, ASurfaceControl*, int32_t, int32_t);
    using TxSetCropFn = void (*)(ASurfaceTransaction*, ASurfaceControl*, const ARect&);
    using TxSetZOrderFn = void (*)(ASurfaceTransaction*, ASurfaceControl*, int32_t);
    using TxSetBufferAlphaFn = void (*)(ASurfaceTransaction*, ASurfaceControl*, float);
    using TxSetBufferDataSpaceFn = void (*)(ASurfaceTransaction*, ASurfaceControl*, enum ADataSpace);

    BuilderDefaultFn builderDefault{};
    BuilderDestructFn builderDestruct{};
    BuilderSetParentFn builderSetParent{};
    BuilderSetFlagsFn builderSetFlags{};
    BuilderSetFormatFn builderSetFormat{};
    BuilderSetHiddenFn builderSetHidden{};
    BuilderSetOpaqueFn builderSetOpaque{};
    BuilderSetNameFn builderSetName{};
    BuilderBuildFn builderBuild{};
    SurfaceDestructFn surfaceDestruct{};
    SurfaceValidFn surfaceValid{};
    GetMainSurfaceFn getMainSurface{};
    AsNativeSurfaceFn asNativeSurface{};
    TxSetRelativeLayerFn txSetRelativeLayer{};
    TxSetWindowCropFn txSetWindowCrop{};
    TxFn txShow{};
    TxFn txHide{};
    NativeTxMutFn nativeTxMut{};

    AhbAllocFn ahbAlloc{};
    AhbAcquireFn ahbAcquire{};
    AhbReleaseFn ahbRelease{};
    AhbDescribeFn ahbDescribe{};
    TxCreateFn txCreate{};
    TxDeleteFn txDelete{};
    TxApplyFn txApply{};
    TxSetBufferFn txSetBuffer{};
    TxSetOnCompleteFn txSetOnComplete{};
    TxLatchTimeFn txLatchTime{};
    TxSetBufferWithReleaseFn txSetBufferWithRelease{};
    TxSetVisibilityFn txSetVisibility{};
    TxSetTransparencyFn txSetTransparency{};
    JniGetCreatedJavaVMsFn jniGetCreatedJavaVMs{};
    ScFromJavaFn scFromJava{};
    ScAcquireFn scAcquire{};
    ScReleaseFn scRelease{};
    RootLeashFn rootLeash{};
    SurfaceLayerIdFn surfaceLayerId{};
    TxReparentFn txReparent{};
    TxSetPositionFn txSetPosition{};
    TxSetCropFn txSetCrop{};
    TxSetZOrderFn txSetZOrder{};
    TxSetBufferAlphaFn txSetBufferAlpha{};
    TxSetBufferDataSpaceFn txSetBufferDataSpace{};
};

struct GlesApi {
    decltype(&eglGetDisplay) getDisplay{};
    decltype(&eglInitialize) initialize{};
    decltype(&eglChooseConfig) chooseConfig{};
    decltype(&eglCreatePbufferSurface) createPbufferSurface{};
    decltype(&eglDestroySurface) destroySurface{};
    decltype(&eglCreateContext) createContext{};
    decltype(&eglDestroyContext) destroyContext{};
    decltype(&eglMakeCurrent) makeCurrent{};
    decltype(&eglGetError) getError{};
    decltype(&eglGetProcAddress) getProcAddress{};
    PFNEGLCREATEIMAGEKHRPROC createImageKhr{};
    PFNEGLDESTROYIMAGEKHRPROC destroyImageKhr{};
    PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC getNativeClientBuffer{};
    PFNEGLCREATESYNCKHRPROC createSyncKhr{};
    PFNEGLDESTROYSYNCKHRPROC destroySyncKhr{};
    PFNEGLWAITSYNCKHRPROC waitSyncKhr{};
    PFNEGLDUPNATIVEFENCEFDANDROIDPROC dupNativeFenceFd{};

    decltype(&glCreateShader) createShader{};
    decltype(&glShaderSource) shaderSource{};
    decltype(&glCompileShader) compileShader{};
    decltype(&glGetShaderiv) getShaderiv{};
    decltype(&glDeleteShader) deleteShader{};
    decltype(&glCreateProgram) createProgram{};
    decltype(&glAttachShader) attachShader{};
    decltype(&glLinkProgram) linkProgram{};
    decltype(&glGetProgramiv) getProgramiv{};
    decltype(&glDeleteProgram) deleteProgram{};
    decltype(&glUseProgram) useProgram{};
    decltype(&glGetUniformLocation) getUniformLocation{};
    decltype(&glGetAttribLocation) getAttribLocation{};
    decltype(&glUniform1f) uniform1f{};
    decltype(&glUniform1i) uniform1i{};
    decltype(&glUniform2f) uniform2f{};
    decltype(&glGenTextures) genTextures{};
    decltype(&glDeleteTextures) deleteTextures{};
    decltype(&glBindTexture) bindTexture{};
    decltype(&glTexParameteri) texParameteri{};
    decltype(&glTexImage2D) texImage2D{};
    decltype(&glActiveTexture) activeTexture{};
    decltype(&glGenFramebuffers) genFramebuffers{};
    decltype(&glDeleteFramebuffers) deleteFramebuffers{};
    decltype(&glBindFramebuffer) bindFramebuffer{};
    decltype(&glFramebufferTexture2D) framebufferTexture2D{};
    decltype(&glCheckFramebufferStatus) checkFramebufferStatus{};
    decltype(&glViewport) viewport{};
    decltype(&glEnable) enable{};
    decltype(&glDisable) disable{};
    decltype(&glScissor) scissor{};
    decltype(&glClearColor) clearColor{};
    decltype(&glClear) clear{};
    decltype(&glVertexAttribPointer) vertexAttribPointer{};
    decltype(&glEnableVertexAttribArray) enableVertexAttribArray{};
    decltype(&glDisableVertexAttribArray) disableVertexAttribArray{};
    decltype(&glDrawArrays) drawArrays{};
    decltype(&glFlush) flush{};
    decltype(&glFinish) finish{};
    decltype(&glGetError) glError{};
    decltype(&glReadPixels) readPixels{};
    PFNGLEGLIMAGETARGETTEXTURE2DOESPROC imageTargetTexture2D{};
};

struct CaptureRequest {
    uint64_t generation{};
    void* layerHandle{};
    bool opening{};
    int32_t srcWidth{};
    int32_t srcHeight{};
    int32_t fboWidth{};
    int32_t fboHeight{};
    bool pending{};
};

struct RenderRequest {
    uint64_t seq{};
    uint64_t generation{};
    GenieWarp genie{};
    float cropTop{};
    float cropH{1.f};
    bool pending{};
    int64_t queuedNs{};
};

struct RenderResult {
    uint64_t seq{};
    uint64_t generation{};
    AHardwareBuffer* ahb{};
    int fenceFd{-1};
    bool ok{};
    int64_t queuedNs{};
    GenieWarp pose{};
    std::unique_ptr<BufferLease> lease;
};

const void* vtablePtr(const void* raw) {
    return raw ? static_cast<const uint8_t*>(raw) + 16 : nullptr;
}

NativeSymbolResolver* openResolver(const char* name, const char* fullPath) {
    if (auto* r = NewNativeSymbolResolver(name, nullptr)) return r;
    if (fullPath) {
        if (auto* r = NewNativeSymbolResolver(fullPath, nullptr)) return r;
    }
    __android_log_print(ANDROID_LOG_WARN, kLogTag, "Genie resolver missing: %s", name);
    return nullptr;
}

template <typename T>
bool sym(NativeSymbolResolver* r, const char* name, T& out) {
    out = reinterpret_cast<T>(LookupNativeSymbol(r, name, false, nullptr));
    if (!out) {
        __android_log_print(ANDROID_LOG_WARN, kLogTag, "Genie missing sym: %s", name);
    }
    return out != nullptr;
}

template <typename T>
bool dynSym(void* lib, const char* name, T& out) {
    out = reinterpret_cast<T>(dlsym(lib, name));
    if (!out) {
        __android_log_print(ANDROID_LOG_WARN, kLogTag, "Genie missing dynSym: %s", name);
    }
    return out != nullptr;
}

template <typename T>
void eglExtSym(GlesApi& g, const char* name, T& out) {
    out = reinterpret_cast<T>(g.getProcAddress(name));
}

void* openLib(const char* name) {
    if (void* h = dlopen(name, RTLD_NOLOAD | RTLD_NOW)) return h;
    return dlopen(name, RTLD_NOW);
}

void decStrongVbase(const GuiCaptureApi& api, void* obj, const void* owner) {
    if (!obj || !api.decStrong) return;
    const auto* base = static_cast<const uint8_t*>(obj);
    const auto* vptr = *reinterpret_cast<const uint8_t* const*>(obj);
    const ptrdiff_t offset = *reinterpret_cast<const ptrdiff_t*>(vptr - 0x18);
    api.decStrong(const_cast<uint8_t*>(base + offset), owner);
}

void decStrongDirect(const GuiCaptureApi& api, void* obj, const void* owner) {
    if (!obj || !api.decStrong) return;
    api.decStrong(obj, owner);
}

void decLightRefFence(void* fence) {
    if (!fence) return;
    auto* countPtr = reinterpret_cast<int32_t*>(static_cast<uint8_t*>(fence) + 8);
    if (__atomic_fetch_sub(countPtr, 1, __ATOMIC_ACQ_REL) == 1) {
        auto** vtable = *reinterpret_cast<void***>(fence);
        reinterpret_cast<void (*)(void*)>(vtable[3])(fence);
    }
}

bool loadGuiCaptureApi(GuiCaptureApi& out) {
    auto* gui = openResolver("libgui.so", "/system/lib64/libgui.so");
    auto* ui = openResolver("libui.so", "/system/lib64/libui.so");
    auto* utils = openResolver("libutils.so", "/system/lib64/libutils.so");
    const bool ok = gui && ui && utils &&
                    sym(gui, "_ZN7android19ComposerServiceAIDL18getComposerServiceEv", out.getComposer) &&
                    sym(gui, "_ZNK7android14SurfaceControl9getHandleEv", out.getHandle) &&
                    sym(gui,
                        "_ZN7android3gui17BpSurfaceComposer17captureLayersSyncERKNS0_"
                        "16LayerCaptureArgsEPNS0_20ScreenCaptureResultsE",
                        out.captureLayersSync) &&
                    sym(utils, "_ZNK7android7RefBase9decStrongEPKv", out.decStrong) &&
                    sym(utils, "_ZN7android7String8D1Ev", out.destroyString8) &&
                    sym(gui, "_ZTVN7android3gui16LayerCaptureArgsE", out.layerArgsVtbl) &&
                    sym(gui, "_ZTVN7android3gui11CaptureArgsE", out.captureArgsVtbl) &&
                    sym(gui, "_ZTVN7android3gui5ARectE", out.rectVtbl) &&
                    sym(gui, "_ZTVN7android3gui20ScreenCaptureResultsE", out.resultsVtbl) &&
                    sym(ui, "_ZNK7android13GraphicBuffer17toAHardwareBufferEv", out.toAhb) &&
                    sym(ui, "_ZNK7android5Fence3dupEv", out.fenceDup);
    if (gui) FreeNativeSymbolResolver(gui);
    if (ui) FreeNativeSymbolResolver(ui);
    if (utils) FreeNativeSymbolResolver(utils);
    return ok;
}

bool loadDisplayOverlayApi(DisplayOverlayApi& out) {
    auto* ui = openResolver(kUiLibrary, "/system_ext/lib64/libhyper_os_ui_public.so");
    auto* aidl = openResolver(kAidlLibrary, "/system_ext/lib64/libhyper_os_aidl.dylib.so");
    void* android = openLib("libandroid.so");
    if (!android) __android_log_print(ANDROID_LOG_WARN, kLogTag, "Genie dlopen failed: libandroid.so");
    bool ok = ui && aidl && android &&
              sym(ui, "SurfaceControlBuilder_default", out.builderDefault) &&
              sym(ui, "SurfaceControlBuilder_destruct", out.builderDestruct) &&
              sym(ui, "SurfaceControlBuilder_set_parent", out.builderSetParent) &&
              sym(ui, "SurfaceControlBuilder_set_flags", out.builderSetFlags) &&
              sym(ui, "SurfaceControlBuilder_set_format", out.builderSetFormat) &&
              sym(ui, "SurfaceControlBuilder_set_hidden", out.builderSetHidden) &&
              sym(ui, "SurfaceControlBuilder_set_opaque", out.builderSetOpaque) &&
              sym(ui, "SurfaceControlBuilder_set_name", out.builderSetName) &&
              sym(ui, "SurfaceControlBuilder_build", out.builderBuild) &&
              sym(ui, "SurfaceControl_destruct", out.surfaceDestruct) &&
              sym(ui, "SurfaceControl_is_valid", out.surfaceValid) &&
              sym(ui, "SurfaceControl_get_main_surface_control", out.getMainSurface) &&
              sym(ui, "SurfaceControl_as_native_surface_control", out.asNativeSurface) &&
              sym(ui, "SurfaceControlTransaction_set_relative_layer", out.txSetRelativeLayer) &&
              sym(ui, "SurfaceControlTransaction_set_window_crop", out.txSetWindowCrop) &&
              sym(ui, "SurfaceControlTransaction_show", out.txShow) &&
              sym(ui, "SurfaceControlTransaction_hide", out.txHide) &&
              dynSym(android, "AHardwareBuffer_allocate", out.ahbAlloc) &&
              dynSym(android, "AHardwareBuffer_acquire", out.ahbAcquire) &&
              dynSym(android, "AHardwareBuffer_release", out.ahbRelease) &&
              dynSym(android, "AHardwareBuffer_describe", out.ahbDescribe) &&
              dynSym(android, "ASurfaceTransaction_create", out.txCreate) &&
              dynSym(android, "ASurfaceTransaction_delete", out.txDelete) &&
              dynSym(android, "ASurfaceTransaction_apply", out.txApply) &&
              dynSym(android, "ASurfaceTransaction_setBuffer", out.txSetBuffer) &&
              dynSym(android, "ASurfaceTransaction_setVisibility", out.txSetVisibility) &&
              dynSym(android, "ASurfaceTransaction_setBufferTransparency", out.txSetTransparency);
    if (ok) {
        dynSym(android, "ASurfaceControl_fromJava", out.scFromJava);
        dynSym(android, "ASurfaceControl_acquire", out.scAcquire);
        dynSym(android, "ASurfaceControl_release", out.scRelease);
        dynSym(android, "ASurfaceTransaction_reparent", out.txReparent);
        dynSym(android, "ASurfaceTransaction_setPosition", out.txSetPosition);
        dynSym(android, "ASurfaceTransaction_setCrop", out.txSetCrop);
        dynSym(android, "ASurfaceTransaction_setZOrder", out.txSetZOrder);
#ifndef NDEBUG
        out.txSetOnComplete = reinterpret_cast<DisplayOverlayApi::TxSetOnCompleteFn>(
                dlsym(android, "ASurfaceTransaction_setOnComplete"));
        out.txLatchTime = reinterpret_cast<DisplayOverlayApi::TxLatchTimeFn>(
                dlsym(android, "ASurfaceTransactionStats_getLatchTime"));
#endif
        out.txSetBufferWithRelease = reinterpret_cast<DisplayOverlayApi::TxSetBufferWithReleaseFn>(
                dlsym(android, "ASurfaceTransaction_setBufferWithRelease"));
        dynSym(android, "ASurfaceTransaction_setBufferAlpha", out.txSetBufferAlpha);
        dynSym(android, "ASurfaceTransaction_setBufferDataSpace", out.txSetBufferDataSpace);
        sym(ui, "Root_leash", out.rootLeash);
        sym(ui, "SurfaceControl_get_layer_id", out.surfaceLayerId);
        if (void* nativeHelper = openLib("libnativehelper.so")) {
            dynSym(nativeHelper, "JNI_GetCreatedJavaVMs", out.jniGetCreatedJavaVMs);
        }
        const uint8_t* txMut = LookupUniqueRustFunction(aidl, kNativeTxMutPattern, kNativeTxMutSize);
        if (!txMut || *reinterpret_cast<const uint32_t*>(txMut + 0x0c) != kNativeTxMutLoadInstr) {
            ok = false;
        } else {
            out.nativeTxMut = reinterpret_cast<DisplayOverlayApi::NativeTxMutFn>(
                    const_cast<uint8_t*>(txMut));
        }
    }
    if (ui) FreeNativeSymbolResolver(ui);
    if (aidl) FreeNativeSymbolResolver(aidl);
    return ok;
}

bool loadGlesApi(GlesApi& g) {
    void* egl = openLib("libEGL.so");
    void* gl = openLib("libGLESv2.so");
    if (!egl || !gl) {
        __android_log_print(ANDROID_LOG_WARN, kLogTag, "Genie GL dlopen egl=%d gl=%d",
                            egl != nullptr, gl != nullptr);
        return false;
    }
    bool ok = dynSym(egl, "eglGetDisplay", g.getDisplay) &&
              dynSym(egl, "eglInitialize", g.initialize) &&
              dynSym(egl, "eglChooseConfig", g.chooseConfig) &&
              dynSym(egl, "eglCreatePbufferSurface", g.createPbufferSurface) &&
              dynSym(egl, "eglDestroySurface", g.destroySurface) &&
              dynSym(egl, "eglCreateContext", g.createContext) &&
              dynSym(egl, "eglDestroyContext", g.destroyContext) &&
              dynSym(egl, "eglMakeCurrent", g.makeCurrent) &&
              dynSym(egl, "eglGetError", g.getError) &&
              dynSym(egl, "eglGetProcAddress", g.getProcAddress) &&
              dynSym(gl, "glCreateShader", g.createShader) &&
              dynSym(gl, "glShaderSource", g.shaderSource) &&
              dynSym(gl, "glCompileShader", g.compileShader) &&
              dynSym(gl, "glGetShaderiv", g.getShaderiv) &&
              dynSym(gl, "glDeleteShader", g.deleteShader) &&
              dynSym(gl, "glCreateProgram", g.createProgram) &&
              dynSym(gl, "glAttachShader", g.attachShader) &&
              dynSym(gl, "glLinkProgram", g.linkProgram) &&
              dynSym(gl, "glGetProgramiv", g.getProgramiv) &&
              dynSym(gl, "glDeleteProgram", g.deleteProgram) &&
              dynSym(gl, "glUseProgram", g.useProgram) &&
              dynSym(gl, "glGetUniformLocation", g.getUniformLocation) &&
              dynSym(gl, "glGetAttribLocation", g.getAttribLocation) &&
              dynSym(gl, "glUniform1f", g.uniform1f) &&
              dynSym(gl, "glUniform1i", g.uniform1i) &&
              dynSym(gl, "glUniform2f", g.uniform2f) &&
              dynSym(gl, "glGenTextures", g.genTextures) &&
              dynSym(gl, "glDeleteTextures", g.deleteTextures) &&
              dynSym(gl, "glBindTexture", g.bindTexture) &&
              dynSym(gl, "glTexParameteri", g.texParameteri) &&
              dynSym(gl, "glActiveTexture", g.activeTexture) &&
              dynSym(gl, "glGenFramebuffers", g.genFramebuffers) &&
              dynSym(gl, "glDeleteFramebuffers", g.deleteFramebuffers) &&
              dynSym(gl, "glBindFramebuffer", g.bindFramebuffer) &&
              dynSym(gl, "glFramebufferTexture2D", g.framebufferTexture2D) &&
              dynSym(gl, "glCheckFramebufferStatus", g.checkFramebufferStatus) &&
              dynSym(gl, "glViewport", g.viewport) &&
              dynSym(gl, "glEnable", g.enable) &&
              dynSym(gl, "glDisable", g.disable) &&
              dynSym(gl, "glScissor", g.scissor) &&
              dynSym(gl, "glClearColor", g.clearColor) &&
              dynSym(gl, "glClear", g.clear) &&
              dynSym(gl, "glVertexAttribPointer", g.vertexAttribPointer) &&
              dynSym(gl, "glEnableVertexAttribArray", g.enableVertexAttribArray) &&
              dynSym(gl, "glDisableVertexAttribArray", g.disableVertexAttribArray) &&
              dynSym(gl, "glDrawArrays", g.drawArrays) &&
              dynSym(gl, "glFlush", g.flush) &&
              dynSym(gl, "glFinish", g.finish) &&
              dynSym(gl, "glGetError", g.glError) &&
              dynSym(gl, "glReadPixels", g.readPixels);
    if (!ok) return false;
    eglExtSym(g, "eglCreateImageKHR", g.createImageKhr);
    eglExtSym(g, "eglDestroyImageKHR", g.destroyImageKhr);
    eglExtSym(g, "eglGetNativeClientBufferANDROID", g.getNativeClientBuffer);
    eglExtSym(g, "eglCreateSyncKHR", g.createSyncKhr);
    eglExtSym(g, "eglDestroySyncKHR", g.destroySyncKhr);
    eglExtSym(g, "eglWaitSyncKHR", g.waitSyncKhr);
    eglExtSym(g, "eglDupNativeFenceFDANDROID", g.dupNativeFenceFd);
    eglExtSym(g, "glEGLImageTargetTexture2DOES", g.imageTargetTexture2D);
    dynSym(gl, "glTexImage2D", g.texImage2D);  // Opening probe only; close does not depend on it.
    return g.createImageKhr && g.destroyImageKhr && g.getNativeClientBuffer &&
           g.imageTargetTexture2D;
}

constexpr char kVertexShader300[] = R"(#version 300 es
in vec2 aPos;
uniform vec2 uScreen;
out vec2 vScreenPos;
void main() {
    vScreenPos = aPos;
    vec2 ndc = (aPos / max(uScreen, vec2(1.0))) * 2.0 - 1.0;
    gl_Position = vec4(ndc, 0.0, 1.0);
}
)";

constexpr char kFragmentShader300[] = R"(#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
in vec2 vScreenPos;
uniform samplerExternalOES uTex;
uniform float uTopY;
uniform float uBotY;
uniform float uTopCX;
uniform float uTopW;
uniform float uBotCX;
uniform float uBotW;
uniform float uRadius;
uniform float uAlpha;
uniform float uCropTop;
uniform float uCropH;
uniform float uBlurPx;
uniform float uOpening;
uniform float uEdgeFeather;
out vec4 fragColor;
void main() {
    float H = max(uBotY - uTopY, 1.0);
    float v = clamp((vScreenPos.y - uTopY) / H, 0.0, 1.0);
    float p = pow(max(v, 1e-4), 0.78);
    float s = p * p * (3.0 - 2.0 * p);
    float cx = mix(uTopCX, uBotCX, s);
    // Opening uses straight tapered sides; return keeps its organic funnel.
    float side = mix(s, v, uOpening);
    float hw = max(0.5 * mix(uTopW, uBotW, side), 1.0);
    float dx = vScreenPos.x - cx;
    float ds_dv = 4.68 * pow(max(v, 1e-4), 0.56) * (1.0 - p);
    float signX = dx < 0.0 ? -1.0 : 1.0;
    float dSide_dv = mix(ds_dv, 1.0, uOpening);
    float slope = clamp((signX * ds_dv * (uBotCX - uTopCX)
                        + 0.5 * dSide_dv * (uBotW - uTopW)) / H, -6.0, 6.0);
    float rTop = min(uRadius, min(uTopW, H) * 0.5);
    float rBot = min(uRadius, min(uBotW, H) * 0.5);
    float r = clamp(mix(rTop, rBot, v), 0.0, min(hw, H * 0.5));
    float halfH = 0.5 * H;
    float dy = vScreenPos.y - (uTopY + halfH);
    float qx = abs(dx) - (hw - r);
    float qy = abs(dy) - (halfH - r);
    float sdRaw = length(max(vec2(qx, qy), 0.0)) + min(max(qx, qy), 0.0) - r;
    float edgeWeight = smoothstep(-2.0, 2.0, qx - qy);
    float invScale = mix(1.0, inversesqrt(1.0 + slope * slope), edgeWeight);
    float sd = sdRaw * invScale;
    float coverage = 1.0 - smoothstep(-0.6, 0.6, sd);
    vec2 rawUV = vec2(0.5 + dx / (2.0 * hw), uCropTop + v * uCropH);
    vec2 uv = clamp(rawUV, 0.0, 1.0);
    if (uOpening > 0.5 && uBlurPx > 0.0) {
        // Blur premultiplied window color and coverage together, like
        // filtering the already-composed card. Never sample the backdrop.
        vec2 pos = max(vec2(qx, qy), 0.0);
        vec2 outward = dot(pos, pos) > 1e-6 ? normalize(pos)
                    : (qx > qy ? vec2(1.0, 0.0) : vec2(0.0, 1.0));
        vec2 normal = normalize(vec2(outward.x * signX,
                                outward.y * (dy < 0.0 ? -1.0 : 1.0) - outward.x * slope));
        float aa = 0.6 + 0.60 * uEdgeFeather;
        vec4 acc = vec4(0.0);
        for (int iy = -1; iy <= 1; ++iy) {
            for (int ix = -1; ix <= 1; ++ix) {
                vec2 tap = vec2(float(ix), float(iy)) * uEdgeFeather;
                float dEdge = sd + dot(tap, normal);
                float mask = 1.0 - smoothstep(-aa, aa, dEdge);
                float weight = (ix == 0 ? 2.0 : 1.0) * (iy == 0 ? 2.0 : 1.0);
                vec2 sampleUV = clamp(rawUV + tap * vec2(0.5 / hw, uCropH / H), 0.0, 1.0);
                acc += texture(uTex, sampleUV) * (mask * weight);
            }
        }
        fragColor = acc * (0.0625 * uAlpha);
        return;
    }
    vec4 texel = texture(uTex, uv);
    if (uBlurPx > 0.0) {
        // Content blur is independent of the feathered silhouette.
        vec2 d = min(vec2(0.04), uBlurPx * vec2(0.5 / hw, uCropH / H) * 0.44);
        vec2 x = vec2(d.x, 0.0);
        vec2 y = vec2(0.0, d.y);
        vec4 axial = texture(uTex, uv + x) + texture(uTex, uv - x)
                   + texture(uTex, uv + y) + texture(uTex, uv - y);
        vec4 corners = texture(uTex, uv + d) + texture(uTex, uv - d)
                     + texture(uTex, uv + x - y) + texture(uTex, uv - x + y);
        texel = (4.0 * texel + 2.0 * axial + corners) * 0.0625;
    }
    fragColor = texel * (uAlpha * coverage);
}
)";

constexpr char kVertexShader100[] = R"(
attribute vec2 aPos;
uniform vec2 uScreen;
varying vec2 vScreenPos;
void main() {
    vScreenPos = aPos;
    vec2 ndc = (aPos / max(uScreen, vec2(1.0))) * 2.0 - 1.0;
    gl_Position = vec4(ndc, 0.0, 1.0);
}
)";

constexpr char kFragmentShader100[] = R"(
#extension GL_OES_EGL_image_external : require
precision highp float;
varying vec2 vScreenPos;
uniform samplerExternalOES uTex;
uniform float uTopY;
uniform float uBotY;
uniform float uTopCX;
uniform float uTopW;
uniform float uBotCX;
uniform float uBotW;
uniform float uRadius;
uniform float uAlpha;
uniform float uCropTop;
uniform float uCropH;
uniform float uBlurPx;
uniform float uOpening;
uniform float uEdgeFeather;
void main() {
    float H = max(uBotY - uTopY, 1.0);
    float v = clamp((vScreenPos.y - uTopY) / H, 0.0, 1.0);
    float p = pow(max(v, 0.0001), 0.78);
    float s = p * p * (3.0 - 2.0 * p);
    float cx = mix(uTopCX, uBotCX, s);
    // Opening uses straight tapered sides; return keeps its organic funnel.
    float side = mix(s, v, uOpening);
    float hw = max(0.5 * mix(uTopW, uBotW, side), 1.0);
    float dx = vScreenPos.x - cx;
    float ds_dv = 4.68 * pow(max(v, 0.0001), 0.56) * (1.0 - p);
    float signX = dx < 0.0 ? -1.0 : 1.0;
    float dSide_dv = mix(ds_dv, 1.0, uOpening);
    float slope = clamp((signX * ds_dv * (uBotCX - uTopCX)
                        + 0.5 * dSide_dv * (uBotW - uTopW)) / H, -6.0, 6.0);
    float rTop = min(uRadius, min(uTopW, H) * 0.5);
    float rBot = min(uRadius, min(uBotW, H) * 0.5);
    float r = clamp(mix(rTop, rBot, v), 0.0, min(hw, H * 0.5));
    float halfH = 0.5 * H;
    float dy = vScreenPos.y - (uTopY + halfH);
    float qx = abs(dx) - (hw - r);
    float qy = abs(dy) - (halfH - r);
    float sdRaw = length(max(vec2(qx, qy), 0.0)) + min(max(qx, qy), 0.0) - r;
    float edgeWeight = smoothstep(-2.0, 2.0, qx - qy);
    float invScale = mix(1.0, inversesqrt(1.0 + slope * slope), edgeWeight);
    float sd = sdRaw * invScale;
    float coverage = 1.0 - smoothstep(-0.6, 0.6, sd);
    vec2 rawUV = vec2(0.5 + dx / (2.0 * hw), uCropTop + v * uCropH);
    vec2 uv = clamp(rawUV, 0.0, 1.0);
    if (uOpening > 0.5 && uBlurPx > 0.0) {
        // Blur premultiplied window color and coverage together, like
        // filtering the already-composed card. Never sample the backdrop.
        vec2 pos = max(vec2(qx, qy), 0.0);
        vec2 outward = dot(pos, pos) > 1e-6 ? normalize(pos)
                    : (qx > qy ? vec2(1.0, 0.0) : vec2(0.0, 1.0));
        vec2 normal = normalize(vec2(outward.x * signX,
                                outward.y * (dy < 0.0 ? -1.0 : 1.0) - outward.x * slope));
        float aa = 0.6 + 0.60 * uEdgeFeather;
        vec4 acc = vec4(0.0);
        for (int iy = -1; iy <= 1; ++iy) {
            for (int ix = -1; ix <= 1; ++ix) {
                vec2 tap = vec2(float(ix), float(iy)) * uEdgeFeather;
                float dEdge = sd + dot(tap, normal);
                float mask = 1.0 - smoothstep(-aa, aa, dEdge);
                float weight = (ix == 0 ? 2.0 : 1.0) * (iy == 0 ? 2.0 : 1.0);
                vec2 sampleUV = clamp(rawUV + tap * vec2(0.5 / hw, uCropH / H), 0.0, 1.0);
                acc += texture2D(uTex, sampleUV) * (mask * weight);
            }
        }
        gl_FragColor = acc * (0.0625 * uAlpha);
        return;
    }
    vec4 texel = texture2D(uTex, uv);
    if (uBlurPx > 0.0) {
        // Content blur is independent of the feathered silhouette.
        vec2 d = min(vec2(0.04), uBlurPx * vec2(0.5 / hw, uCropH / H) * 0.44);
        vec2 x = vec2(d.x, 0.0);
        vec2 y = vec2(0.0, d.y);
        vec4 axial = texture2D(uTex, uv + x) + texture2D(uTex, uv - x)
                   + texture2D(uTex, uv + y) + texture2D(uTex, uv - y);
        vec4 corners = texture2D(uTex, uv + d) + texture2D(uTex, uv - d)
                     + texture2D(uTex, uv + x - y) + texture2D(uTex, uv - x + y);
        texel = (4.0 * texel + 2.0 * axial + corners) * 0.0625;
    }
    gl_FragColor = texel * (uAlpha * coverage);
}
)";

GLuint compileShader(const GlesApi& g, GLenum type, const char* src) {
    const GLuint s = g.createShader(type);
    if (!s) return 0;
    g.shaderSource(s, 1, &src, nullptr);
    g.compileShader(s);
    GLint ok = 0;
    g.getShaderiv(s, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        g.deleteShader(s);
        return 0;
    }
    return s;
}

GLuint linkProgram(const GlesApi& g, const char* vSrc, const char* fSrc) {
    const GLuint vs = compileShader(g, GL_VERTEX_SHADER, vSrc);
    const GLuint fs = compileShader(g, GL_FRAGMENT_SHADER, fSrc);
    if (!vs || !fs) {
        if (vs) g.deleteShader(vs);
        if (fs) g.deleteShader(fs);
        return 0;
    }
    const GLuint p = g.createProgram();
    if (p) {
        g.attachShader(p, vs);
        g.attachShader(p, fs);
        g.linkProgram(p);
        GLint ok = 0;
        g.getProgramiv(p, GL_LINK_STATUS, &ok);
        if (!ok) {
            g.deleteProgram(p);
            g.deleteShader(vs);
            g.deleteShader(fs);
            return 0;
        }
    }
    g.deleteShader(vs);
    g.deleteShader(fs);
    return p;
}

enum class HostKind : uint8_t { kNone, kTransitionRoot, kJavaHost, kMainSurface };

const char* hostKindName(HostKind kind) {
    switch (kind) {
        case HostKind::kTransitionRoot: return "TransitionRoot";
        case HostKind::kJavaHost: return "JavaHost";
        case HostKind::kMainSurface: return "MainSurface";
        case HostKind::kNone: break;
    }
    return "None";
}

bool installTransitionHostHook();

class GenieRenderer {
public:
    bool init() {
        std::lock_guard lock(initLock_);
        if (initialized_) return ready_;
        initialized_ = true;
        const bool guiOk = loadGuiCaptureApi(gui_);
        const bool dispOk = guiOk && loadDisplayOverlayApi(display_);
        const bool glesOk = dispOk && loadGlesApi(gles_);
        if (!glesOk) {
            __android_log_print(ANDROID_LOG_WARN, kLogTag,
                                "GenieRenderer disabled: gui=%d disp=%d gles=%d",
                                guiOk, dispOk, glesOk);
            return false;
        }
        ready_ = true;
        installTransitionHostHook();
        worker_ = std::thread(&GenieRenderer::workerLoop, this);
        worker_.detach();
        return true;
    }

    void onTransitionInfoRoot(const void* root) {
        if (!ready_ || !root || !display_.rootLeash || !display_.asNativeSurface ||
            !display_.scAcquire || !display_.scRelease) {
            return;
        }
        const void* leash = display_.rootLeash(root);
        if (!leash) return;
        if (display_.surfaceValid && !display_.surfaceValid(leash)) return;
        ASurfaceControl* asHost = display_.asNativeSurface(leash);
        if (!asHost) return;
        const int32_t layerId = display_.surfaceLayerId ? display_.surfaceLayerId(leash) : -1;
        display_.scAcquire(asHost);
        const auto now = std::chrono::steady_clock::now();
        ASurfaceControl* prev = nullptr;
        {
            std::lock_guard lock(transitionHostLock_);
            prev = (transitionHost_ == asHost) ? asHost : transitionHost_;
            transitionHost_ = asHost;
            transitionHostAt_ = now;
            transitionHostLayerId_ = layerId;
            ++transitionHostSeq_;
        }
        if (prev) display_.scRelease(prev);
    }

    bool ready() const { return ready_; }

    bool hasCaptureReady(uint64_t generation) const {
        return ready_ && captureReadyGen_.load(std::memory_order_acquire) == generation;
    }

    void triggerStandalone(uint64_t generation) {
        if (!ready_) return;
        {
            std::lock_guard lock(stateLock_);
            if (captureReadyGen_.load(std::memory_order_acquire) != generation) return;
            standaloneGen_ = generation;
            standaloneActive_ = true;
            standaloneForce_ = true;
            nextStandaloneTick_ = std::chrono::steady_clock::now();
        }
        workerCv_.notify_one();
    }

    void startCapture(uint64_t generation, const void* appSurface, float sourceWidth,
                      float sourceHeight, float screenWidth, float screenHeight, bool opening = false,
                      bool refreshOpening = false) {
        if (!ready_ || !appSurface || !(sourceWidth >= 1.f && sourceHeight >= 1.f &&
                                        screenWidth >= 1.f && screenHeight >= 1.f)) {
            return;
        }
        uint64_t expected = lastStartedGen_.load(std::memory_order_relaxed);
        if (refreshOpening ? expected != generation : expected >= generation) return;
        ASurfaceControl* nativeSc = display_.asNativeSurface(appSurface);
        if (!nativeSc) return;
        SpOut handleOut = gui_.getHandle(nativeSc);
        void* handlePtr = handleOut.ptr;
        handleOut.ptr = nullptr;
        if (!handlePtr) return;
        if (!refreshOpening &&
            !lastStartedGen_.compare_exchange_strong(expected, generation,
                                                     std::memory_order_acq_rel)) {
            decStrongVbase(gui_, handlePtr, &handlePtr);
            return;
        }
        void* staleHandle = nullptr;
        {
            std::lock_guard lock(stateLock_);
            if (lastStartedGen_.load(std::memory_order_acquire) != generation) {
                decStrongVbase(gui_, handlePtr, &handlePtr);
                return;
            }
            if (refreshOpening) {
                if (openingRejectedCaptureGen_.load(std::memory_order_acquire) != generation ||
                    openingRetriedGen_.load(std::memory_order_relaxed) >= generation ||
                    captureReadyGen_.load(std::memory_order_acquire) != generation) {
                    decStrongVbase(gui_, handlePtr, &handlePtr);
                    return;
                }
                openingRetriedGen_.store(generation, std::memory_order_release);
                captureReadyGen_.store(0, std::memory_order_release);
            }
            staleHandle = captureReq_.layerHandle;
            captureReq_.opening = opening;
            captureReq_.generation = generation;
            captureReq_.layerHandle = handlePtr;
            captureReq_.srcWidth = static_cast<int32_t>(std::lround(sourceWidth));
            captureReq_.srcHeight = static_cast<int32_t>(std::lround(sourceHeight));
            captureReq_.fboWidth = static_cast<int32_t>(std::ceil(screenWidth));
            captureReq_.fboHeight = static_cast<int32_t>(std::ceil(screenHeight));
            captureReq_.pending = true;
            idleReleasePending_ = false;
        }
        if (staleHandle) decStrongVbase(gui_, staleHandle, &staleHandle);
        if (opening) noteOpenDiag(OpenDiag::CaptureQueued, refreshOpening ? 1 : 0);
        workerCv_.notify_one();
    }

    OpeningGeniePreparation openingPreparation(uint64_t generation) {
        if (!ready_ || !display_.txSetBufferWithRelease) {
            return OpeningGeniePreparation::Unavailable;
        }
        if (lastStartedGen_.load(std::memory_order_acquire) != generation) {
            // The first Home frame can already be at the early trigger point.
            // Give capture the bounded preparation window before fallback.
            return OpeningGeniePreparation::Pending;
        }
        const int64_t now = monotonicNanos();
        std::lock_guard lock(stateLock_);
        // Check under the same lock that queues recapture. Acquire the
        // texture first: worker clears any old rejection before publishing it.
        const bool textureReady = captureReadyGen_.load(std::memory_order_acquire) == generation;
        const bool rejected = openingRejectedCaptureGen_.load(std::memory_order_acquire) == generation;
        const bool retried = openingRetriedGen_.load(std::memory_order_acquire) == generation;
        const bool failed = openingFailedCaptureGen_.load(std::memory_order_acquire) == generation;
        if (openingCaptureExhausted(failed, textureReady, rejected, retried)) {
            return OpeningGeniePreparation::Unavailable;
        }
        if (textureReady && !rejected && renderRes_.ok && renderRes_.ahb &&
            renderRes_.generation == generation && now - renderRes_.queuedNs <= 34'000'000) {
            return OpeningGeniePreparation::Ready;
        }
        return OpeningGeniePreparation::Pending;
    }

    void prepareOpening(uint64_t generation, const void* appSurface,
                        const WindowFrame& appFrame, const GenieWarp& genie,
                        float sourceWidth, float sourceHeight, float screenWidth,
                        float screenHeight, float revealInMs) {
        if (!ready_ || !display_.txSetBufferWithRelease || !appSurface || !genie.opening) return;
        if (lastStartedGen_.load(std::memory_order_acquire) != generation) {
            startCapture(generation, appSurface, sourceWidth, sourceHeight, screenWidth,
                         screenHeight, /*opening=*/true);
            return;
        }
        if (captureReadyGen_.load(std::memory_order_acquire) != generation) return;
        if (openingRejectedCaptureGen_.load(std::memory_order_acquire) == generation) {
            // Capture closer to reveal once, while Home still shows no app
            // pixels. Never retry after the live app has been chosen.
            if (revealInMs > 8.f && revealInMs <= 48.f &&
                openingRetriedGen_.load(std::memory_order_acquire) < generation) {
                startCapture(generation, appSurface, sourceWidth, sourceHeight, screenWidth,
                             screenHeight, /*opening=*/true, /*refreshOpening=*/true);
            }
            return;
        }
        GenieWarp seed = genie;
        seed.alpha = .12f;  // This becomes visible only if accepted at reveal.
        seed.blurPx = seed.initialBlurPx;
        float cropTop = 0.f;
        float cropH = 1.f;
        computeCrop(appFrame, seed, sourceWidth, sourceHeight, cropTop, cropH);
        {
            std::lock_guard lock(stateLock_);
            if (captureReadyGen_.load(std::memory_order_acquire) != generation) return;
            // A first job validates coverage/contrast, then refresh the ready
            // projection close enough to the deadline to avoid a stale seed.
            if (openingPreparedGen_ == generation && revealInMs > 42.f) return;
            openingPreparedGen_ = generation;
            renderReq_ = {++renderSeq_, generation, seed, cropTop, cropH, true, monotonicNanos()};
            idleReleasePending_ = false;
        }
        workerCv_.notify_one();
    }

    void chooseLiveOpening(void* transaction, uint64_t generation) {
        if (!ready_) return;
        std::lock_guard overlayLock(overlayLock_);
        if (!openingDecision_.allowsWarp(generation)) return;
        if (overlayVisible_ && visibleGen_ == generation) hideOverlayLocked(transaction);
        openingDecision_.chooseLive(generation);
        noteOpenDiag(OpenDiag::ProjectionStartup,
                    captureReadyGen_.load(std::memory_order_acquire) == generation,
                    openingRejectedCaptureGen_.load(std::memory_order_acquire) == generation);
        noteOpenDiag(OpenDiag::GenieLiveFallback, 1);
    }

    bool render(void* transaction, uint64_t generation, const void* appSurface,
                const WindowFrame& appFrame, const GenieWarp& genie, float sourceWidth,
                float sourceHeight, float screenWidth, float screenHeight,
                const GenieWarp* openingNext) {
        if (!ready_ || !transaction || !appSurface || !genie.active ||
            (genie.opening && !display_.txSetBufferWithRelease)) return false;
        if (lastStartedGen_.load(std::memory_order_acquire) != generation) {
            startCapture(generation, appSurface, sourceWidth, sourceHeight, screenWidth,
                         screenHeight, genie.opening);
            return false;
        }
        if (captureReadyGen_.load(std::memory_order_acquire) != generation) {
            return false;
        }
        if (genie.opening && openingRejectedCaptureGen_.load(std::memory_order_acquire) == generation) {
            return false;
        }

        const int64_t nowNs = genie.opening ? monotonicNanos() : 0;
        const bool handoff = genie.opening && genie.alpha < appFrame.alpha;
        const GenieWarp& toRender = genie.opening && openingNext && openingNext->active && !handoff
                ? *openingNext : genie;
        float projectedBlur = toRender.blurPx;
        if (genie.opening) {
            std::lock_guard overlayLock(overlayLock_);
            if (!openingDecision_.allowsWarp(generation)) return false;
            projectedBlur = openingProjectionBlur(
                    toRender.blurPx, toRender.initialBlurPx, openingFirstGen_ == generation,
                    (nowNs - openingFirstNs_) / 1e6f);

        }

        float cropTop = 0.f;
        float cropH = 1.f;
        WindowFrame cropFrame = appFrame;
        if (genie.opening) cropFrame.width = toRender.botWidth;
        computeCrop(cropFrame, toRender, sourceWidth, sourceHeight, cropTop, cropH);

        uint64_t seq = 0;
        RenderResult res{};
        {
            std::lock_guard lock(stateLock_);
            if (captureReadyGen_.load(std::memory_order_acquire) != generation) return false;
            seq = ++renderSeq_;
            if (genie.opening && renderRes_.ok && renderRes_.ahb &&
                renderRes_.generation == generation && renderRes_.seq < seq &&
                seq - renderRes_.seq <= 3 &&
                matchesOpeningPose(renderRes_.pose, genie, screenWidth, screenHeight,
                                   (nowNs - renderRes_.queuedNs) / 1e6f, handoff)) {
                res = std::move(renderRes_);
                renderRes_.fenceFd = -1;
                renderRes_.ok = false;
            }
            renderReq_.seq = seq;
            renderReq_.generation = generation;
            renderReq_.genie = toRender;
            renderReq_.genie.blurPx = projectedBlur;
            renderReq_.cropTop = cropTop;
            renderReq_.cropH = cropH;
            renderReq_.queuedNs = nowNs;
            renderReq_.pending = true;
            idleReleasePending_ = false;
            standaloneGen_ = genie.opening ? 0 : generation;
            standaloneActive_ = !genie.opening;
            standaloneForce_ = false;
            lastHostRenderAt_ = std::chrono::steady_clock::now();
            nextStandaloneTick_ = lastHostRenderAt_ + std::chrono::milliseconds(16);
        }
        workerCv_.notify_one();

        // The return path retains its original synchronous rendezvous.
        // Opening only uses the completed previous projection, avoiding a
        // condition wait (and any GPU readback time) on Home's frame thread.
        if (!genie.opening) {
            std::unique_lock lock(stateLock_);
            const bool done = resultCv_.wait_for(lock, kRenderTimeout, [&] {
                return renderRes_.seq >= seq || !renderReq_.pending;
            });
            if (done && renderRes_.seq == seq && renderRes_.ok && renderRes_.ahb) {
                res = std::move(renderRes_);
                renderRes_.fenceFd = -1;
                renderRes_.ok = false;
            }
        }

        std::lock_guard overlayLock(overlayLock_);
        if (captureReadyGen_.load(std::memory_order_acquire) != generation ||
            lastStartedGen_.load(std::memory_order_acquire) != generation ||
            (genie.opening && !openingDecision_.allowsWarp(generation))) {
            if (res.fenceFd >= 0) close(res.fenceFd);
            return false;
        }
        const auto miss = [&] {
            if (!overlayVisible_ || visibleGen_ != generation) return false;
            if (!genie.opening) return true;
            if (openingDecision_.hold(generation,
                    !handoff && matchesOpeningPose(openingPresentedPose_, genie, screenWidth,
                                                  screenHeight,
                                                  (nowNs - openingPresentedNs_) / 1e6f, false))) {
                noteOpenCadence(generation, OpenFrameStat::Held);
                return true;
            }
            // Once the live surface is exposed, never switch back to warped
            // or stale imagery in this transition.
            hideOverlayLocked(transaction);
            openingDecision_.chooseLive(generation);
            noteOpenDiag(OpenDiag::GenieLiveFallback, 2,
                         static_cast<int>(std::abs(openingPresentedPose_.botY - genie.botY)
                                          * 1000.f / screenHeight));
            return false;
        };
        if (!res.ok) {
            if (res.fenceFd >= 0) close(res.fenceFd);
            return miss();
        }
        if (!ensureOverlaySurfaceLocked()) {
            if (res.fenceFd >= 0) close(res.fenceFd);
            return genie.opening ? miss() : false;
        }
        refreshHostSurfaceLocked(generation, /*preferMainSurface=*/false);
        if (display_.txReparent && (!hostSurface_ ||
                                    (genie.opening && hostFetchedGen_ != generation))) {
            if (res.fenceFd >= 0) close(res.fenceFd);
            if (!loggedMissingHost_) {
                loggedMissingHost_ = true;
                if (genie.opening) noteOpenDiag(OpenDiag::HostUnavailable);
                __android_log_print(ANDROID_LOG_WARN, kLogTag,
                                    "Genie waiting for Display-0 host");
            }
            return genie.opening ? miss() : false;
        }

        ASurfaceTransaction* nativeTx = display_.nativeTxMut(transaction);
        ASurfaceControl* asOverlay = display_.asNativeSurface(overlaySurface_);
        if (!nativeTx || !asOverlay) {
            if (res.fenceFd >= 0) close(res.fenceFd);
            return genie.opening ? miss() : false;
        }

        const int32_t w = fboWidth_.load(std::memory_order_acquire);
        const int32_t h = fboHeight_.load(std::memory_order_acquire);
        applyNativeOverlayParamsLocked(nativeTx, asOverlay, generation, res);
        display_.txSetRelativeLayer(transaction, overlaySurface_, appSurface, 1);
        display_.txSetWindowCrop(transaction, overlaySurface_, 0, 0, w, h);
        display_.txShow(transaction, overlaySurface_);
        if (display_.txSetVisibility) {
            display_.txSetVisibility(nativeTx, asOverlay, ASURFACE_TRANSACTION_VISIBILITY_SHOW);
        }
        overlayVisible_ = true;
        visibleGen_ = generation;
        if (genie.opening) {
#ifndef NDEBUG
            if (openDiagnosticEnabled()) {
                noteOpenCadence(generation, OpenFrameStat::Fresh);
                if (display_.txSetOnComplete && display_.txLatchTime) {
                    static const auto readLatch = display_.txLatchTime;
                    auto* token = reinterpret_cast<void*>(static_cast<uintptr_t>(generation));
                    display_.txSetOnComplete(nativeTx, token, [](void* opaque, ASurfaceTransactionStats* stats) {
                        noteOpenCadence(reinterpret_cast<uintptr_t>(opaque), OpenFrameStat::Latched,
                                        stats ? readLatch(stats) : 0);
                    });
                } else {
                    noteOpenCadence(generation, OpenFrameStat::Latched, 0);
                }
            }
#endif
            if (openingFirstGen_ != generation) {
                // After submitting the first valid image at the configured
                // initial setting, fade gently instead of catching up in one frame.
                openingFirstGen_ = generation;
                openingFirstNs_ = nowNs;
            }
            openingPresentedNs_ = res.queuedNs;
            openingPresentedPose_ = res.pose;
            openingDecision_.submitted(generation);
        }
        if (!loggedRenderOk_) {
            loggedRenderOk_ = true;
            __android_log_print(ANDROID_LOG_INFO, kLogTag,
                                "Genie overlay active %dx%d crop=[%.2f,%.2f]", w, h, cropTop, cropH);
        }
        return true;
    }

    void clear(void* transaction, uint64_t generation) {
        if (!ready_) return;
        {
            std::lock_guard overlayLock(overlayLock_);
            if (overlaySurface_ && overlayVisible_ && visibleGen_ <= generation) {
                if (transaction) {
                    hideOverlayLocked(transaction);
                } else {
                    hideDetachedOverlayLocked();
                }
            }
        }
        scheduleIdleCleanup(generation);
    }

private:
    void hideOverlayLocked(void* transaction) {
        ASurfaceTransaction* nativeTx = display_.nativeTxMut(transaction);
        ASurfaceControl* asOverlay = display_.asNativeSurface(overlaySurface_);
        if (nativeTx && asOverlay) {
            display_.txSetBuffer(nativeTx, asOverlay, nullptr, -1);
            if (display_.txSetVisibility) {
                display_.txSetVisibility(nativeTx, asOverlay, ASURFACE_TRANSACTION_VISIBILITY_HIDE);
            }
        }
        display_.txHide(transaction, overlaySurface_);
        overlayVisible_ = false;
    }

    static void computeCrop(const WindowFrame& appFrame, const GenieWarp& genie,
                            float sourceWidth, float sourceHeight, float& outCropTop,
                            float& outCropH) {
        const float height = std::max(genie.botY - genie.topY, 1.f);
        const float aspect = std::max(sourceHeight, 1.f) / std::max(sourceWidth, 1.f);
        const float naturalH =
                std::max(appFrame.width, 1.f) * aspect * std::max(genie.stretchY, 1e-3f);
        outCropH = std::clamp(height / std::max(naturalH, 1.f), 1e-3f, 1.f);
        outCropTop = (1.f - outCropH) * std::clamp(genie.cropAnchorY, 0.f, 1.f);
    }

    void applyNativeOverlayParamsLocked(ASurfaceTransaction* nativeTx, ASurfaceControl* asOverlay,
                                        uint64_t generation, RenderResult& res) {
        if (res.lease) {
            // May release synchronously when a transaction replaces an unlatched buffer.
            display_.txSetBufferWithRelease(nativeTx, asOverlay, res.ahb, res.fenceFd,
                                            res.lease.release(), BufferLease::released);
        } else {
            display_.txSetBuffer(nativeTx, asOverlay, res.ahb, res.fenceFd);
        }
        res.fenceFd = -1;
        display_.txSetTransparency(nativeTx, asOverlay,
                                   ASURFACE_TRANSACTION_TRANSPARENCY_TRANSLUCENT);
        if (display_.txSetBufferDataSpace) {
            display_.txSetBufferDataSpace(nativeTx, asOverlay, ADATASPACE_SRGB);
        }
        if (display_.txSetBufferAlpha) {
            display_.txSetBufferAlpha(nativeTx, asOverlay, 1.0f);
        }
        if (display_.txSetPosition) {
            display_.txSetPosition(nativeTx, asOverlay, 0, 0);
        }
        if (hostSurface_ && display_.txReparent &&
            (reparentedGen_ != generation || lastReparentedHost_ != hostSurface_)) {
            display_.txReparent(nativeTx, asOverlay, hostSurface_);
            lastReparentedHost_ = hostSurface_;
            reparentedGen_ = generation;
            if (!loggedHostReparent_) {
                loggedHostReparent_ = true;
                __android_log_print(ANDROID_LOG_INFO, kLogTag,
                                    "Genie reparented overlay=%p host=%p gen=%llu",
                                    asOverlay, hostSurface_,
                                    static_cast<unsigned long long>(generation));
            }
        }
    }

    void renderStandaloneFrame(uint64_t generation) {
        WindowFrame appFrame{};
        GenieWarp genie{};
        float srcW = 0.f;
        float srcH = 0.f;
        bool detached = false;
        if (!stepStandaloneGenie(generation, &appFrame, &genie, &srcW, &srcH, &detached)) {
            std::lock_guard lock(stateLock_);
            if (standaloneGen_ == generation) {
                standaloneActive_ = false;
                standaloneForce_ = false;
                standaloneGen_ = 0;
            }
            return;
        }
        {
            std::lock_guard lock(stateLock_);
            if (renderReq_.pending || standaloneGen_ != generation || !standaloneActive_) {
                return;
            }
        }

        float cropTop = 0.f;
        float cropH = 1.f;
        computeCrop(appFrame, genie, srcW, srcH, cropTop, cropH);

        RenderRequest req{};
        req.generation = generation;
        req.genie = genie;
        req.cropTop = cropTop;
        req.cropH = cropH;
        {
            std::lock_guard lock(stateLock_);
            req.seq = ++renderSeq_;
        }
        RenderResult res = executeRender(req);
        if (!res.ok || !res.ahb) {
            if (res.fenceFd >= 0) close(res.fenceFd);
            return;
        }

        std::lock_guard overlayLock(overlayLock_);
        if (!ensureOverlaySurfaceLocked()) {
            if (res.fenceFd >= 0) close(res.fenceFd);
            return;
        }
        refreshHostSurfaceLocked(generation, /*preferMainSurface=*/detached);
        if (display_.txReparent && !hostSurface_) {
            if (res.fenceFd >= 0) close(res.fenceFd);
            return;
        }
        ASurfaceControl* asOverlay = display_.asNativeSurface(overlaySurface_);
        ASurfaceTransaction* tx = display_.txCreate();
        if (!tx || !asOverlay) {
            if (tx) display_.txDelete(tx);
            if (res.fenceFd >= 0) close(res.fenceFd);
            return;
        }
        const int32_t w = fboWidth_.load(std::memory_order_acquire);
        const int32_t h = fboHeight_.load(std::memory_order_acquire);
        applyNativeOverlayParamsLocked(tx, asOverlay, generation, res);
        if (display_.txSetCrop && w > 0 && h > 0) {
            display_.txSetCrop(tx, asOverlay, ARect{0, 0, w, h});
        }
        if (detached && display_.txSetZOrder) {
            display_.txSetZOrder(tx, asOverlay, 0x7ffffff0);
        }
        if (display_.txSetVisibility) {
            display_.txSetVisibility(tx, asOverlay, ASURFACE_TRANSACTION_VISIBILITY_SHOW);
        }
        display_.txApply(tx);
        display_.txDelete(tx);
        overlayVisible_ = true;
        visibleGen_ = generation;
    }

    bool ensureOverlaySurfaceLocked() {
        if (overlaySurface_ && display_.surfaceValid(overlaySurface_)) return true;
        if (overlaySurface_) {
            display_.surfaceDestruct(overlaySurface_);
            overlaySurface_ = nullptr;
            overlayVisible_ = false;
            lastReparentedHost_ = nullptr;
            reparentedGen_ = 0;
        }
        const MainSurfaceResult main = display_.getMainSurface();
        void* mainSurface = (main.tag == 0 && main.surface && display_.surfaceValid(main.surface))
                                    ? main.surface
                                    : nullptr;
        void* builder = display_.builderDefault();
        if (!builder) {
            if (main.tag == 0 && main.surface) display_.surfaceDestruct(main.surface);
            return false;
        }
        if (mainSurface) {
            display_.builderSetParent(builder, mainSurface);
        }
        display_.builderSetFlags(builder, kOverlayFlags);
        display_.builderSetFormat(builder, kRgba8888Format);
        display_.builderSetHidden(builder, true);
        display_.builderSetOpaque(builder, false);
        BuildResult res = display_.builderBuild(builder);
        if (res.tag != 0) {
            __android_log_print(ANDROID_LOG_WARN, kLogTag, "Genie surface build failed tag=%d",
                                res.tag);
            display_.builderSetName(builder, res.error);
            display_.builderDestruct(builder);
            if (main.tag == 0 && main.surface) display_.surfaceDestruct(main.surface);
            return false;
        }
        display_.builderDestruct(builder);
        if (main.tag == 0 && main.surface) display_.surfaceDestruct(main.surface);
        if (!res.surface || !display_.surfaceValid(res.surface)) {
            if (res.surface) display_.surfaceDestruct(res.surface);
            return false;
        }
        overlaySurface_ = res.surface;
        lastReparentedHost_ = nullptr;
        reparentedGen_ = 0;
        return true;
    }

    ASurfaceControl* acquireJavaGenieHostLocked() const {
        if (!display_.jniGetCreatedJavaVMs || !display_.scFromJava || !display_.scRelease ||
            !display_.txReparent) {
            return nullptr;
        }
        JavaVM* vm = nullptr;
        jsize vmCount = 0;
        if (display_.jniGetCreatedJavaVMs(&vm, 1, &vmCount) != JNI_OK || !vm || vmCount <= 0) {
            return nullptr;
        }
        JNIEnv* env = nullptr;
        bool attached = false;
        jint envState = vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
        if (envState == JNI_EDETACHED) {
            JavaVMAttachArgs args{JNI_VERSION_1_6, nullptr, nullptr};
            if (vm->AttachCurrentThread(&env, &args) != JNI_OK || !env) {
                return nullptr;
            }
            attached = true;
        } else if (envState != JNI_OK || !env) {
            return nullptr;
        }

        auto finish = [&](ASurfaceControl* result) -> ASurfaceControl* {
            if (attached) vm->DetachCurrentThread();
            return result;
        };

        if (env->PushLocalFrame(16) != JNI_OK) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            return finish(nullptr);
        }

        ASurfaceControl* hostSc = nullptr;
        jclass intentClass = env->FindClass("android/content/Intent");
        jclass scClass = env->FindClass("android/view/SurfaceControl");
        if (env->ExceptionCheck() || !intentClass || !scClass) {
            env->ExceptionClear();
            env->PopLocalFrame(nullptr);
            return finish(nullptr);
        }

        jmethodID parseUri = env->GetStaticMethodID(
                intentClass, "parseUri", "(Ljava/lang/String;I)Landroid/content/Intent;");
        jmethodID getParcelable = env->GetMethodID(
                intentClass, "getParcelableExtra",
                "(Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/Object;");
        jmethodID scIsValid = env->GetMethodID(scClass, "isValid", "()Z");
        if (env->ExceptionCheck() || !parseUri || !getParcelable || !scIsValid) {
            env->ExceptionClear();
            env->PopLocalFrame(nullptr);
            return finish(nullptr);
        }

        jstring uriStr = env->NewStringUTF("island://genie-host");
        jstring extraStr = env->NewStringUTF("host");
        jobject intentObj = uriStr ? env->CallStaticObjectMethod(
                                             intentClass, parseUri, uriStr, jint{0})
                                   : nullptr;
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            intentObj = nullptr;
        }
        jobject hostObj = (intentObj && extraStr)
                                  ? env->CallObjectMethod(intentObj, getParcelable, extraStr, scClass)
                                  : nullptr;
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            hostObj = nullptr;
        }
        if (hostObj && env->CallBooleanMethod(hostObj, scIsValid) == JNI_TRUE &&
            !env->ExceptionCheck()) {
            hostSc = display_.scFromJava(env, hostObj);
        } else if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }

        env->PopLocalFrame(nullptr);
        return finish(hostSc);
    }

    ASurfaceControl* acquireMainSurfaceHostLocked(int32_t& outLayerId) const {
        outLayerId = -1;
        if (!display_.scAcquire || !display_.scRelease || !display_.getMainSurface ||
            !display_.surfaceValid || !display_.surfaceDestruct || !display_.asNativeSurface) {
            return nullptr;
        }
        const MainSurfaceResult main = display_.getMainSurface();
        if (main.tag != 0 || !main.surface) return nullptr;
        ASurfaceControl* asHost = nullptr;
        if (display_.surfaceValid(main.surface)) {
            outLayerId = display_.surfaceLayerId ? display_.surfaceLayerId(main.surface) : -1;
            asHost = display_.asNativeSurface(main.surface);
            if (asHost) display_.scAcquire(asHost);
        }
        display_.surfaceDestruct(main.surface);
        return asHost;
    }

    ASurfaceControl* acquireTransitionHostLocked(uint64_t& outSeq, int32_t& outLayerId) const {
        outSeq = 0;
        outLayerId = -1;
        if (!display_.scAcquire || !display_.scRelease) return nullptr;
        const auto now = std::chrono::steady_clock::now();
        std::lock_guard lock(transitionHostLock_);
        if (!transitionHost_ || (now - transitionHostAt_) > kTransitionHostMaxAge) {
            return nullptr;
        }
        outSeq = transitionHostSeq_;
        outLayerId = transitionHostLayerId_;
        display_.scAcquire(transitionHost_);
        return transitionHost_;
    }

    ASurfaceControl* acquireHostByKindLocked(HostKind kind, uint64_t& outSeq,
                                             int32_t& outLayerId) const {
        outSeq = 0;
        outLayerId = -1;
        switch (kind) {
            case HostKind::kTransitionRoot:
                return acquireTransitionHostLocked(outSeq, outLayerId);
            case HostKind::kJavaHost:
                return acquireJavaGenieHostLocked();
            case HostKind::kMainSurface:
                return acquireMainSurfaceHostLocked(outLayerId);
            case HostKind::kNone:
                break;
        }
        return nullptr;
    }

    ASurfaceControl* selectHostCandidateLocked(bool preferMainSurface, HostKind& outKind,
                                               uint64_t& outSeq, int32_t& outLayerId) const {
        static constexpr HostKind kActiveOrder[3] = {
                HostKind::kTransitionRoot, HostKind::kJavaHost, HostKind::kMainSurface};
        static constexpr HostKind kDetachedOrder[3] = {
                HostKind::kMainSurface, HostKind::kTransitionRoot, HostKind::kJavaHost};
        const HostKind* order = preferMainSurface ? kDetachedOrder : kActiveOrder;
        for (int i = 0; i < 3; ++i) {
            if (ASurfaceControl* host = acquireHostByKindLocked(order[i], outSeq, outLayerId)) {
                outKind = order[i];
                return host;
            }
        }
        outKind = HostKind::kNone;
        return nullptr;
    }

    void refreshHostSurfaceLocked(uint64_t generation, bool preferMainSurface) {
        if (generation != hostAttemptGen_) {
            hostAttemptGen_ = generation;
            hostRetryCooldown_ = 0;
            mainFallbackGen_ = 0;
        }
        bool hasPendingTransition = false;
        {
            std::lock_guard lock(transitionHostLock_);
            hasPendingTransition =
                    transitionHost_ && transitionHostSeq_ != consumedTransitionSeq_;
        }
        const bool wantMainFallback = preferMainSurface &&
                                      hostKind_ != HostKind::kMainSurface &&
                                      mainFallbackGen_ != generation;
        const bool wantTransitionUpgrade = !preferMainSurface && hasPendingTransition;
        if (hostSurface_ && hostFetchedGen_ == generation && !wantMainFallback &&
            !wantTransitionUpgrade) {
            return;
        }
        if (!hostSurface_ && !hasPendingTransition && hostRetryCooldown_ > 0) {
            --hostRetryCooldown_;
            return;
        }
        if (preferMainSurface) mainFallbackGen_ = generation;

        HostKind nextKind = HostKind::kNone;
        uint64_t seq = 0;
        int32_t layerId = -1;
        ASurfaceControl* next =
                selectHostCandidateLocked(preferMainSurface, nextKind, seq, layerId);
        if (!next) {
            if (!hostSurface_) hostRetryCooldown_ = 15;
            return;
        }
        hostRetryCooldown_ = 0;
        hostFetchedGen_ = generation;
        if (nextKind == HostKind::kTransitionRoot) {
            consumedTransitionSeq_ = seq;
        }
        const bool kindChanged = (nextKind != hostKind_);
        if (next != hostSurface_) {
            if (hostSurface_) {
                if (lastReparentedHost_ == hostSurface_) {
                    lastReparentedHost_ = nullptr;
                }
                display_.scRelease(hostSurface_);
            }
            hostSurface_ = next;
        } else {
            display_.scRelease(next);
        }
        hostKind_ = nextKind;
        hostLayerId_ = layerId;
        if (hostLoggedGen_ != generation || kindChanged) {
            hostLoggedGen_ = generation;
            __android_log_print(ANDROID_LOG_INFO, kLogTag,
                                "Genie host=%s ptr=%p layer=%d detached=%d gen=%llu",
                                hostKindName(hostKind_), hostSurface_, hostLayerId_,
                                preferMainSurface ? 1 : 0,
                                static_cast<unsigned long long>(generation));
        }
    }

    void releaseStaleHosts() {
        ASurfaceControl* oldHost = nullptr;
        ASurfaceControl* oldTrans = nullptr;
        {
            std::lock_guard overlayLock(overlayLock_);
            if (!overlayVisible_ && hostSurface_) {
                oldHost = hostSurface_;
                hostSurface_ = nullptr;
                lastReparentedHost_ = nullptr;
                hostKind_ = HostKind::kNone;
                hostLayerId_ = -1;
                hostAttemptGen_ = 0;
                hostFetchedGen_ = 0;
                hostLoggedGen_ = 0;
                reparentedGen_ = 0;
                mainFallbackGen_ = 0;
            }
            const auto now = std::chrono::steady_clock::now();
            std::lock_guard transLock(transitionHostLock_);
            if (transitionHost_ && (now - transitionHostAt_) >= kIdleReleaseDelay) {
                oldTrans = transitionHost_;
                transitionHost_ = nullptr;
                transitionHostLayerId_ = -1;
            }
        }
        if (oldHost && display_.scRelease) display_.scRelease(oldHost);
        if (oldTrans && display_.scRelease) display_.scRelease(oldTrans);
    }

    void hideDetachedOverlayLocked() {
        ASurfaceControl* asOverlay = display_.asNativeSurface(overlaySurface_);
        ASurfaceTransaction* tx = display_.txCreate();
        if (tx && asOverlay) {
            display_.txSetVisibility(tx, asOverlay, ASURFACE_TRANSACTION_VISIBILITY_HIDE);
            display_.txSetBuffer(tx, asOverlay, nullptr, -1);
            display_.txApply(tx);
        }
        if (tx) display_.txDelete(tx);
        overlayVisible_ = false;
    }

    void scheduleIdleCleanup(uint64_t generation) {
        if (captureReadyGen_.load(std::memory_order_acquire) <= generation) {
            captureReadyGen_.store(0, std::memory_order_release);
        }
        {
            std::lock_guard lock(stateLock_);
            if (captureReq_.generation <= generation) {
                if (captureReq_.layerHandle) {
                    decStrongVbase(gui_, captureReq_.layerHandle, &captureReq_.layerHandle);
                    captureReq_.layerHandle = nullptr;
                }
                captureReq_.pending = false;
            }
            if (renderReq_.generation <= generation) renderReq_.pending = false;
            if (standaloneGen_ <= generation) {
                standaloneActive_ = false;
                standaloneForce_ = false;
                standaloneGen_ = 0;
            }
            idleReleasePending_ = true;
            idleDeadline_ = std::chrono::steady_clock::now() + kIdleReleaseDelay;
        }
        workerCv_.notify_one();
    }

    bool initEglOnWorker() {
        if (eglReady_) return true;
        dpy_ = gles_.getDisplay(EGL_DEFAULT_DISPLAY);
        if (dpy_ == EGL_NO_DISPLAY || !gles_.initialize(dpy_, nullptr, nullptr)) return false;

        EGLint cfgAttribs[] = {
                EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
                EGL_SURFACE_TYPE,    EGL_PBUFFER_BIT,
                EGL_RED_SIZE,        8,
                EGL_GREEN_SIZE,      8,
                EGL_BLUE_SIZE,       8,
                EGL_ALPHA_SIZE,      8,
                EGL_NONE,
        };
        EGLConfig cfg = nullptr;
        EGLint count = 0;
        if (!gles_.chooseConfig(dpy_, cfgAttribs, &cfg, 1, &count) || count == 0) {
            cfgAttribs[1] = EGL_OPENGL_ES2_BIT;
            if (!gles_.chooseConfig(dpy_, cfgAttribs, &cfg, 1, &count) || count == 0) return false;
        }
        const EGLint ctxAttribs[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
        ctx_ = gles_.createContext(dpy_, cfg, EGL_NO_CONTEXT, ctxAttribs);
        if (ctx_ == EGL_NO_CONTEXT) return false;

        if (!gles_.makeCurrent(dpy_, EGL_NO_SURFACE, EGL_NO_SURFACE, ctx_)) {
            const EGLint pbAttribs[] = {EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE};
            pbuffer_ = gles_.createPbufferSurface(dpy_, cfg, pbAttribs);
            if (pbuffer_ == EGL_NO_SURFACE ||
                !gles_.makeCurrent(dpy_, pbuffer_, pbuffer_, ctx_)) {
                return false;
            }
        }

        program_ = linkProgram(gles_, kVertexShader300, kFragmentShader300);
        if (!program_) program_ = linkProgram(gles_, kVertexShader100, kFragmentShader100);
        if (!program_) {
            __android_log_print(ANDROID_LOG_WARN, kLogTag, "Genie shader compile/link failed");
            return false;
        }

        aPosLoc_ = gles_.getAttribLocation(program_, "aPos");
        uScreenLoc_ = gles_.getUniformLocation(program_, "uScreen");
        uTexLoc_ = gles_.getUniformLocation(program_, "uTex");
        uTopYLoc_ = gles_.getUniformLocation(program_, "uTopY");
        uBotYLoc_ = gles_.getUniformLocation(program_, "uBotY");
        uTopCXLoc_ = gles_.getUniformLocation(program_, "uTopCX");
        uTopWLoc_ = gles_.getUniformLocation(program_, "uTopW");
        uBotCXLoc_ = gles_.getUniformLocation(program_, "uBotCX");
        uBotWLoc_ = gles_.getUniformLocation(program_, "uBotW");
        uRadiusLoc_ = gles_.getUniformLocation(program_, "uRadius");
        uAlphaLoc_ = gles_.getUniformLocation(program_, "uAlpha");
        uCropTopLoc_ = gles_.getUniformLocation(program_, "uCropTop");
        uCropHLoc_ = gles_.getUniformLocation(program_, "uCropH");
        uBlurPxLoc_ = gles_.getUniformLocation(program_, "uBlurPx");
        uOpeningLoc_ = gles_.getUniformLocation(program_, "uOpening");
        uEdgeFeatherLoc_ = gles_.getUniformLocation(program_, "uEdgeFeather");
        if (aPosLoc_ < 0 || uTexLoc_ < 0) return false;

        eglReady_ = true;
        return true;
    }

    void releaseCaptureTexture() {
        if (capFenceFd_ >= 0) {
            close(capFenceFd_);
            capFenceFd_ = -1;
        }
        if (capTex_) {
            gles_.deleteTextures(1, &capTex_);
            capTex_ = 0;
        }
        if (capImage_ != EGL_NO_IMAGE_KHR) {
            gles_.destroyImageKhr(dpy_, capImage_);
            capImage_ = EGL_NO_IMAGE_KHR;
        }
        if (capAhb_) {
            display_.ahbRelease(capAhb_);
            capAhb_ = nullptr;
        }
        captureReadyGen_.store(0, std::memory_order_release);
    }

    void releaseSlot(SlotBuffer& slot) {
        if (slot.fbo) gles_.deleteFramebuffers(1, &slot.fbo);
        if (slot.tex) gles_.deleteTextures(1, &slot.tex);
        if (slot.image != EGL_NO_IMAGE_KHR) gles_.destroyImageKhr(dpy_, slot.image);
        slot.access.reset();
        if (slot.ahb) display_.ahbRelease(slot.ahb);
        slot = {};
    }

    void releaseOutputSlots() {
        releaseProbeTargets();
        for (auto& slot : slots_) releaseSlot(slot);
        fboWidth_.store(0, std::memory_order_release);
        fboHeight_.store(0, std::memory_order_release);
        allocatedSlots_ = nextSlot_ = 0;
        disableExtraSlots_ = false;
    }

    bool allocateOutputSlot(SlotBuffer& slot, int32_t width, int32_t height) {
        AHardwareBuffer_Desc desc{};
        desc.width = static_cast<uint32_t>(width);
        desc.height = static_cast<uint32_t>(height);
        desc.layers = 1;
        desc.format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
        desc.usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
                     AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT |
                     AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY;
        if (display_.ahbAlloc(&desc, &slot.ahb) != 0 || !slot.ahb) {
            releaseSlot(slot);
            return false;
        }
        if (display_.txSetBufferWithRelease) {
            slot.access = std::make_shared<BufferAccess>(
                    slot.ahb, display_.ahbAcquire, display_.ahbRelease);
        }
        const EGLint imgAttribs[] = {EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE};
        const EGLClientBuffer clientBuf = gles_.getNativeClientBuffer(slot.ahb);
        slot.image = clientBuf ? gles_.createImageKhr(dpy_, EGL_NO_CONTEXT,
                                                       EGL_NATIVE_BUFFER_ANDROID,
                                                       clientBuf, imgAttribs)
                               : EGL_NO_IMAGE_KHR;
        if (slot.image == EGL_NO_IMAGE_KHR) {
            releaseSlot(slot);
            return false;
        }
        gles_.genTextures(1, &slot.tex);
        gles_.bindTexture(GL_TEXTURE_2D, slot.tex);
        gles_.texParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        gles_.texParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        gles_.texParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        gles_.texParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        gles_.imageTargetTexture2D(GL_TEXTURE_2D, slot.image);
        gles_.genFramebuffers(1, &slot.fbo);
        gles_.bindFramebuffer(GL_FRAMEBUFFER, slot.fbo);
        gles_.framebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, slot.tex, 0);
        const bool complete = slot.tex && slot.fbo &&
                gles_.checkFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE;
        gles_.bindFramebuffer(GL_FRAMEBUFFER, 0);
        if (!complete) releaseSlot(slot);
        return complete;
    }

    bool ensureOutputSlots(int32_t width, int32_t height) {
        if (width <= 0 || height <= 0) return false;
        if (fboWidth_.load(std::memory_order_relaxed) == width &&
            fboHeight_.load(std::memory_order_relaxed) == height && allocatedSlots_ != 0) {
            return true;
        }
        releaseOutputSlots();
        const int base = display_.txSetBufferWithRelease ? kFencedOverlaySlots : kLegacySlotCount;
        for (int i = 0; i < base; ++i) {
            if (!allocateOutputSlot(slots_[i], width, height)) {
                __android_log_print(ANDROID_LOG_WARN, kLogTag, "Genie output pool allocation failed %dx%d",
                                    width, height);
                releaseOutputSlots();
                return false;
            }
            ++allocatedSlots_;
        }
        fboWidth_.store(width, std::memory_order_release);
        fboHeight_.store(height, std::memory_order_release);
        return true;
    }

    void executeCapture(uint64_t generation, void* layerHandle, int32_t srcW, int32_t srcH,
                        int32_t fboW, int32_t fboH, bool opening) {
        releaseCaptureTexture();
        if (opening) {
            checkedOpeningGen_ = 0;
            openingDrawable_ = false;
            openingRejectedCaptureGen_.store(0, std::memory_order_release);
        }
        if (!initEglOnWorker() || !ensureOutputSlots(fboW, fboH)) {
            decStrongVbase(gui_, layerHandle, &layerHandle);
            return;
        }

        SpOut composer = gui_.getComposer();
        void* composerPtr = composer.ptr;
        composer.ptr = nullptr;
        if (!composerPtr) {
            decStrongVbase(gui_, layerHandle, &layerHandle);
            return;
        }

        LayerCaptureArgsRaw args{};
        auto* raw = args.data;
        *reinterpret_cast<const void**>(raw + 0x00) = vtablePtr(gui_.layerArgsVtbl);
        *reinterpret_cast<const void**>(raw + 0x08) = vtablePtr(gui_.captureArgsVtbl);
        *reinterpret_cast<int32_t*>(raw + 0x10) = kRgba8888Format;
        *reinterpret_cast<const void**>(raw + 0x18) = vtablePtr(gui_.rectVtbl);
        *reinterpret_cast<int32_t*>(raw + 0x20) = 0;
        *reinterpret_cast<int32_t*>(raw + 0x24) = 0;
        *reinterpret_cast<int32_t*>(raw + 0x28) = srcW;
        *reinterpret_cast<int32_t*>(raw + 0x2c) = srcH;
        *reinterpret_cast<float*>(raw + 0x30) = kCaptureScale;
        *reinterpret_cast<float*>(raw + 0x34) = kCaptureScale;
        raw[0x38] = 0;
        *reinterpret_cast<int32_t*>(raw + 0x3c) = -1;
        *reinterpret_cast<int32_t*>(raw + 0x40) = 0;
        raw[0x44] = 0;
        *reinterpret_cast<void**>(raw + 0xc8) = layerHandle;
        // LayerCaptureArgs.childrenOnly: the opening leash itself is initially
        // hidden and cropped to pill size. Capture its children in local space.
        raw[0xd0] = opening ? 1 : 0;

        ScreenCaptureResultsRaw results{};
        auto* r = results.data;
        *reinterpret_cast<const void**>(r + 0x00) = vtablePtr(gui_.resultsVtbl);
        *reinterpret_cast<int32_t*>(r + 0x38) = 0;
        *reinterpret_cast<uint32_t*>(r + 0x44) = 0x08810000u;
        *reinterpret_cast<float*>(r + 0x50) = 1.f;

        BinderStatus status = gui_.captureLayersSync(composerPtr, raw, r);
        const bool ok = status.exception == 0 && status.error == 0;
        if (gui_.destroyString8) gui_.destroyString8(&status.message);
        decStrongVbase(gui_, composerPtr, &composerPtr);
        decStrongVbase(gui_, layerHandle, &layerHandle);

        void* gb = *reinterpret_cast<void**>(r + 0x08);
        void* fence = *reinterpret_cast<void**>(r + 0x10);
        const int32_t fenceStatus = *reinterpret_cast<int32_t*>(r + 0x18);
        int dupFd = -1;
        if (fenceStatus == 0 && fence) {
            dupFd = gui_.fenceDup(fence);
            decLightRefFence(fence);
        }

        AHardwareBuffer* ahb = nullptr;
        if (ok && gb) {
            ahb = gui_.toAhb(gb);
            if (ahb) display_.ahbAcquire(ahb);
        } else {
            __android_log_print(ANDROID_LOG_WARN, kLogTag,
                                "Genie captureLayersSync failed exc=%d err=%d gb=%d",
                                status.exception, status.error, gb != nullptr);
        }
        if (gb) decStrongDirect(gui_, gb, r + 0x08);
        if (!ahb) {
            if (opening) noteOpenDiag(OpenDiag::CaptureFailed, status.exception, status.error);
            if (dupFd >= 0) close(dupFd);
            return;
        }

        const EGLint imgAttribs[] = {EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE};
        EGLClientBuffer capClient = gles_.getNativeClientBuffer(ahb);
        EGLImageKHR img = capClient ? gles_.createImageKhr(dpy_, EGL_NO_CONTEXT,
                                                          EGL_NATIVE_BUFFER_ANDROID,
                                                          capClient, imgAttribs)
                                    : EGL_NO_IMAGE_KHR;
        if (img == EGL_NO_IMAGE_KHR) {
            if (opening) noteOpenDiag(OpenDiag::CaptureFailed, -1);
            __android_log_print(ANDROID_LOG_WARN, kLogTag,
                                "Genie cap EGLImage failed err=0x%x client=%d",
                                gles_.getError(), capClient != nullptr);
            display_.ahbRelease(ahb);
            if (dupFd >= 0) close(dupFd);
            return;
        }

        GLuint tex = 0;
        gles_.genTextures(1, &tex);
        gles_.bindTexture(GL_TEXTURE_EXTERNAL_OES, tex);
        gles_.texParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        gles_.texParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        gles_.texParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        gles_.texParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        gles_.imageTargetTexture2D(GL_TEXTURE_EXTERNAL_OES, img);

        capAhb_ = ahb;
        capImage_ = img;
        capTex_ = tex;
        capFenceFd_ = dupFd;
        captureReadyGen_.store(generation, std::memory_order_release);
        if (opening) noteOpenDiag(OpenDiag::CaptureTextureReady);
        if (!loggedCaptureOk_) {
            loggedCaptureOk_ = true;
            AHardwareBuffer_Desc cd{};
            display_.ahbDescribe(ahb, &cd);
            __android_log_print(ANDROID_LOG_INFO, kLogTag,
                                "Genie capture ready %dx%d -> %dx%d fd=%d cap=%ux%u fmt=%u usage=0x%llx glErr=0x%x",
                                srcW, srcH, fboW, fboH, dupFd, cd.width, cd.height, cd.format,
                                static_cast<unsigned long long>(cd.usage), gles_.glError());
        }
    }

    void drawCapturedQuad(const float (&quad)[8], int viewportW, int viewportH,
                         const GenieWarp& g, float cropTop, float cropH) {
        gles_.useProgram(program_);
        gles_.uniform2f(uScreenLoc_, static_cast<float>(viewportW), static_cast<float>(viewportH));
        gles_.activeTexture(GL_TEXTURE0);
        gles_.bindTexture(GL_TEXTURE_EXTERNAL_OES, capTex_);
        gles_.uniform1i(uTexLoc_, 0);
        gles_.uniform1f(uTopYLoc_, g.topY);
        gles_.uniform1f(uBotYLoc_, g.botY);
        gles_.uniform1f(uTopCXLoc_, g.topCenterX);
        gles_.uniform1f(uTopWLoc_, g.topWidth);
        gles_.uniform1f(uBotCXLoc_, g.botCenterX);
        gles_.uniform1f(uBotWLoc_, g.botWidth);
        gles_.uniform1f(uRadiusLoc_, g.radius);
        gles_.uniform1f(uAlphaLoc_, g.alpha);
        gles_.uniform1f(uCropTopLoc_, cropTop);
        gles_.uniform1f(uCropHLoc_, cropH);
        gles_.uniform1f(uBlurPxLoc_, g.blurPx);
        gles_.uniform1f(uOpeningLoc_, g.opening ? 1.f : 0.f);
        gles_.uniform1f(uEdgeFeatherLoc_, openingEdgeFeatherPx(g));
        gles_.enableVertexAttribArray(static_cast<GLuint>(aPosLoc_));
        gles_.vertexAttribPointer(static_cast<GLuint>(aPosLoc_), 2, GL_FLOAT, GL_FALSE, 0, quad);
        gles_.drawArrays(GL_TRIANGLE_STRIP, 0, 4);
        gles_.disableVertexAttribArray(static_cast<GLuint>(aPosLoc_));
    }

    void releaseProbeTargets() {
        if (probeFbo_) gles_.deleteFramebuffers(1, &probeFbo_);
        if (probeTex_) gles_.deleteTextures(1, &probeTex_);
        probeFbo_ = 0;
        probeTex_ = 0;
    }

    bool ensureProbeTargets() {
        if (probeFbo_) return true;
        if (!gles_.texImage2D) return false;
        gles_.genTextures(1, &probeTex_);
        gles_.bindTexture(GL_TEXTURE_2D, probeTex_);
        gles_.texParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        gles_.texParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        gles_.texImage2D(GL_TEXTURE_2D, 0, GL_RGBA, kCaptureProbeSize, kCaptureProbeSize,
                         0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
        gles_.genFramebuffers(1, &probeFbo_);
        gles_.bindFramebuffer(GL_FRAMEBUFFER, probeFbo_);
        gles_.framebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, probeTex_, 0);
        if (!probeTex_ || !probeFbo_ ||
            gles_.checkFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
            gles_.bindFramebuffer(GL_FRAMEBUFFER, 0);
            releaseProbeTargets();
            return false;
        }
        return true;
    }

    bool probeOpeningCapture(uint64_t generation) {
        CaptureQuality quality{};
        if (!ensureProbeTargets()) {
            noteOpenDiag(OpenDiag::CaptureFailed, 7);  // dedicated probe target unavailable
        } else {
            // This FBO is never submitted to SurfaceFlinger. Sample the source
            // with all texture coordinates, no crop/blur/low seed alpha.
            gles_.bindFramebuffer(GL_FRAMEBUFFER, probeFbo_);
            gles_.viewport(0, 0, kCaptureProbeSize, kCaptureProbeSize);
            gles_.disable(GL_BLEND);
            gles_.disable(GL_SCISSOR_TEST);
            gles_.clearColor(0.f, 0.f, 0.f, 0.f);
            gles_.clear(GL_COLOR_BUFFER_BIT);
            const float edge = kCaptureProbeSize;
            const float quad[8] = {0.f, 0.f, edge, 0.f, 0.f, edge, edge, edge};
            GenieWarp rect{};
            rect.botY = edge;
            rect.topCenterX = rect.botCenterX = edge * .5f;
            rect.topWidth = rect.botWidth = edge;
            rect.alpha = 1.f;
            drawCapturedQuad(quad, kCaptureProbeSize, kCaptureProbeSize, rect, 0.f, 1.f);

            CaptureProbe pixels{};
            gles_.readPixels(0, 0, kCaptureProbeSize, kCaptureProbeSize,
                             GL_RGBA, GL_UNSIGNED_BYTE, pixels.data());
            const GLenum error = gles_.glError();
            gles_.clear(GL_COLOR_BUFFER_BIT);
            gles_.bindFramebuffer(GL_FRAMEBUFFER, 0);
            if (error == GL_NO_ERROR) {
                quality = measureCaptureQuality(pixels);
            } else {
                noteOpenDiag(OpenDiag::CaptureFailed, 8, static_cast<int>(error));
            }
        }
        checkedOpeningGen_ = generation;
        openingDrawable_ = quality.usable();
        if (!openingDrawable_) {
            openingRejectedCaptureGen_.store(generation, std::memory_order_release);
            noteOpenDiag(OpenDiag::CaptureBlank, quality.coveredPercent, quality.spread);
        }
        return openingDrawable_;
    }

    RenderResult executeRender(const RenderRequest& req) {
        RenderResult res{};
        res.seq = req.seq;
        res.generation = req.generation;
        res.queuedNs = req.queuedNs;
        res.pose = req.genie;
        const int32_t fboW = fboWidth_.load(std::memory_order_relaxed);
        const int32_t fboH = fboHeight_.load(std::memory_order_relaxed);
        if (!eglReady_ || !capTex_ ||
            captureReadyGen_.load(std::memory_order_acquire) != req.generation ||
            fboW <= 0 || fboH <= 0) {
            return res;
        }

        if (req.genie.opening && checkedOpeningGen_ == req.generation && !openingDrawable_) {
            return res;
        }
        const int base = display_.txSetBufferWithRelease ? kFencedOverlaySlots : kLegacySlotCount;
        const int slotCount = req.genie.opening ? allocatedSlots_ : std::min(allocatedSlots_, base);
        if (slotCount <= 0) return res;
        nextSlot_ %= slotCount;
        SlotBuffer* available = nullptr;
        const auto isSignaled = [](int fd) { return fenceSignaled(fd); };
        const auto closeFence = [](int fd) { close(fd); };
        for (int i = 0; i < slotCount; ++i) {
            auto& candidate = slots_[nextSlot_];
            nextSlot_ = (nextSlot_ + 1) % slotCount;
            if (!candidate.fbo || !candidate.ahb ||
                (candidate.access && !candidate.access->fence.acquire(isSignaled, closeFence))) continue;
            available = &candidate;
            break;
        }
        if (!available && req.genie.opening && !disableExtraSlots_ &&
            display_.txSetBufferWithRelease && allocatedSlots_ < openingOverlaySlotLimit(fboW, fboH)) {
            // Expand only when all released-state checks fail. GLES allocation
            // is on this worker; the desktop and compositor are never blocked.
            auto& extra = slots_[allocatedSlots_];
            if (allocateOutputSlot(extra, fboW, fboH)) {
                ++allocatedSlots_;
                if (extra.access && extra.access->fence.acquire(isSignaled, closeFence)) {
                    available = &extra;
                    noteOpenDiag(OpenDiag::ProjectionPool, allocatedSlots_);
                }
            } else {
                // Retain the original working pool if optional growth fails.
                disableExtraSlots_ = true;
            }
        }
        // Dropping the projection is safer than overwriting an in-flight frame.
        if (!available) {
            if (req.genie.opening) noteOpenCadence(req.generation, OpenFrameStat::Busy);
            return res;
        }
        SlotBuffer& slot = *available;
        if (slot.access) res.lease = std::make_unique<BufferLease>(slot.access);

        if (capFenceFd_ >= 0) {
            if (gles_.createSyncKhr && gles_.waitSyncKhr && gles_.destroySyncKhr) {
                const EGLint syncAttribs[] = {EGL_SYNC_NATIVE_FENCE_FD_ANDROID, capFenceFd_,
                                              EGL_NONE};
                EGLSyncKHR capSync =
                        gles_.createSyncKhr(dpy_, EGL_SYNC_NATIVE_FENCE_ANDROID, syncAttribs);
                if (capSync != EGL_NO_SYNC_KHR) {
                    capFenceFd_ = -1;
                    gles_.waitSyncKhr(dpy_, capSync, 0);
                    gles_.destroySyncKhr(dpy_, capSync);
                }
            }
            if (capFenceFd_ >= 0) {
                close(capFenceFd_);
                capFenceFd_ = -1;
            }
        }

        const GenieWarp& g = req.genie;
        if (g.opening && checkedOpeningGen_ != req.generation && !probeOpeningCapture(req.generation)) {
            return res;
        }
        const float minLeft = std::min(g.topCenterX - g.topWidth * .5f,
                                       g.botCenterX - g.botWidth * .5f);
        const float maxRight = std::max(g.topCenterX + g.topWidth * .5f,
                                        g.botCenterX + g.botWidth * .5f);
        // Include the full feather in both the drawn quad and its dirty rect.
        const float feather = openingEdgeFeatherPx(g);
        const float maxSlope = (std::abs(g.botCenterX - g.topCenterX) +
                                .5f * std::abs(g.botWidth - g.topWidth)) /
                               std::max(1.f, g.botY - g.topY);
        const float kPad = 4.f + feather * 2.1f * std::hypot(1.f, maxSlope);
        const int qLeft = std::clamp(static_cast<int>(std::floor(minLeft - kPad)), 0, fboW);
        const int qRight = std::clamp(static_cast<int>(std::ceil(maxRight + kPad)), qLeft, fboW);
        const int qTop = std::clamp(static_cast<int>(std::floor(g.topY - kPad)), 0, fboH);
        const int qBottom = std::clamp(static_cast<int>(std::ceil(g.botY + kPad)), qTop, fboH);
        const DirtyRect newDirty{qLeft, qTop, qRight - qLeft, qBottom - qTop};

        gles_.bindFramebuffer(GL_FRAMEBUFFER, slot.fbo);
        gles_.viewport(0, 0, fboW, fboH);
        gles_.disable(GL_BLEND);
        gles_.clearColor(0.f, 0.f, 0.f, 0.f);
        if (slot.needsFullClear) {
            gles_.disable(GL_SCISSOR_TEST);
            gles_.clear(GL_COLOR_BUFFER_BIT);
            slot.needsFullClear = false;
        } else if (slot.dirty.w > 0 && slot.dirty.h > 0) {
            gles_.enable(GL_SCISSOR_TEST);
            gles_.scissor(slot.dirty.x, slot.dirty.y, slot.dirty.w, slot.dirty.h);
            gles_.clear(GL_COLOR_BUFFER_BIT);
            gles_.disable(GL_SCISSOR_TEST);
        }

        if (newDirty.w > 0 && newDirty.h > 0) {
            const float x0 = static_cast<float>(newDirty.x);
            const float x1 = static_cast<float>(newDirty.x + newDirty.w);
            const float y0 = static_cast<float>(newDirty.y);
            const float y1 = static_cast<float>(newDirty.y + newDirty.h);
            const float quad[8] = {x0, y0, x1, y0, x0, y1, x1, y1};

            drawCapturedQuad(quad, fboW, fboH, g, req.cropTop, req.cropH);
            if (!g.opening && !loggedDrawDiag_) {
                loggedDrawDiag_ = true;
                const int cx = std::clamp(static_cast<int>(std::lround(0.5f * (g.topCenterX + g.botCenterX))),
                                          0, fboW - 1);
                const int cy = std::clamp(static_cast<int>(std::lround(0.5f * (g.topY + g.botY))),
                                          0, fboH - 1);
                uint8_t px[4]{};
                gles_.readPixels(cx, cy, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, px);
                __android_log_print(
                        ANDROID_LOG_INFO, kLogTag,
                        "Genie draw diag pos(%d,%d)=rgba(%u,%u,%u,%u) glErr=0x%x box=[%d,%d,%d,%d] top=(%.0f,%.0f,%.0f) bot=(%.0f,%.0f,%.0f) a=%.2f",
                        cx, cy, px[0], px[1], px[2], px[3], gles_.glError(), newDirty.x, newDirty.y,
                        newDirty.w, newDirty.h, g.topY, g.topCenterX, g.topWidth, g.botY,
                        g.botCenterX, g.botWidth, g.alpha);
            }
        }
        slot.dirty = newDirty;
        gles_.bindFramebuffer(GL_FRAMEBUFFER, 0);
        int fenceFd = -1;
        if (gles_.createSyncKhr && gles_.dupNativeFenceFd && gles_.destroySyncKhr) {
            EGLSyncKHR sync = gles_.createSyncKhr(dpy_, EGL_SYNC_NATIVE_FENCE_ANDROID, nullptr);
            gles_.flush();
            if (sync != EGL_NO_SYNC_KHR) {
                fenceFd = gles_.dupNativeFenceFd(dpy_, sync);
                gles_.destroySyncKhr(dpy_, sync);
            }
        }
        // A missing acquire fence is only legal once all producer writes are done.
        // This is the GL worker, never the launcher frame thread.
        if (fenceFd < 0) gles_.finish();

        res.ahb = slot.ahb;
        res.fenceFd = fenceFd;
        res.ok = true;
        if (req.genie.opening) noteOpenCadence(req.generation, OpenFrameStat::Drawn);
        return res;
    }

    void workerLoop() {
        while (true) {
            CaptureRequest cap{};
            RenderRequest ren{};
            bool doIdle = false;
            bool runStandalone = false;
            uint64_t runGen = 0;
            {
                std::unique_lock lock(stateLock_);
                while (!captureReq_.pending && !renderReq_.pending) {
                    const auto now = std::chrono::steady_clock::now();
                    if (standaloneActive_ && standaloneGen_ != 0) {
                        const auto readyAt =
                                standaloneForce_
                                        ? nextStandaloneTick_
                                        : std::max(nextStandaloneTick_,
                                                   lastHostRenderAt_ + std::chrono::milliseconds(16));
                        if (now >= readyAt) {
                            runStandalone = true;
                            runGen = standaloneGen_;
                            nextStandaloneTick_ = now + std::chrono::milliseconds(8);
                            break;
                        }
                        workerCv_.wait_until(lock, readyAt);
                    } else if (idleReleasePending_) {
                        if (workerCv_.wait_until(lock, idleDeadline_) == std::cv_status::timeout &&
                            !captureReq_.pending && !renderReq_.pending &&
                            !(standaloneActive_ && standaloneGen_ != 0) && idleReleasePending_) {
                            doIdle = true;
                            idleReleasePending_ = false;
                            break;
                        }
                    } else {
                        workerCv_.wait(lock);
                    }
                }
                if (captureReq_.pending) {
                    cap = captureReq_;
                    captureReq_.layerHandle = nullptr;
                    captureReq_.pending = false;
                }
                if (renderReq_.pending) {
                    ren = renderReq_;
                    renderReq_.pending = false;
                    runStandalone = false;
                }
            }

            if (doIdle) {
                {
                    std::lock_guard lock(stateLock_);
                    if (renderRes_.fenceFd >= 0) close(renderRes_.fenceFd);
                    renderRes_ = {};
                }
                releaseCaptureTexture();
                releaseOutputSlots();
                releaseStaleHosts();
                continue;
            }
            if (cap.pending) {
                executeCapture(cap.generation, cap.layerHandle, cap.srcWidth, cap.srcHeight,
                               cap.fboWidth, cap.fboHeight, cap.opening);
                if (cap.opening && captureReadyGen_.load(std::memory_order_acquire) != cap.generation) {
                    openingFailedCaptureGen_.store(cap.generation, std::memory_order_release);
                }
            }
            if (ren.pending) {
                RenderResult res = executeRender(ren);
                {
                    std::lock_guard lock(stateLock_);
                    // A busy buffer pool must not erase a still usable completed result.
                    if (!ren.genie.opening || res.ok || !renderRes_.ok ||
                        renderRes_.generation != ren.generation) {
                        if (renderRes_.fenceFd >= 0) close(renderRes_.fenceFd);
                        renderRes_ = std::move(res);
                    }
                }
                resultCv_.notify_all();
            } else if (runStandalone) {
                renderStandaloneFrame(runGen);
            }
        }
    }

    std::mutex initLock_;
    bool initialized_{false};
    bool ready_{false};
    GuiCaptureApi gui_{};
    DisplayOverlayApi display_{};
    GlesApi gles_{};

    std::thread worker_;
    std::mutex stateLock_;
    std::condition_variable workerCv_;
    std::condition_variable resultCv_;
    // These two are private to the GL worker.
    uint64_t checkedOpeningGen_{};
    bool openingDrawable_{};
    std::atomic<uint64_t> openingRetriedGen_{};
    std::atomic<uint64_t> openingRejectedCaptureGen_{};
    std::atomic<uint64_t> openingFailedCaptureGen_{};
    std::atomic<uint64_t> lastStartedGen_{0};
    std::atomic<uint64_t> captureReadyGen_{0};
    std::atomic<int32_t> fboWidth_{0};
    std::atomic<int32_t> fboHeight_{0};
    uint64_t renderSeq_{0};
    CaptureRequest captureReq_{};
    RenderRequest renderReq_{};
    RenderResult renderRes_{};
    uint64_t openingPreparedGen_{};  // Under stateLock_.
    bool idleReleasePending_{false};
    std::chrono::steady_clock::time_point idleDeadline_{};
    uint64_t standaloneGen_{0};
    bool standaloneActive_{false};
    bool standaloneForce_{false};
    std::chrono::steady_clock::time_point lastHostRenderAt_{};
    std::chrono::steady_clock::time_point nextStandaloneTick_{};

    std::mutex overlayLock_;
    OpeningProjectionAdmission openingDecision_{};
    uint64_t openingFirstGen_{};
    int64_t openingFirstNs_{};
    int64_t openingPresentedNs_{};
    GenieWarp openingPresentedPose_{};
    void* overlaySurface_{nullptr};
    bool overlayVisible_{false};
    ASurfaceControl* hostSurface_{nullptr};
    ASurfaceControl* lastReparentedHost_{nullptr};
    HostKind hostKind_{HostKind::kNone};
    int32_t hostLayerId_{-1};
    uint64_t hostFetchedGen_{0};
    uint64_t hostAttemptGen_{0};
    uint64_t hostLoggedGen_{0};
    uint64_t reparentedGen_{0};
    uint64_t mainFallbackGen_{0};
    uint64_t consumedTransitionSeq_{0};
    uint32_t hostRetryCooldown_{0};
    mutable std::mutex transitionHostLock_;
    ASurfaceControl* transitionHost_{nullptr};
    std::chrono::steady_clock::time_point transitionHostAt_{};
    int32_t transitionHostLayerId_{-1};
    uint64_t transitionHostSeq_{0};
    bool loggedMissingHost_{false};
    bool loggedHostReparent_{false};
    bool loggedCaptureOk_{false};
    bool loggedDrawDiag_{false};
    bool loggedRenderOk_{false};
    uint64_t visibleGen_{0};

    bool eglReady_{false};
    EGLDisplay dpy_{EGL_NO_DISPLAY};
    EGLContext ctx_{EGL_NO_CONTEXT};
    EGLSurface pbuffer_{EGL_NO_SURFACE};
    GLuint program_{0};
    GLint aPosLoc_{-1};
    GLint uScreenLoc_{-1};
    GLint uTexLoc_{-1};
    GLint uTopYLoc_{-1};
    GLint uBotYLoc_{-1};
    GLint uTopCXLoc_{-1};
    GLint uTopWLoc_{-1};
    GLint uBotCXLoc_{-1};
    GLint uBotWLoc_{-1};
    GLint uRadiusLoc_{-1};
    GLint uAlphaLoc_{-1};
    GLint uCropTopLoc_{-1};
    GLint uCropHLoc_{-1}, uBlurPxLoc_{-1}, uOpeningLoc_{-1}, uEdgeFeatherLoc_{-1};

    AHardwareBuffer* capAhb_{nullptr};
    EGLImageKHR capImage_{EGL_NO_IMAGE_KHR};
    GLuint capTex_{0};
    GLuint probeTex_{0}, probeFbo_{0};
    int capFenceFd_{-1};
    SlotBuffer slots_[kSlotCount]{};
    int nextSlot_{0};
    int allocatedSlots_{0};  // GL worker only.
    bool disableExtraSlots_{false};
};

GenieRenderer& instance() {
    static GenieRenderer renderer;
    return renderer;
}

using TransitionRootFn = const void* (*)(const void* info, size_t index);
std::atomic<TransitionRootFn> gOrigTransitionInfoRoot{nullptr};

const void* hookTransitionInfoRoot(const void* info, size_t index) {
    const auto orig = gOrigTransitionInfoRoot.load(std::memory_order_acquire);
    if (!orig) return nullptr;
    const void* root = orig(info, index);
    if (index == 0 && root) {
        instance().onTransitionInfoRoot(root);
    }
    return root;
}

bool installTransitionHostHook() {
    NativeSymbolResolver* resolver = openResolver("libapp_launcher.so", nullptr);
    if (!resolver) return false;
    void* base = GetNativeBaseAddress(resolver);
    void** slot = LookupNativePltSlot(resolver, "TransitionInfo_root");
    if (slot && *slot) {
        gOrigTransitionInfoRoot.store(reinterpret_cast<TransitionRootFn>(*slot),
                                      std::memory_order_release);
    }
    FreeNativeSymbolResolver(resolver);
    if (!base) return false;
    void* orig = nullptr;
    if (InstallPltHook(base, "TransitionInfo_root",
                       reinterpret_cast<void*>(hookTransitionInfoRoot), &orig) != 0) {
        __android_log_print(ANDROID_LOG_WARN, kLogTag, "Genie TransitionInfo_root PLT hook failed");
        return false;
    }
    if (orig) {
        gOrigTransitionInfoRoot.store(reinterpret_cast<TransitionRootFn>(orig),
                                      std::memory_order_release);
    }
    __android_log_print(ANDROID_LOG_INFO, kLogTag, "Genie TransitionInfo_root hook active");
    return true;
}

}  // namespace

bool initGenieRenderer() {
    return instance().init();
}

bool hasGenieRenderer() {
    return instance().ready();
}

bool hasGenieCaptureReady(uint64_t generation) {
    return instance().hasCaptureReady(generation);
}

void triggerGenieStandalone(uint64_t generation) {
    instance().triggerStandalone(generation);
}

void startGenieCapture(uint64_t generation, const void* appSurface, float sourceWidth,
                       float sourceHeight, float screenWidth, float screenHeight, bool opening) {
    instance().startCapture(generation, appSurface, sourceWidth, sourceHeight, screenWidth,
                            screenHeight, opening);
}

OpeningGeniePreparation openingGeniePreparation(uint64_t generation) {
    return instance().openingPreparation(generation);
}

void prepareOpeningGenie(uint64_t generation, const void* appSurface,
                         const WindowFrame& appFrame, const GenieWarp& genie,
                         float sourceWidth, float sourceHeight, float screenWidth,
                         float screenHeight, float revealInMs) {
    instance().prepareOpening(generation, appSurface, appFrame, genie, sourceWidth, sourceHeight,
                              screenWidth, screenHeight, revealInMs);
}

void chooseLiveOpeningGenie(void* transaction, uint64_t generation) {
    instance().chooseLiveOpening(transaction, generation);
}

bool renderGenieOverlay(void* transaction, uint64_t generation, const void* appSurface,
                        const WindowFrame& appFrame, const GenieWarp& genie,
                        float sourceWidth, float sourceHeight, float screenWidth,
                        float screenHeight, const GenieWarp* openingNext) {
    return instance().render(transaction, generation, appSurface, appFrame, genie, sourceWidth,
                             sourceHeight, screenWidth, screenHeight, openingNext);
}

void clearGenieOverlay(void* transaction, uint64_t generation) {
    instance().clear(transaction, generation);
}

void clearGenieOverlay(uint64_t generation) {
    instance().clear(nullptr, generation);
}

}  // namespace island
