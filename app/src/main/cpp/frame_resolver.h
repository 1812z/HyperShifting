#pragma once

#include <initializer_list>
#include <stddef.h>
#include <stdint.h>
#include <string.h>

namespace island {

// Image-relative addresses of the launcher's AArch64 JUMP_SLOT relocations.
struct FrameSlots {
    uintptr_t valid, matrixGet, matrixSet, position, crop, alpha, radii;
};

namespace frame_detail {

constexpr uint32_t kBtiC = 0xd503245fu;
constexpr uint32_t kRet = 0xd65f03c0u;

inline uint32_t word(const uint8_t* p) {
    uint32_t value;
    memcpy(&value, p, sizeof(value));
    return value;
}

// Prove that the BL goes through this image's PLT to the expected import. The
// addresses of both the function and the PLT change across launcher releases.
struct Code {
    const uint8_t* text;
    size_t size;
    uintptr_t vaddr;

    bool calls(size_t at, uintptr_t expected) const {
        const uint32_t bl = word(text + at);
        if (!expected || (bl & 0xfc000000u) != 0x94000000u) return false;
        const int32_t delta = static_cast<int32_t>(bl << 6) >> 4;
        const int64_t target = static_cast<int64_t>(at) + delta;
        if (target < 0 || static_cast<size_t>(target) > size - 16) return false;
        size_t plt = static_cast<size_t>(target);
        if (word(text + plt) == kBtiC) {
            plt += 4;
            if (plt > size - 16) return false;
        }
        const uint8_t* p = text + plt;
        const uint32_t adrp = word(p);
        const uint32_t ldr = word(p + 4);
        if ((adrp & 0x9f00001fu) != 0x90000010u ||      // adrp x16, page
            (ldr & 0xffc003ffu) != 0xf9400211u ||       // ldr x17, [x16, #offset]
            word(p + 12) != 0xd61f0220u) return false;  // br x17
        const uint32_t offset = ((ldr >> 10) & 0xfffu) * 8u;
        if (offset >= 4096 || word(p + 8) != (0x91000210u | offset << 10)) return false;
        const uint32_t imm = ((adrp >> 3) & 0x1ffffcu) | ((adrp >> 29) & 3u);
        const int32_t pages = static_cast<int32_t>(imm << 11) >> 11;
        const uintptr_t page = (vaddr + plt) & ~uintptr_t{4095};
        return page + static_cast<int64_t>(pages) * 4096 + offset == expected;
    }
};

// SurfaceTransactionApplier::apply_params(tx, &owned_params). Check the loads
// from the 128-byte record as well as the visibility, crop, alpha and Vec tags.
inline bool compactLayout(const uint8_t* p) {
    return word(p + 0x04) == 0xfd002beeu && word(p + 0x14) == 0xa9097bfdu &&
           word(p + 0x30) == 0xa9405837u && word(p + 0x34) == 0xaa0003f8u &&
           word(p + 0x38) == 0xa9446433u && word(p + 0x3c) == 0x3941f028u &&
           word(p + 0x48) == 0x34000b88u && word(p + 0x50) == 0x294e2c2au &&
           word(p + 0x54) == 0xb940183au && word(p + 0x58) == 0xbd401c28u &&
           word(p + 0x5c) == 0xaa1303e0u && word(p + 0x64) == 0xb9407828u &&
           word(p + 0x68) == 0xaa0103fcu && word(p + 0x70) == 0x294d243bu &&
           word(p + 0x128) == 0x360000dbu && word(p + 0x140) == 0x340000bau &&
           word(p + 0x154) == 0xb10006ffu && word(p + 0x15c) == 0xf9400b88u &&
           word(p + 0x160) == 0xf100211fu && word(p + 0x340) == kRet;
}

inline bool hasCalls(const Code& code, size_t first, bool verbose, const FrameSlots& slots) {
    const uint32_t matrix = verbose ? 0xaa1503e0u : 0xaa1903e0u;  // mov x0,x21 / x25
    // Android Matrix [scaleX, scaleY, skewX, skewY, translateX, translateY].
    constexpr uint32_t indices[] = {0, 4, 1, 3, 2, 5};
    for (size_t i = 0; i < 6; ++i) {
        const size_t call = first + i * 16;
        const uint32_t arg = i == 0 ? 0x2a1f03e1u : (0x52800001u | indices[i] << 5);
        const size_t index = call - (i == 0 ? 4 : 8);
        if (word(code.text + index - 4) != matrix || word(code.text + index) != arg ||
            !code.calls(call, slots.matrixGet)) return false;
    }
    const uint32_t tx = verbose ? 0xaa1903e0u : 0xaa1803e0u;       // mov x0,x25 / x24
    const uint32_t surface = verbose ? 0xaa1403e1u : 0xaa1303e1u;  // mov x1,x20 / x19
    const size_t radii = first + (verbose ? 0x11c : 0x118);
    if (word(code.text + first + 0x5c) != tx || word(code.text + first + 0x68) != surface ||
        word(code.text + radii - 0x18) != tx || word(code.text + radii - 0x14) != surface) {
        return false;
    }
    for (size_t offset : {0x84u, 0xa4u, 0xb8u}) {
        if (word(code.text + first + offset - 8) != tx ||
            word(code.text + first + offset - 4) != surface) return false;
    }
    return code.calls(first - (verbose ? 0x18 : 0x14), slots.valid) &&
           code.calls(first + 0x70, slots.matrixSet) &&
           code.calls(first + 0x84, slots.position) &&
           code.calls(first + 0xa4, slots.crop) &&
           code.calls(first + 0xb8, slots.alpha) &&
           code.calls(radii, slots.radii);
}

// 8.01.02 formats a diagnostic before applying the same record. Locate the
// second block by its field loads so changes in logging don't shift every site.
inline bool verboseLayout(const Code& code, size_t entry, const FrameSlots& slots) {
    const uint8_t* p = code.text + entry;
    if (word(p + 0x04) != 0x6d0133edu || word(p + 0x10) != 0xa9047bfdu ||
        word(p + 0x30) != 0xf9402435u || word(p + 0x34) != 0xaa0103f8u ||
        word(p + 0x38) != 0xaa0003f4u || word(p + 0x108) != 0xb9406b13u ||
        word(p + 0x10c) != 0xf9001ff4u || word(p + 0x16c) != 0xf9402314u ||
        !code.calls(entry + 0x18c, slots.valid)) return false;
    constexpr size_t blockSize = 0x2f4;
    for (size_t offset = 0x190; offset <= 0x390 && offset + blockSize <= code.size - entry;
         offset += 4) {
        const auto* block = p + offset;
        if (word(block) == kRet) return false;
        if (word(block) != 0xa9406b1bu) continue;
        return word(block + 0x04) == 0x3941f308u && word(block + 0x08) == 0x34000b48u &&
               word(block + 0x14) == 0xb9401b1cu && word(block + 0x18) == 0xaa1403e0u &&
               word(block + 0x1c) == 0xbd401f08u && word(block + 0x24) == 0x294da309u &&
               word(block + 0x2c) == 0x294ea309u && word(block + 0x3c) == 0xf9401ff9u &&
               word(block + 0xdc) == 0x340000d3u && word(block + 0xf4) == 0x340000bcu &&
               word(block + 0x10c) == 0xb100077fu && word(block + 0x114) == 0xf9400b08u &&
               word(block + 0x118) == 0xf100211fu && word(block + 0x2f0) == kRet &&
               hasCalls(code, entry + offset + 0x4c, true, slots);
    }
    return false;
}

}  // namespace frame_detail

// Offline verification uses the same function with an unmapped ELF segment.
inline uintptr_t resolveFrameEntry(const uint8_t* text, size_t size, uintptr_t textVaddr,
                                   const FrameSlots& slots) {
    using namespace frame_detail;
    if (!text || size < 0x344 || size > 0x4000000 || textVaddr > 0x4000000 - size ||
        (textVaddr & 3u)) return 0;
    const Code code{text, size, textVaddr};
    uintptr_t found = 0;
    for (size_t at = 0; at <= size - 0x344; at += 4) {
        const uint32_t first = word(text + at);
        if (first == 0xd103c3ffu) {
            if (!compactLayout(text + at) || !hasCalls(code, at + 0x98, false, slots)) continue;
        } else if (first == 0xfc160feeu) {
            if (!verboseLayout(code, at, slots)) continue;
        } else {
            continue;
        }
        if (found) return 0;
        const uint32_t previous = at >= 4 ? word(text + at - 4) : 0;
        // Never jump into the middle of a prologue that already signed LR.
        if (previous == 0xd503233fu || previous == 0xd503237fu) return 0;
        found = textVaddr + at - (previous == kBtiC ? 4 : 0);
        if (!found) return 0;
    }
    return found;
}

}  // namespace island
