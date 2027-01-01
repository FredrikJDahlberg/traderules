#include <cstdlib>

#include "org/limitless/traderules/checks.h"
#include "org/limitless/traderules/feed.h"
#include "org/limitless/traderules/markets.h"
#include "org/limitless/traderules/plan.h"

/// Tests the engine, the interpreter, the handwritten rules and the generated C++.
using namespace org::limitless::traderules;
using namespace org::limitless::traderules::checks;

static void invalid() {
    auto texts = lines(slurp("invalid.txt"));
    check(texts.size() >= 12, "too few invalid rules");
    for (auto& t : texts) {
        bool rejected = false;
        try {
            readRules(t, workload::names(1), "SEK");
        } catch (const RuleError&) {
            rejected = true;
        }
        check(rejected, "accepted: " + t);
    }
}

static void handwritten() {
    for (auto [count, instruments] : {std::pair{100, 1}, {10'000, 1}, {10'000, 100}}) {
        std::string name = "MIXED-" + std::to_string(count) + "x" + std::to_string(instruments), end = ".rules";
        auto rules = readRules(slurp(name + end), workload::names(instruments), "SEK");
        auto lists = listsOf(rules, instruments);
        auto v = longs(name + ".bin");
        auto numbers = workload::numbersFrom(folder + "/" + name + ".numbers.bin");
        Interpreted interpreted(rules, lists, 100);
        HandwrittenMixed handwritten(numbers, lists, 100);
        for (size_t k = 0; k < 100'000; k++) {  // with a missing value
            Values t = values(&v[k % 4'096 * FIELD_COUNT]);
            t.field(int(k / 3 % FIELD_COUNT)) = MISSING;
            int instrument = int(k % size_t(instruments));
            size_t i = k / size_t(instruments) % lists[instrument].size();
            check(interpreted.test(instrument, i, t) == handwritten.test(instrument, i, t) &&
                      interpreted.limit(instrument, i, t) == handwritten.limit(instrument, i, t),
                  "HANDWRITTEN " + name + end + ": differs on update " + std::to_string(k) + " without a value");
        }
    }
}

/// The limits that the engine keeps whatever the rules say.
static void safety() {
    auto rules = readRules(workload::text("SMALL", 0, 0), workload::names(1), "SEK");
    auto lists = listsOf(rules, 1);
    Interpreted e(rules, lists, 100);
    int64_t time = localNanos(2026, 1, 2, 10 * 60, "Europe/Stockholm");
    Values good;
    good.last = 990'000;
    good.vwap = 1'000'000;
    auto sent = [&](Safety& s, const Values& t, int64_t limitOffset = 0) {
        rules[0].limit.value = SCALE + limitOffset;
        Interpreted changed(rules, lists, 100);
        Orders orders;
        Engine engine(rules, lists, changed, orders, &s);
        engine.startDay(2026, 1, 2);
        engine.onUpdate(time, 0, t);
        return orders.list.size();
    };
    {
        Safety s;
        check(sent(s, good) == 1, "an order within the limits");
        check(sent(s, good, 50'000) == 1 && sent(s, good, -50'000) == 1 && s.badPrices == 0, "exactly 5 % away");
        check(sent(s, good, 50'200) == 0 && sent(s, good, -50'001) == 0 && s.badPrices == 2, "more than 5 % away, after rounding");
        s.stopped = true;
        check(sent(s, good) == 0, "stopped");
        s.stopped = false;
        s.maxQuantity = 500;
        check(sent(s, good) == 1, "the largest quantity");
        s.maxQuantity = 499;
        check(sent(s, good) == 0 && s.badQuantities == 1, "more than the largest quantity");
    }
    Safety s;
    Values t = good;
    t.vwap = Safety::MAX_VALUE;
    check(sent(s, t) == 1 && s.badValues == 0, "the largest value");
    for (int64_t v : {Safety::MAX_VALUE + 1, std::numeric_limits<int64_t>::max()}) {
        t.vwap = v;
        check(sent(s, t) == 0, "acted on an impossible value");
    }
    check(s.badValues == 2, "impossible values");
    t = good;
    t.last = -1;
    check(sent(s, t) == 0 && s.badPrices == 1, "acted on a negative price");

    // Pressing the button while the orders of an update are being sent stops the rest of them.
    auto many = readRules(workload::texts("SMALL", 10, 1), workload::names(1), "SEK");
    auto all = listsOf(many, 1);
    Interpreted ten(many, all, 100);
    struct Presser {
        Safety& safety;
        int orders = 0;
        void order(int, int, bool, int64_t, int64_t) { safety.stopped = ++orders == 3; }
    } presser{s};
    Engine engine(many, all, ten, presser, &s);
    engine.startDay(2026, 1, 2);
    engine.onUpdate(time, 0, good);
    check(presser.orders == 3, "orders after the button was pressed: " + std::to_string(presser.orders));
}

/// The same local times as in Java, without changing the process's time zone.
static void zones() {
    setenv("TZ", "Asia/Tokyo", 1);
    tzset();
    auto all = lines(slurp("zones.txt"));
    check(all.size() > 100'000, "too few local times");
    for (auto& line : all) {
        std::istringstream in(line);
        std::string zone;
        int year, month, day, minute;
        int64_t expected;
        in >> zone >> year >> month >> day >> minute >> expected;
        int64_t found = localNanos(year, month, day, minute, zone);
        check(found == expected, "the time " + line + " is " + std::to_string(found));
    }
    check(localNanos(2026, 1, 60, 0, "Europe/Stockholm") == localNanos(2026, 3, 1, 0, "Europe/Stockholm"), "a day past the month's end");
    check(std::getenv("TZ") == std::string("Asia/Tokyo"), "the process's time zone was changed");
    bool thrown = false;
    try {
        localNanos(2026, 1, 1, 0, "Europe/Nowhere");
    } catch (const std::runtime_error&) {
        thrown = true;
    }
    check(thrown, "accepted an unknown time zone");
}

/// Generated code makes the shared comparisons before the loop if there are enough similar rules in a row. Random rules, in
/// the order of their shapes, must match as in the interpreter.
static void rows() {
    const int instruments = 150;
    auto rules = readRules(slurp("batch-24.txt"), workload::names(instruments), "SEK");
    auto lists = listsOf(rules, instruments);
    for (auto& list : lists)
        std::stable_sort(list.begin(), list.end(),
                         [&](int a, int b) { return batching::Shape(rules[a]).text < batching::Shape(rules[b]).text; });
    size_t n = lists[0].size(), row = size_t(FIELD_COUNT) + n;
    auto cases = longs("batch-24.bin");
    size_t updates = cases.size() / row / instruments;
    Interpreted interpreted(rules, lists, 100);
    auto e = generated(rules, lists, 100);
    long yes = 0;
    for (int i = 0; i < instruments; i++)
        for (size_t k = 0; k < updates; k++) {
            Values t = values(&cases[(size_t(i) * updates + k) * row]);
            const Match* m = nullptr;
            int found = e->evaluate(i, t, m), at = 0;
            for (size_t p = 0; p < n; p++) {
                if (!interpreted.test(i, p, t)) continue;
                yes++;
                check(
                    at < found && m[at].index == int64_t(p) && m[at].limit == interpreted.limit(i, p, t),
                    "similar rules in a row: rule \"" + rules[lists[i][p]].name + "\" on instrument " + std::to_string(i) + "\n" + show(t));
                at++;
            }
            check(at == found, "similar rules in a row: too many matches");
        }
    check(yes > 100'000, "too few matches");
}

/// The window is in the time of the rule's market.
static void markets() {
    std::string known;
    for (auto& [market, zone] : MARKET_ZONES) known += market + " " + zone + "\n";
    check(known == slurp("markets.txt"), "the markets differ from Java's");
    const std::map<std::string, int> names = {{"SEB@XSTO", 0}, {"700@XLON", 1}, {"1C@XNYS", 2}};
    std::string text = slurp("markets.rules");
    for (std::string version : workload::VERSIONS) {
        if (version == "HANDWRITTEN") continue;
        auto rules = readRules(text, names, "SEK");
        auto lists = listsOf(rules, 3);
        Orders orders;
        workload::with(version, "", rules, lists, [&](auto& e) {
            Engine engine(rules, lists, e, orders);
            engine.startDay(2026, 3, 27);
            Values t;
            t.bid = 995'000;
            int64_t midnight = localNanos(2026, 3, 27, 0, "Europe/London");  // the same as UTC
            for (int minute = 0; minute < 24 * 60; minute += 5)
                for (int i = 0; i < 3; i++) engine.onUpdate(midnight + minute * 60'000'000'000, i, t);
        });
        check(orders.list == lines(slurp("markets.orders")), version + ": the markets' orders differ from Java's");
    }
}

/// Updates written to a file must come back unchanged.
static void feeds() {
    const int64_t most = std::numeric_limits<int64_t>::max();
    std::stringstream file;
    feed::header(file);
    std::vector<feed::Event> events;
    for (int64_t v : {int64_t(0), int64_t(1), int64_t(-1), int64_t(-10'001), int64_t(1'000'500), most, -most, MISSING})
        events.push_back({1'774'771'200'000'000'000 + int64_t(events.size()), int(events.size() % 2), {v, 1, 2, v, v, v, v, v}});
    for (auto& e : events) feed::write(file, e, e.instrument ? "B" : "A");
    std::map<std::string, int> names;
    auto back = feed::read(file, names);
    check(back.size() == events.size() && names.size() == 2, "the number of updates");
    for (size_t i = 0; i < events.size(); i++)
        for (int f = 0; f < FIELD_COUNT; f++)
            check(back[i].time == events[i].time && back[i].instrument == events[i].instrument &&
                      back[i].values.field(f) == events[i].values.field(f),
                  "an update changed in the file");
    std::istringstream few("last,ask,bid,time,instrument\n1.00005,2,1.5,2026-03-27T08:00:00Z,A\n");
    auto e = feed::read(few, names).at(0).values;
    check(e.last == 10'001 && e.spread == 5'000 && e.volume == MISSING, "a file with few columns");
    for (std::string bad : {"x,,,2026-03-27T08:00:00Z,A", "1,,,2026-03-27T08:00:00,A", "1,2026-03-27T08:00:00Z,A",
                            ".,,,2026-03-27T08:00:00Z,A", "99999999999999999999,,,2026-03-27T08:00:00Z,A"}) {
        std::istringstream in("last,ask,bid,time,instrument\n" + bad + "\n");
        bool thrown = false;
        try {
            feed::read(in, names);
        } catch (const std::runtime_error&) {
            thrown = true;
        }
        check(thrown, "accepted the line " + bad);
    }
}

/// Without a group, runs all of them. The groups do not depend on each other, so they can run at the same time.
int main(int argc, char** argv) {
    return run(argc, argv, [](int group) {
        using workload::with;
        const std::vector<std::string> some = {"INTERPRETED", "NATIVE_SHARED", "NATIVE_BATCHED"};
        if (group == 0 || group == 1) {
            counting(with, some);
            invalid();
            safety();
            zones();
            markets();
            rows();
            failing(with, workload::VERSIONS);
            feeds();
            handwritten();
            sameWorkload(with, workload::VERSIONS);
            mixed(with, workload::VERSIONS);
            damaged(with, workload::VERSIONS);
        }
        if (group == 0 || group == 2) fuzz(with, some);
        if (group == 0 || group == 3) batches<NativeBatched>("NATIVE_BATCHED", 150, 24);
        if (group == 0 || group == 4) batches<NativeBatched>("NATIVE_BATCHED", 24, 150);
    });
}
