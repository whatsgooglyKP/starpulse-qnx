#pragma once
// Pure helpers for GET /capture?from_ms=&to_ms= and "Range: bytes=-N".
// No QNX headers, so this file also builds in a host unit test.
//
// Selection rules (used by the Android Drive Report):
//   * from_ms / to_ms keep only capture lines whose own "unix_ms" is inside the
//     window (inclusive). Lines without a readable unix_ms are dropped when a
//     window is given.
//   * A suffix range keeps the END of the selected lines. The cut is moved
//     forward to the next line start, so the answer is always whole JSONL lines.
// Without a window and without a range the caller serves the file unchanged.

#include <cstdint>
#include <cctype>
#include <cerrno>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <string>

namespace starpulse::capture_select {

struct Options {
    bool has_from = false;
    bool has_to = false;
    std::int64_t from_ms = 0;
    std::int64_t to_ms = 0;
    bool has_tail = false;
    std::uint64_t tail_bytes = 0;

    bool windowed() const { return has_from || has_to; }
    bool selective() const { return windowed() || has_tail; }
};

inline bool parse_i64(const std::string& s, std::int64_t& out) {
    if (s.empty() || s.size() > 19) return false;
    for (char c : s) {
        if (c < '0' || c > '9') return false;
    }
    errno = 0;
    char* end = nullptr;
    const long long v = std::strtoll(s.c_str(), &end, 10);
    if (errno != 0 || end == nullptr || *end != '\0') return false;
    out = static_cast<std::int64_t>(v);
    return true;
}

// query is the part after '?', e.g. "from_ms=100&to_ms=200". Unknown keys are ignored.
inline void parse_query(const std::string& query, Options& o) {
    std::size_t pos = 0;
    while (pos <= query.size()) {
        std::size_t amp = query.find('&', pos);
        if (amp == std::string::npos) amp = query.size();
        const std::string kv = query.substr(pos, amp - pos);
        const std::size_t eq = kv.find('=');
        if (eq != std::string::npos) {
            const std::string key = kv.substr(0, eq);
            std::int64_t v = 0;
            if (parse_i64(kv.substr(eq + 1), v)) {
                if (key == "from_ms") { o.has_from = true; o.from_ms = v; }
                else if (key == "to_ms") { o.has_to = true; o.to_ms = v; }
            }
        }
        if (amp == query.size()) break;
        pos = amp + 1;
    }
}

// Only the suffix form "bytes=-N" (N > 0) is supported. Anything else is ignored,
// which means the full (or windowed) body is served with 200, as HTTP allows.
inline void parse_suffix_range(std::string range, Options& o) {
    // trim
    while (!range.empty() && (range.front() == ' ' || range.front() == '\t')) range.erase(range.begin());
    while (!range.empty() && (range.back() == ' ' || range.back() == '\t' || range.back() == '\r')) range.pop_back();
    for (char& c : range) c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    const std::string p = "bytes=-";
    if (range.compare(0, p.size(), p) != 0) return;
    std::int64_t n = 0;
    if (!parse_i64(range.substr(p.size()), n) || n <= 0) return;
    o.has_tail = true;
    o.tail_bytes = static_cast<std::uint64_t>(n);
}

// Reads the top-level "unix_ms" of a capture line. The writer puts it right after
// {"capture":"starpulse_drive", so the first occurrence is the line's own time.
inline std::int64_t line_unix_ms(const char* line, std::size_t len) {
    static const char key[] = "\"unix_ms\":";
    const std::size_t klen = sizeof(key) - 1;
    if (len < klen) return -1;
    for (std::size_t i = 0; i + klen <= len; ++i) {
        if (std::memcmp(line + i, key, klen) == 0) {
            std::size_t j = i + klen;
            std::int64_t v = 0;
            std::size_t digits = 0;
            while (j < len && line[j] >= '0' && line[j] <= '9' && digits < 19) {
                v = v * 10 + (line[j] - '0');
                ++j;
                ++digits;
            }
            return digits == 0 ? -1 : v;
        }
    }
    return -1;
}

// Collects selected lines in file order while keeping memory bounded by the tail
// size (plus one read chunk) when a tail is requested.
class Selector {
public:
    explicit Selector(const Options& o) : o_(o) {}

    void feed(const char* data, std::size_t n) {
        pending_.append(data, n);
        std::size_t start = 0;
        while (true) {
            const std::size_t nl = pending_.find('\n', start);
            if (nl == std::string::npos) break;
            take_line(pending_.data() + start, nl - start + 1);
            start = nl + 1;
        }
        pending_.erase(0, start);
    }

    // Call once at end of file. A final line without '\n' is ignored only if it is
    // incomplete... keep it: the committed size ends on a line boundary normally.
    void finish() {
        if (!pending_.empty()) {
            take_line(pending_.data(), pending_.size());
            pending_.clear();
        }
    }

    std::string body() const {
        std::string out;
        out.reserve(static_cast<std::size_t>(kept_bytes_));
        for (const std::string& l : kept_) out += l;
        return out;
    }

    std::uint64_t kept_bytes() const { return kept_bytes_; }
    // Bytes of selected lines that were dropped from the front by the tail limit.
    std::uint64_t dropped_bytes() const { return dropped_bytes_; }
    std::uint64_t selected_bytes() const { return kept_bytes_ + dropped_bytes_; }

private:
    void take_line(const char* line, std::size_t len) {
        if (o_.windowed()) {
            const std::int64_t t = line_unix_ms(line, len);
            if (t < 0) return;
            if (o_.has_from && t < o_.from_ms) return;
            if (o_.has_to && t > o_.to_ms) return;
        }
        kept_.emplace_back(line, len);
        kept_bytes_ += len;
        if (o_.has_tail) {
            // Drop whole lines from the front while the kept bytes exceed the limit
            // (never drop the last line, so one huge line is still returned).
            while (kept_bytes_ > o_.tail_bytes && kept_.size() > 1) {
                const std::uint64_t drop = kept_.front().size();
                kept_.pop_front();
                kept_bytes_ -= drop;
                dropped_bytes_ += drop;
            }
        }
    }

    Options o_;
    std::deque<std::string> kept_;
    std::uint64_t kept_bytes_ = 0;
    std::uint64_t dropped_bytes_ = 0;
    std::string pending_;
};

}  // namespace starpulse::capture_select
