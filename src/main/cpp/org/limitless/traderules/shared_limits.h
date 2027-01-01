#pragma once

#include <algorithm>
#include <cstdint>
#include <limits>
#include <stdexcept>
#include <vector>

namespace org::limitless::traderules {

/// Limits on the orders of all rules together: how many in any one second, and their value in a day, separately for each
/// currency. Every order sent counts, buys and sells alike, also if it is later cancelled or rejected. The same as Java's
/// SharedLimits. Allocates nothing per order.
class SharedLimits {
    static constexpr int64_t SECOND = 1'000'000'000, PRICE_UNITS = 10'000;

    int64_t maxValue;
    std::vector<int64_t> left;   // of the day's value, by currency, in 1/10,000
    std::vector<int64_t> times;  // of the latest orders, as many as may be sent in a second
    size_t oldest = 0;           // the place in times of the earliest

public:
    /// The largest daily value is in whole units of each currency.
    SharedLimits(int maxPerSecond, int64_t maxDailyValue, size_t currencies) {
        if (maxPerSecond < 1 || maxPerSecond > 1'000'000 || maxDailyValue < 1 ||
            maxDailyValue > std::numeric_limits<int64_t>::max() / PRICE_UNITS)
            throw std::invalid_argument("shared limits");
        maxValue = maxDailyValue * PRICE_UNITS;
        left.resize(currencies);
        times.resize(size_t(maxPerSecond));
        startDay();
    }

    void startDay() {
        std::fill(left.begin(), left.end(), maxValue);
        std::fill(times.begin(), times.end(), std::numeric_limits<int64_t>::min());
        oldest = 0;
    }

    bool allowsTime(int64_t time) const { return time - SECOND >= times[oldest]; }

    /// Divides, as the product could overflow.
    bool allowsValue(size_t currency, int64_t quantity, int64_t price) const { return price > 0 && quantity <= left[currency] / price; }

    /// Counts an order. One from before a restart may be over the limits, and then nothing is left.
    void sent(size_t currency, int64_t quantity, int64_t price, int64_t time) {
        left[currency] = allowsValue(currency, quantity, price) ? left[currency] - quantity * price : 0;
        times[oldest] = time;
        oldest = oldest + 1 == times.size() ? 0 : oldest + 1;
    }
};

}  // namespace org::limitless::traderules
