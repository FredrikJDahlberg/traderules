#include <set>

#include "org/limitless/traderules/generated.h"
#include "org/limitless/traderules/plan.h"

namespace org::limitless::traderules {
namespace {

using namespace batching;

std::string str(size_t v) { return std::to_string(v); }

std::string join(const std::vector<std::string>& parts, const char* between) {
    std::string code;
    for (auto& p : parts) code += (code.empty() ? "" : between) + p;
    return code.empty() ? "true" : code;
}

/// The function of one batch. What does not vary inside its loops is left for the compiler to move out.
class Generator : public Plan {
    std::set<int> fields;

public:
    std::string code;  // from the parameters on

    Generator(const Rule& rule, const Shape& shape, std::vector<const std::vector<int64_t>*> n, const std::vector<Values>& sample)
        : Plan(rule, shape, std::move(n), sample) {
        std::vector<const Node*> alternatives;
        split(shape.when, '|', alternatives);
        std::string body;
        for (size_t a = 0; a < alternatives.size(); a++) body += alternative(int(a), *alternatives[a]);
        code =
            "(const Values* t, const char* data, i64 at, i64 tickSize, u64* __restrict bits, i64* __restrict limits) {\n"
            "  const i64* const d = (const i64*)(data + at);\n  const i64 n = d[0];\n  int any = 0;\n";
        size_t at = 1;
        for (size_t i = 0; i < shared.size(); i++) code += "  const i64 s" + str(i) + " = d[" + str(at++) + "];\n";
        for (size_t i = 0; i < columns.size(); i++) code += array("c" + str(i), at++);
        for (size_t i = 0; i < orders.size(); i++) code += array("p" + str(i), at++);
        for (int f : fields) code += std::string("  const i64 ") + FIELDS[f] + " = t->" + FIELDS[f] + ";\n";
        code += body + "  return any;\n}\n";
    }

private:
    static std::string array(const std::string& name, size_t at) {
        return "  const i64* __restrict const " + name + " = (const i64*)(data + d[" + str(at) + "]);\n";
    }
    std::string get(int field) {
        fields.insert(field);
        return FIELDS[field];
    }
    std::vector<std::string> present(const Node& n) {
        std::vector<std::string> v;
        for (auto* o : {&n.left, &n.right})
            if (o->field != CONSTANT) v.push_back(get(o->field) + " != MISSING");
        return v;
    }
    std::string value(const Operand& o, int slot, int a, const std::string& i) {
        std::string number = slot == LITERAL ? "SCALE"
                             : varies(slot)  ? "c" + columnPlace(a, slot) + "[" + i + "]"
                                             : "s" + sharedPlace(slot);
        return o.field == CONSTANT ? number : get(o.field) + " * " + number;
    }
    std::string compare(const Node& n, int a, const std::string& i) {
        std::string l = value(n.left, n.leftSlot, a, i);
        return l + " " + n.op + " " + value(n.right, n.rightSlot, a, i);
    }
    std::string condition(const Node& n, int a, const std::string& i) {
        std::vector<std::string> parts;
        if (n.kind == '?') {
            parts = present(n);
            parts.push_back(compare(n, a, i));
        } else {
            for (auto& p : n.parts) parts.push_back(condition(p, a, i));
        }
        return "(" + join(parts, n.kind == '|' ? " || " : " && ") + ")";
    }

    std::string alternative(int a, const Node& node) {
        std::vector<const Node*> parts;
        split(node, '&', parts);
        std::vector<std::string> once, rest;
        for (auto* p : parts) {
            if (!varies(*p)) {
                once.push_back(condition(*p, a, ""));
            } else if (p->kind == '?') {
                for (auto& c : present(*p)) once.push_back(c);
            }
        }
        auto [each, index] = choose(parts);
        std::string code = "  do {\n    if (!(" + join(once, " && ") + ")) break;\n    i64 i = 0, step = 1, left = n;\n";
        std::string going = "left > 0";
        if (index) {
            // The inequality is true for the rules at one end only. A small batch starts at that end and stops where it is
            // false, and a large one finds that place by binary search.
            code += "    const bool atStart = " + compare(*index, a, "0") + ", atEnd = " + compare(*index, a, "n - 1") +
                    ";\n    if (!atStart && !atEnd) break;\n";
            if (numbers.size() > LINEAR_UP_TO) {
                code +=
                    "    if (atStart != atEnd) {\n      i64 low = 0, high = n - 1;\n      while (high - low > 1) {\n"
                    "        const i64 m = (low + high) / 2;\n        if (atStart == (" +
                    compare(*index, a, "m") +
                    ")) low = m; else high = m;\n      }\n"
                    "      if (atStart) left = high; else i = high, left = n - high;\n    }\n";
            } else {
                code += "    const bool all = atStart && atEnd;\n    if (!atStart) i = n - 1, step = -1;\n";
                going += " && (all || " + compare(*index, a, "i") + ")";
            }
        }
        for (auto* p : each) rest.push_back(p->kind == '?' ? compare(*p, a, "i") : condition(*p, a, "i"));
        const Operand& l = rule.limit;
        std::string limit = (rule.buy ? "down(" : "up(") + value(l, shape.limitSlot, a, "i") + ", tickSize)";
        if (l.field != CONSTANT) limit = get(l.field) + " == MISSING ? MISSING : " + limit;
        limit = "const i64 limit = " + limit + ";\n";
        bool own = varies(shape.limitSlot);
        if (!own) code += "    " + limit;
        code += "    for (; " + going + "; left--, i += step) {\n";
        if (!rest.empty()) code += "      if (!(" + join(rest, " && ") + ")) continue;\n";
        if (own) code += "      " + limit;
        code += "      const i64 p = p" + std::to_string(a) + "[i];\n";
        return code + "      bits[p >> 6] |= 1ULL << (p & 63);\n      limits[p] = limit;\n      any = 1;\n    }\n  } while (false);\n";
    }
};

}  // namespace

NativeBatched::NativeBatched(const std::vector<Rule>& rules, const RuleLists& lists, int64_t tickSize, const std::vector<Values>& sample)
    : calls(lists.size()), tickSize(tickSize) {
    std::map<std::string, size_t> kinds;
    std::string code = PRELUDE;
    std::vector<std::vector<std::pair<size_t, int64_t>>> batches(lists.size());
    forEachBatch(
        rules, lists, sample,
        [&](size_t instrument, const Rule& rule, const Shape& shape, auto& numbers, auto& positions, const std::vector<Values>& own) {
            Generator g(rule, shape, numbers, own);
            auto [kind, added] = kinds.try_emplace(g.code, kinds.size());
            if (added) code += "extern \"C\" int b" + str(kind->second) + g.code;
            batches[instrument].emplace_back(kind->second, g.write(data, 0, positions));
        });
    library = std::make_unique<Library>(code);
    std::vector<Function> functions;
    for (size_t k = 0; k < kinds.size(); k++) functions.push_back(library->get<Function>("b" + str(k)));
    size_t longest = 1;
    for (size_t i = 0; i < lists.size(); i++) {
        longest = std::max(longest, lists[i].size());
        for (auto& [kind, header] : batches[i]) calls[i].push_back({functions[kind], header});
    }
    found.resize((longest + 63) / 64);
    prices.resize(longest);
}

}  // namespace org::limitless::traderules
