#include <chrono>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <iostream>

#include "org/limitless/traderules/engine.h"
#include "org/limitless/traderules/generated.h"
#include "org/limitless/traderules/interpreter.h"
#include "org/limitless/traderules/simulation.h"

/// Replays trading days, simulated or from a file, through the native versions that production would run and through the
/// interpreter, one update at a time. Stops at the first update where their orders differ, or where an order breaks a limit.
/// Build it with -DCHECKED=ON to also find memory faults and overflow, in the engine and in the generated code.
using namespace org::limitless::traderules;

static const char* const USAGE = R"(usage: replay <rules file> [options]
  --updates FILE     replay these updates (see feed.h) instead of simulated days
  --seed N           for the simulated days (1)
  --days N           simulated days (4); the clocks change on the third
  --per-day N        simulated updates a day (20000)
  --instruments N    simulated instruments on market XSTO, S0 and on (100)
  --price N          their first price, in 1/10,000 of the currency unit (1000000)
  --write FILE       also write the simulated updates to a file
  --max-quantity N   largest order, in shares (10000)
  --max-away N       largest distance from the last price, in millionths (50000)
  --no-stop          do not press the stop button for the rest of the second simulated day
)";

#ifdef TRADERULES_CHECKED
/// ANTLR's library is installed without these checks, so vectors that pass between it and this program look damaged. Only
/// that kind of check is off; reading outside a vector is still found by the standard library's own checks.
extern "C" const char* __asan_default_options() { return "detect_container_overflow=0"; }
#endif

static constexpr int64_t TICK_SIZE = 100;

struct Order {
    int rule, instrument;
    bool buy;
    int64_t quantity, limit;
    bool operator==(const Order&) const = default;
};

struct Orders {
    std::vector<Order> list;
    void order(int rule, int instrument, bool buy, int64_t quantity, int64_t limit) {
        list.push_back({rule, instrument, buy, quantity, limit});
    }
};

/// One version with its own engine, limits and stop button.
struct Version {
    std::string name;
    Orders orders;
    Safety safety;
    explicit Version(std::string name) : name(std::move(name)) {}
    virtual ~Version() = default;
    virtual void startDay(int year, int month, int day) = 0;
    virtual void onUpdate(const feed::Event& e) = 0;
};

template <class Rules>
struct Running : Version {
    std::unique_ptr<Rules> evaluator;
    Engine<Rules, Orders> engine;
    Running(std::string name, const std::vector<Rule>& rules, const RuleLists& lists, std::unique_ptr<Rules> e)
        : Version(std::move(name)), evaluator(std::move(e)), engine(rules, lists, *evaluator, orders, &safety) {}
    void startDay(int year, int month, int day) override { engine.startDay(year, month, day); }
    void onUpdate(const feed::Event& e) override { engine.onUpdate(e.time, e.instrument, e.values); }
};

/// Checks an order against its rule without using the engine: the local time comes from the clock's time, not the other
/// way around.
class Checker {
    struct Sent {
        int count = 0;
        int64_t time = 0;
    };
    const std::vector<Rule>& rules;
    std::map<std::pair<int, int>, Sent> sent;  // today, by rule and instrument
    std::string zone;

public:
    explicit Checker(const std::vector<Rule>& rules) : rules(rules) {}
    void startDay() { sent.clear(); }

    std::string fault(const Order& o, const feed::Event& e, const Safety& safety) {
        const Rule& r = rules[size_t(o.rule)];
        if (safety.stopped) return "sent after the stop button was pressed";
        if (o.instrument != e.instrument) return "for another instrument";
        if (o.buy != r.buy || o.quantity != r.quantity) return "not the rule's action";
        if (r.zone != zone) {
            zone = r.zone;
            setenv("TZ", zone.c_str(), 1);
            tzset();
        }
        time_t seconds = e.time / 1'000'000'000;
        std::tm t{};
        localtime_r(&seconds, &t);
        int minute = t.tm_hour * 60 + t.tm_min;
        if (minute < r.fromMinute || minute >= r.toMinute) return "outside the rule's window";
        Sent& s = sent[{o.rule, o.instrument}];
        if (s.count == r.daily) return "more than the rule's daily count";
        if (s.count && e.time - s.time < r.spacingNanos) return "too soon after the one before";
        s = {s.count + 1, e.time};
        if (o.quantity > safety.maxQuantity) return "above the largest quantity";
        double last = double(e.values.last), away = std::abs(double(o.limit) - last);
        if (e.values.last <= 0 || o.limit <= 0 || away * 1e6 > last * double(safety.maxAway) * (1 + 1e-12))
            return "too far from the last price";
        return "";
    }
};

