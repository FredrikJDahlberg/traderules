#pragma once

#include "org/limitless/traderules/batch.h"
#include "org/limitless/traderules/wasm.h"
#include "org/limitless/traderules/workload.h"

namespace org::limitless::traderules::wasm_versions {

const std::vector<std::string> VERSIONS = {"WASM_OWN", "WASM_SHARED", "WASM_PER_RULE", "WASM_BATCHED", "WASM_BATCHED_SAMPLED"};

/// As workload::with, for the versions in WebAssembly.
struct With {
    template <class Use>
    void operator()(const std::string& version, const std::string&, const std::vector<Rule>& rules, const RuleLists& lists, Use use,
                    const std::vector<Values>& sample = {}, const std::vector<MixedNumbers>& = {}) const {
        if (version == "WASM_BATCHED" || version == "WASM_BATCHED_SAMPLED") {
            Batched e(rules, lists, workload::TICK_SIZE, version == "WASM_BATCHED" ? std::vector<Values>() : sample);
            return use(e);
        }
        static const std::map<std::string, WasmMode> modes = {
            {"WASM_OWN", WasmMode::OWN}, {"WASM_SHARED", WasmMode::SHARED}, {"WASM_PER_RULE", WasmMode::PER_RULE}};
        auto mode = modes.find(version);
        if (mode == modes.end()) throw std::runtime_error("unknown version " + version);
        auto e = wasm(rules, lists, workload::TICK_SIZE, mode->second);
        use(*e);
    }
};
constexpr With with;

}  // namespace org::limitless::traderules::wasm_versions
