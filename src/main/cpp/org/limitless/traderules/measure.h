#pragma once

#include "org/limitless/traderules/rule.h"

namespace org::limitless::traderules {

enum class Unit { PRICE, SHARES };

/// What a measure is calculated from, a bit for each. The rule service ignores what no rule needs.
enum Input { TRADES = 1, ORDERS = 2, OWN_TRADES = 4, OWN_ORDERS = 8 };

/// What rules can read, in the order of the fields of Values. The same as in Java's Measure. To add a measure, add it to
/// both, with a field in Values, a word in the grammar, and its calculation in the rule service.
struct Measure {
    Unit unit;
    Input input;
};
inline constexpr Measure MEASURES[FIELD_COUNT] = {
    {Unit::PRICE, TRADES},       // last
    {Unit::PRICE, ORDERS},       // bid
    {Unit::PRICE, ORDERS},       // ask
    {Unit::PRICE, ORDERS},       // spread
    {Unit::SHARES, OWN_TRADES},  // position
    {Unit::PRICE, TRADES},       // vwap
    {Unit::SHARES, TRADES},      // volume
    {Unit::SHARES, OWN_ORDERS},  // open orders
};
enum MeasureBit { LAST = 1, BID = 2, ASK = 4, SPREAD = 8, POSITION = 16, VWAP = 32, VOLUME = 64, OPEN_ORDERS = 128 };

constexpr int measuresFrom(Input input) {
    int bits = 0;
    for (int i = 0; i < FIELD_COUNT; i++) bits |= MEASURES[i].input == input ? 1 << i : 0;
    return bits;
}

/// The measures that a rule reads, a bit for each.
inline int usedBy(const Operand& o) { return o.field == CONSTANT ? 0 : 1 << o.field; }
inline int usedBy(const Condition& c) {
    int bits = c.kind == Condition::COMPARE ? usedBy(c.left) | usedBy(c.right) : 0;
    for (auto& p : c.parts) bits |= usedBy(p);
    return bits;
}
inline int usedBy(const Rule& r) { return usedBy(r.when) | usedBy(r.limit); }

}  // namespace org::limitless::traderules
