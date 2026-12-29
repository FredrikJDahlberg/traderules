#pragma once

#include <cstdio>
#include <fstream>
#include <sstream>

#include "org/limitless/traderules/generated.h"
#include "org/limitless/traderules/handwritten.h"
#include "org/limitless/traderules/interpreter.h"

/// The benchmark's rules and updates. They must equal those of Workload.java, which the test checks.
namespace org::limitless::traderules::workload {

const std::vector<std::string> SIZES = {"SMALL", "MEDIUM", "LARGE"}, DATA = {"FIRST_FAILS", "ALL_EVALUATED", "FIRES"};
const std::vector<std::string> VERSIONS = {"INTERPRETED", "HANDWRITTEN", "NATIVE_SHARED", "NATIVE_BATCHED", "NATIVE_BATCHED_SAMPLED"};
constexpr int64_t TICK_SIZE = 100;

inline std::map<std::string, int> names(int instruments) {
    std::map<std::string, int> m;
    for (int i = 0; i < instruments; i++) m["S" + std::to_string(i) + "@XSTO"] = i;
    return m;
}

inline std::vector<int64_t> offsets(const std::string& size, int rule) {
    int64_t first = 5'000 + rule % 1'000;
    if (size == "LARGE") return {first, first + 2'500, first + 5'000, first + 10'000};
    return {first};
}

inline std::string text(const std::string& size, int rule, int instrument) {
    std::string when = "(";
    for (int64_t o : offsets(size, rule)) {
        char b[80];
        std::snprintf(b, sizeof b, "last price < %lld.%04lld %% below today.vwap", (long long)(o / 10'000), (long long)(o % 10'000));
        if (when.size() > 1) when += ") or (";
        when += b;
        if (size != "SMALL") when += " and spread <= 0.10 SEK and position < 5000 shares and today.volume > 100000 shares";
    }
    return "rule \"r" + std::to_string(rule) + "\" { market: XSTO; instruments: S" + std::to_string(instrument) +
           "; window: 09:00 .. 17:25; when: " + when +
           "); then: buy { quantity: 500 shares, limit: last price }; daily: 1000, 1 minutes apart; }\n";
}

inline std::string texts(const std::string& size, int rules, int instruments) {
    std::string s;
    for (int i = 0; i < rules; i++) s += text(size, i, i % instruments);
    return s;
}

/// A file that the Java tests wrote.
inline std::string slurp(const std::string& path) {
    std::ifstream in(path, std::ios::binary);
    if (!in) throw std::runtime_error("cannot read " + path + "; run gradle rulesTest first");
    std::ostringstream s;
    s << in.rdbuf();
    return s.str();
}

/// Java writes the high byte first.
inline std::vector<int64_t> longs(const std::string& path) {
    std::string s = slurp(path);
    std::vector<int64_t> v(s.size() / 8);
    for (size_t i = 0; i < v.size(); i++) {
        uint64_t x = 0;
        for (int b = 0; b < 8; b++) x = x << 8 | uint8_t(s[i * 8 + b]);
        v[i] = int64_t(x);
    }
    return v;
}

inline Values values(const int64_t* v) {
    Values t;
    for (int f = 0; f < FIELD_COUNT; f++) t.field(f) = v[f];
    return t;
}

inline std::vector<Values> updatesFrom(const std::string& path) {
    auto v = longs(path);
    std::vector<Values> updates;
    for (size_t i = 0; i < v.size(); i += FIELD_COUNT) updates.push_back(values(&v[i]));
    return updates;
}

inline std::vector<MixedNumbers> numbersFrom(const std::string& path) {
    auto v = longs(path);
    std::vector<MixedNumbers> numbers;
    for (size_t i = 0; i < v.size(); i += 7) numbers.push_back({v[i], v[i + 1], v[i + 2], v[i + 3], v[i + 4], v[i + 5], v[i + 6]});
    return numbers;
}

/// Calls use with the evaluator of a version. Only the versions ending with SAMPLED use the sample.
/// The numbers are for the handwritten version of the mixed rules, which have no size.
struct With {
    template <class Use>
    void operator()(const std::string& version, const std::string& size, const std::vector<Rule>& rules, const RuleLists& lists, Use use,
                    const std::vector<Values>& sample = {}, const std::vector<MixedNumbers>& numbers = {}) const {
        if (version == "INTERPRETED") {
            Interpreted e(rules, lists, TICK_SIZE);
            return use(e);
        }
        if (version == "NATIVE_BATCHED" || version == "NATIVE_BATCHED_SAMPLED") {
            NativeBatched e(rules, lists, TICK_SIZE, version == "NATIVE_BATCHED" ? std::vector<Values>() : sample);
            return use(e);
        }
        if (version == "NATIVE_SHARED") {
            auto e = generated(rules, lists, TICK_SIZE);
            return use(*e);
        }
        if (version != "HANDWRITTEN") throw std::runtime_error("unknown version " + version);
        if (!numbers.empty()) {
            HandwrittenMixed e(numbers, lists, TICK_SIZE);
            return use(e);
        }
        std::vector<int64_t> factors;
        for (size_t i = 0; i < rules.size(); i++)
            for (int64_t o : offsets(size, int(i))) factors.push_back(SCALE - o);
        auto run = [&](auto e) { use(e); };
        if (size == "SMALL")
            run(Handwritten<1>(factors, lists, TICK_SIZE));
        else if (size == "MEDIUM")
            run(Handwritten<4>(factors, lists, TICK_SIZE));
        else
            run(Handwritten<16>(factors, lists, TICK_SIZE));
    }
};
constexpr With with;

/// java.util.Random, so that both languages use the same updates.
class JavaRandom {
    uint64_t seed;
    int32_t bits(int n) {
        seed = (seed * 0x5DEECE66DULL + 0xB) & ((1ULL << 48) - 1);
        return int32_t(int64_t(seed << 16) >> (64 - n));
    }

public:
    explicit JavaRandom(uint64_t s) : seed((s ^ 0x5DEECE66DULL) & ((1ULL << 48) - 1)) {}
    int nextInt(int bound) {
        int32_t r = int32_t(uint32_t(bits(32)) >> 1);
        if ((bound & (bound - 1)) == 0) return int((int64_t(bound) * r) >> 31);
        for (int32_t u = r; int64_t(u) - (r = u % bound) + (bound - 1) > INT32_MAX; u = int32_t(uint32_t(bits(32)) >> 1)) {
        }
        return r;
    }
};

/// Update i is for instrument i % instruments.
inline std::vector<Values> updates(const std::string& data, int count) {
    JavaRandom random(42);
    std::vector<Values> updates(count);
    for (Values& t : updates) {
        t.vwap = 1'000'000 + random.nextInt(1'000'000);
        t.last = data == "FIRST_FAILS" ? t.vwap + random.nextInt(10'000) : t.vwap * 9 / 10 - random.nextInt(10'000);
        t.spread = 100 * (1 + random.nextInt(10));
        t.bid = t.last - t.spread;
        t.ask = t.last;
        t.position = random.nextInt(5'000);
        t.volume = data == "FIRES" ? 100'001 + random.nextInt(1'000'000) : random.nextInt(100'001);
    }
    return updates;
}

}  // namespace org::limitless::traderules::workload
