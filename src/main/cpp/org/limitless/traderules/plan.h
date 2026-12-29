#pragma once

#include <algorithm>
#include <limits>
#include <map>
#include <numeric>

#include "org/limitless/traderules/rule.h"
#include "org/limitless/traderules/safety.h"

/// What the batched versions have in common, whatever code they generate: which rules are evaluated together, what they
/// share, and which inequality they are sorted by.
namespace org::limitless::traderules::batching {

constexpr int LITERAL = -1;
constexpr size_t LINEAR_UP_TO = 128;

/// A condition with "not" pushed down. The slots number the rule's numbers.
struct Node {
    char kind;  // '|', '&' or '?' for a comparison
    std::vector<Node> parts;
    std::string op;  // as in C++
    Operand left{}, right{};
    int leftSlot = LITERAL, rightSlot = LITERAL;
};

/// A rule with its numbers taken out.
struct Shape {
    std::vector<int64_t> numbers;
    std::string text;
    Node when;
    int limitSlot;

    explicit Shape(const Rule& r) : when(node(r.when, false)) {
        text += r.buy ? "buy" : "sell";
        limitSlot = slot(r.limit);
    }

    Node node(const Condition& c, bool negated) {
        if (c.kind == Condition::NOT) return node(c.parts[0], !negated);
        if (c.kind == Condition::COMPARE) {
            static const char* const plain[] = {"<", "<=", ">", ">=", "=="};
            static const char* const opposite[] = {">=", ">", "<=", "<", "!="};
            Node n{'?', {}, (negated ? opposite : plain)[int(c.op)], c.left, c.right};
            n.leftSlot = slot(c.left);
            text += n.op;
            n.rightSlot = slot(c.right);
            return n;
        }
        Node n{(c.kind == Condition::AND) != negated ? '&' : '|', {}, ""};
        text += std::string("(") + n.kind;
        for (auto& p : c.parts) n.parts.push_back(node(p, negated));
        text += ")";
        return n;
    }

    int slot(const Operand& o) {
        bool literal = o.field != CONSTANT && o.value == SCALE;
        text += std::to_string(o.field) + (literal ? "." : "#");
        if (literal) return LITERAL;
        numbers.push_back(o.value);
        return int(numbers.size()) - 1;
    }
};

inline void split(const Node& n, char kind, std::vector<const Node*>& out) {
    if (n.kind != kind) return out.push_back(&n);
    for (auto& p : n.parts) split(p, kind, out);
}

inline int64_t value(const Operand& o, int slot, const Values& t, const std::vector<int64_t>& own) {
    int64_t number = slot == LITERAL ? SCALE : own[slot];
    if (o.field == CONSTANT) return number;
    int64_t v = t.field(o.field);
    return v == MISSING ? v : v * number;
}

inline bool holds(const Node& n, const Values& t, const std::vector<int64_t>& own) {
    auto part = [&](auto& p) { return holds(p, t, own); };
    if (n.kind == '&') return std::all_of(n.parts.begin(), n.parts.end(), part);
    if (n.kind == '|') return std::any_of(n.parts.begin(), n.parts.end(), part);
    int64_t l = value(n.left, n.leftSlot, t, own), r = value(n.right, n.rightSlot, t, own);
    if (l == MISSING || r == MISSING) return false;
    return n.op == "<" ? l < r : n.op == "<=" ? l <= r : n.op == ">" ? l > r : n.op == ">=" ? l >= r : n.op == "==" ? l == r : l != r;
}

/// The rules of one batch and their numbers.
class Plan {
protected:
    const Rule& rule;
    const Shape& shape;
    std::vector<const std::vector<int64_t>*> numbers;  // by rule of the batch, then slot
    std::vector<bool> varying;
    const std::vector<Values>& sample;
    std::vector<int64_t> shared;
    struct Column {
        int alternative, slot;
        bool operator==(const Column&) const = default;
    };
    std::vector<Column> columns;
    std::vector<std::vector<int>> orders;

    Plan(const Rule& rule, const Shape& shape, std::vector<const std::vector<int64_t>*> n, const std::vector<Values>& sample)
        : rule(rule), shape(shape), numbers(std::move(n)), varying(shape.numbers.size()), sample(sample) {
        for (size_t k = 0; k < varying.size(); k++)
            for (auto* v : numbers) varying[k] = varying[k] || (*v)[k] != (*numbers[0])[k];
    }

