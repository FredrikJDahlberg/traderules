#pragma once

#include <algorithm>
#include <bit>

#include "org/limitless/traderules/evaluator.h"
#include "org/limitless/traderules/safety.h"
#include "org/limitless/traderules/tick_sizes.h"
#include "org/limitless/traderules/zone.h"

namespace org::limitless::traderules {

/// An Evaluator leaves the matches in a list, so their orders are sent in a second pass. Versions that answer for one rule at
/// a time, such as the interpreter, need no list.
///
/// Runs the rules of each instrument on its updates, with the same checks per rule as the Java engine. The safety limits are
/// optional, as the benchmarks have none.
template <class Versions, class Sink>
class Engine {
    struct Active {
        int64_t from, to, earliest, spacing, quantity;
        int count, daily, id;
        bool buy, ready;
        const TickSizes* tickSizes;  // or null if the limits are already rounded
        void sent(int64_t time) {
            count++;
            earliest = time + spacing;
        }
    };
    static constexpr std::pair<int64_t, int64_t> CLOSED = {std::numeric_limits<int64_t>::max(), MISSING};
    const std::vector<Rule>& rules;
    Versions& evaluator;
    Sink& sink;
    Safety* safety;
    std::vector<std::vector<Active>> byInstrument;
    std::vector<std::pair<int64_t, int64_t>> open;  // the earliest start and the latest end of an instrument's windows

    /// A refused order does not count as sent, so the rule may try again on the next update.
    void send(Active& a, int64_t time, int instrument, int64_t limit, const Values& t) {
        if (a.tickSizes) limit = a.tickSizes->round(limit, a.buy);
        if (safety && (safety->stopped.load(std::memory_order_relaxed) || !safety->allows(a.quantity, limit, t))) return;
        // For limits that the rules share, if the sink has any.
        if constexpr (requires { sink.allows(instrument, a.quantity, limit, time); })
            if (!sink.allows(instrument, a.quantity, limit, time)) return;
        a.sent(time);
        sink.order(a.id, instrument, a.buy, a.quantity, limit);
    }

public:
    /// The tick sizes, if any, are by instrument, for limits that the evaluator's tick size does not round enough.
    Engine(const std::vector<Rule>& rules, const RuleLists& lists, Versions& evaluator, Sink& sink, Safety* safety = nullptr,
           const std::vector<const TickSizes*>& tickSizes = {})
        : rules(rules), evaluator(evaluator), sink(sink), safety(safety) {
        for (auto& list : lists) {
            const TickSizes* sizes = tickSizes.empty() ? nullptr : tickSizes.at(byInstrument.size());
            auto& actives = byInstrument.emplace_back();
            for (int i : list)
                actives.push_back({0, 0, 0, rules[i].spacingNanos, rules[i].quantity, 0, rules[i].daily, i, rules[i].buy, false, sizes});
        }
        open.assign(byInstrument.size(), CLOSED);  // until the first startDay
    }

    /// Sets the day's windows and clears the counts. Called before the open, not per update.
    void startDay(int year, int month, int day) {
        std::map<std::pair<std::string, int>, int64_t> known;
        auto at = [&](const Rule& r, int minute) {
            auto [found, added] = known.try_emplace({r.zone, minute});
            if (added) found->second = localNanos(year, month, day, minute, r.zone);
            return found->second;
        };
        open.clear();
        for (auto& actives : byInstrument) {
            auto& [from, to] = open.emplace_back(CLOSED);
            for (Active& a : actives) {
                a.from = at(rules[a.id], rules[a.id].fromMinute);
                a.to = at(rules[a.id], rules[a.id].toMinute);
                a.earliest = MISSING;
                a.count = 0;
                from = std::min(from, a.from);
                to = std::max(to, a.to);
            }
        }
    }

    /// When the windows of the day open, and for which instrument, in the order of time.
    std::vector<std::pair<int64_t, int>> openings() const {
        std::vector<std::pair<int64_t, int>> all;
        for (size_t i = 0; i < byInstrument.size(); i++)
            for (const Active& a : byInstrument[i]) all.emplace_back(a.from, int(i));
        std::sort(all.begin(), all.end());
        all.erase(std::unique(all.begin(), all.end()), all.end());
        return all;
    }

    /// Counts an order that the rule sent earlier in the day, before a restart.
    void sent(int rule, int instrument, int64_t time) {
        for (Active& a : byInstrument[size_t(instrument)])
            if (a.id == rule) a.sent(time);
    }

    /// The window includes its start and excludes its end. The time is the update's own.
    void onUpdate(int64_t time, int instrument, const Values& t) {
        if (!safety) return evaluate(time, instrument, t);
        if (!safety->stopped.load(std::memory_order_relaxed)) evaluate(time, instrument, safety->clean(t));
    }

private:
    /// Windows, daily counts and spacing are checked only for the rules whose condition is true.
    void sendMarked(int64_t time, int instrument, const Values& t) {
        if (!evaluator.evaluate(instrument, t)) return;
        auto& actives = byInstrument[instrument];
        uint64_t* words = evaluator.bits();
        const int64_t* limits = evaluator.limits();
        for (size_t w = 0; w * 64 < actives.size(); w++) {
            uint64_t bits = words[w];
            if (!bits) continue;
            words[w] = 0;
            for (; bits; bits &= bits - 1) {
                size_t i = w * 64 + size_t(std::countr_zero(bits));
                if (i >= actives.size()) [[unlikely]]
                    throw std::runtime_error("match for a rule that does not exist");
                Active& a = actives[i];
                if (a.count >= a.daily || time < a.from || time >= a.to || time < a.earliest) continue;
                if (int64_t limit = limits[i]; limit != MISSING) send(a, time, instrument, limit, t);
            }
        }
    }

    void evaluate(int64_t time, int instrument, const Values& t) {
        auto& actives = byInstrument[instrument];
        if constexpr (AnswersWithBits<Versions>) {
            if (time < open[instrument].first || time >= open[instrument].second) return;
            try {
                sendMarked(time, instrument, t);
            } catch (...) {
                // What is left of this update's matches must not be sent on a later one. The bits are shared by all instruments.
                std::fill_n(evaluator.bits(), (actives.size() + 63) / 64, 0);
                throw;
            }
        } else if constexpr (!std::is_base_of_v<Evaluator, Versions>) {
            for (size_t i = 0; i < actives.size(); i++) {
                Active& a = actives[i];
                if (a.count >= a.daily || time < a.from || time >= a.to || time < a.earliest) continue;
                if (!evaluator.test(instrument, i, t)) continue;
                if (int64_t limit = evaluator.limit(instrument, i, t); limit != MISSING) send(a, time, instrument, limit, t);
            }
            return;
        } else {
            bool any = false;
            for (Active& a : actives) {
                a.ready = a.count < a.daily && time >= a.from && time < a.to && time >= a.earliest;
                any |= a.ready;
            }
            if (!any) return;
            const Match* m;
            for (int n = evaluator.evaluate(instrument, t, m); n > 0; n--, m++) {
                Active& a = actives[size_t(m->index)];
                if (!a.ready || m->limit == MISSING) continue;
                a.ready = false;  // faulty code may report a rule twice
                send(a, time, instrument, m->limit, t);
            }
        }
    }
};

}  // namespace org::limitless::traderules
