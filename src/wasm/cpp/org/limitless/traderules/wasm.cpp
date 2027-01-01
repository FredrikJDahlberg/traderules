#include <algorithm>
#include <cstring>
#include <unordered_map>

#include "org/limitless/traderules/sandbox.h"
#include "org/limitless/traderules/wasm.h"

/// Generates WebAssembly text from the rules and runs it with wasmtime.
///
/// Memory: the values at 0, the matches from MATCHES, then the rules' numbers. The host writes the values and reads the
/// matches; the module has no imports, so it can reach nothing else.
///
/// As in the Java compiler, "not" is pushed down to the comparisons and every comparison also requires its values to
/// be present, which is true exactly when three-valued logic gives true.
namespace org::limitless::traderules {
namespace {

constexpr int MATCHES = 64;
static_assert(sizeof(Values) <= MATCHES);
const char* const FIELDS[] = {"$last", "$bid", "$ask", "$spread", "$position", "$vwap", "$volume", "$openOrders"};

/// The code of one rule. With shared numbers they are loaded from $n, otherwise they are constants.
struct Generator {
    bool shared;
    std::vector<int64_t> numbers;
    bool used[FIELD_COUNT] = {};

    std::string number(int64_t v) {
        if (!shared || v == SCALE) return "(i64.const " + std::to_string(v) + ")";
        numbers.push_back(v);
        return "(i64.load offset=" + std::to_string(8 * (numbers.size() - 1)) + " (local.get $n))";
    }
    std::string get(int field) {
        used[field] = true;
        return std::string("(local.get ") + FIELDS[field] + ")";
    }
    std::string value(const Operand& o) {
        return o.field == CONSTANT ? number(o.value) : "(i64.mul " + get(o.field) + " " + number(o.value) + ")";
    }
    std::string present(const Operand& o, const std::string& code) {
        return o.field == CONSTANT ? code
                                   : "(i32.and (i64.ne " + get(o.field) + " (i64.const " + std::to_string(MISSING) + ")) " + code + ")";
    }

    std::string condition(const Condition& c, bool negated) {
        if (c.kind == Condition::NOT) return condition(c.parts[0], !negated);
        if (c.kind == Condition::COMPARE) {
            static const char* const plain[] = {"lt_s", "le_s", "gt_s", "ge_s", "eq"};
            static const char* const opposite[] = {"ge_s", "gt_s", "le_s", "lt_s", "ne"};
            std::string l = value(c.left), r = value(c.right);
            return present(c.left,
                           present(c.right, std::string("(i64.") + (negated ? opposite : plain)[int(c.op)] + " " + l + " " + r + ")"));
        }
        // Stops at the first part that decides, like the other versions.
        bool all = (c.kind == Condition::AND) != negated;
        std::vector<std::string> parts;
        for (auto& p : c.parts) parts.push_back(condition(p, negated));
        std::string code = parts.back();
        for (size_t i = parts.size() - 1; i-- > 0;)
            code = "(if (result i32) " + parts[i] +
                   (all ? " (then " + code + ") (else (i32.const 0)))" : " (then (i32.const 1)) (else " + code + "))");
        return code;
    }

    /// Appends a match to $out if the rule's condition is true.
    std::string rule(const Rule& r) {
        std::string test = condition(r.when, false), scaled = value(r.limit);
        std::string limit = "(if (result i64) " + present(r.limit, "(i32.const 1)") + " (then (i64.mul (call " +
                            (r.buy ? "$down " : "$up ") + scaled + " (i64.mul (local.get $tickSize) (i64.const " + std::to_string(SCALE) +
                            "))) (local.get $tickSize))) (else (i64.const " + std::to_string(MISSING) + ")))";
        return "(if " + test + " (then (i64.store (local.get $out) (local.get $index)) (i64.store offset=8 (local.get $out) " + limit +
               ") (local.set $out (i32.add (local.get $out) (i32.const 16)))))";
    }

    std::string locals() const {
        std::string s;
        for (int f = 0; f < FIELD_COUNT; f++)
            if (used[f]) s += std::string(" (local ") + FIELDS[f] + " i64)";
        return s;
    }
    std::string loads() const {
        std::string s;
        for (int f = 0; f < FIELD_COUNT; f++)
            if (used[f]) s += std::string(" (local.set ") + FIELDS[f] + " (i64.load offset=" + std::to_string(8 * f) + " (i32.const 0)))";
        return s;
    }
};

struct Wasm : Evaluator {
    /// Rules in a row that one call evaluates.
    struct Call {
        wasmtime_func_t function;
        int32_t numbers, count;
        int64_t first;
    };
    std::unique_ptr<Sandbox> sandbox;
    std::vector<std::vector<Call>> calls;
    std::vector<int64_t> counts;  ///< rules per instrument
    uint8_t* memory;
    int64_t tickSize;

