#include "org/limitless/traderules/batch.h"

#include <cstring>
#include <set>

#include "org/limitless/traderules/plan.h"
#include "org/limitless/traderules/sandbox.h"

/// Memory: the values at 0, a bit per rule from BITS, a limit per rule, and then for each batch a header and its numbers.
/// The header holds the number of rules, the shared numbers, and the addresses of the arrays, 8 bytes each.
namespace org::limitless::traderules {

struct Batched::Call {
    int32_t batches, count;
    wasmtime_func_t run;
};

namespace {

using namespace batching;

const char* const NAMES[] = {"$last", "$bid", "$ask", "$spread", "$position", "$vwap", "$volume", "$openOrders"};
const char* const PARAMETERS = "(param $list i32) (param $count i32) (param $tickSize i64) (result i32)";

std::string str(int64_t v) { return std::to_string(v); }

std::string both(const std::vector<std::string>& parts) {
    std::string code = parts.empty() ? "(i32.const 1)" : parts.back();
    for (size_t i = parts.size(); i-- > 1;) code = "(if (result i32) " + parts[i - 1] + " (then " + code + ") (else (i32.const 0)))";
    return code;
}

/// The code and the numbers of one batch.
class Generator : public Plan {
    std::set<int> fields;
    std::vector<std::pair<std::string, std::string>> hoisted;  // code and name, for the present alternative
    std::string hoistCode, locals;
    int hoists = 0;

public:
    std::string code;

    Generator(const Rule& rule, const Shape& shape, std::vector<const std::vector<int64_t>*> n, const std::vector<Values>& sample)
        : Plan(rule, shape, std::move(n), sample) {
        std::vector<const Node*> alternatives;
        split(shape.when, '|', alternatives);
        std::string body;
        for (size_t a = 0; a < alternatives.size(); a++) body += alternative(int(a), *alternatives[a]);
        // Shared numbers, arrays and orders are only known now, so their places in the header are filled in here.
        std::string loads = " (local.set $n (i32.wrap_i64 (i64.load (local.get $d))))";
        size_t at = 8;
        auto load = [&](const std::string& name, bool address) {
            locals += " (local " + name + (address ? " i32)" : " i64)");
            std::string value = "(i64.load offset=" + str(int64_t(at)) + " (local.get $d))";
            loads += " (local.set " + name + " " + (address ? "(i32.wrap_i64 " + value + ")" : value) + ")";
            at += 8;
        };
        for (size_t i = 0; i < shared.size(); i++) load("$s" + str(int64_t(i)), false);
        for (size_t i = 0; i < columns.size(); i++) load("$c" + str(int64_t(i)), true);
        for (size_t i = 0; i < orders.size(); i++) load("$p" + str(int64_t(i)), true);
        for (int f : fields) {
            locals += std::string(" (local ") + NAMES[f] + " i64)";
            loads += std::string(" (local.set ") + NAMES[f] + " (i64.load offset=" + str(8 * f) + " (i32.const 0)))";
        }
        code =
            "(type $batch) (param $d i32) (param $tickSize i64) (result i32) (local $n i32) (local $left i32) (local $step i32) (local "
            "$low "
            "i32) (local $high i32) (local $m i32) (local $atEnd "
            "i32)"
            " (local $all i32) (local $i i32) (local $p i32) (local $atStart i32) (local $any i32) (local $limit i64)" +
            locals + loads + body + "\n    (local.get $any)";
    }

private:
    std::string get(int field) {
        fields.insert(field);
        return std::string("(local.get ") + NAMES[field] + ")";
    }
    std::vector<std::string> present(const Node& n) {
        std::vector<std::string> v;
        for (auto* o : {&n.left, &n.right})
            if (o->field != CONSTANT) v.push_back("(i64.ne " + get(o->field) + " (i64.const " + str(MISSING) + "))");
        return v;
    }

    /// With an index, what does not vary is computed before the loop.
    std::string condition(const Node& n, int a, const std::string& i) {
        if (!i.empty() && !varies(n)) return hoist("i32", condition(n, a, ""));
        if (n.kind == '?') {
            auto v = present(n);
            v.push_back(compare(n, a, i));
            return both(v);
        }
        std::string code = condition(n.parts.back(), a, i);
        for (size_t k = n.parts.size() - 1; k-- > 0;) {
            std::string first = condition(n.parts[k], a, i);
            code = "(if (result i32) " + first +
                   (n.kind == '&' ? " (then " + code + ") (else (i32.const 0)))" : " (then (i32.const 1)) (else " + code + "))");
        }
        return code;
    }

