#pragma once

// proto_wire.hpp — minimal, zero-dependency protobuf wire-format codec.
//
// Just enough of https://protobuf.dev/programming-guides/encoding/ to build
// the Starlink `Request{get_status:{}}` message and to walk the dish's
// `Response{dish_get_status:{...}}` reply without libprotobuf:
//   wire type 0 VARINT, 1 I64, 2 LEN, 5 I32 (3/4 deprecated groups rejected).
// Unknown fields are skipped, so newer dish firmware that adds fields keeps
// decoding cleanly.

#include <cstddef>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

namespace starpulse {
namespace proto {

enum WireType : std::uint8_t {
    kVarint = 0,
    kI64 = 1,
    kLen = 2,
    kI32 = 5,
};

// ---------------------------------------------------------------- encoding

inline void put_varint(std::string& out, std::uint64_t v) {
    while (v >= 0x80U) {
        out.push_back(static_cast<char>((v & 0x7FU) | 0x80U));
        v >>= 7;
    }
    out.push_back(static_cast<char>(v));
}

inline void put_tag(std::string& out, std::uint32_t field, WireType wt) {
    put_varint(out, (static_cast<std::uint64_t>(field) << 3) | wt);
}

inline void put_len_field(std::string& out, std::uint32_t field, const std::string& payload) {
    put_tag(out, field, kLen);
    put_varint(out, payload.size());
    out.append(payload);
}

inline void put_fixed32(std::string& out, std::uint32_t v) {
    for (int i = 0; i < 4; ++i) {
        out.push_back(static_cast<char>((v >> (8 * i)) & 0xFFU));
    }
}

inline void put_float_field(std::string& out, std::uint32_t field, float f) {
    std::uint32_t bits = 0;
    std::memcpy(&bits, &f, sizeof(bits));
    put_tag(out, field, kI32);
    put_fixed32(out, bits);
}

// ---------------------------------------------------------------- decoding

// A field as seen on the wire. For kLen, `data`/`size` reference the payload
// inside the parent buffer (no copy). For kVarint/kI64/kI32, `u64` holds the
// raw little-endian value.
struct Field {
    std::uint32_t number = 0;
    WireType type = kVarint;
    std::uint64_t u64 = 0;
    const std::uint8_t* data = nullptr;
    std::size_t size = 0;

    float as_float() const noexcept {
        const std::uint32_t bits = static_cast<std::uint32_t>(u64);
        float f = 0.0F;
        std::memcpy(&f, &bits, sizeof(f));
        return f;
    }
    double as_double() const noexcept {
        double d = 0.0;
        std::memcpy(&d, &u64, sizeof(d));
        return d;
    }
    bool as_bool() const noexcept { return u64 != 0; }
    std::int32_t as_int32() const noexcept {
        return static_cast<std::int32_t>(static_cast<std::uint32_t>(u64));
    }
    std::int64_t as_int64() const noexcept { return static_cast<std::int64_t>(u64); }
    std::string as_string() const {
        return std::string(reinterpret_cast<const char*>(data), size);
    }
};

class Reader {
public:
    Reader(const std::uint8_t* data, std::size_t size) noexcept
        : p_(data), end_(data + size) {}
    explicit Reader(const Field& len_field) noexcept
        : p_(len_field.data), end_(len_field.data + len_field.size) {}

    bool ok() const noexcept { return ok_; }
    bool at_end() const noexcept { return p_ >= end_; }

    // Returns false at clean end of buffer or on malformed input (then ok()==false).
    bool next(Field& f) noexcept {
        if (!ok_ || p_ >= end_) {
            return false;
        }
        std::uint64_t key = 0;
        if (!read_varint(key)) {
            return fail();
        }
        const std::uint64_t number = key >> 3;
        if (number == 0 || number > 0x1FFFFFFFULL) {
            return fail();
        }
        f.number = static_cast<std::uint32_t>(number);
        f.type = static_cast<WireType>(key & 0x7U);
        f.u64 = 0;
        f.data = nullptr;
        f.size = 0;
        switch (f.type) {
            case kVarint:
                return read_varint(f.u64) ? true : fail();
            case kI64:
                return read_fixed(8, f.u64) ? true : fail();
            case kI32:
                return read_fixed(4, f.u64) ? true : fail();
            case kLen: {
                std::uint64_t len = 0;
                if (!read_varint(len) || len > static_cast<std::uint64_t>(end_ - p_)) {
                    return fail();
                }
                f.data = p_;
                f.size = static_cast<std::size_t>(len);
                p_ += len;
                return true;
            }
            default:
                return fail();  // groups (3/4) and reserved types 6/7
        }
    }

    // Decodes a `repeated float` field occurrence (packed LEN or single I32).
    static bool append_floats(const Field& f, std::vector<float>& out) {
        if (f.type == kI32) {
            out.push_back(f.as_float());
            return true;
        }
        if (f.type != kLen || (f.size % 4) != 0) {
            return false;
        }
        for (std::size_t i = 0; i < f.size; i += 4) {
            std::uint32_t bits = static_cast<std::uint32_t>(f.data[i]) |
                                 (static_cast<std::uint32_t>(f.data[i + 1]) << 8) |
                                 (static_cast<std::uint32_t>(f.data[i + 2]) << 16) |
                                 (static_cast<std::uint32_t>(f.data[i + 3]) << 24);
            float v = 0.0F;
            std::memcpy(&v, &bits, sizeof(v));
            out.push_back(v);
        }
        return true;
    }

private:
    bool fail() noexcept {
        ok_ = false;
        return false;
    }

    bool read_varint(std::uint64_t& v) noexcept {
        v = 0;
        for (int shift = 0; shift < 64; shift += 7) {
            if (p_ >= end_) {
                return false;
            }
            const std::uint8_t b = *p_++;
            v |= static_cast<std::uint64_t>(b & 0x7FU) << shift;
            if ((b & 0x80U) == 0) {
                return true;
            }
        }
        return false;  // > 10 bytes
    }

    bool read_fixed(int nbytes, std::uint64_t& v) noexcept {
        if (static_cast<std::ptrdiff_t>(nbytes) > (end_ - p_)) {
            return false;
        }
        v = 0;
        for (int i = 0; i < nbytes; ++i) {
            v |= static_cast<std::uint64_t>(p_[i]) << (8 * i);
        }
        p_ += nbytes;
        return true;
    }

    const std::uint8_t* p_;
    const std::uint8_t* end_;
    bool ok_ = true;
};

}  // namespace proto
}  // namespace starpulse
