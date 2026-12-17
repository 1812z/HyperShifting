#include "frame_hook.h"

#include <algorithm>
#include <atomic>
#include <android/log.h>
#include <cmath>
#include <cstring>
#include <elf.h>
#include <inttypes.h>
#include <mutex>

#include "app_blur.h"
#include "genie_renderer.h"
#include "open_diagnostics.h"
#include "flight.h"
#include "frame_resolver.h"
#include "layer_transform.h"
#include "lsposed_hook_backend.h"
#include "stock_open_blur.h"

namespace island {
namespace {

using ApplyParams = void (*)(void*, uint8_t*);
using SurfaceInt = int32_t (*)(const void*);

struct Graphics {
    bool (*valid)(const void*);
    SurfaceInt layerId;
    SurfaceInt width;
    SurfaceInt height;
    float (*get)(const void*, int32_t);
    void (*setScale)(void*, float, float);
    void (*rotate)(void*, float);
    void (*translate)(void*, float, float);
    void (*setValues)(void*, const float*);
    void (*setRadii)(void*, const void*, const float*);
};

Graphics graphics{};
void* originalApply{};
bool verifiedStockOpeningBlur{};
thread_local uint64_t lastStockHoldLogged{};
thread_local uint64_t lastRawOpenMaskLogged{};
std::atomic<uint64_t> backdropSample{};
thread_local uint64_t lastBackdropClearLogged{};

int carriedBackdrop(const uint8_t* data, uint64_t generation) {
    if (!verifiedStockOpeningBlur) return 0;
    uint64_t previous = backdropSample.load(std::memory_order_relaxed);
    uint32_t present;
    int32_t radius;
    std::memcpy(&present, data + 0x28, sizeof(present));
    std::memcpy(&radius, data + 0x2c, sizeof(radius));
    // OEM may update blur in one pack then omit the property in a following
    // geometry pack, including on another render thread. Never cross epochs.
    if (present == 1 && radius >= 0 && radius <= 512) {
        const uint64_t next = generation << 10 | static_cast<uint64_t>(radius);
        while ((previous >> 10) <= generation &&
               !backdropSample.compare_exchange_weak(previous, next, std::memory_order_relaxed)) {}
        return 0;
    }
    return present == 0 && (previous >> 10) == generation ? previous & 1023 : 0;
}

struct ElementOrder {
    void (*setRelativeLayer)(void*, const void*, const void*, int32_t);
    void* (*cloneSurface)(const void*);
    void (*dropSurface)(void*);
};

struct RetainedElement {
    void* surface{};
    int32_t id{-1};
    uint64_t generation{};
};

ElementOrder elementOrder{};
std::mutex elementOrderLock;
RetainedElement retainedElement;

void retainElementSurface(const void* surface, int32_t id, uint64_t generation) {
    if (!elementOrder.setRelativeLayer || !elementOrder.cloneSurface || !elementOrder.dropSurface ||
        !surface || id < 0) {
        return;
    }
    {
        std::lock_guard lock(elementOrderLock);
        if (retainedElement.generation > generation) return;
        if (retainedElement.surface && retainedElement.generation == generation &&
            retainedElement.id == id && graphics.valid(retainedElement.surface) &&
            graphics.layerId(retainedElement.surface) == id) {
            return;
        }
    }
    void* copy = elementOrder.cloneSurface(surface);
    if (!copy) return;
    if (!graphics.valid(copy) || graphics.layerId(copy) != id) {
        elementOrder.dropSurface(copy);
        return;
    }
    void* stale = nullptr;
    {
        std::lock_guard lock(elementOrderLock);
        if (retainedElement.generation > generation ||
            (retainedElement.surface && retainedElement.generation == generation &&
             retainedElement.id == id && graphics.valid(retainedElement.surface) &&
             graphics.layerId(retainedElement.surface) == id)) {
            elementOrder.dropSurface(copy);
            return;
        }
        stale = retainedElement.surface;
        retainedElement = {copy, id, generation};
    }
    if (stale) elementOrder.dropSurface(stale);
}

void placeAppBehindElement(void* transaction, const void* appSurface, int32_t elementId,
                           uint64_t generation) {
    if (!elementOrder.setRelativeLayer || !transaction || !appSurface || elementId < 0) return;
    std::lock_guard lock(elementOrderLock);
    if (retainedElement.surface && retainedElement.generation == generation &&
        retainedElement.id == elementId && graphics.valid(retainedElement.surface) &&
        graphics.layerId(retainedElement.surface) == elementId) {
        elementOrder.setRelativeLayer(transaction, appSurface, retainedElement.surface, -1);
    }
}

// The Rust caller moves one 128-byte SurfaceParams onto the stack. It owns
// the matrix, surface and radii, and drops all three during apply_params.
constexpr size_t kHasAlpha = 0x18, kAlpha = 0x1c;
constexpr size_t kSurface = 0x40, kMatrix = 0x48;
constexpr size_t kHasCrop = 0x68, kCrop = 0x6c, kVisible = 0x7c;

template <typename T>
T read(const uint8_t* data, size_t offset) {
    T value;
    std::memcpy(&value, data + offset, sizeof(value));
    return value;
}

template <typename T>
void write(uint8_t* data, size_t offset, T value) {
    std::memcpy(data + offset, &value, sizeof(value));
}

struct Layer {
    int32_t id;
    void* surface;
    void* matrix;
    float* radii;
    float sourceWidth, sourceHeight;
    bool hasAlpha;
    WindowFrame native;
};

bool readLayer(const FlightGate& gate, const uint8_t* data, Layer& layer) {
    layer.surface = read<void*>(data, kSurface);
    if (!layer.surface || !graphics.valid(layer.surface)) return false;
    layer.id = graphics.layerId(layer.surface);
    if (layer.id < 0) return false;
    // Both supported apply_params variants call remove() for a zero visibility
    // byte. The rest of the record may have no matrix, alpha or crop at all.
    if (data[kVisible] == 0) {
        onLayerRemoved(gate.generation, layer.id);
        return false;
    }
    const bool known = layer.id == gate.appLayerId || layer.id == gate.elementLayerId;
    if (!known && gate.elementLayerId >= 0) return false;

    layer.matrix = read<void*>(data, kMatrix);
    const uint32_t hasCrop = read<uint32_t>(data, kHasCrop);
    const uint32_t hasAlpha = read<uint32_t>(data, kHasAlpha);
    if (hasCrop > 1 || hasAlpha > 1) return false;
    if (!known && !hasAlpha) return false;
    layer.hasAlpha = hasAlpha != 0;
    layer.native.alpha = hasAlpha ? read<float>(data, kAlpha) : 1.f;
    if (!(layer.native.alpha >= 0 && layer.native.alpha <= 1)) return false;
    if (!layer.matrix) {
        return known && !gate.nativeAlpha && hasAlpha && !hasCrop;
    }
    Crop crop{};
    if (hasCrop) {
        crop = read<Crop>(data, kCrop);
        if (crop.left < 0 || crop.top < 0 || crop.right <= crop.left || crop.bottom <= crop.top ||
            crop.right > 16384 || crop.bottom > 16384) return false;
    }
    // Leashes can be bufferless containers. The logical display dimensions
    // from SystemUI remain valid even as Home clips the window to a sliver.
    float w = gate.screenWidth, h = gate.screenHeight;
    if (!(w > 0 && h > 0)) {
        w = static_cast<float>(graphics.width(layer.surface));
        h = static_cast<float>(graphics.height(layer.surface));
        if (!(w > 0 && h > 0)) {
            w = static_cast<float>(crop.right);
            h = static_cast<float>(crop.bottom);
        }
    }
    if (!(w > 0 && w <= 16384 && h > w && h <= 16384)) return false;
    if (!hasCrop) crop = {0, 0, static_cast<int32_t>(w), static_cast<int32_t>(h)};
    layer.sourceWidth = w;
    layer.sourceHeight = h;

    const float a = graphics.get(layer.matrix, 0), b = graphics.get(layer.matrix, 1);
    const float c = graphics.get(layer.matrix, 3), d = graphics.get(layer.matrix, 4);
    const float tx = graphics.get(layer.matrix, 2), ty = graphics.get(layer.matrix, 5);
    const float sx = std::hypot(a, c), sy = std::hypot(b, d);
    // Ignore landscape, mirrored and sheared layers. The native crop origin
    // is in buffer coordinates, including when the source is bottom-aligned.
    if (!(a > 0 && d > 0 && sx > 0.01f && sx < 2.f && sy > 0.01f && sy < 2.f &&
          std::abs(a * b + c * d) < 0.02f * sx * sy)) return false;
    const float cx = (crop.left + crop.right) * .5f;
    const float cy = (crop.top + crop.bottom) * .5f;
    WindowFrame& frame = layer.native;
    frame.width = (crop.right - crop.left) * sx;
    frame.height = (crop.bottom - crop.top) * sy;
    frame.left = tx + a * cx + b * cy - frame.width * .5f;
    frame.top = ty + c * cx + d * cy - frame.height * .5f;
    frame.rotationDeg = std::atan2(c, a) / kRadians;
    frame.stretchY = sy / sx;
    const float hidden = h - (crop.bottom - crop.top);
    frame.cropAnchorY = hidden > 0 ? std::clamp(crop.top / hidden, 0.f, 1.f) : 0.f;
    if (read<uint64_t>(data, 0) != UINT64_MAX && read<uint64_t>(data, 0x10) == 8) {
        layer.radii = read<float*>(data, 8);
        if (layer.radii) frame.radius = layer.radii[0] * sx;
    }
    return std::isfinite(frame.left) && std::isfinite(frame.top) &&
           std::isfinite(frame.radius) && frame.radius >= 0;
}

// Per-thread: both Home's sync and async transaction builders invoke the
// applier in a tight loop on one thread. Never retain a native object here.
struct BatchSample {
    uint64_t generation{};
    uintptr_t transaction{};
    int64_t timestamp{};
    WindowFrame nativeApp{};
    FlightFrame output{};
    bool hasApp{}, hasAppAlpha{};
};
thread_local BatchSample batch;
thread_local bool applying;

bool pairedWithApp(const WindowFrame& frame) {
    const auto& app = batch.nativeApp;
    return std::abs(frame.left - app.left) < 2.f && std::abs(frame.top - app.top) < 2.f &&
           std::abs(frame.width - app.width) < 2.f && std::abs(frame.height - app.height) < 2.f &&
           std::abs(frame.rotationDeg - app.rotationDeg) < .25f &&
           std::abs(frame.alpha + app.alpha - 1.f) < 0.02f;
}

bool resolveOutput(const FlightGate& gate, uintptr_t transaction, const Layer& layer,
                   FlightFrame& output) {
    const bool sameBatch = batch.generation == gate.generation && batch.transaction == transaction &&
                           monotonicNanos() - batch.timestamp < 2'000'000;
    // Alpha-only changes also occur in unrelated Home transitions. Only follow
    // them after this specific transaction has submitted its app geometry.
    if (!layer.matrix) {
        if (!sameBatch || !batch.hasApp) return false;
        output = batch.output;
        return true;
    }
    const bool element = layer.id != gate.appLayerId;
    if (element && layer.id != gate.elementLayerId) {
        // A full-screen background can have exactly the app's dimensions. Only
        // infer the second layer from a verified app in this same transaction.
        if (gate.elementLayerId >= 0 || !sameBatch || !batch.hasAppAlpha || !layer.hasAlpha ||
            !pairedWithApp(layer.native) || !bindElement(gate.generation, layer.id)) return false;
    }
    if (element) {
        if (!sameBatch) {
            // A known island may arrive first. Leave the initial handoff
            // untouched until a verified app frame starts the motion clock.
            if (!previewFlight(gate.generation, &output)) return false;
            batch = {gate.generation, transaction, monotonicNanos(), {}, output, false, false};
            return true;
        }
        output = batch.output;
        return true;
    }
    if (!sampleFlight(gate.generation, static_cast<uintptr_t>(layer.id), layer.sourceWidth,
                      layer.sourceHeight, layer.native, &output)) return false;
    // Always validate the live app above, including when a preview was
    // sampled first. Use a single timestamp for both surfaces in the batch.
    if (sameBatch && !batch.hasApp && !output.preserveAppTransform) output = batch.output;
    batch = {gate.generation, transaction, monotonicNanos(), layer.native, output, true,
             layer.hasAlpha};
    return true;
}

bool writeLayer(void* transaction, uint8_t* data, const Layer& layer, const WindowFrame& frame,
                bool nativeAlpha) {
    if (!(frame.alpha >= 0 && frame.alpha <= 1)) return false;
    if (!layer.matrix) {
        if (!nativeAlpha) write(data, kAlpha, frame.alpha);
        return true;
    }
    LayerTransform transform;
    if (!makeLayerTransform(frame, layer.sourceWidth, layer.sourceHeight, transform)) return false;
    if (graphics.setValues) {
        const float values[9] = {
            transform.m00, transform.m01, transform.tx,
            transform.m10, transform.m11, transform.ty,
            0.f, 0.f, 1.f,
        };
        graphics.setValues(layer.matrix, values);
    } else {
        graphics.setScale(layer.matrix, transform.scaleX, transform.scaleY);
        if (frame.rotationDeg != 0.f) graphics.rotate(layer.matrix, frame.rotationDeg);
        graphics.translate(layer.matrix, transform.tx, transform.ty);
    }
    write(data, kHasCrop, uint32_t{1});
    write(data, kCrop, transform.crop);
    if (!nativeAlpha) {
        write(data, kHasAlpha, uint32_t{1});
        write(data, kAlpha, frame.alpha);
    }
    float fallback[8];
    float* radii = layer.radii ? layer.radii : fallback;
    for (int i = 0; i < 8; i += 2) {
        radii[i] = transform.radiusX;
        radii[i + 1] = transform.radiusY;
    }
    if (!layer.radii) {
        // Rust would release a Vec inserted here with its own allocator. When
        // no radii were supplied, set them directly on the same transaction.
        graphics.setRadii(transaction, layer.surface, radii);
    }
    return true;
}

bool applyIslandOpenParams(void* transaction, uint8_t* data, ScopedStockOpeningBlur& stockBlur) {
    FlightGate gate;
    if (!activeIslandOpen(&gate) || gate.appLayerId < 0) return false;
    Layer layer{};
    layer.id = -1;
    const auto maskRawLayer = [&] {
        // readLayer records the exact surface ID even if it rejects partial
        // or unusual geometry. Never reinterpret an unrelated or removed layer.
        if (data[kVisible] != 1 || read<uint32_t>(data, kHasAlpha) > 1 ||
            !shouldMaskRawOpeningLayer(gate.generation, layer.id)) return false;
        write(data, kHasAlpha, uint32_t{1});
        write(data, kAlpha, 0.f);
        stockBlur.holdClear(data, verifiedStockOpeningBlur);
        if (lastRawOpenMaskLogged != gate.generation) {
            lastRawOpenMaskLogged = gate.generation;
            noteOpenDiag(OpenDiag::RawOpenMasked, layer.id == gate.appLayerId, layer.matrix != nullptr);
        }
        return true;
    };
    if (!readLayer(gate, data, layer)) return maskRawLayer();
    if (!layer.matrix && maskRawLayer()) return true;
    if (layer.id == gate.elementLayerId) {
        // The real SystemUI DynamicIslandContentView now collapses with the
        // plugin's native expandedToHiddenAnimation; hide Home's duplicate Hero
        // element surface so it never stretches across or covers our app card.
        WindowFrame hidden = layer.native;
        hidden.alpha = 0.f;
        return writeLayer(transaction, data, layer, hidden, false);
    }
    if (layer.id != gate.appLayerId || !layer.matrix) return false;
    FlightFrame output;
    if (!sampleIslandOpen(gate.generation, static_cast<uintptr_t>(layer.id), layer.sourceWidth,
                          layer.sourceHeight, layer.native, &output)) return maskRawLayer();
    FlightGate current;
    if (output.preserveAppTransform || !activeIslandOpen(&current) ||
        current.generation != gate.generation) return false;
    if (!writeLayer(transaction, data, layer, output.app, false)) return maskRawLayer();
    if (gate.cardTilt) {
        // Scale only the verified backdrop field of this exact opening app surface.
        const int remembered = output.openingBackdropTail ? carriedBackdrop(data, gate.generation) : 0;
        const int held = stockBlur.applyFraction(data, verifiedStockOpeningBlur,
                output.openingBackdropFraction, remembered);
        if (output.openingBackdropTail && held && output.openingBackdropFraction == 0.f &&
            layer.native.width > .55f * layer.sourceWidth && lastBackdropClearLogged != gate.generation) {
            lastBackdropClearLogged = gate.generation;
            noteOpenDiag(OpenDiag::StockBackgroundClear, held);
        }
        if (held && lastStockHoldLogged != gate.generation) {
            lastStockHoldLogged = gate.generation;
            noteOpenDiag(OpenDiag::StockBackgroundHeld, held);
        }
    }
    if (gate.cardTilt && output.genie.active && output.app.alpha == 0.f) {
        // The worker may prepare the app texture but must not touch any
        // visible layer while SystemUI gathers its notification.
        prepareOpeningGenie(gate.generation, layer.surface, output.app, output.genie,
                            layer.sourceWidth, layer.sourceHeight, gate.screenWidth,
                            gate.screenHeight, output.openingRevealInMs);
        return true;
    }
    if (gate.cardTilt && output.genie.active) {
        const bool rendered = renderGenieOverlay(transaction, gate.generation, layer.surface,
                                                 output.app, output.genie, layer.sourceWidth,
                                                 layer.sourceHeight, gate.screenWidth,
                                                 gate.screenHeight, &output.openingNextWarp);
        if (!activeIslandOpen(&current) || current.generation != gate.generation) {
            clearGenieOverlay(transaction, gate.generation);
            return true;
        }
        if (current.log || openDiagnosticEnabled()) noteOpenGenieFrame(gate.generation, rendered);
        if (!rendered) {
            chooseLiveOpeningGenie(transaction, gate.generation);
            if (output.app.alpha > 0.f) {
                setOpeningLiveBlur(transaction, layer.surface, layer.id, gate.generation,
                                   output.genie.blurPx, layer.sourceWidth, output.app.width);
            }
        }
        // Once both edges match, expose the live app under the fading capture.
        if (rendered && output.genie.alpha >= output.app.alpha) write(data, kAlpha, 0.f);
    } else if (gate.cardTilt) {
        clearGenieOverlay(transaction, gate.generation);
        if (output.app.alpha > 0.f) {
            setOpeningLiveBlur(transaction, layer.surface, layer.id, gate.generation, 0.f,
                               layer.sourceWidth, output.app.width);
            confirmLiveTail(gate.generation);
        }
    }
    if (!gate.cardTilt) {
        // Preserve the original rectangular-opening route.
        setAppBlur(transaction, layer.surface, layer.id, output.blurRadius, gate.generation,
                   output.displayBlurRadius, layer.sourceWidth, layer.sourceHeight);
    }
    return true;
}

void applyParams(void* transaction, uint8_t* data) {
    const auto original = reinterpret_cast<ApplyParams>(
            __atomic_load_n(&originalApply, __ATOMIC_ACQUIRE));
    if (applying) return original(transaction, data);
    applying = true;
    ScopedStockOpeningBlur stockBlur;
    FlightGate gate;
    if (transaction && data && activeFlight(&gate) && gate.appLayerId >= 0) {
        Layer layer{};
        FlightFrame output;
        FlightGate current;
        // Keep both original records in the handoff transaction. A reversed
        // open can still have distinct crops, masks and alpha on its two layers.
        if (readLayer(gate, data, layer)) {
            if (gate.elementLayerId >= 0 && layer.id == gate.elementLayerId) {
                retainElementSurface(layer.surface, layer.id, gate.generation);
            }
            const bool resolved =
                    resolveOutput(gate, reinterpret_cast<uintptr_t>(transaction), layer, output);
            if (resolved && output.preserveAppTransform && gate.cardTilt &&
                layer.id == gate.appLayerId) {
                startGenieCapture(gate.generation, layer.surface, layer.sourceWidth,
                                  layer.sourceHeight, gate.screenWidth, gate.screenHeight);
            }
            if (resolved && !output.preserveAppTransform &&
                activeFlight(&current) && current.generation == gate.generation &&
                (layer.id == current.appLayerId || layer.id == current.elementLayerId)) {
                const bool app = layer.id == current.appLayerId;
                if (!app) {
                    retainElementSurface(layer.surface, layer.id, current.generation);
                    writeLayer(transaction, data, layer, output.element, current.nativeAlpha);
                } else {
                    const float alpha = current.nativeAlpha ? layer.native.alpha : output.app.alpha;
                    bool renderedGenie = false;
                    if (current.cardTilt && output.genie.active && alpha > 0.f && layer.matrix) {
                        renderedGenie = renderGenieOverlay(
                                transaction, current.generation, layer.surface, output.app,
                                output.genie, layer.sourceWidth, layer.sourceHeight,
                                current.screenWidth, current.screenHeight);
                    } else {
                        clearGenieOverlay(transaction, current.generation);
                    }
                    WindowFrame appFrame = output.app;
                    const bool appNativeAlpha = current.nativeAlpha && !renderedGenie;
                    if (renderedGenie) appFrame.alpha = 0.f;
                    if (writeLayer(transaction, data, layer, appFrame, appNativeAlpha) &&
                        layer.matrix) {
                        setAppBlur(transaction, layer.surface, layer.id,
                                   alpha > 0.f ? output.blurRadius : 0, current.generation,
                                   output.displayBlurRadius, layer.sourceWidth, layer.sourceHeight);
                        if (alpha > 0.f && (output.element.alpha > 0.f || current.nativeAlpha) &&
                            current.elementLayerId >= 0) {
                            placeAppBehindElement(transaction, layer.surface,
                                                  current.elementLayerId, current.generation);
                        }
                    }
                }
            }
        }
    } else if (transaction && data) {
        applyIslandOpenParams(transaction, data, stockBlur);
    }
    original(transaction, data);
    applying = false;
}

template <typename T>
bool load(NativeSymbolResolver* resolver, const char* name, T& out) {
    void** slot = LookupNativePltSlot(resolver, name);
    if (!slot) return false;
    out = reinterpret_cast<T>(__atomic_load_n(slot, __ATOMIC_ACQUIRE));
    return out != nullptr;
}

uintptr_t resolve(uint8_t* base, NativeSymbolResolver* resolver) {
    const auto* eh = reinterpret_cast<const Elf64_Ehdr*>(base);
    if (std::memcmp(eh->e_ident, ELFMAG, SELFMAG) || eh->e_machine != EM_AARCH64 ||
        eh->e_ident[EI_CLASS] != ELFCLASS64 || eh->e_ident[EI_DATA] != ELFDATA2LSB ||
        eh->e_type != ET_DYN || eh->e_phentsize != sizeof(Elf64_Phdr) ||
        eh->e_phnum > 128 || eh->e_phoff != sizeof(Elf64_Ehdr)) return 0;
    const auto* headers = reinterpret_cast<const Elf64_Phdr*>(base + eh->e_phoff);
    const Elf64_Phdr* code = nullptr;
    for (uint16_t i = 0; i < eh->e_phnum; ++i) {
        const auto& ph = headers[i];
        if (ph.p_type != PT_LOAD || !(ph.p_flags & PF_X)) continue;
        if (code || ph.p_flags != (PF_R | PF_X) || ph.p_vaddr > 0x4000000u ||
            ph.p_filesz > ph.p_memsz || ph.p_memsz > 0x4000000u - ph.p_vaddr) return 0;
        code = &ph;
    }
    if (!code) return 0;
    const auto slot = [base, resolver](const char* name) -> uintptr_t {
        void** p = LookupNativePltSlot(resolver, name);
        return p ? reinterpret_cast<uintptr_t>(p) - reinterpret_cast<uintptr_t>(base) : 0;
    };
    const FrameSlots slots{slot("SurfaceControl_is_valid"), slot("RustMatrix_get"),
                           slot("SurfaceControlTransaction_set_matrix"),
                           slot("SurfaceControlTransaction_set_position"),
                           slot("SurfaceControlTransaction_set_window_crop"),
                           slot("SurfaceControlTransaction_set_alpha"),
                           slot("SurfaceControlTransaction_set_mi_corner_radii")};
    const uintptr_t entry = resolveFrameEntry(base + code->p_vaddr, code->p_filesz, code->p_vaddr, slots);
    if (entry >= code->p_vaddr && entry - code->p_vaddr < code->p_filesz) {
        verifiedStockOpeningBlur = hasVerifiedStockOpeningBlur(
                base + entry, code->p_filesz - (entry - code->p_vaddr));
    }
    return entry;
}

}  // namespace

bool isVerifiedOpening9262() {
    return verifiedStockOpeningBlur;
}

bool installFrameHook(uint8_t* base) {
    if (!base) return false;
    NativeSymbolResolver* resolver = NewNativeSymbolResolver(nullptr, base);
    if (!resolver) return false;
    const uintptr_t entry = resolve(base, resolver);
    const bool ready = entry && load(resolver, "SurfaceControl_is_valid", graphics.valid) &&
            load(resolver, "SurfaceControl_get_layer_id", graphics.layerId) &&
            load(resolver, "SurfaceControl_width", graphics.width) &&
            load(resolver, "SurfaceControl_height", graphics.height) &&
            load(resolver, "RustMatrix_get", graphics.get) &&
            load(resolver, "RustMatrix_set_scale", graphics.setScale) &&
            load(resolver, "RustMatrix_post_rotate", graphics.rotate) &&
            load(resolver, "RustMatrix_post_translate", graphics.translate) &&
            load(resolver, "SurfaceControlTransaction_set_mi_corner_radii", graphics.setRadii);
    FreeNativeSymbolResolver(resolver);
    if (!ready || InstallInlineHook(base + entry, reinterpret_cast<void*>(applyParams),
                                    &originalApply) != kHookSuccess) return false;
    if (auto* gfx = NewNativeSymbolResolver("libhyper_os_graphics_public.so", nullptr)) {
        graphics.setValues = reinterpret_cast<decltype(graphics.setValues)>(
                LookupNativeSymbol(gfx, "RustMatrix_set_values", false, nullptr));
        FreeNativeSymbolResolver(gfx);
    }
    if (auto* ui = NewNativeSymbolResolver("libhyper_os_ui_public.so", nullptr)) {
        ElementOrder order{};
        order.setRelativeLayer = reinterpret_cast<decltype(order.setRelativeLayer)>(
                LookupNativeSymbol(ui, "SurfaceControlTransaction_set_relative_layer", false, nullptr));
        order.cloneSurface = reinterpret_cast<decltype(order.cloneSurface)>(
                LookupNativeSymbol(ui, "SurfaceControl_clone", false, nullptr));
        order.dropSurface = reinterpret_cast<decltype(order.dropSurface)>(
                LookupNativeSymbol(ui, "SurfaceControl_destruct", false, nullptr));
        FreeNativeSymbolResolver(ui);
        if (order.setRelativeLayer && order.cloneSurface && order.dropSurface) {
            elementOrder = order;
        }
    }
    __android_log_print(ANDROID_LOG_INFO, "IslandAnim",
                        "apply_params resolved at 0x%" PRIxPTR " zOrder=%d skew=%d",
                        entry, elementOrder.setRelativeLayer != nullptr, graphics.setValues != nullptr);
    return true;
}

void clearFlightElementSurface(uint64_t generation) {
    if (!elementOrder.dropSurface) return;
    void* stale = nullptr;
    {
        std::lock_guard lock(elementOrderLock);
        if (retainedElement.surface && retainedElement.generation <= generation) {
            stale = retainedElement.surface;
            retainedElement = {};
        }
    }
    if (stale) elementOrder.dropSurface(stale);
}

}  // namespace island