    std::string compare(const Node& n, int a, const std::string& i) {
        std::string l = side(n.left, n.leftSlot, a, i);
        static const std::map<std::string, std::string> names = {{"<", "lt_s"},  {"<=", "le_s"}, {">", "gt_s"},
                                                                 {">=", "ge_s"}, {"==", "eq"},   {"!=", "ne"}};
        return "(i64." + names.at(n.op) + " " + l + " " + side(n.right, n.rightSlot, a, i) + ")";
    }
    std::string side(const Operand& o, int slot, int a, const std::string& i) {
        std::string v = value(o, slot, a, i);
        return i.empty() || varies(slot) ? v : hoist("i64", v);
    }
    std::string value(const Operand& o, int slot, int a, const std::string& i) {
        std::string number = slot == LITERAL ? "(i64.const " + str(SCALE) + ")"
                             : varies(slot)
                                 ? "(i64.load (i32.add (local.get $c" + columnPlace(a, slot) + ") (i32.shl " + i + " (i32.const 3))))"
                                 : "(local.get $s" + sharedPlace(slot) + ")";
        return o.field == CONSTANT ? number : "(i64.mul " + get(o.field) + " " + number + ")";
    }
    std::string hoist(const std::string& type, const std::string& value) {
        for (auto& [known, name] : hoisted)
            if (known == value) return "(local.get " + name + ")";
        std::string name = "$h" + str(hoists++);
        locals += " (local " + name + " " + type + ")";
        hoistCode += "\n      (local.set " + name + " " + value + ")";
        hoisted.emplace_back(value, name);
        return "(local.get " + name + ")";
    }

