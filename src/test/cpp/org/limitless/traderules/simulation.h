#pragma once

#include <algorithm>
#include <set>

#include "org/limitless/traderules/engine.h"
#include "org/limitless/traderules/feed.h"

namespace org::limitless::traderules {

/// Trading days made up from a seed. Prices wander and sometimes jump, volume builds up, nothing is known of an instrument
/// before its first trade, and some instruments are busier than others. On top of that come the values that history
/// seldom has: missing, zero, negative and enormous ones, and values at and next to the numbers in the rules.
class Simulation {
    struct Instrument {
        int64_t last, volume = 0, position = 0;
        __int128 traded = 0;
        std::vector<std::pair<int, int64_t>> edges;  // fields, and numbers that rules compare them with
    };
    std::vector<Instrument> instruments;
    std::vector<std::pair<int, std::string>> windows;  // minutes and zones where a window starts or ends
    int64_t price;
    uint64_t state;

    /// SplitMix64, so that a seed gives the same days everywhere.
    uint64_t random() {
        uint64_t z = state += 0x9E3779B97F4A7C15ULL;
        z = (z ^ (z >> 30)) * 0xBF58476D1CE4E5B9ULL;
        z = (z ^ (z >> 27)) * 0x94D049BB133111EBULL;
        return z ^ (z >> 31);
    }
    int64_t upTo(int64_t n) { return int64_t(random() % uint64_t(n)); }  // from 0 to n - 1

    static void collect(const Condition& c, std::vector<std::pair<int, int64_t>>& edges) {
        for (auto& p : c.parts) collect(p, edges);
        if (c.kind != Condition::COMPARE) return;
        if (c.left.field != CONSTANT && c.right.field == CONSTANT) edges.emplace_back(c.left.field, c.right.value / SCALE);
        if (c.right.field != CONSTANT && c.left.field == CONSTANT) edges.emplace_back(c.right.field, c.left.value / SCALE);
    }

public:
    Simulation(const std::vector<Rule>& rules, const RuleLists& lists, int64_t price, uint64_t seed) : price(price), state(seed) {
        std::set<std::pair<int, std::string>> all;
        for (auto& r : rules) all.insert({{r.fromMinute, r.zone}, {r.toMinute, r.zone}});
        windows.assign(all.begin(), all.end());
        for (auto& list : lists) {
            Instrument i{price, 0, 0, 0, {}};
            for (int r : list) collect(rules[size_t(r)].when, i.edges);
            instruments.push_back(i);
        }
    }

    void filled(int instrument, bool buy, int64_t quantity) { instruments[size_t(instrument)].position += buy ? quantity : -quantity; }

    /// Calls use(event) for about the given number of updates. The position in an update has the orders filled so far.
    template <class Use>
    void day(int year, int month, int date, int64_t updates, Use use) {
        for (Instrument& i : instruments) {
            i.last = price + price * (upTo(4'001) - 2'000) / 100'000;
            i.volume = i.position = 0;
            i.traded = 0;
        }
        // At each edge of a window every instrument has an update, and one the nanosecond before.
        std::vector<int64_t> edges;
        for (auto& [minute, zone] : windows) {
            int64_t at = localNanos(year, month, date, minute, zone);
            edges.insert(edges.end(), {at - 1, at});
        }
        std::sort(edges.begin(), edges.end());
        constexpr int64_t MINUTE = 60'000'000'000;
        int64_t time = edges.front() - 5 * MINUTE, step = (edges.back() + 10 * MINUTE - time) / updates;
        size_t edge = 0;
        for (int64_t k = 0; k < updates; k++) {
            time += upTo(2 * step);
            for (; edge < edges.size() && edges[edge] <= time; edge++)
                for (size_t i = 0; i < instruments.size(); i++) use(feed::Event{edges[edge], int(i), values(instruments[i])});
            auto n = int64_t(instruments.size());
            int64_t i = std::min(upTo(n), upTo(n));
            use(feed::Event{time, int(i), values(instruments[size_t(i)])});
        }
    }

private:
    Values values(Instrument& i) {
        i.last += i.last * (upTo(2'001) - 1'000) / 1'000'000;
        if (upTo(2'000) == 0) i.last += i.last * (upTo(201) - 100) / 1'000;  // a jump of up to 10 %
        i.last = std::max<int64_t>(i.last, 100);
        if (upTo(i.volume ? 2 : 20) == 0) {
            int64_t shares = 1 + upTo(2'000);
            i.volume += shares;
            i.traded += __int128(shares) * i.last;
        }
        Values t;
        int64_t spread = 100 * (1 + upTo(15));
        t.bid = i.last - spread / 2;
        t.ask = t.bid + spread;
        t.spread = spread;
        t.position = i.position;
        t.volume = i.volume;
        t.openOrders = upTo(2) ? 0 : 100 * upTo(20);
        if (i.volume) {
            t.last = i.last;
            t.vwap = int64_t(i.traded / i.volume);
        }
        if (!i.edges.empty() && upTo(5) == 0) {
            auto [field, value] = i.edges[size_t(upTo(int64_t(i.edges.size())))];
            t.field(field) = value + upTo(3) - 1;
        }
        if (upTo(30) == 0) {
            constexpr int64_t MOST = std::numeric_limits<int64_t>::max();
            const int64_t odd[] = {MISSING,           MISSING, 0, -1, -i.last, MOST, -MOST, Safety::MAX_VALUE, Safety::MAX_VALUE + 1,
                                   -Safety::MAX_VALUE};
            t.field(int(upTo(FIELD_COUNT))) = odd[upTo(std::size(odd))];
        }
        return t;
    }
};

}  // namespace org::limitless::traderules
