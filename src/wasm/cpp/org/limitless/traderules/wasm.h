#pragma once

#include <memory>

#include "org/limitless/traderules/evaluator.h"

namespace org::limitless::traderules {

enum class WasmMode {
    OWN,       ///< A function per rule, with its numbers in the code. One call into the sandbox per update.
    SHARED,    ///< A function per shape of rule, looping over the rules' numbers. One call per run of rules of one shape.
    PER_RULE,  ///< As SHARED, but one call into the sandbox per rule, to show what the crossing costs.
};
std::unique_ptr<Evaluator> wasm(const std::vector<Rule>& rules, const RuleLists& lists, int64_t tickSize, WasmMode mode);

/// One instrument evaluated by the given function body instead of generated code, to test how faulty code is handled.
std::unique_ptr<Evaluator> wasmModule(const std::string& body, int rules);

/// Runs WebAssembly text that is expected to be faulty, and returns the runtime's message. Empty if it did not fail.
std::string runFaulty(const std::string& wat);

}  // namespace org::limitless::traderules
