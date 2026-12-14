#include "frame_resolver.h"

#include <cinttypes>
#include <cstdio>
#include <cstring>
#include <vector>
#ifdef _WIN32
#include <fcntl.h>
#include <io.h>
#endif

namespace {

void setWord(uint8_t* p, uint32_t value) {
    std::memcpy(p, &value, sizeof(value));
}

// Rebase BL instructions to keep the original import targets when copying a
// candidate or inserting an extra logging instruction in the verbose layout.
void copyCode(std::vector<uint8_t>& code, size_t from, size_t to, size_t length) {
    for (size_t i = 0; i < length; i += 4) {
        uint32_t instruction = island::frame_detail::word(code.data() + from + i);
        if ((instruction & 0xfc000000u) == 0x94000000u) {
            const uint32_t adjustment = (to - from) / 4;
            instruction = 0x94000000u | ((instruction - adjustment) & 0x03ffffffu);
        }
        setWord(code.data() + to + i, instruction);
    }
}

bool checkBtiPlt() {
    // BL, BTI c, ADRP x16, LDR x17, ADD x16, BR x17.  BTI is the last word
    // on one page and ADRP is the first word on the next.
    constexpr uint32_t words[] = {0x94000001u, 0xd503245fu, 0x90000010u,
                                  0xf9400611u, 0x91002210u, 0xd61f0220u};
    const island::frame_detail::Code code{reinterpret_cast<const uint8_t*>(words),
                                          sizeof(words), 0xff8};
    return code.calls(0, 0x1008) && !code.calls(0, 8);
}

}  // namespace

int main() {
#ifdef _WIN32
    _setmode(_fileno(stdin), _O_BINARY);
#endif
    static_assert(sizeof(island::FrameSlots) == 7 * sizeof(uint64_t));
    uint64_t address, size, expected;
    island::FrameSlots slots;
    if (!std::fread(&address, sizeof(address), 1, stdin) ||
        !std::fread(&size, sizeof(size), 1, stdin) ||
        !std::fread(&expected, sizeof(expected), 1, stdin) ||
        !std::fread(&slots, sizeof(slots), 1, stdin) || size > 0x4000000 ||
        expected < address || expected - address >= size) return 1;
    std::vector<uint8_t> code(size);
    if (std::fread(code.data(), 1, size, stdin) != size) return 1;
    const auto resolve = [&] {
        return island::resolveFrameEntry(code.data(), code.size(), address, slots);
    };
    const uintptr_t actual = resolve();
    std::printf("apply_params reference=0x%" PRIx64 " resolved=0x%" PRIxPTR "\n", expected, actual);
    if (!actual || actual != expected) return 2;

    // A changed field, branch target or import is enough to reject this ABI.
    using island::frame_detail::word;
    const auto prologue = actual - address;
    const bool hasBti = word(code.data() + prologue) == island::frame_detail::kBtiC;
    const auto entry = prologue + (hasBti ? 4 : 0);
    const bool verbose = word(code.data() + entry) == 0xfc160feeu;
    size_t block = entry;
    if (verbose) {
        block += 0x190;
        while (block + 4 <= code.size() && word(code.data() + block) != 0xa9406b1bu) block += 4;
        if (block + 0x2f4 > code.size()) return 3;
    }
    const auto end = block + (verbose ? 0x2f4 : 0x344);
    code[entry + 0x30] ^= 1;
    if (resolve()) return 3;
    code[entry + 0x30] ^= 1;
    const auto firstGet = block + (verbose ? 0x4c : 0x98);
    code[firstGet] ^= 4;
    if (resolve()) return 4;
    code[firstGet] ^= 4;
    slots.matrixGet += 8;
    if (resolve()) return 5;
    slots.matrixGet -= 8;
    if (resolve() != actual) return 6;
    code[firstGet - 8] ^= 0x20;  // Matrix pointer in the wrong register
    if (resolve()) return 7;
    code[firstGet - 8] ^= 0x20;
    if (island::resolveFrameEntry(code.data(), end - 1, address, slots)) return 8;
    if (!checkBtiPlt()) return 9;

    const size_t second = (code.size() + 3) & ~size_t{3};
    code.resize(second + end - entry + 4);
    // Move the verbose diagnostic boundary by one instruction.
    if (verbose) {
        copyCode(code, entry, second, block - entry);
        setWord(code.data() + second + block - entry, 0xd503201fu);  // NOP
        copyCode(code, block, second + block - entry + 4, end - block);
    } else {
        copyCode(code, entry, second, end - entry);
    }
    if (resolve()) return 10;  // Two valid functions must not produce a hook.
    code[entry] ^= 1;
    setWord(code.data() + second - 4, island::frame_detail::kBtiC);
    if (resolve() != address + second - 4) return 11;
    setWord(code.data() + second - 4, 0xd503233fu);  // Unsupported PACIASP
    if (resolve()) return 12;
    std::puts("layout, argument, BL/PLT, BTI, truncation and ambiguity checks passed");
    return 0;
}
