#include "org/limitless/traderules/checks.h"
#include "org/limitless/traderules/versions.h"

/// Tests the versions in WebAssembly, and that faulty code stays inside the sandbox.
using namespace org::limitless::traderules;
using namespace org::limitless::traderules::checks;

/// Faulty code must fail inside the sandbox and leave the engine running.
static void faults() {
    std::string m = runFaulty("(module (memory 1 1) (func (export \"run\") (i64.store (i32.const 0x7fffff00) (i64.const 1))))");
    check(m.find("out of bounds") != std::string::npos, "writing outside the memory: " + m);
    m = runFaulty("(module (func (export \"run\") (drop (i64.div_s (i64.const 1) (i64.const 0)))))");
    check(m.find("divide by zero") != std::string::npos, "dividing by zero: " + m);

    auto run = [](const std::string& body) -> std::string {
        auto e = wasmModule(body, 2);
        const Match* matches;
        try {
            return std::to_string(e->evaluate(0, Values{}, matches));
        } catch (const std::runtime_error& x) {
            return x.what();
        }
    };
    check(run("(local.get $out)") == "0", "no matches");
    check(run("(i64.store (local.get $out) (i64.const 1)) (i32.add (local.get $out) (i32.const 16))") == "1", "one match");
    for (std::string out : {"-16", "0", "72", "112", "2147483600"})  // 112 is three matches of two rules
        check(run("(i32.const " + out + ")").find("wrong number") != std::string::npos, "accepted the end of matches " + out);
    for (std::string index : {"-1", "2", "4611686018427387904"})
        check(run("(i64.store (local.get $out) (i64.const " + index + ")) (i32.add (local.get $out) (i32.const 16))")
                      .find("does not exist") != std::string::npos,
              "accepted a match for rule " + index);
}

/// The engine keeps the daily count even if a faulty module reports the same rule twice.
static void repeated() {
    auto rules = readRules(workload::text("SMALL", 0, 0) + workload::text("SMALL", 1, 0), workload::names(1), "SEK");
    for (Rule& r : rules) r.daily = 1;
    auto lists = listsOf(rules, 1);
    auto e = wasmModule(
        "(i64.store offset=8 (local.get $out) (i64.const 100)) (i64.store offset=24 (local.get $out) (i64.const 100)) "
        "(i32.add (local.get $out) (i32.const 32))",
        2);
    Orders orders;
    Engine engine(rules, lists, *e, orders);
    engine.startDay(2026, 1, 2);
    engine.onUpdate(localNanos(2026, 1, 2, 10 * 60, "Europe/Stockholm"), 0, Values{});
    check(orders.list.size() == 1, "a repeated match sent " + std::to_string(orders.list.size()) + " orders");
}

/// Bits that faulty code sets for rules that do not exist must not reach the engine's lists.
static void faultyBits() {
    auto rules = readRules(workload::text("SMALL", 0, 0) + workload::text("SMALL", 1, 0), workload::names(1), "SEK");
    auto lists = listsOf(rules, 1);
    auto run = [&](const std::string& bits) {
        Batched e("(i64.store (i32.const 64) (i64.const " + bits +
                      ")) (i64.store (i32.const 72) (i64.const 100)) (i64.store (i32.const 80) (i64.const 100)) (i32.const 1)",
                  2);
        Orders orders;
        Engine engine(rules, lists, e, orders);
        engine.startDay(2026, 1, 2);
        engine.onUpdate(localNanos(2026, 1, 2, 10 * 60, "Europe/Stockholm"), 0, Values{});
        return orders.list.size();
    };
    check(run("3") == 2, "two rules");
    for (std::string bits : {"4", "-9223372036854775808"}) {
        bool thrown = false;
        try {
            run(bits);
        } catch (const std::runtime_error&) {
            thrown = true;
        }
        check(thrown, "accepted the bits " + bits);
    }
}

/// Without a group, runs all of them. The groups do not depend on each other, so they can run at the same time.
int main(int argc, char** argv) {
    return run(argc, argv, [](int group) {
        using wasm_versions::with;
        const std::vector<std::string> all = wasm_versions::VERSIONS, some = {"WASM_SHARED", "WASM_BATCHED", "WASM_BATCHED_SAMPLED"};
        if (group == 0 || group == 1) {
            counting(with, some);
            faults();
            repeated();
            faultyBits();
            failing(with, all);
            sameWorkload(with, all);
            mixed(with, some);
            damaged(with, some);
        }
        if (group == 0 || group == 2) fuzz(with, all);
        if (group == 0 || group == 3) {
            batches<Batched>("WASM_BATCHED", 150, 24);
            batches<Batched>("WASM_BATCHED", 24, 150);
        }
    });
}
