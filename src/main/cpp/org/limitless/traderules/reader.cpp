#include "org/limitless/traderules/rule.h"

#include <filesystem>
#include <set>

#include "TradeRulesPerfLexer.h"
#include "TradeRulesPerfParser.h"
#include "org/limitless/traderules/markets.h"
#include "org/limitless/traderules/measure.h"

namespace org::limitless::traderules {
namespace {

using Parser = grammar::TradeRulesPerfParser;

[[noreturn]] void fail(size_t line, size_t column, const std::string& m) {
    throw RuleError("line " + std::to_string(line) + ":" + std::to_string(column) + " " + m);
}
[[noreturn]] void fail(antlr4::Token* t, const std::string& m) { fail(t->getLine(), t->getCharPositionInLine(), m); }

struct Thrower : antlr4::BaseErrorListener {
    void syntaxError(antlr4::Recognizer*, antlr4::Token*, size_t line, size_t column, const std::string& m, std::exception_ptr) override {
        fail(line, column, m);
    }
};

struct Typed {
    Operand operand;
    Unit unit;
};

/// The number times 10^decimals, which must be whole.
int64_t whole(Parser::NumberContext* c, size_t decimals) {
    std::string text = c->getText(), fraction;
    if (size_t dot = text.find('.'); dot != std::string::npos) {
        fraction = text.substr(dot + 1);
        text.resize(dot);
    }
    while (!fraction.empty() && fraction.back() == '0') fraction.pop_back();
    if (fraction.size() <= decimals) {
        fraction.resize(decimals, '0');
        text += fraction;
        text.erase(0, std::min(text.find_first_not_of('0'), text.size() - 1));
        if (text.size() <= 18) return std::stoll(text);
    }
    fail(c->start, c->getText() + " is too large or has too many decimals");
}

int integer(antlr4::Token* t) {
    try {
        return std::stoi(t->getText());
    } catch (const std::out_of_range&) {
        fail(t, t->getText() + " is too large");
    }
}

int minute(antlr4::Token* t) {
    std::string s = t->getText();
    int h = std::stoi(s.substr(0, 2)), m = std::stoi(s.substr(3));
    if (h > 23 || m > 59) fail(t, s + " is not a time of day");
    return h * 60 + m;
}

struct Reader {
    const std::map<std::string, int>& instruments;
    const std::vector<std::string>& currencies;
    const std::string* currency = nullptr;  // of the rule being read, or null if its instruments differ

    Typed level(Parser::LevelContext* c) const {
        static const std::map<std::string, int> fields = {{"price", 0},    {"bid", 1},  {"ask", 2},   {"spread", 3},
                                                          {"position", 4}, {"vwap", 5}, {"volume", 6}, {"orders", 7}};
        int field = fields.at(c->field()->stop->getText());
        int64_t factor = SCALE;
        if (c->number()) {
            int64_t offset = whole(c->number(), c->children[1]->getText() == "%" ? 4 : 2);
            if (offset > SCALE) fail(c->start, "an offset cannot exceed 100 %");
            factor += c->children[2]->getText() == "above" ? offset : -offset;
        }
        return {{field, factor}, MEASURES[field].unit};
    }

    Typed operand(Parser::OperandContext* c) const {
        if (c->level()) return level(c->level());
        bool price = c->CURRENCY();
        if (price && !currency) fail(c->start, "the rule's instruments trade in different currencies");
        if (price && c->CURRENCY()->getText() != *currency) fail(c->start, "the instrument trades in " + *currency);
        int64_t units = whole(c->number(), price ? 4 : 0);
        if (units > std::numeric_limits<int64_t>::max() / (2 * SCALE)) fail(c->start, "number too large");
        return {{CONSTANT, units * SCALE}, price ? Unit::PRICE : Unit::SHARES};
    }

    Condition condition(Parser::ConditionContext* c) const {
        Condition r{Condition::OR, {}};
        for (auto* p : c->conjunction()) r.parts.push_back(conjunction(p));
        return r.parts.size() == 1 ? Condition(r.parts[0]) : r;
    }

    Condition conjunction(Parser::ConjunctionContext* c) const {
        Condition r{Condition::AND, {}};
        for (auto* p : c->term()) r.parts.push_back(term(p));
        return r.parts.size() == 1 ? Condition(r.parts[0]) : r;
    }

    Condition term(Parser::TermContext* c) const {
        if (c->term()) return {Condition::NOT, {term(c->term())}};
        if (c->condition()) return condition(c->condition());
        static const std::map<std::string, Op> ops = {{"<", Op::LT}, {"<=", Op::LE}, {">", Op::GT}, {">=", Op::GE}, {"=", Op::EQ}};
        auto* k = c->comparison();
        Typed l = operand(k->operand(0)), r = operand(k->operand(1));
        if (l.unit != r.unit) fail(k->start, "cannot compare a price with a number of shares");
        return {Condition::COMPARE, {}, ops.at(k->children[1]->getText()), l.operand, r.operand};
    }

