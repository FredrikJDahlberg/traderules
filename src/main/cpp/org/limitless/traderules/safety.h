#pragma once

#include <atomic>
#include <cstdlib>

#include "org/limitless/traderules/rule.h"

namespace org::limitless::traderules {

/// What the engine checks whatever the rules say. A rule that is wrong but valid is stopped only here.
struct Safety {
    /// The largest quantity of one order, in shares.
    int64_t maxQuantity = 10'000;
    /// How far a limit price may be from the last price, in millionths of the last price.
    int64_t maxAway = 50'000;
    /// The stop button, which any thread may press. It stays pressed until it is released, also over a new day.
    std::atomic<bool> stopped = false;

    // What has been refused, for the engine's own thread.
    int64_t badValues = 0, badQuantities = 0, badPrices = 0;

    /// Rules multiply a value by at most 2 * SCALE, so nothing overflows up to here. The reader has the same limit for
    /// the numbers in rules.
    static constexpr int64_t MAX_VALUE = std::numeric_limits<int64_t>::max() / (2 * SCALE);

    /// The values, with those that cannot be real taken as missing, so that no rule acts on them.
    Values clean(Values t) {
        for (int f = 0; f < FIELD_COUNT; f++) {
            int64_t& v = t.field(f);
            if (v >= -MAX_VALUE && v <= MAX_VALUE) continue;
            badValues += v != MISSING;
            v = MISSING;
        }
        return t;
    }

    /// Without a last price, there is nothing to compare the limit with, so the order is refused.
    bool allows(int64_t quantity, int64_t limit, const Values& t) {
        if (quantity > maxQuantity) return badQuantities++, false;
        bool near = t.last > 0 && limit > 0 && __int128(std::abs(limit - t.last)) * SCALE <= __int128(t.last) * maxAway;
        if (!near) badPrices++;
        return near;
    }
};

}  // namespace org::limitless::traderules