    int evaluate(int instrument, const Values& t, const Match*& matches) override {
        std::memcpy(memory, &t, sizeof t);
        int32_t out = MATCHES;
        for (const Call& c : calls[instrument]) {
            wasmtime_val_raw_t v[5];
            v[0].i32 = out;
            v[1].i64 = tickSize;
            v[2].i64 = c.first;
            v[3].i32 = c.numbers;
            v[4].i32 = c.count;
            wasm_trap_t* trap = nullptr;
            auto* error = wasmtime_func_call_unchecked(sandbox->context, &c.function, v, 5, &trap);
            if (error || trap) [[unlikely]]
                check(error, trap);
            out = v[0].i32;
        }
        // What comes out of the sandbox is not trusted: a wrong position would make the host write outside its lists.
        int64_t rules = counts[instrument], bytes = int64_t(out) - MATCHES;
        if (bytes < 0 || bytes > rules * int64_t(sizeof(Match)) || bytes % int64_t(sizeof(Match))) [[unlikely]]
            throw std::runtime_error("WebAssembly: wrong number of matches");
        matches = reinterpret_cast<const Match*>(memory + MATCHES);
        int n = int(bytes / int64_t(sizeof(Match)));
        bool good = true;
        for (int i = 0; i < n; i++) good &= uint64_t(matches[i].index) < uint64_t(rules);
        if (!good) [[unlikely]]
            throw std::runtime_error("WebAssembly: match for a rule that does not exist");
        return n;
    }
};

const std::string PARAMETERS = "(param $out i32) (param $tickSize i64) (param $index i64) (param $n i32) (param $count i32) (result i32)";

}  // namespace

std::unique_ptr<Evaluator> wasm(const std::vector<Rule>& rules, const RuleLists& lists, int64_t tickSize, WasmMode mode) {
    size_t longest = 1;
    for (auto& l : lists) longest = std::max(longest, l.size());
    std::string functions;
    std::vector<int> shape(rules.size());
    std::vector<std::vector<int64_t>> numbers(rules.size());
    std::unordered_map<std::string, int> shapes;
    bool shared = mode != WasmMode::OWN;
    for (size_t i = 0; i < rules.size(); i++) {
        Generator g{shared, {}};
        std::string code = g.rule(rules[i]);
        numbers[i] = g.numbers;
        if (!shared) {
            functions += "  (func $r" + std::to_string(i) + " (param $out i32) (param $tickSize i64) (param $index i64) (result i32)" +
                         g.locals() + g.loads() + "\n    " + code + "\n    (local.get $out))\n";
            continue;
        }
        auto [found, added] = shapes.try_emplace(code, int(shapes.size()));
        shape[i] = found->second;
        if (!added) continue;
        functions += "  (func (export \"s" + std::to_string(shape[i]) + "\") " + PARAMETERS + g.locals() + g.loads() +
                     "\n    (loop $next\n      " + code + "\n      (local.set $n (i32.add (local.get $n) (i32.const " +
                     std::to_string(8 * g.numbers.size()) + ")))\n      (local.set $index (i64.add (local.get $index) (i64.const 1)))" +
                     "\n      (br_if $next (local.tee $count (i32.sub (local.get $count) (i32.const 1)))))\n    (local.get $out))\n";
    }
    if (!shared)
        for (size_t i = 0; i < lists.size(); i++) {
            functions += "  (func (export \"i" + std::to_string(i) + "\") " + PARAMETERS + "\n";
            for (size_t k = 0; k < lists[i].size(); k++)
                functions += "    (local.set $out (call $r" + std::to_string(lists[i][k]) +
                             " (local.get $out) (local.get $tickSize) (i64.const " + std::to_string(k) + ")))\n";
            functions += "    (local.get $out))\n";
        }

    std::vector<int64_t> table;
    size_t base = MATCHES + longest * sizeof(Match);
    auto e = std::make_unique<Wasm>();
    struct Planned {
        int shape, numbers, count, first;
    };
    std::vector<std::vector<Planned>> plan(lists.size());
    for (size_t i = 0; i < lists.size(); i++)
        for (size_t k = 0; k < lists[i].size(); k++) {
            int rule = lists[i][k];
            if (!shared) {
                if (k == 0) plan[i].push_back({int(i), 0, 0, 0});
                continue;
            }
            if (mode == WasmMode::PER_RULE || plan[i].empty() || plan[i].back().shape != shape[rule])
                plan[i].push_back({shape[rule], int(base + table.size() * 8), 0, int(k)});
            plan[i].back().count++;
            table.insert(table.end(), numbers[rule].begin(), numbers[rule].end());
        }
    size_t pages = (base + table.size() * 8) / 65536 + 1;
    e->sandbox = std::make_unique<Sandbox>("(module\n  (memory (export \"memory\") " + std::to_string(pages) + " " + std::to_string(pages) +
                                           ")" + ROUNDING + functions + ")");
    auto memory = e->sandbox->get("memory");
    // The memory cannot grow, so its address stays the same.
    e->memory = wasmtime_memory_data(e->sandbox->context, &memory.of.memory);
    std::memcpy(e->memory + base, table.data(), table.size() * 8);
    e->tickSize = tickSize;
    for (auto& l : lists) e->counts.push_back(int64_t(l.size()));
    for (auto& p : plan) {
        auto& calls = e->calls.emplace_back();
        for (auto& c : p)
            calls.push_back({e->sandbox->get((shared ? "s" : "i") + std::to_string(c.shape)).of.func, c.numbers, c.count, c.first});
    }
    return e;
}

std::unique_ptr<Evaluator> wasmModule(const std::string& body, int rules) {
    auto e = std::make_unique<Wasm>();
    e->sandbox = std::make_unique<Sandbox>("(module (memory (export \"memory\") 1 1) (func (export \"run\") " + PARAMETERS + body + "))");
    auto memory = e->sandbox->get("memory");
    e->memory = wasmtime_memory_data(e->sandbox->context, &memory.of.memory);
    e->tickSize = 100;
    e->counts = {rules};
    e->calls = {{{e->sandbox->get("run").of.func, 0, rules, 0}}};
    return e;
}

std::string runFaulty(const std::string& wat) {
    Sandbox s(wat);
    auto run = s.get("run");
    wasm_trap_t* trap = nullptr;
    auto* error = wasmtime_func_call(s.context, &run.of.func, nullptr, 0, nullptr, 0, &trap);
    return take(error, trap);
}

}  // namespace org::limitless::traderules