static std::string show(const Order& o, const std::vector<Rule>& rules) {
    return "rule " + std::to_string(o.rule + 1) + " (\"" + rules[size_t(o.rule)].name + "\") " + (o.buy ? "buys " : "sells ") +
           std::to_string(o.quantity) + " at " + feed::number(o.limit, true);
}

int main(int argc, char** argv) try {
    std::map<std::string, std::string> options = {
        {"--updates", ""},        {"--seed", "1"},        {"--days", "4"}, {"--per-day", "20000"},
        {"--instruments", "100"}, {"--price", "1000000"}, {"--write", ""}, {"--max-quantity", "10000"},
        {"--max-away", "50000"},  {"--no-stop", ""}};
    if (argc < 2 || argv[1][0] == '-') return std::cerr << USAGE, 2;
    for (int i = 2; i < argc; i++) {
        auto option = options.find(argv[i]);
        bool flag = !std::strcmp(argv[i], "--no-stop");
        if (option == options.end() || (!flag && i + 1 == argc)) return std::cerr << USAGE, 2;
        option->second = flag ? "yes" : argv[++i];
    }
    auto integer = [&](const char* name, int64_t least) {
        int64_t v = feed::number(options.at(name), false);
        if (v < least) throw std::runtime_error(std::string(name) + " must be at least " + std::to_string(least));
        return v;
    };
    auto begun = std::chrono::steady_clock::now();
    bool simulated = options["--updates"].empty();
    std::map<std::string, int> names;
    std::vector<feed::Event> recorded;
    if (simulated) {
        for (int i = 0, n = int(integer("--instruments", 1)); i < n; i++) names["S" + std::to_string(i) + "@XSTO"] = i;
    } else {
        std::ifstream in(options["--updates"]);
        if (!in) throw std::runtime_error("cannot read " + options["--updates"]);
        recorded = feed::read(in, names);
        if (recorded.empty()) throw std::runtime_error("no updates in " + options["--updates"]);
    }
    std::vector<std::string> instruments(names.size());
    for (auto& [name, i] : names) instruments[size_t(i)] = name;
    std::ifstream file(argv[1]);
    if (!file) throw std::runtime_error("cannot read " + std::string(argv[1]));
    auto rules = readRules(std::string(std::istreambuf_iterator<char>(file), {}), names, "SEK");
    if (rules.empty()) throw std::runtime_error("no rules in " + std::string(argv[1]));
    auto lists = listsOf(rules, int(names.size()));
    int64_t price = integer("--price", 100), seed = integer("--seed", 0);

    // The sample must have the same number of updates for each instrument; what is left over stays missing.
    std::vector<Values> sample(names.size() * 40);
    std::vector<size_t> have(names.size());
    Simulation(rules, lists, price, uint64_t(~seed)).day(2026, 3, 26, int64_t(sample.size()) * 2, [&](const feed::Event& e) {
        auto i = size_t(e.instrument);
        if (have[i] < 40) sample[have[i]++ * names.size() + i] = e.values;
    });

    std::vector<std::unique_ptr<Version>> versions;
    auto add = [&]<class E>(const char* name, std::unique_ptr<E> e) {
        versions.push_back(std::make_unique<Running<E>>(name, rules, lists, std::move(e)));
        versions.back()->safety.maxQuantity = integer("--max-quantity", 1);
        versions.back()->safety.maxAway = integer("--max-away", 0);
    };
    add("INTERPRETED", std::make_unique<Interpreted>(rules, lists, TICK_SIZE));
    add("NATIVE_SHARED", generated(rules, lists, TICK_SIZE));
    add("NATIVE_BATCHED", std::make_unique<NativeBatched>(rules, lists, TICK_SIZE));
    add("NATIVE_BATCHED_SAMPLED", std::make_unique<NativeBatched>(rules, lists, TICK_SIZE, sample));
    Version& reference = *versions[0];

    Checker checker(rules);
    int64_t updates = 0, orders = 0, whileStopped = 0;
    uint64_t hash = 14695981039346656037ULL;
    std::set<int> acted;
    auto startDay = [&](int year, int month, int day) {
        checker.startDay();
        for (auto& v : versions) {
            v->startDay(year, month, day);
            v->safety.stopped = false;
        }
    };
    auto play = [&](const feed::Event& e) {
        updates++;
        whileStopped += reference.safety.stopped;
        for (auto& v : versions) {
            v->orders.list.clear();
            v->onUpdate(e);
        }
        std::string fault;
        for (auto& v : versions) {
            auto &expected = reference.orders.list, &found = v->orders.list;
            if (found == expected) continue;
            size_t i = 0;
            while (i < found.size() && i < expected.size() && found[i] == expected[i]) i++;
            fault = v->name + " and INTERPRETED differ.\n  " + v->name + ": " + (i < found.size() ? show(found[i], rules) : "nothing") +
                    "\n  INTERPRETED: " + (i < expected.size() ? show(expected[i], rules) : "nothing");
            break;
        }
        for (auto& o : reference.orders.list) {
            if (!fault.empty()) break;
            if (auto f = checker.fault(o, e, reference.safety); !f.empty()) fault = show(o, rules) + ": " + f;
            acted.insert(o.rule);
            for (int64_t v : {int64_t(o.rule), o.quantity, o.limit, e.time}) hash = (hash ^ uint64_t(v)) * 1099511628211ULL;
            for (char c : instruments[size_t(o.instrument)]) hash = (hash ^ uint8_t(c)) * 1099511628211ULL;
        }
        if (!fault.empty()) {
            std::cerr << "FAILED at update " << updates << (simulated ? " with seed " + std::to_string(seed) : "") << ": " << fault << "\n";
            feed::header(std::cerr);
            feed::write(std::cerr, e, instruments[size_t(e.instrument)]);
            std::exit(1);
        }
        orders += int64_t(reference.orders.list.size());
    };

    int64_t days = 0;
    if (simulated) {
        std::ofstream out;
        if (!options["--write"].empty()) {
            out.open(options["--write"]);
            if (!out) throw std::runtime_error("cannot write " + options["--write"]);
            feed::header(out);
        }
        Simulation simulation(rules, lists, price, uint64_t(seed));
        int64_t perDay = integer("--per-day", 1);
        for (int64_t n = integer("--days", 1); days < n; days++) {
            // Summer time starts in Europe on 29 March.
            startDay(2026, 3, int(27 + days));
            int64_t today = 0;
            simulation.day(2026, 3, int(27 + days), perDay, [&](const feed::Event& e) {
                if (days == 1 && options["--no-stop"].empty() && ++today == perDay / 2)
                    for (auto& v : versions) v->safety.stopped = true;
                if (out.is_open()) feed::write(out, e, instruments[size_t(e.instrument)]);
                play(e);
                for (auto& o : reference.orders.list) simulation.filled(o.instrument, o.buy, o.quantity);
            });
        }
    } else {
        int64_t today = -1;
        for (auto& e : recorded) {
            // A new day starts when the UTC date changes.
            if (int64_t date = e.time / 86'400'000'000'000; date != today) {
                today = date;
                days++;
                time_t seconds = e.time / 1'000'000'000;
                std::tm t{};
                gmtime_r(&seconds, &t);
                startDay(t.tm_year + 1900, t.tm_mon + 1, t.tm_mday);
            }
            play(e);
        }
    }
    const Safety& s = reference.safety;
    double took = std::chrono::duration<double>(std::chrono::steady_clock::now() - begun).count();
    std::cout << rules.size() << " rules, " << days << " days, " << updates << " updates, " << whileStopped << " of them while stopped\n"
              << orders << " orders from " << acted.size() << " rules, the same in " << versions.size() << " versions; checksum "
              << std::hex << hash << std::dec << "\nrefused: " << s.badValues << " values, " << s.badPrices << " prices, "
              << s.badQuantities << " quantities\n"
#ifdef TRADERULES_CHECKED
              << "memory and overflow checks on, no faults\n"
#else
              << "memory and overflow checks off\n"
#endif
              << took << " s\n";
    if (!orders) return std::cerr << "FAILED: no orders, so nothing was compared\n", 1;
} catch (const std::exception& e) {
    std::cerr << "FAILED: " << e.what() << "\n";
    return 1;
}
