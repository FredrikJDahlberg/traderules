#pragma once

#include <memory>

#include "org/limitless/traderules/rule.h"

namespace org::limitless::traderules {

struct Sandbox;

/// Evaluates all rules of an instrument together in WebAssembly, with one call per update. As in Java's BatchCompiler,
/// what the rules share is checked once, and the rules are sorted by a number of an inequality, so that only those for
/// which it is true are visited. Sample updates show which inequality leaves the fewest.
///
/// The sandbox answers with a bit per rule, so it cannot report a rule twice, whatever its code does.
class Batched {
    struct Call;
    std::unique_ptr<Sandbox> sandbox;
    std::vector<Call> calls;  // by instrument
    std::unique_ptr<Call> function;
    uint8_t* memory = nullptr;
    int64_t tickSize;
    size_t limitsAt = 0;

public:
    /// The sample, if any, has typical updates, update i being for instrument i % instruments. It only affects speed.
    Batched(const std::vector<Rule>& rules, const RuleLists& lists, int64_t tickSize, const std::vector<Values>& sample = {});
    /// One instrument evaluated by the given function body, to test how faulty code is handled.
    Batched(const std::string& body, int rules);
    ~Batched();

    /// Whether any rule's condition is certainly true. Their bits are then set, and stay set until they are cleared.
    bool evaluate(int instrument, const Values& t);
    uint64_t* bits() { return reinterpret_cast<uint64_t*>(memory + BITS); }
    /// By position in the instrument's list: the limit price, or MISSING. Only for the rules whose bits are set.
    const int64_t* limits() const { return reinterpret_cast<const int64_t*>(memory + limitsAt); }

    static constexpr size_t BITS = 64;
    static_assert(sizeof(Values) <= BITS);
};

}  // namespace org::limitless::traderules
