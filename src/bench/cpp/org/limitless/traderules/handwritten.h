#pragma once

#include "org/limitless/traderules/rule.h"

/// These answer for one rule at a time, i being its position in the instrument's list, so the engine needs only one pass over
/// the rules.
namespace org::limitless::traderules {

/// The benchmark's rules as a developer would write them, for conditions with 1, 4 or 16 comparisons.
/// The factors are the rules' offsets in millionths, one per rule or, for 16 comparisons, four.
template <int COMPARISONS>
class Handwritten {
    static constexpr int N = COMPARISONS == 16 ? 4 : 1;
    std::vector<std::vector<int64_t>> factors;
    int64_t tickSize;

    static bool rest(const Values& t) {
        return t.spread != MISSING && t.spread <= 1'000 && t.position != MISSING && t.position < 5'000 && t.volume != MISSING &&
               t.volume > 100'000;
    }

public:
    Handwritten(const std::vector<int64_t>& all, const RuleLists& lists, int64_t tickSize) : tickSize(tickSize) {
        for (auto& list : lists) {
            auto& f = factors.emplace_back();
            for (int rule : list) f.insert(f.end(), all.begin() + rule * N, all.begin() + (rule + 1) * N);
        }
    }
    bool test(int instrument, size_t i, const Values& t) const {
        if (t.last == MISSING || t.vwap == MISSING) return false;
        const int64_t* f = &factors[instrument][i * N];
        // Like the other versions, repeats the shared conditions for each offset.
        for (int k = 0; k < N; k++)
            if (t.last * SCALE < t.vwap * f[k] && (COMPARISONS == 1 || rest(t))) return true;
        return false;
    }
    int64_t limit(int, size_t, const Values& t) const { return t.last == MISSING ? MISSING : roundLimit(t.last * SCALE, tickSize, true); }
};

/// The kind and the numbers of a mixed rule, as the Java tests write them.
struct MixedNumbers {
    int64_t shape, below, above, price, spread, position, volume;
};

/// The rules of eight kinds in the benchmark's mixed cases, as a developer would write them.
class HandwrittenMixed {
    std::vector<std::vector<MixedNumbers>> rules;
    int64_t tickSize;

    static bool sells(int64_t shape) { return shape == 1 || shape == 2; }

public:
    HandwrittenMixed(const std::vector<MixedNumbers>& all, const RuleLists& lists, int64_t tickSize) : tickSize(tickSize) {
        for (auto& list : lists) {
            auto& own = rules.emplace_back();
            for (int i : list) own.push_back(all.at(size_t(i)));
        }
    }
    bool test(int instrument, size_t i, const Values& t) const {
        const MixedNumbers& n = rules[instrument][i];
        bool prices = t.last != MISSING && t.vwap != MISSING;
        auto spreadUpTo = [&](int64_t most) { return t.spread != MISSING && t.spread <= most; };
        auto positionBelow = [&] { return t.position != MISSING && t.position < n.position; };
        auto volumeAbove = [&] { return t.volume != MISSING && t.volume > n.volume; };
        switch (n.shape) {
            case 0:
                return prices && t.last * SCALE < t.vwap * n.below && spreadUpTo(n.spread) && positionBelow();
            case 1:
                return prices && t.last * SCALE > t.vwap * n.above && t.position != MISSING && t.position > n.position;
            case 2:
                return t.bid != MISSING && t.bid >= n.price && volumeAbove() && spreadUpTo(500);
            case 3:
                return positionBelow() && ((t.ask != MISSING && t.ask <= n.price) || (prices && t.last * SCALE < t.vwap * n.below));
            case 4:
                return t.spread != MISSING && t.spread >= n.spread && prices && t.last < t.vwap && volumeAbove();
            case 5:
                return prices && t.last * SCALE <= t.vwap * n.below && positionBelow();
            case 6:
                return prices && (t.last * SCALE < t.vwap * n.below || t.last * SCALE > t.vwap * n.above) && spreadUpTo(n.spread);
            default:
                return t.ask != MISSING && t.ask < n.price && volumeAbove() && positionBelow();
        }
    }
    int64_t limit(int instrument, size_t i, const Values& t) const {
        bool sell = sells(rules[instrument][i].shape);
        int64_t price = sell ? t.bid : t.ask;
        return price == MISSING ? MISSING : roundLimit(price * SCALE, tickSize, !sell);
    }
};

}  // namespace org::limitless::traderules
