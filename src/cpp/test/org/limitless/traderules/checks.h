#pragma once

#include <fstream>
#include <iostream>
#include <sstream>

#include "org/limitless/traderules/engine.h"
#include "org/limitless/traderules/feed.h"
#include "org/limitless/traderules/workload.h"

/// Checks of any versions against the files that the Java tests write (gradle rulesTest).
namespace org::limitless::traderules::checks {

inline long done = 0;
inline void check(bool ok, const std::string& what) {
    done++;
    if (!ok) throw std::runtime_error(what);
}

inline std::string folder;

inline std::string slurp(const std::string& name) { return workload::slurp(folder + "/" + name); }
inline std::vector<int64_t> longs(const std::string& name) { return workload::longs(folder + "/" + name); }
using workload::tick;

inline std::vector<std::string> lines(const std::string& text) {
    std::vector<std::string> v;
    std::istringstream in(text);
    for (std::string l; std::getline(in, l);) v.push_back(l);
    return v;
}

inline std::string show(const Tick& t) {
    static const char* const names[] = {"last", "bid", "ask", "spread", "position", "vwap", "volume"};
    std::string s = "tick:";
    for (int f = 0; f < FIELD_COUNT; f++)
        s += std::string(" ") + names[f] + "=" + (t.field(f) == MISSING ? "missing" : std::to_string(t.field(f)));
    return s;
}

template <class With>
void fuzz(With with, const std::vector<std::string>& versions) {
    auto texts = lines(slurp("fuzz.txt"));
    auto cases = longs("fuzz.bin");
    int n = int(texts.size()), perRule = int(cases.size() / 9 / texts.size());
    // Each rule has its own ticks, so each gets its own instrument.
    std::string all;
    for (int i = 0; i < n; i++) {
        std::string t = texts[i];
        all += t.replace(t.find("S0@"), 2, "S" + std::to_string(i)) + "\n";
    }
    auto rules = readRules(all, workload::names(n), "SEK");
    auto lists = listsOf(rules, n);
    long yes = 0, total = 0;
    for (auto& version : versions) {
        with(version, "", rules, lists, [&]<class E>(E& e) {
            const int64_t* c = cases.data();
            for (int i = 0; i < n; i++)
                for (int k = 0; k < perRule; k++, c += 9) {
                    Tick t = tick(c);
                    Match own{};
                    const Match* m = nullptr;
                    int found;
                    if constexpr (std::is_base_of_v<Evaluator, E>) {
                        found = e.evaluate(i, t, m);
                    } else if constexpr (AnswersWithBits<E>) {
                        found = e.evaluate(i, t);
                        if (found) own.limit = e.limits()[0];
                        m = &own;
                    } else {
                        found = e.test(i, 0, t);
                        if (found) own.limit = e.limit(i, 0, t);
                        m = &own;
                    }
                    bool expected = c[7] == 1;
                    yes += expected;
                    total++;
                    bool ok = found == expected && (!expected || (m->index == 0 && m->limit == c[8]));
                    check(ok, version + " gives " + (found ? "true, limit " + std::to_string(m->limit) : "false") +
                                  ", Java's interpreter " + (expected ? "true, limit " + std::to_string(c[8]) : "false") +
                                  "\nrule: " + texts[i] + "\n" + show(t));
                }
        });
    }
    check(yes > total / 10 && yes < total * 9 / 10, "one-sided fuzz");
    std::cout << "fuzz: " << n << " rules, " << perRule << " ticks each, " << versions.size() << " versions\n";
}

struct Orders {
    std::vector<std::string> list;
    void order(int rule, int instrument, bool buy, int64_t quantity, int64_t limit) {
        list.push_back(std::to_string(rule) + " " + std::to_string(instrument) + (buy ? " true " : " false ") + std::to_string(quantity) +
                       " " + std::to_string(limit));
    }
};

template <class With>
void sameWorkload(With with, const std::vector<std::string>& versions) {
    for (auto& size : workload::SIZES)
        for (auto& data : workload::DATA) {
            std::string name = size + "-" + data, text = workload::texts(size, 50, 5);
            check(text == slurp(name + ".rules"), name + ": rules differ from Java's");
            auto v = longs(name + ".bin");
            auto own = workload::ticks(data, 5'000);
            for (int i = 0; i < 5'000; i++)
                for (int f = 0; f < FIELD_COUNT; f++)
                    check(own[i].field(f) == v[i * 7 + f], name + ": tick " + std::to_string(i) + " differs from Java's");
            auto expected = lines(slurp(name + ".orders"));
            check(data != "FIRES" || !expected.empty(), "no orders");
            auto rules = readRules(text, workload::names(5), "SEK");
            auto lists = listsOf(rules, 5);
            for (auto& version : versions) {
                Orders orders;
                with(version, size, rules, lists, [&](auto& e) {
                    Engine engine(rules, lists, e, orders);
                    engine.startDay(2026, 1, 2);
                    int64_t time = localNanos(2026, 1, 2, 9 * 60, "Europe/Stockholm");
                    for (int i = 0; i < 5'000; i++) engine.onTick(time += 5'000'000'000, i % 5, tick(&v[(5'000 + i) * 7]));
                });
                check(orders.list == expected, version + " " + name + ": orders differ from Java's");
            }
        }
}

template <class With>
void counting(With with, const std::vector<std::string>& versions) {
    auto rules = readRules(
        "rule \"r\" { instruments: S0@XSTO; window: 09:00 .. 17:25, Europe/Stockholm; when: bid > 1 SEK; "
        "then: buy { quantity: 1 shares, limit: bid }; daily: 2, 10 minutes apart; }",
        workload::names(1), "SEK");
    auto lists = listsOf(rules, 1);
    for (auto& version : versions)
        with(version, "", rules, lists, [&](auto& e) {
            Tick t;
            t.bid = 995'000;
            const int64_t minute = 60'000'000'000;
            for (int day = 27; day <= 30; day++) {  // the clocks change on 29 March
                Orders orders;
                Engine engine(rules, lists, e, orders);
                engine.startDay(2026, 3, day);
                int64_t open = localNanos(2026, 3, day, 9 * 60, "Europe/Stockholm");
                check(open == (1'774'598'400 + (day - 27) * 86'400 - (day >= 29 ? 3'600 : 0)) * 1'000'000'000LL, "the opening time");
                engine.onTick(open - 1, 0, t);
                check(orders.list.empty(), "before the window");
                engine.onTick(open, 0, t);
                engine.onTick(open + 10 * minute - 1, 0, t);
                check(orders.list.size() == 1, "first order, then spacing");
                engine.onTick(open + 505 * minute, 0, t);
                check(orders.list.size() == 1, "the window's end is outside it");
                engine.onTick(open + 10 * minute, 0, t);
                engine.onTick(open + 30 * minute, 0, t);
                check(orders.list.size() == 2, "daily count");
            }
        });
}

/// If an order cannot be sent, the rest of the tick's matches must not be sent on a later tick, of any instrument.
template <class With>
void failing(With with, const std::vector<std::string>& versions) {
    struct Failing : Orders {
        bool fails = true;
        void order(int rule, int instrument, bool buy, int64_t quantity, int64_t limit) {
            if (fails) throw std::runtime_error("cannot send");
            Orders::order(rule, instrument, buy, quantity, limit);
        }
    };
    auto rules = readRules(workload::texts("SMALL", 400, 2), workload::names(2), "SEK");
    auto lists = listsOf(rules, 2);
    int64_t time = localNanos(2026, 1, 2, 10 * 60, "Europe/Stockholm");
    for (auto& version : versions)
        with(version, "SMALL", rules, lists, [&](auto& e) {
            Failing orders;
            Engine engine(rules, lists, e, orders);
            Tick t;
            t.vwap = 1'000'000;
            t.last = 900'000;  // all rules are true
            engine.onTick(time, 0, t);  // nothing may be sent before the first day
            engine.startDay(2026, 1, 2);
            bool thrown = false;
            try {
                engine.onTick(time, 0, t);
            } catch (const std::runtime_error&) {
                thrown = true;
            }
            check(thrown, version + " hid that an order could not be sent");
            orders.fails = false;
            t.last = 994'998;  // only the first rule of each instrument is true
            engine.onTick(time + 120'000'000'000, 1, t);
            engine.onTick(time + 120'000'000'000, 0, t);
            check(orders.list == std::vector<std::string>{"1 1 true 500 994900", "0 0 true 500 994900"},
                  version + " sent " + std::to_string(orders.list.size()) + " orders after a failure");
        });
}

/// The batched version on rules of a few shapes per instrument: the same rules and limits as Java's interpreter.
template <class E>
void batches(const std::string& version, int instruments, int copies) {
    auto texts = lines(slurp("batch-" + std::to_string(copies) + ".txt"));
    auto cases = longs("batch-" + std::to_string(copies) + ".bin");
    auto rules = readRules(slurp("batch-" + std::to_string(copies) + ".txt"), workload::names(instruments), "SEK");
    auto lists = listsOf(rules, instruments);
    size_t n = lists[0].size(), ticks = cases.size() / (FIELD_COUNT + n) / instruments;
    check(cases.size() == ticks * instruments * (FIELD_COUNT + n) && ticks == 200, "the size of the batch file");
    std::vector<Tick> sample;  // for each instrument, some of its own ticks
    for (size_t k = 0; k < 10; k++)
        for (int i = 0; i < instruments; i++) sample.push_back(tick(&cases[(size_t(i) * ticks + k * 7) * (FIELD_COUNT + n)]));
    for (bool sampled : {false, true}) {
        E e(rules, lists, 100, sampled ? sample : std::vector<Tick>());
        const int64_t* c = cases.data();
        for (int i = 0; i < instruments; i++)
            for (size_t k = 0; k < ticks; k++) {
                Tick t = tick(c);
                c += FIELD_COUNT;
                bool any = e.evaluate(i, t), expectedAny = false;
                for (size_t p = 0; p < n; p++, c++) {
                    bool found = e.bits()[p / 64] >> (p % 64) & 1, expected = *c != MISSING + 1;
                    expectedAny |= expected;
                    check(found == expected && (!expected || e.limits()[p] == *c),
                          version + " gives " + (found ? "true, limit " + std::to_string(e.limits()[p]) : "false") +
                              ", Java's interpreter " + (expected ? "true, limit " + std::to_string(*c) : "false") +
                              "\nrule: " + texts[lists[i][p]] + "\n" + show(t));
                }
                check(any == expectedAny, "any match");
                std::fill_n(e.bits(), (n + 63) / 64, 0);
            }
    }
    std::cout << version << " batches: " << rules.size() << " rules on " << instruments << " instruments, " << ticks << " ticks each\n";
}

template <class With>
void mixed(With with, const std::vector<std::string>& versions) {
    for (auto [count, instruments] : {std::pair{100, 1}, {10'000, 1}, {10'000, 100}}) {
        std::string name = "MIXED-" + std::to_string(count) + "x" + std::to_string(instruments);
        for (std::string end : {".rules", ".reversed.rules"}) {
            auto rules = readRules(slurp(name + end), workload::names(instruments), "SEK");
            auto lists = listsOf(rules, instruments);
            auto v = longs(name + ".bin");
            auto sample = workload::ticksFrom(folder + "/" + name + ".sample.bin");
            auto numbers = workload::numbersFrom(folder + "/" + name + ".numbers.bin");
            auto expected = lines(slurp(name + ".orders"));
            for (auto& version : versions) {
                Orders orders;
                with(
                    version, "", rules, lists,
                    [&](auto& e) {
                        Engine engine(rules, lists, e, orders);
                        engine.startDay(2026, 1, 2);
                        int64_t time = localNanos(2026, 1, 2, 9 * 60, "Europe/Stockholm");
                        for (int i = 0; i < 4'096; i++) engine.onTick(time += 100'000'000, i % instruments, tick(&v[i * 7]));
                    },
                    sample, numbers);
                check(!expected.empty() && orders.list == expected, version + " " + name + end + ": orders differ from Java's");
            }
        }
    }
}

/// Damaged ticks with the safety limits on: the same orders and refusals as in Java.
template <class With>
void damaged(With with, const std::vector<std::string>& versions) {
    for (auto [count, instruments] : {std::pair{100, 1}, {10'000, 100}}) {
        std::string size = std::to_string(count) + "x" + std::to_string(instruments), name = "SAFE-" + size;
        auto rules = readRules(slurp("MIXED-" + size + ".rules"), workload::names(instruments), "SEK");
        auto lists = listsOf(rules, instruments);
        auto ticks = workload::ticksFrom(folder + "/" + name + ".bin");
        auto numbers = workload::numbersFrom(folder + "/MIXED-" + size + ".numbers.bin");
        auto expected = lines(slurp(name + ".orders"));
        std::vector<Tick> sample(ticks.begin(), ticks.begin() + 40 * instruments);
        for (auto& version : versions) {
            Orders orders;
            Safety safety;
            with(
                version, "", rules, lists,
                [&](auto& e) {
                    Engine engine(rules, lists, e, orders, &safety);
                    engine.startDay(2026, 1, 2);
                    int64_t time = localNanos(2026, 1, 2, 10 * 60, "Europe/Stockholm");
                    for (size_t i = 0; i < ticks.size(); i++) {
                        if (i == 2'000) safety.stopped = true;
                        if (i == 2'500) safety.stopped = false;
                        engine.onTick(time += 100'000'000, int(i % size_t(instruments)), ticks[i]);
                    }
                },
                sample, numbers);
            orders.list.push_back("refused " + std::to_string(safety.badValues) + " " + std::to_string(safety.badPrices));
            check(orders.list == expected, version + " " + name + ": orders or refusals differ from Java's");
        }
    }
}

/// Runs a program's tests, and says which one failed.
template <class Tests>
int run(int argc, char** argv, Tests tests) {
    if (argc != 2 && argc != 3) return std::cerr << "usage: " << argv[0] << " <golden folder> [group]\n", 2;
    folder = argv[1];
    try {
        tests(argc == 3 ? std::atoi(argv[2]) : 0);
    } catch (const std::exception& e) {
        std::cerr << "FAILED: " << e.what() << "\n";
        return 1;
    }
    std::cout << done << " checks passed\n";
    return done == 0;
}

}  // namespace org::limitless::traderules::checks
