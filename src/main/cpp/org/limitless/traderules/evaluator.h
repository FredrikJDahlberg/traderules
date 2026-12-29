#pragma once

#include <concepts>

#include "org/limitless/traderules/rule.h"

/// The two ways in which generated code answers. The engine accepts either, whatever the code was generated in.
namespace org::limitless::traderules {

/// A rule whose condition is certainly true: its position in the instrument's list, and its limit price or MISSING.
struct Match {
    int64_t index, limit;
};

/// Evaluates all rules of one instrument on one update, in order, and returns the number of matches.
struct Evaluator {
    virtual ~Evaluator() = default;
    virtual int evaluate(int instrument, const Values& t, const Match*& matches) = 0;
};

/// Evaluates all rules of an instrument together, and answers with a bit and a limit per rule.
template <class E>
concept AnswersWithBits = requires(E& e, const Values& t) {
    { e.evaluate(0, t) } -> std::convertible_to<bool>;
    { e.bits() } -> std::same_as<uint64_t*>;
    { e.limits() } -> std::same_as<const int64_t*>;
};

}  // namespace org::limitless::traderules
