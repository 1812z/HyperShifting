#include "stock_open_blur.h"

#include <array>
#include <cassert>
#include <cstdio>
#include <cstdlib>

int main(int argc, char** argv) {
    if (argc == 3) {
        FILE* file = std::fopen(argv[1], "rb");
        assert(file);
        assert(std::fseek(file, std::strtol(argv[2], nullptr, 0), SEEK_SET) == 0);
        std::array<uint8_t, 0x4f8> code{};
        assert(std::fread(code.data(), code.size(), 1, file) == 1);
        std::fclose(file);
        assert(island::hasVerifiedStockOpeningBlur(code.data(), code.size()));
        assert(!island::hasVerifiedStockOpeningBlur(code.data(), code.size() - 1));
        code[0x4f4] ^= 1;
        assert(!island::hasVerifiedStockOpeningBlur(code.data(), code.size()));
    }
    std::array<uint8_t, 0x80> data{};
    constexpr uint32_t flag = 1;
    constexpr int32_t radius = 34;
    std::memcpy(data.data() + 0x28, &flag, sizeof(flag));
    std::memcpy(data.data() + 0x2c, &radius, sizeof(radius));
    const auto read = [&] {
        int32_t value;
        std::memcpy(&value, data.data() + 0x2c, sizeof(value));
        return value;
    };
    {
        island::ScopedStockOpeningBlur blur;
        assert(blur.holdClear(data.data(), false) == 0 && read() == 34);
        assert(blur.holdClear(data.data(), true) == 34 && read() == 0);
        assert(blur.holdClear(data.data(), true) == 0 && read() == 0);
    }
    assert(read() == 34);
    {
        island::ScopedStockOpeningBlur blur;
        assert(blur.applyFraction(data.data(), true, 1.f) == 0 && read() == 34);
        assert(blur.applyFraction(data.data(), true, .5f) == 34 && read() == 17);
    }
    assert(read() == 34);
    data[0x28] = 0; // OEM no longer sends an update, old radius may still be displayed.
    {
        island::ScopedStockOpeningBlur continuation;
        assert(continuation.applyFraction(data.data(), true, .15f, 34) == 34);
        assert(data[0x28] == 1 && read() == 5);
    }
    assert(data[0x28] == 0 && read() == 34);
    {
        island::ScopedStockOpeningBlur clear;
        assert(clear.applyFraction(data.data(), true, 0.f, 34) == 34);
        assert(data[0x28] == 1 && read() == 0);
    }
    assert(data[0x28] == 0 && read() == 34);
    data[0x28] = 2;
    island::ScopedStockOpeningBlur rejected;
    assert(rejected.holdClear(data.data(), true) == 0 && read() == 34);
    std::puts("Verified stock layout, opening blur scope, restore and invalid-tag fallback");
}
