#pragma once

#include <cstdint>
#include <limits>
#include <map>
#include <stdexcept>
#include <string>
#include <vector>

/// The rule model. It mirrors the Java version's Values and Rule.
namespace org::limitless::traderules {

constexpr int64_t MISSING = std::numeric_limits<int64_t>::min();
/// Offsets are whole millionths, so comparisons are exact integer arithmetic.
constexpr int64_t SCALE = 1'000'000;
constexpr int FIELD_COUNT = 8;
constexpr int CONSTANT = -1;

/// Market and position values. Prices are in 1/10,000 of the currency unit. Copied as it is to WebAssembly memory.
struct Values {
    int64_t last = MISSING, bid = MISSING, ask = MISSING, spread = MISSING;
    int64_t position = MISSING, vwap = MISSING, volume = MISSING, openOrders = MISSING;
    int64_t field(int i) const { return (&last)[i]; }
    int64_t& field(int i) { return (&last)[i]; }
};
static_assert(sizeof(Values) == FIELD_COUNT * 8);

/// A field times a factor in millionths, or a constant already multiplied by SCALE.
struct Operand {
    int field;
    int64_t value;
};

enum class Op { LT, LE, GT, GE, EQ };

struct Condition {
    enum Kind { OR, AND, NOT, COMPARE } kind;
    std::vector<Condition> parts;
    Op op{};
    Operand left{}, right{};
};

struct Rule {
    std::string name;
    std::vector<int> instruments;
    int fromMinute, toMinute;
    std::string zone;
    Condition when;
    bool buy;
    int64_t quantity;
    Operand limit;
    int daily;
    int64_t spacingNanos;
};

struct RuleError : std::runtime_error {
    using std::runtime_error::runtime_error;
};

/// Parses rule text, checks its units and resolves instrument names. Those given have the market, as in ERICB@XSTO.
/// The currencies are by the instrument's number.
std::vector<Rule> readRules(const std::string& text, const std::map<std::string, int>& instruments,
                            const std::vector<std::string>& currencies);
/// For instruments that all trade in one currency.
std::vector<Rule> readRules(const std::string& text, const std::map<std::string, int>& instruments, const std::string& currency);

/// Reading text and evaluating it both go deeper for each "not" and bracket, and must not run out of stack.
constexpr int MAX_NESTING = 10;

/// For each instrument, the numbers of its rules.
using RuleLists = std::vector<std::vector<int>>;
RuleLists listsOf(const std::vector<Rule>& rules, int instruments);

/// Rounds a price scaled by SCALE to the tick size: down for a buy, up for a sell.
inline int64_t roundLimit(int64_t scaled, int64_t tickSize, bool buy) {
    int64_t unit = SCALE * tickSize, q = scaled / unit, r = scaled % unit;
    if (buy && r < 0) q--;
    if (!buy && r > 0) q++;
    return q * tickSize;
}

}  // namespace org::limitless::traderules
