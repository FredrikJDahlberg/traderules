#pragma once

#include <algorithm>
#include <cstdlib>
#include <iostream>
#include <time.h>

#include "org/limitless/traderules/engine.h"
#include "org/limitless/traderules/workload.h"

/// Measures one configuration in its own process and prints a histogram, which bench.py puts together.
/// Arguments: version size data rules instruments batch warmupMs measureMs [safe]
/// With safe, the engine also checks its safety limits.
/// With size MIXED or MIXED_REVERSED, data is the folder with the files that the Java tests wrote.
namespace org::limitless::traderules::benchmark {

/// The same clock as Java's System.nanoTime.
inline int64_t now() {
#ifdef __APPLE__
    return int64_t(clock_gettime_nsec_np(CLOCK_UPTIME_RAW));
#else
    timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return int64_t(t.tv_sec) * 1'000'000'000 + t.tv_nsec;
#endif
}

struct Sink {
    int64_t orders = 0;
    void order(int rule, int, bool, int64_t, int64_t limit) {
        orders++;
        asm volatile("" : : "r"(rule), "r"(limit));
    }
};

template <class Engine>
struct Run {
    Engine& engine;
    const std::vector<Values>& updates;
    int instruments, batch;
    int64_t step, time = 1, end = 0;
    int day = 0;
    size_t next = 0;

    /// Starts a new day if the coming updates would pass the window's end. Not part of the measured time.
    void prepare() {
        if (time + batch * step <= end) return;
        day++;
        engine.startDay(2026, 1, 1 + day);  // mktime carries days over into the next months
        time = localNanos(2026, 1, 1 + day, 9 * 60, "Europe/Stockholm");
        end = localNanos(2026, 1, 1 + day, 17 * 60 + 25, "Europe/Stockholm");
    }

    void go(int64_t nanos, std::vector<int64_t>* samples) {
        for (int64_t stop = now() + nanos; now() < stop;) {
            prepare();
            int64_t start = now();
            for (int i = 0; i < batch; i++) {
                engine.onUpdate(time, int(next % size_t(instruments)), updates[next]);
                time += step;
                next = (next + 1) & (updates.size() - 1);
            }
            int64_t took = now() - start;
            if (samples) samples->push_back(took / batch);
        }
    }
};

template <class With>
int bench(int argc, char** argv, With with) {
    if (argc != 9 && argc != 10)
        return std::cerr << "usage: rules_bench version size data rules instruments batch warmupMs measureMs [safe]\n", 2;
    std::string version = argv[1], size = argv[2], data = argv[3];
    int count = std::atoi(argv[4]), instruments = std::atoi(argv[5]), batch = std::atoi(argv[6]);
    bool mixed = size.starts_with("MIXED");
    std::string file = data + "/MIXED-" + argv[4] + "x" + argv[5];
    int64_t t0 = now();
    auto rules = readRules(
        mixed ? workload::slurp(file + (size == "MIXED" ? ".rules" : ".reversed.rules")) : workload::texts(size, count, instruments),
        workload::names(instruments), "SEK");
    auto lists = listsOf(rules, instruments);
    auto sample = mixed ? workload::updatesFrom(file + ".sample.bin") : std::vector<Values>();
    auto numbers = mixed ? workload::numbersFrom(file + ".numbers.bin") : std::vector<MixedNumbers>();
    int64_t t1 = now();
    with(
        version, size, rules, lists,
        [&](auto& evaluator) {
            int64_t t2 = now();
            auto updates = mixed ? workload::updatesFrom(file + ".bin") : workload::updates(data, 4096);
            Sink sink;
            Safety safety;
            Engine engine(rules, lists, evaluator, sink, argc == 10 ? &safety : nullptr);
            // Rules may act once a minute, so with updates a minute apart every rule fires on every update.
            Run run{engine, updates, instruments, batch, data == "FIRES" ? 60'000'000'000LL * instruments : mixed ? 100'000'000 : 1'000};
            std::vector<int64_t> samples(20'000'000);  // touched here, so that no page faults come between the samples
            samples.clear();
            run.go(std::atoll(argv[7]) * 1'000'000, nullptr);
            int64_t before = sink.orders;
            run.go(std::atoll(argv[8]) * 1'000'000, &samples);
            int64_t expected = data == "FIRES" ? int64_t(samples.size()) * batch * (count / instruments) : 0;
            if (mixed ? sink.orders == 0 : sink.orders - before != expected) {
                std::cerr << "sent " << sink.orders - before << " orders, expected " << expected << "\n";
                std::exit(1);
            }
            std::sort(samples.begin(), samples.end());
            std::cout << "{\"parseMs\": " << (t1 - t0) / 1'000'000 << ", \"compileMs\": " << (t2 - t1) / 1'000'000 << ", \"histogram\": [";
            for (size_t i = 0, j; i < samples.size(); i = j) {
                for (j = i; j < samples.size() && samples[j] == samples[i]; j++) {
                }
                std::cout << (i ? ", " : "") << "[" << samples[i] << ", " << j - i << "]";
            }
            std::cout << "]}\n";
        },
        sample, numbers);
    return 0;
}

}  // namespace org::limitless::traderules::benchmark