    Rule rule(Parser::TradeRuleContext* c) {
        Rule r;
        std::string name = c->STRING()->getText();
        r.name = name.substr(1, name.size() - 2);
        auto words = c->name();
        std::string market = words[0]->getText();
        auto zone = MARKET_ZONES.find(market);
        if (zone == MARKET_ZONES.end()) fail(words[0]->start, "unknown market " + market);
        r.zone = zone->second;
        if (!std::filesystem::is_regular_file("/usr/share/zoneinfo/" + r.zone)) fail(words[0]->start, "unknown time zone " + r.zone);
        for (size_t i = 1; i < words.size(); i++) {
            auto found = instruments.find(words[i]->getText() + "@" + market);
            if (found == instruments.end()) fail(words[i]->start, "unknown instrument " + words[i]->getText() + " on " + market);
            r.instruments.push_back(found->second);
        }
        if (std::set<int>(r.instruments.begin(), r.instruments.end()).size() != r.instruments.size())
            fail(c->start, "instrument named twice");
        currency = &currencies.at(size_t(r.instruments[0]));
        for (int i : r.instruments)
            if (currency && currencies.at(size_t(i)) != *currency) currency = nullptr;
        r.fromMinute = minute(c->TIME(0)->getSymbol());
        r.toMinute = minute(c->TIME(1)->getSymbol());
        if (r.fromMinute >= r.toMinute) fail(c->TIME(1)->getSymbol(), "the window must end after it starts");
        r.daily = integer(c->INT(0)->getSymbol());
        int64_t minutes = c->INT().size() > 1 ? integer(c->INT(1)->getSymbol()) : 0;
        if (r.daily < 1) fail(c->INT(0)->getSymbol(), "daily must be at least 1");
        if (r.daily > 1 && minutes < 1) fail(c->INT(0)->getSymbol(), "a daily count above 1 needs a spacing");
        if (minutes > 24 * 60) fail(c->INT(1)->getSymbol(), "the spacing cannot exceed a day");
        r.spacingNanos = minutes * 60'000'000'000LL;
        auto* a = c->orderAction();
        r.buy = a->start->getText() == "buy";
        r.quantity = integer(a->INT()->getSymbol());
        if (r.quantity < 1) fail(a->INT()->getSymbol(), "quantity must be at least 1 share");
        Typed limit = level(a->level());
        if (limit.unit != Unit::PRICE) fail(a->level()->start, "the limit must be a price");
        r.limit = limit.operand;
        r.when = condition(c->condition());
        return r;
    }
};

/// Before parsing, as the parser itself would run out of stack.
void checkNesting(antlr4::CommonTokenStream& tokens) {
    tokens.fill();
    std::vector<int> open;  // for each bracket, itself and the "not"s before it
    int depth = 0, nots = 0;
    for (auto* t : tokens.getTokens()) {
        std::string text = t->getText();
        if (text == "not") {
            nots++;
        } else {
            if (text == "(") {
                open.push_back(nots + 1);
                depth += nots + 1;
            } else if (text == ")" && !open.empty()) {
                depth -= open.back();
                open.pop_back();
            }
            nots = 0;
        }
        if (depth + nots > MAX_NESTING) fail(t, "more than " + std::to_string(MAX_NESTING) + " brackets and \"not\"s inside each other");
    }
}

}  // namespace

std::vector<Rule> readRules(const std::string& text, const std::map<std::string, int>& instruments, const std::string& currency) {
    int most = -1;
    for (auto& [name, number] : instruments) most = std::max(most, number);
    return readRules(text, instruments, std::vector<std::string>(size_t(most + 1), currency));
}

std::vector<Rule> readRules(const std::string& text, const std::map<std::string, int>& instruments,
                            const std::vector<std::string>& currencies) {
    Thrower thrower;
    antlr4::ANTLRInputStream input(text);
    grammar::TradeRulesPerfLexer lexer(&input);
    lexer.removeErrorListeners();
    lexer.addErrorListener(&thrower);
    antlr4::CommonTokenStream tokens(&lexer);
    checkNesting(tokens);
    Parser parser(&tokens);
    parser.removeErrorListeners();
    parser.addErrorListener(&thrower);
    Reader reader{instruments, currencies};
    std::vector<Rule> rules;
    for (auto* r : parser.ruleFile()->tradeRule()) rules.push_back(reader.rule(r));
    return rules;
}

RuleLists listsOf(const std::vector<Rule>& rules, int instruments) {
    RuleLists lists(instruments);
    for (size_t i = 0; i < rules.size(); i++)
        for (int instrument : rules[i].instruments) lists[instrument].push_back(int(i));
    return lists;
}

}  // namespace org::limitless::traderules
