#include "org/limitless/traderules/generated.h"

#include <algorithm>
#include <unordered_map>

#include "org/limitless/traderules/library.h"

namespace org::limitless::traderules {
namespace {

/// With fewer rules in a row, it is better to compare only what each rule needs than to make the shared comparisons first.
constexpr int64_t AHEAD_FROM = 8;

/// The code of one shape of rule. Its numbers are read from n, except those marked as shared, which are written into the code.
struct Generator {
    std::vector<bool> shared;  // by number, or empty if it is not known yet
    std::vector<int64_t> numbers;
    size_t own = 0;      // numbers that are not shared
    bool ahead = false;  // whether comparisons of shared numbers are made before the loop
    std::vector<std::string> made;
    bool used[FIELD_COUNT] = {};

    std::string number(int64_t v) {
        if (v == SCALE) return "SCALE";
        numbers.push_back(v);
        if (!shared.empty() && shared[numbers.size() - 1]) return std::to_string(v) + "LL";
        return "n[" + std::to_string(own++) + "]";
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
            size_t before = own;
            std::string l = value(c.left), r = value(c.right);
            std::string code = "(" + present(c.left) + present(c.right) + l + " " + (negated ? opposite : plain)[int(c.op)] + " " + r + ")";
            if (!ahead || own != before) return code;
            auto found = std::find(made.begin(), made.end(), code);
            if (found == made.end()) found = made.insert(found, code);
            return "same" + std::to_string(found - made.begin());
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
        std::string limit = (r.buy ? "down(" : "up(") + scaled + ", tickSize)";
        if (!missing.empty()) limit = missing + "true ? " + limit + " : MISSING";
        for (size_t k = 0; k < made.size(); k++) loads += "  const bool same" + std::to_string(k) + " = " + made[k] + ";\n";
        return "(const Values* t, Match* __restrict out, i64 tickSize, i64 index, const i64* __restrict n, i64 count) {\n" + loads +
               "  for (; count > 0; count--, index++, n += " + std::to_string(own) + ")\n    if (" + test + ")\n      *out++ = {index, " +
               limit + "};\n  return out;\n}\n";
    }
};

using Function = Match* (*)(const Values*, Match*, int64_t, int64_t, const int64_t*, int64_t);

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

    int evaluate(int instrument, const Values& t, const Match*& matches) override {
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
    std::vector<size_t> first;              // by shape, a rule that has it
    std::vector<std::vector<bool>> shared;  // by shape, whether all its rules have the same number
    for (size_t i = 0; i < rules.size(); i++) {
        Generator g;
        std::string function = g.function(rules[i]);
        numbers[i] = std::move(g.numbers);
        auto [found, added] = shapes.try_emplace(function, int(shapes.size()));
        shape[i] = found->second;
        if (added) {
            first.push_back(i);
            shared.emplace_back(numbers[i].size(), true);
        }
        auto& same = shared[shape[i]];
        for (size_t k = 0; k < same.size(); k++) same[k] = same[k] && numbers[i][k] == numbers[first[shape[i]]][k];
    }
    std::string code = PRELUDE;
    for (size_t s = 0; s < first.size(); s++) {
        for (bool ahead : {false, true}) {
            Generator g;
            g.shared = shared[s];
            g.ahead = ahead;
            code += std::string("extern \"C\" Match* ") + (ahead ? "a" : "s") + std::to_string(s) + g.function(rules[first[s]]);
        }
    }
    auto e = std::make_unique<Generated>();
    e->library = std::make_unique<Library>(code);
    e->tickSize = tickSize;
    std::vector<Function> functions, ahead;
    for (size_t s = 0; s < shapes.size(); s++) {
        functions.push_back(e->library->get<Function>("s" + std::to_string(s)));
        ahead.push_back(e->library->get<Function>("a" + std::to_string(s)));
    }
    size_t longest = 1;
    for (auto& list : lists) {
        auto& calls = e->calls.emplace_back();
        longest = std::max(longest, list.size());
        for (size_t k = 0; k < list.size(); k++) {
            int rule = list[k];
            if (k == 0 || shape[list[k - 1]] != shape[rule]) calls.push_back({functions[shape[rule]], e->table.size(), int64_t(k), 0});
            calls.back().count++;
            for (size_t j = 0; j < numbers[rule].size(); j++)
                if (!shared[shape[rule]][j]) e->table.push_back(numbers[rule][j]);
        }
    }
    for (auto& calls : e->calls)
        for (auto& c : calls)
            if (c.count >= AHEAD_FROM)
                c.function = ahead[size_t(std::find(functions.begin(), functions.end(), c.function) - functions.begin())];
    e->out.resize(longest);
    return e;
}

}  // namespace org::limitless::traderules
