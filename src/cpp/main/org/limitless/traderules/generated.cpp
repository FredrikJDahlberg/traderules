#include "org/limitless/traderules/generated.h"

#include <unordered_map>

#include "org/limitless/traderules/library.h"

namespace org::limitless::traderules {
namespace {

/// The code of one shape of rule. Its numbers are read from n.
struct Generator {
    std::vector<int64_t> numbers;
    bool used[FIELD_COUNT] = {};

    std::string number(int64_t v) {
        if (v == SCALE) return "SCALE";
        numbers.push_back(v);
        return "n[" + std::to_string(numbers.size() - 1) + "]";
    }
    std::string value(const Operand& o) {
        if (o.field == CONSTANT) return number(o.value);
        used[o.field] = true;
        return std::string(FIELDS[o.field]) + " * " + number(o.value);
    }
    static std::string present(const Operand& o) { return o.field == CONSTANT ? "" : std::string(FIELDS[o.field]) + " != MISSING && "; }

    std::string condition(const Condition& c, bool negated) {
        if (c.kind == Condition::NOT) return condition(c.parts[0], !negated);
        if (c.kind == Condition::COMPARE) {
            static const char* const plain[] = {"<", "<=", ">", ">=", "=="};
            static const char* const opposite[] = {">=", ">", "<=", "<", "!="};
            std::string l = value(c.left), r = value(c.right);
            return "(" + present(c.left) + present(c.right) + l + " " + (negated ? opposite : plain)[int(c.op)] + " " + r + ")";
        }
        std::string code;
        for (auto& p : c.parts)
            code += (code.empty() ? "(" : (c.kind == Condition::AND) != negated ? " && " : " || ") + condition(p, negated);
        return code + ")";
    }

    /// The parameters and body of a function that evaluates count rules and appends the matches to out.
    std::string function(const Rule& r) {
        std::string test = condition(r.when, false), scaled = value(r.limit), missing = present(r.limit), loads;
        for (int f = 0; f < FIELD_COUNT; f++)
            if (used[f]) loads += std::string("  const i64 ") + FIELDS[f] + " = t->" + FIELDS[f] + ";\n";
        std::string limit = (r.buy ? "down(" : "up(") + scaled + ", tick)";
        if (!missing.empty()) limit = missing + "true ? " + limit + " : MISSING";
        return "(const Tick* t, Match* __restrict out, i64 tick, i64 index, const i64* __restrict n, i64 count) {\n" + loads +
               "  for (; count > 0; count--, index++, n += " + std::to_string(numbers.size()) + ")\n    if (" + test +
               ")\n      *out++ = {index, " + limit + "};\n  return out;\n}\n";
    }
};

using Function = Match* (*)(const Tick*, Match*, int64_t, int64_t, const int64_t*, int64_t);

struct Generated : Evaluator {
    /// Rules in a row with the same shape.
    struct Call {
        Function function;
        size_t numbers;
        int64_t first, count;
    };
    std::unique_ptr<Library> library;
    std::vector<std::vector<Call>> calls;
    std::vector<int64_t> table;
    std::vector<Match> out;
    int64_t tickSize;

    int evaluate(int instrument, const Tick& t, const Match*& matches) override {
        Match* end = out.data();
        for (const Call& c : calls[instrument]) end = c.function(&t, end, tickSize, c.first, table.data() + c.numbers, c.count);
        matches = out.data();
        return int(end - out.data());
    }
};

}  // namespace

std::unique_ptr<Evaluator> generated(const std::vector<Rule>& rules, const RuleLists& lists, int64_t tickSize) {
    std::unordered_map<std::string, int> shapes;
    std::vector<int> shape(rules.size());
    std::vector<std::vector<int64_t>> numbers(rules.size());
    std::string code = PRELUDE;
    for (size_t i = 0; i < rules.size(); i++) {
        Generator g;
        std::string function = g.function(rules[i]);
        numbers[i] = g.numbers;
        auto [found, added] = shapes.try_emplace(function, int(shapes.size()));
        shape[i] = found->second;
        if (added) code += "extern \"C\" Match* s" + std::to_string(shape[i]) + function;
    }
    auto e = std::make_unique<Generated>();
    e->library = std::make_unique<Library>(code);
    e->tickSize = tickSize;
    std::vector<Function> functions;
    for (size_t s = 0; s < shapes.size(); s++) {
        functions.push_back(e->library->get<Function>("s" + std::to_string(s)));
    }
    size_t longest = 1;
    for (auto& list : lists) {
        auto& calls = e->calls.emplace_back();
        longest = std::max(longest, list.size());
        for (size_t k = 0; k < list.size(); k++) {
            int rule = list[k];
            if (k == 0 || shape[list[k - 1]] != shape[rule]) calls.push_back({functions[shape[rule]], e->table.size(), int64_t(k), 0});
            calls.back().count++;
            e->table.insert(e->table.end(), numbers[rule].begin(), numbers[rule].end());
        }
    }
    e->out.resize(longest);
    return e;
}

}  // namespace org::limitless::traderules
