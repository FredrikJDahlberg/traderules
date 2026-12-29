#pragma once

#include "org/limitless/traderules/safety.h"

namespace org::limitless::traderules {

/// The tick sizes of one instrument, by price.
class TickSizes {
public:
    struct Step {
        int64_t from, size;
    };

    /// The prices from which the tick sizes apply rise from 0. Each must be on both its own tick size and the one before,
    /// so that rounding within one never gives a price that is wrong in the next.
    explicit TickSizes(std::vector<Step> given) : steps(std::move(given)) {
        if (steps.empty() || steps[0].from != 0) throw std::invalid_argument("tick sizes must start at price 0");
        for (size_t i = 0; i < steps.size(); i++) {
            auto [from, size] = steps[i];
            bool good = size > 0 && size <= Safety::MAX_VALUE && from <= Safety::MAX_VALUE;
            if (good && i > 0) good = from > steps[i - 1].from && from % size == 0 && from % steps[i - 1].size == 0;
            if (!good) throw std::invalid_argument("tick size " + std::to_string(size) + " from price " + std::to_string(from));
        }
    }

    /// Rounds a price down for a buy, up for a sell.
    int64_t round(int64_t price, bool buy) const {
        size_t i = steps.size() - 1;
        while (i > 0 && price < steps[i].from) i--;
        int64_t size = steps[i].size, rest = price % size;
        int64_t down = price - (rest < 0 ? rest + size : rest);
        return buy || down == price ? down : down + size;
    }

private:
    std::vector<Step> steps;
};

}  // namespace org::limitless::traderules
