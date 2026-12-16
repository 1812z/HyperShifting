#pragma once

#include <cstdint>
#include <cstring>

namespace island {

// Optional field, independently verified in stock 8.01.02.9262 apply_params.
// Match the complete data load/store and call sequence before touching it.
inline bool hasVerifiedStockOpeningBlur(const uint8_t* entry, size_t remaining) {
    if (!entry || remaining < 0x4f8) return false;
    constexpr struct { size_t offset; uint32_t instruction; } checks[]{
        {0x034, 0xaa0103f8}, {0x16c, 0xf9402314}, {0x290, 0x29452309},
        {0x2a4, 0x2905a7e8}, {0x4e0, 0xb94033e8}, {0x4e4, 0x340000a8},
        {0x4e8, 0xb9402fe2}, {0x4ec, 0xaa1903e0}, {0x4f0, 0xaa1403e1},
        {0x4f4, 0x9419fef8},
    };
    for (const auto& check : checks) {
        uint32_t value;
        std::memcpy(&value, entry + check.offset, sizeof(value));
        if (value != check.instruction) return false;
    }
    return true;
}

class ScopedStockOpeningBlur {
public:
    ScopedStockOpeningBlur() = default;
    ScopedStockOpeningBlur(const ScopedStockOpeningBlur&) = delete;
    ScopedStockOpeningBlur& operator=(const ScopedStockOpeningBlur&) = delete;
    ~ScopedStockOpeningBlur() {
        if (field_) std::memcpy(field_, &original_, sizeof(original_));
    }
    int holdClear(uint8_t* params, bool verified) {
        if (!verified || !params || field_) return 0;
        uint32_t present;
        int32_t radius;
        std::memcpy(&present, params + 0x28, sizeof(present));
        std::memcpy(&radius, params + 0x2c, sizeof(radius));
        if (present != 1 || radius <= 0 || radius > 512) return 0;
        field_ = params + 0x2c;
        original_ = radius;
        constexpr int32_t clear = 0;
        std::memcpy(field_, &clear, sizeof(clear));
        return radius;
    }
private:
    uint8_t* field_{};
    int32_t original_{};
};

}  // namespace island