    std::string alternative(int a, const Node& node) {
        hoisted.clear();
        hoistCode.clear();
        std::vector<const Node*> parts;
        split(node, '&', parts);
        std::vector<std::string> once;
        for (auto* p : parts) {
            if (!varies(*p)) {
                once.push_back(condition(*p, a, ""));
            } else if (p->kind == '?') {
                for (auto& c : present(*p)) once.push_back(c);
            }
        }
        auto [each, found] = choose(parts);
        std::string start, stop;
        if (found) {
            const Node& index = *found;
            std::string last = "(i32.sub (local.get $n) (i32.const 1))";
            // The inequality is true for the rules at one end only. As in Java, a small batch starts at that end and stops
            // where it is false, and a large one finds that place by binary search.
            start = "\n (local.set $atStart " + compare(index, a, "(i32.const 0)") + ")";
            start += "\n (local.set $atEnd " + compare(index, a, last) + ")";
            start += "\n (br_if $x (i32.eqz (i32.or (local.get $atStart) (local.get $atEnd))))";
            if (numbers.size() > LINEAR_UP_TO) {
                start += "\n (if (i32.ne (local.get $atStart) (local.get $atEnd)) (then";
                start += "\n (local.set $low (i32.const 0)) (local.set $high " + last + ")";
                start += "\n (block $found (loop $search";
                start += "\n (br_if $found (i32.le_s (i32.sub (local.get $high) (local.get $low)) (i32.const 1)))";
                start += "\n (local.set $m (i32.shr_u (i32.add (local.get $low) (local.get $high)) (i32.const 1)))";
                start += "\n (if (i32.eq (local.get $atStart) " + compare(index, a, "(local.get $m)") + ")";
                start += " (then (local.set $low (local.get $m))) (else (local.set $high (local.get $m))))";
                start += "\n (br $search)))";
                start += "\n (if (local.get $atStart) (then (local.set $left (local.get $high)))";
                start += " (else (local.set $i (local.get $high)) (local.set $left (i32.sub (local.get $n) (local.get $high)))))))";
            } else {
                start += "\n (local.set $all (i32.and (local.get $atStart) (local.get $atEnd)))";
                start += "\n (if (i32.eqz (local.get $atStart)) (then";
                start += " (local.set $i " + last + ") (local.set $step (i32.const -1))))";
                stop = "\n (if (i32.eqz (local.get $all)) (then (br_if $x (i32.eqz " + compare(index, a, "(local.get $i)") + "))))";
            }
        }
        std::vector<std::string> rest;
        for (auto* p : each) rest.push_back(p->kind == '?' ? compare(*p, a, "(local.get $i)") : condition(*p, a, "(local.get $i)"));
        const Operand& l = rule.limit;
        std::string scaled = value(l, shape.limitSlot, a, "(local.get $i)");
        std::string limit = "(i64.mul (call " + std::string(rule.buy ? "$down " : "$up ") + scaled +
                            " (i64.mul (local.get $tickSize) (i64.const " + str(SCALE) + "))) (local.get $tickSize))";
        if (l.field != CONSTANT)
            limit = "(if (result i64) (i64.eq " + get(l.field) + " (i64.const " + str(MISSING) + ")) (then (i64.const " + str(MISSING) +
                    ")) (else " + limit + "))";
        limit = "\n      (local.set $limit " + limit + ")";
        bool own = varies(shape.limitSlot);
        std::string bit =
            "(i32.add (i32.const " + str(int64_t(Batched::BITS)) + ") (i32.shl (i32.shr_u (local.get $p) (i32.const 6)) (i32.const 3)))";
        std::string code = "\n (block $x";
        if (!once.empty()) code += "\n (br_if $x (i32.eqz " + both(once) + "))";
        code += hoistCode + "\n (local.set $i (i32.const 0)) (local.set $step (i32.const 1)) (local.set $left (local.get $n))" + start;
        if (!own) code += limit;
        code += "\n (loop $next" + stop + "\n (block $no";
        if (!rest.empty()) code += "\n (br_if $no (i32.eqz " + both(rest) + "))";
        if (own) code += limit;
        code += "\n (local.set $p (i32.load (i32.add (local.get $p" + str(a) + ") (i32.shl (local.get $i) (i32.const 3)))))";
        code += "\n (i64.store " + bit + " (i64.or (i64.load " + bit + ") (i64.shl (i64.const 1) (i64.extend_i32_u (local.get $p)))))";
        code += "\n (i64.store offset=LIMITS (i32.shl (local.get $p) (i32.const 3)) (local.get $limit))";
        code += "\n (local.set $any (i32.const 1)))";
        code += "\n (local.set $i (i32.add (local.get $i) (local.get $step)))";
        return code + "\n (br_if $next (local.tee $left (i32.sub (local.get $left) (i32.const 1))))))";
    }
};

size_t limitsAfter(size_t rules) { return Batched::BITS + (rules + 63) / 64 * 8; }

void replaceAll(std::string& s, const std::string& from, const std::string& to) {
    for (size_t at = 0; (at = s.find(from, at)) != std::string::npos; at += to.size()) s.replace(at, from.size(), to);
}

}  // namespace

Batched::~Batched() = default;

Batched::Batched(const std::vector<Rule>& rules, const RuleLists& lists, int64_t tickSize, const std::vector<Values>& sample)
    : tickSize(tickSize) {
    size_t longest = 1;
    for (auto& l : lists) longest = std::max(longest, l.size());
    limitsAt = limitsAfter(longest);
    size_t base = limitsAt + longest * 8;
    std::map<std::string, int> kinds;
    std::string functions, names;
    std::vector<int64_t> data;
    std::vector<std::vector<int64_t>> batches(lists.size());
    forEachBatch(
        rules, lists, sample,
        [&](size_t instrument, const Rule& rule, const Shape& shape, auto& numbers, auto& positions, const std::vector<Values>& own) {
            Generator g(rule, shape, numbers, own);
            auto [kind, added] = kinds.try_emplace(g.code, int(kinds.size()));
            if (added) {
                functions += "\n  (func $b" + str(kind->second) + " " + g.code + ")";
                names += " $b" + str(kind->second);
            }
            batches[instrument].push_back(int64_t(uint32_t(kind->second)) | int64_t(g.write(data, base, positions)) << 32);
        });
    for (auto& own : batches) {
        calls.push_back({int32_t(base + data.size() * 8), int32_t(own.size()), {}});
        data.insert(data.end(), own.begin(), own.end());
    }
    replaceAll(functions, "offset=LIMITS", "offset=" + str(int64_t(limitsAt)));
    std::string pages = str(int64_t((base + data.size() * 8) / 65536 + 1));
    sandbox = std::make_unique<Sandbox>("(module (type $batch (func (param i32 i64) (result i32)))\n  (memory (export \"memory\") " +
                                        pages + " " + pages + ")\n  (table funcref (elem" + names + "))" + ROUNDING + functions +
                                        "\n  (func (export \"run\") " + PARAMETERS + R"( (local $any i32)
    (block $end (loop $next
      (br_if $end (i32.eqz (local.get $count)))
      (local.set $any (i32.or (local.get $any)
        (call_indirect (type $batch) (i32.load offset=4 (local.get $list)) (local.get $tickSize) (i32.load (local.get $list)))))
      (local.set $list (i32.add (local.get $list) (i32.const 8)))
      (local.set $count (i32.sub (local.get $count) (i32.const 1)))
      (br $next)))
    (local.get $any)))
)");
    auto exported = sandbox->get("memory");
    // The memory cannot grow, so its address stays the same.
    memory = wasmtime_memory_data(sandbox->context, &exported.of.memory);
    std::memcpy(memory + base, data.data(), data.size() * 8);
    function = std::make_unique<Call>(Call{0, 0, sandbox->get("run").of.func});
}

Batched::Batched(const std::string& body, int rules) : tickSize(100), limitsAt(limitsAfter(size_t(rules))) {
    sandbox = std::make_unique<Sandbox>("(module (memory (export \"memory\") 1 1) (func (export \"run\") " + std::string(PARAMETERS) +
                                        body + "))");
    auto exported = sandbox->get("memory");
    memory = wasmtime_memory_data(sandbox->context, &exported.of.memory);
    calls.push_back({0, 0, {}});
    function = std::make_unique<Call>(Call{0, 0, sandbox->get("run").of.func});
}

bool Batched::evaluate(int instrument, const Values& t) {
    std::memcpy(memory, &t, sizeof t);
    wasmtime_val_raw_t v[3];
    v[0].i32 = calls[instrument].batches;
    v[1].i32 = calls[instrument].count;
    v[2].i64 = tickSize;
    wasm_trap_t* trap = nullptr;
    auto* error = wasmtime_func_call_unchecked(sandbox->context, &function->run, v, 3, &trap);
    if (error || trap) [[unlikely]]
        check(error, trap);
    return v[0].i32;
}

}  // namespace org::limitless::traderules