    bool varies(int slot) const { return slot != LITERAL && varying[slot]; }
    bool varies(const Node& n) const {
        if (n.kind == '?') return varies(n.leftSlot) || varies(n.rightSlot);
        return std::any_of(n.parts.begin(), n.parts.end(), [&](auto& p) { return varies(p); });
    }

    /// The place of a number that all rules share, or of the array of one that varies.
    std::string sharedPlace(int slot) { return place(shared, (*numbers[0])[slot]); }
    std::string columnPlace(int alternative, int slot) { return place(columns, Column{alternative, slot}); }

    /// The varying parts of an alternative, without the inequality that the rules are sorted by, if there is one.
    struct Choice {
        std::vector<const Node*> each;
        const Node* index = nullptr;
    };
    Choice choose(const std::vector<const Node*>& parts) {
        Choice choice;
        auto& each = choice.each;
        for (auto* p : parts)
            if (varies(*p)) each.push_back(p);
        // The inequality that leaves the fewest rules on the sample, or without one the first.
        std::vector<const Values*> typical;
        for (auto& t : sample)
            if (std::all_of(parts.begin(), parts.end(), [&](auto* p) { return varies(*p) || holds(*p, t, *numbers[0]); }))
                typical.push_back(&t);
        auto found = each.end();
        int64_t fewest = std::numeric_limits<int64_t>::max();
        for (auto p = each.begin(); p != each.end(); p++) {
            const Node& n = **p;
            if (n.kind != '?' || varies(n.leftSlot) == varies(n.rightSlot) || n.op == "==" || n.op == "!=") continue;
            int64_t visits = 0;
            for (auto* t : typical)
                for (auto* own : numbers) visits += holds(n, *t, *own);
            if (visits < fewest) {
                fewest = visits;
                found = p;
            }
        }
        std::vector<int> order(numbers.size());
        std::iota(order.begin(), order.end(), 0);
        if (found != each.end()) {
            choice.index = *found;
            int slot = varies(choice.index->leftSlot) ? choice.index->leftSlot : choice.index->rightSlot;
            std::stable_sort(order.begin(), order.end(), [&](int x, int y) { return (*numbers[x])[slot] < (*numbers[y])[slot]; });
            each.erase(found);
        }
        orders.push_back(order);
        return choice;
    }

public:
    /// Appends the batch's header and arrays to the data, which starts at the given address. Returns the header's address.
    int32_t write(std::vector<int64_t>& data, size_t base, const std::vector<int>& positions) const {
        size_t header = data.size();
        data.push_back(int64_t(numbers.size()));
        data.insert(data.end(), shared.begin(), shared.end());
        size_t addresses = data.size();
        data.resize(addresses + columns.size() + orders.size());
        auto address = [&] { return int64_t(base + data.size() * 8); };
        for (auto& c : columns) {
            data[addresses++] = address();
            for (int r : orders[c.alternative]) data.push_back((*numbers[r])[c.slot]);
        }
        for (auto& o : orders) {
            data[addresses++] = address();
            for (int r : o) data.push_back(positions[r]);
        }
        return int32_t(base + header * 8);
    }

private:
    template <class T>
    static std::string place(std::vector<T>& list, T item) {
        auto found = std::find(list.begin(), list.end(), item);
        if (found == list.end()) found = list.insert(found, item);
        return std::to_string(found - list.begin());
    }
};

/// Calls use(instrument, rule, shape, numbers, positions, sample) for each batch. The positions are in the instrument's
/// list, and the sample has the instrument's own updates, without values that would overflow.
template <class Use>
void forEachBatch(const std::vector<Rule>& rules, const RuleLists& lists, const std::vector<Values>& sample, Use use) {
    std::vector<Shape> shapes;
    for (auto& r : rules) shapes.emplace_back(r);
    for (size_t instrument = 0; instrument < lists.size(); instrument++) {
        auto& list = lists[instrument];
        std::vector<Values> own;
        for (size_t i = instrument; i < sample.size(); i += lists.size()) own.push_back(Safety().clean(sample[i]));
        std::map<std::string, std::vector<int>> groups;  // positions by shape
        for (size_t p = 0; p < list.size(); p++) groups[shapes[list[p]].text].push_back(int(p));
        for (auto& [text, positions] : groups) {
            std::vector<const std::vector<int64_t>*> numbers;
            for (int p : positions) numbers.push_back(&shapes[list[p]].numbers);
            int first = list[positions[0]];
            use(instrument, rules[first], shapes[first], numbers, positions, own);
        }
    }
}

}  // namespace org::limitless::traderules::batching
