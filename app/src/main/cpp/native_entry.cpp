#include "app_blur.h"
#include "genie_renderer.h"
#include "flight.h"
#include "frame_hook.h"
#include "launcher_gate.h"
#include "open_diagnostics.h"
#include "lsposed_hook_backend.h"

#include <android/log.h>
#include <atomic>
#include <cerrno>
#include <cstring>
#include <dlfcn.h>
#include <fcntl.h>
#include <string_view>
#include <unistd.h>

namespace island {
namespace {

constexpr char kLauncher[] = "libapp_launcher.so";
constexpr char kRuntime[] = "libhyper_os_flutter.so";
constexpr char kSpawner[] = "/system_ext/bin/hyos_spawner";
std::atomic<bool> installationAttempted{false};
std::atomic<pid_t> launcherPid{0};
std::atomic<bool> launcherIsGlobal{false};

bool isHyosProcess() {
    char path[128];
    const ssize_t count = readlink("/proc/self/exe", path, sizeof(path));
    return count == sizeof(kSpawner) - 1 && memcmp(path, kSpawner, count) == 0;
}

constexpr bool isHomeImage(std::string_view name) {
    if (name == kLauncher) return true;
    constexpr std::string_view tail = "!/lib/arm64-v8a/libapp_launcher.so";
    if (name.size() <= tail.size() || name.substr(name.size() - tail.size()) != tail) return false;
    auto apk = name.substr(0, name.size() - tail.size());
    if (apk.find("/system/product/") == 0) apk.remove_prefix(7);
    if (apk == "/product/priv-app/MiuiHome/MiuiHome.apk" ||
        apk == "/product/priv-app/MiLauncherGlobal/MiLauncherGlobal.apk") return true;
    if (apk.find("/data/app/") != 0) return false;
    const size_t separator = apk.rfind('/');
    const auto file = apk.substr(separator + 1);
    if (file != "base.apk" && file != "split_config.arm64_v8a.apk") return false;
    const auto directory = apk.substr(0, separator);
    const auto package = directory.substr(directory.rfind('/') + 1);
    return package.find("com.miui.home-") == 0 || package.find("com.mi.android.globallauncher-") == 0;
}

static_assert(isHomeImage("/data/app/~~id/com.miui.home-id/base.apk!/lib/arm64-v8a/libapp_launcher.so"));
static_assert(isHomeImage("/data/app/~~id/com.mi.android.globallauncher-id/"
                          "split_config.arm64_v8a.apk!/lib/arm64-v8a/libapp_launcher.so"));
static_assert(isHomeImage("/product/priv-app/MiuiHome/MiuiHome.apk!/lib/arm64-v8a/libapp_launcher.so"));
static_assert(!isHomeImage("/data/app/~~id/com.miui.home.other-id/base.apk!/lib/arm64-v8a/libapp_launcher.so"));

void initDiagnosticsForHome() {
    if (inLauncherProcess()) {
        initOpenDiagnostic(launcherIsGlobal.load(std::memory_order_relaxed));
    }
}

void installIfLoaded() {
    initDiagnosticsForHome();
    if (installationAttempted.load(std::memory_order_acquire)) return;
    // The LSPosed callback can precede or follow both of these mappings. Resolve
    // only the unique mapped launcher image, including an APK-backed preload.
    NativeSymbolResolver* resolver = NewNativeSymbolResolver(kLauncher, nullptr);
    if (!resolver) {
        noteOpenDiag(OpenDiag::LauncherImageMissing);
        return;
    }
    void* entry = LookupNativeSymbol(resolver, "app_entry_point", false, nullptr);
    auto* base = static_cast<uint8_t*>(GetNativeBaseAddress(resolver));
    FreeNativeSymbolResolver(resolver);
    Dl_info image{};
    if (!entry || !dladdr(entry, &image) || !image.dli_fname || image.dli_fbase != base ||
        !isHomeImage(image.dli_fname)) {
        noteOpenDiag(OpenDiag::LauncherImageRejected);
        __android_log_print(ANDROID_LOG_WARN, "IslandAnim", "Unsupported launcher image");
        return;
    }
    if (!EnsureLsposedMadviseGuard()) {
        noteOpenDiag(OpenDiag::HookGuardRejected);
        return;
    }
    if (installationAttempted.exchange(true, std::memory_order_acq_rel)) return;
    // The observer stays dormant until the complete transaction gate is in place.
    const bool frames = installFrameHook(base);
    const bool gate = frames && installLauncherGate(base);
    const bool blur = gate && initAppBlur();
    const bool genie = gate && initGenieRenderer();
    noteOpenDiag(OpenDiag::HooksInstalled, (frames ? 1 : 0) | (gate ? 2 : 0),
                 (blur ? 1 : 0) | (genie ? 2 : 0));
    __android_log_print(gate ? ANDROID_LOG_INFO : ANDROID_LOG_WARN, "IslandAnim",
                        "Home native hooks: frame=%d gate=%d blur=%d displayBlur=%d genie=%d",
                        frames, gate, blur, hasDisplayBlur(), genie);
}

void onLoaded(const char* name, void* handle) {
    if (!name || !handle || installationAttempted.load(std::memory_order_acquire)) return;
    const char* slash = strrchr(name, '/');
    const char* library = slash ? slash + 1 : name;
    if (strcmp(library, kLauncher) == 0 || strcmp(library, kRuntime) == 0) installIfLoaded();
}

}  // namespace

bool inLauncherProcess() {
    const pid_t pid = getpid();
    if (launcherPid.load(std::memory_order_acquire) == pid) return true;
    if (getuid() == 0) return false;
    const int file = open("/proc/self/cmdline", O_RDONLY | O_CLOEXEC);
    if (file < 0) return false;
    char name[80]{};
    ssize_t length;
    do {
        length = read(file, name, sizeof(name) - 1);
    } while (length < 0 && errno == EINTR);
    close(file);
    if (length <= 0 || !memchr(name, '\0', length) ||
        (strcmp(name, "com.miui.home") && strcmp(name, "com.mi.android.globallauncher"))) {
        return false;
    }
    launcherIsGlobal.store(strcmp(name, "com.mi.android.globallauncher") == 0,
                           std::memory_order_relaxed);
    launcherPid.store(pid, std::memory_order_release);
    return true;
}

}  // namespace island

extern "C" __attribute__((visibility("default")))
NativeOnModuleLoaded native_init(const NativeAPIEntries* entries) {
    island::initDiagnosticsForHome();
    const bool hyos = island::isHyosProcess();
    if (!hyos || !InitializeLsposedHookBackend(entries)) {
        island::noteOpenDiag(island::OpenDiag::BackendUnsupported, hyos ? 1 : 0);
        return nullptr;
    }
    island::noteOpenDiag(island::OpenDiag::NativeEntry);
    __android_log_print(ANDROID_LOG_INFO, "IslandAnim", "HYOS native entry initialized");
    island::installIfLoaded();
    return island::onLoaded;
}
