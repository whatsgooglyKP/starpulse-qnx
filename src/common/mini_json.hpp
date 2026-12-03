#pragma once

// Tiny zero-dependency JSON reader/writer helpers for StarPulse QNX (C++17).
//
// The parser builds a small value tree and records each value's exact
// byte span in the source text, so callers can copy a real value verbatim
// (no re-formatting, no invented precision). Used to validate Pixel 10 UDP
// frames in vehicle_rm and to read /dev/starlink + /dev/vehicle in
// outage_monitor.

#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <string>
#include <utility>
#include <vector>

namespace starpulse {
namespace json {

struct Value {
    enum class Type { kNull, kBool, kNumber, kString, kArray, kObject };

    Type type{Type::kNull};
    bool b{false};
    double num{0.0};
    std::string str;
    std::vector<Value> arr;
    std::vector<std::pair<std::string, Value>> obj;
    std::size_t begin{0};  // byte span [begin, end) in the parsed text
    std::size_t end{0};

    bool is_null() const noexcept { return type == Type::kNull; }
    bool is_bool() const noexcept { return type == Type::kBool; }
    bool is_number() const noexcept { return type == Type::kNumber; }
    bool is_string() const noexcept { return type == Type::kString; }
    bool is_array() const noexcept { return type == Type::kArray; }
    bool is_object() const noexcept { return type == Type::kObject; }

    const Value* get(const std::string& key) const {
        if (type != Type::kObject) {
            return nullptr;
        }
        for (const auto& kv : obj) {
            if (kv.first == key) {
                return &kv.second;
            }
        }
        return nullptr;
    }

    // Dotted lookup, e.g. "obstruction.currently_obstructed".
    const Value* path(const std::string& dotted) const {
        const Value* cur = this;
        std::size_t start = 0;
        while (cur != nullptr) {
            const std::size_t dot = dotted.find('.', start);
            const std::string key = dotted.substr(start, dot == std::string::npos ? std::string::npos
                                                                                  : dot - start);
            cur = cur->get(key);
            if (dot == std::string::npos) {
                return cur;
            }
            start = dot + 1;
        }
        return nullptr;
    }
};

namespace detail {

class Parser {
public:
    explicit Parser(const std::string& s) : s_(s) {}

    bool parse(Value& out, std::string* err) {
        skip_ws();
        if (!value(out, 0)) {
            if (err != nullptr) *err = err_.empty() ? "parse error" : err_;
            return false;
        }
        skip_ws();
        if (i_ != s_.size()) {
            if (err != nullptr) *err = "trailing characters at offset " + std::to_string(i_);
            return false;
        }
        return true;
    }

private:
    static constexpr int kMaxDepth = 32;

    bool fail(const char* what) {
        if (err_.empty()) err_ = std::string(what) + " at offset " + std::to_string(i_);
        return false;
    }

    void skip_ws() {
        while (i_ < s_.size() &&
               (s_[i_] == ' ' || s_[i_] == '\t' || s_[i_] == '\n' || s_[i_] == '\r')) {
            ++i_;
        }
    }

    bool literal(const char* lit) {
        std::size_t n = 0;
        while (lit[n] != '\0') ++n;
        if (s_.compare(i_, n, lit) != 0) return fail("bad literal");
        i_ += n;
        return true;
    }

    static int hexval(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }

    static void put_utf8(std::string& o, std::uint32_t cp) {
        if (cp < 0x80) {
            o.push_back(static_cast<char>(cp));
        } else if (cp < 0x800) {
            o.push_back(static_cast<char>(0xC0 | (cp >> 6)));
            o.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        } else if (cp < 0x10000) {
            o.push_back(static_cast<char>(0xE0 | (cp >> 12)));
            o.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
            o.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        } else {
            o.push_back(static_cast<char>(0xF0 | (cp >> 18)));
            o.push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3F)));
            o.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
            o.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        }
    }

    bool read_hex4(std::uint32_t& cp) {
        if (i_ + 4 > s_.size()) return fail("short \\u escape");
        cp = 0;
        for (int k = 0; k < 4; ++k) {
            const int h = hexval(s_[i_ + static_cast<std::size_t>(k)]);
            if (h < 0) return fail("bad \\u escape");
            cp = (cp << 4) | static_cast<std::uint32_t>(h);
        }
        i_ += 4;
        return true;
    }

    bool string(std::string& o) {
        ++i_;  // opening quote
        while (i_ < s_.size()) {
            const char c = s_[i_++];
            if (c == '"') return true;
            if (static_cast<unsigned char>(c) < 0x20) return fail("control char in string");
            if (c != '\\') {
                o.push_back(c);
                continue;
            }
            if (i_ >= s_.size()) break;
            const char e = s_[i_++];
            switch (e) {
                case '"': o.push_back('"'); break;
                case '\\': o.push_back('\\'); break;
                case '/': o.push_back('/'); break;
                case 'b': o.push_back('\b'); break;
                case 'f': o.push_back('\f'); break;
                case 'n': o.push_back('\n'); break;
                case 'r': o.push_back('\r'); break;
                case 't': o.push_back('\t'); break;
                case 'u': {
                    std::uint32_t cp = 0;
                    if (!read_hex4(cp)) return false;
                    if (cp >= 0xD800 && cp <= 0xDBFF && i_ + 1 < s_.size() && s_[i_] == '\\' &&
                        s_[i_ + 1] == 'u') {
                        i_ += 2;
                        std::uint32_t lo = 0;
                        if (!read_hex4(lo)) return false;
                        if (lo >= 0xDC00 && lo <= 0xDFFF) {
                            cp = 0x10000 + ((cp - 0xD800) << 10) + (lo - 0xDC00);
                        }
                    }
                    put_utf8(o, cp);
                    break;
                }
                default: return fail("bad escape");
            }
        }
        return fail("unterminated string");
    }

