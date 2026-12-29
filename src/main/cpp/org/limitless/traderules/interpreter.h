#pragma once

#include "org/limitless/traderules/rule.h"

namespace org::limitless::traderules {

/// Walks the syntax tree with three-valued logic. Not for production: the generated rules are checked against it. Answers
/// for one rule at a time, i being its position in the instrument's list.
class Interpreted {
    enum Truth { FALSE, UNKNOWN, TRUE };
    std::vector<std::vector<Rule>> rules;
    int64_t tickSize;

    static int64_t value(const Operand& o, const Values& t) {
        if (o.field == CONSTANT) return o.value;
        int64_t v = t.field(o.field);
        return v == MISSING ? v : v * o.value;
    }
    static Truth eval(const Condition& c, const Values& t);

public:
    Interpreted(const std::vector<Rule>& all, const RuleLists& lists, int64_t tickSize) : tickSize(tickSize) {
        for (auto& list : lists) {
            auto& own = rules.emplace_back();
            for (int i : list) own.push_back(all[i]);
        }
    }
    bool test(int instrument, size_t i, const Values& t) const { return eval(rules[instrument][i].when, t) == TRUE; }
    int64_t limit(int instrument, size_t i, const Values& t) const {
        const Rule& r = rules[instrument][i];
        int64_t v = value(r.limit, t);
        return v == MISSING ? v : roundLimit(v, tickSize, r.buy);
    }
};

}  // namespace org::limitless::traderules
