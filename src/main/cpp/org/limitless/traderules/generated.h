#pragma once

#include <memory>

#include "org/limitless/traderules/evaluator.h"
#include "org/limitless/traderules/library.h"

namespace org::limitless::traderules {

/// Rules translated to C++, compiled with the system's compiler and loaded into the engine's process. One function per
/// shape of rule, looping over the rules' numbers. Nothing isolates the rules' code: a fault in the generator could damage
/// the engine.
std::unique_ptr<Evaluator> generated(const std::vector<Rule>& rules, const RuleLists& lists, int64_t tickSize);

/// Evaluates all rules of an instrument together. As in Java's BatchCompiler, what the rules share is checked once, and the
/// rules are sorted by a number of an inequality, so that only those for which it is true are visited. Sample updates show
/// which inequality leaves the fewest. Nothing isolates this code either.
class NativeBatched {
    using Function = int (*)(const Values*, const char*, int64_t, int64_t, uint64_t*, int64_t*);
    struct Call {
        Function function;
        int64_t header;
    };
    std::unique_ptr<Library> library;
    std::vector<std::vector<Call>> calls;  // by instrument
    std::vector<int64_t> data;
    std::vector<uint64_t> found;
    std::vector<int64_t> prices;
    int64_t tickSize;

public:
    /// The sample, if any, has typical updates, update i being for instrument i % instruments. It only affects speed.
    NativeBatched(const std::vector<Rule>& rules, const RuleLists& lists, int64_t tickSize, const std::vector<Values>& sample = {});

    /// Whether any rule's condition is certainly true. Their bits are then set, and stay set until they are cleared.
    bool evaluate(int instrument, const Values& t) {
        int any = 0;
        for (const Call& c : calls[size_t(instrument)])
            any |= c.function(&t, reinterpret_cast<const char*>(data.data()), c.header, tickSize, found.data(), prices.data());
        return any;
    }
    uint64_t* bits() { return found.data(); }
    /// By position in the instrument's list: the limit price, or MISSING. Only for the rules whose bits are set.
    const int64_t* limits() const { return prices.data(); }
};

}  // namespace org::limitless::traderules