    bool number(Value& v) {
        const std::size_t start = i_;
        if (i_ < s_.size() && s_[i_] == '-') ++i_;
        bool digits = false;
        while (i_ < s_.size() && s_[i_] >= '0' && s_[i_] <= '9') { ++i_; digits = true; }
        if (i_ < s_.size() && s_[i_] == '.') {
            ++i_;
            while (i_ < s_.size() && s_[i_] >= '0' && s_[i_] <= '9') { ++i_; digits = true; }
        }
        if (!digits) return fail("bad number");
        if (i_ < s_.size() && (s_[i_] == 'e' || s_[i_] == 'E')) {
            ++i_;
            if (i_ < s_.size() && (s_[i_] == '+' || s_[i_] == '-')) ++i_;
            bool exp_digits = false;
            while (i_ < s_.size() && s_[i_] >= '0' && s_[i_] <= '9') { ++i_; exp_digits = true; }
            if (!exp_digits) return fail("bad exponent");
        }
        const std::string text = s_.substr(start, i_ - start);
        v.type = Value::Type::kNumber;
        v.num = std::strtod(text.c_str(), nullptr);
        return true;
    }

    bool value(Value& v, int depth) {
        if (depth > kMaxDepth) return fail("nesting too deep");
        if (i_ >= s_.size()) return fail("unexpected end");
        v.begin = i_;
        const char c = s_[i_];
        bool ok = false;
        if (c == '{') {
            ok = object(v, depth);
        } else if (c == '[') {
            ok = array(v, depth);
        } else if (c == '"') {
            v.type = Value::Type::kString;
            ok = string(v.str);
        } else if (c == 't') {
            v.type = Value::Type::kBool; v.b = true; ok = literal("true");
        } else if (c == 'f') {
            v.type = Value::Type::kBool; v.b = false; ok = literal("false");
        } else if (c == 'n') {
            v.type = Value::Type::kNull; ok = literal("null");
        } else {
            ok = number(v);
        }
        v.end = i_;
        return ok;
    }

    bool object(Value& v, int depth) {
        v.type = Value::Type::kObject;
        ++i_;
        skip_ws();
        if (i_ < s_.size() && s_[i_] == '}') { ++i_; return true; }
        for (;;) {
            skip_ws();
            if (i_ >= s_.size() || s_[i_] != '"') return fail("expected key");
            std::string key;
            if (!string(key)) return false;
            skip_ws();
            if (i_ >= s_.size() || s_[i_] != ':') return fail("expected ':'");
            ++i_;
            skip_ws();
            Value child;
            if (!value(child, depth + 1)) return false;
            v.obj.emplace_back(std::move(key), std::move(child));
            skip_ws();
            if (i_ < s_.size() && s_[i_] == ',') { ++i_; continue; }
            if (i_ < s_.size() && s_[i_] == '}') { ++i_; return true; }
            return fail("expected ',' or '}'");
        }
    }

    bool array(Value& v, int depth) {
        v.type = Value::Type::kArray;
        ++i_;
        skip_ws();
        if (i_ < s_.size() && s_[i_] == ']') { ++i_; return true; }
        for (;;) {
            skip_ws();
            Value child;
            if (!value(child, depth + 1)) return false;
            v.arr.push_back(std::move(child));
            skip_ws();
            if (i_ < s_.size() && s_[i_] == ',') { ++i_; continue; }
            if (i_ < s_.size() && s_[i_] == ']') { ++i_; return true; }
            return fail("expected ',' or ']'");
        }
    }

    const std::string& s_;
    std::size_t i_{0};
    std::string err_;
};

}  // namespace detail

inline bool parse(const std::string& text, Value& out, std::string* err = nullptr) {
    out = Value{};
    detail::Parser p(text);
    return p.parse(out, err);
}

// Exact source text of a parsed value (e.g. "34.750515", "true", "[0.1,0.2]").
inline std::string raw(const std::string& text, const Value& v) {
    return text.substr(v.begin, v.end - v.begin);
}

inline bool get_number(const Value* v, double& out) {
    if (v == nullptr || !v->is_number()) return false;
    out = v->num;
    return true;
}

inline bool get_bool(const Value* v, bool& out) {
    if (v == nullptr || !v->is_bool()) return false;
    out = v->b;
    return true;
}

inline void append_escaped(std::string& o, const std::string& s) {
    o.push_back('"');
    for (const char ch : s) {
        const auto c = static_cast<unsigned char>(ch);
        switch (c) {
            case '"': o += "\\\""; break;
            case '\\': o += "\\\\"; break;
            case '\n': o += "\\n"; break;
            case '\r': o += "\\r"; break;
            case '\t': o += "\\t"; break;
            default:
                if (c < 0x20) {
                    char buf[8];
                    std::snprintf(buf, sizeof(buf), "\\u%04x", static_cast<unsigned>(c));
                    o += buf;
                } else {
                    o.push_back(ch);
                }
        }
    }
    o.push_back('"');
}

inline std::string num(double d) {
    if (!std::isfinite(d)) return "null";
    char buf[40];
    std::snprintf(buf, sizeof(buf), "%.10g", d);
    return buf;
}

inline std::string num_u64(std::uint64_t u) { return std::to_string(u); }
inline std::string num_i64(std::int64_t i) { return std::to_string(i); }

}  // namespace json
}  // namespace starpulse
