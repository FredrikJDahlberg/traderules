# traderules performance test

Measures how fast trader rules can be evaluated per market data update. The language is described in the [design](docs/design.md), and the measurements are in the [performance results](docs/performance-results.md). The grammar here (`src/main/antlr/TradeRulesPerf.g4`) is its small performance test grammar.

The same rules run in six versions:

| Version | What it is |
| --- | --- |
| `INTERPRETED` | Walks the syntax tree with three-valued logic. The reference. |
| `COMPILED` | One generated Java class per rule, with its numbers in the code. |
| `COMPILED_SHARED` | One generated class for all rules that differ only in their numbers. |
| `HANDWRITTEN` | What a developer would write for one rule at a time. Compare it with `COMPILED_SHARED` for the cost of the rule language; the batched versions use another method. |
| `BATCHED` | All rules of an instrument evaluated together (`BatchCompiler`, `BatchEngine`). |
| `BATCHED_SAMPLED` | As `BATCHED`, but sorts by the most selective inequality, chosen with sample updates when the rules are compiled. |

The first four share the code for windows, daily counts, spacing and sending orders (`Engine`). `BATCHED` sends the same orders in the same order, but checks these only for the rules whose condition is true.

`BATCHED` groups an instrument's rules by shape. In each group it checks once what is the same for all rules, finds the rules that match one inequality, and checks the rest of the condition only for those. For `BATCHED` it is the first one written with a number that differs between the rules; for `BATCHED_SAMPLED` the one that leaves the fewest rules on the sample. The rules are sorted by their number in that inequality, so the ones that match are at one end. Up to 128 rules, they are found by a linear walk from that end; above that, by binary search. `Mixed` with other sizes (`-p rulesByInstruments=1000x1`) shows where the two are equal, which was between 125 and 250 rules per group.

## Where things are

The Java package is `org.limitless.traderules` and the C++ namespace `org::limitless::traderules`, and the files are in `org/limitless/traderules/` under each folder.

| Folder | What is in it |
| --- | --- |
| `docs/` | The design and the performance results, copied from the shared documents on December 28, 2026. |
| `src/main/antlr/` | The grammar, which both languages use. |
| `src/main/sbe/` | The messages of the rule service, for both languages. |
| `src/main/java/`, `src/main/cpp/` | The engine, the safety limits, the reader, the generated rules, the interpreter that they are checked against, and the rule service. |
| `src/jmh/java/`, `src/bench/cpp/` | The benchmarks, their rules and updates, and the handwritten rules. |
| `src/test/java/`, `src/test/cpp/` | The tests, which also cover the benchmarks' code. In C++ also the replay of trading days. |
| `src/wasm/cpp/` | The versions in WebAssembly and their tests. |
| `build/` | Everything that is built, and the results in `build/results/`. `gradle clean` deletes all of it. |

The project needs the `orderbook` repository in a folder beside this one.

## Terms

- **Event:** one or more messages that belong together, such as a trade and the orders that it changed.
- **Values:** what the rules read, everything known of an instrument (`Values`).
- **Update:** the values have changed, so the rules are evaluated (`onUpdate`). The design document and the performance results call this a tick.
- **Tick size:** the smallest step of a price.

## The rule service

`RuleService` connects the engine to a trading system. It reads normalized messages (`src/main/sbe/sbe-traderules.xml`), keeps the values that the rules need, and writes their orders as messages. The Java and C++ versions write the same bytes from the same messages.

1. Send the `Currency` and `Instrument` messages, then call `load` with the rules.
2. Send `StartOfDay`. After a restart, send the day's `NewOrder` messages again next, and then for each instrument `MarketReset`, its orders, `DayTotals`, `Position` and `MarketComplete`.
3. Send orders and trades as they come. The last message of an event has the flag `endOfEvent`, and only then are the rules evaluated.

- **Only what is needed is kept.** An instrument has an order book only if a rule reads `bid`, `ask` or `spread`, and a VWAP only if a rule reads that. `Measure` lists what there is and what it is made from.
- **Rules are evaluated when a value that they read has changed.** A rule that is already true when its window opens, or when its spacing has passed, therefore waits for the next change.
- **All or own orders:** the setting `quotes` says whose orders make the bid and the ask. An order is the firm's own if its `origin`, the desk or system that an earlier system has set, is in `ownOrigins`. With `ownBooks` the service also keeps the own orders in books of their own.
- **Missing data:** after a message that does not fit the order book, the bid and the ask are missing until the next `MarketReset`, so no rule acts on them.
- **Which trades count** in the last price and in the VWAP is decided by who makes the messages (`TradeUse`).
- **The tick size** depends on the instrument and the price. Limits are not rounded for an instrument that is sent without tick sizes, so this can be left to the gateways.
- **Daily counts** survive a restart because the service reads its own orders again. It finds a rule by its name.
- Not done: the service does not hear whether its orders were accepted, rejected or filled. Fills reach it as trades with an own origin.

Latency per message with 10,000 mixed rules on 100 instruments, on an Apple M1 Pro whose clock moves in steps of about 42 ns. The messages are made by the test. About 0.1 % of them lead to an order.

| ns | p50 | p99 | p99.9 |
| --- | ---: | ---: | ---: |
| C++, orders in the market | 42 | 208 | 542 |
| C++, trades | 125 | 209 | 542 |
| Java, orders in the market | 83 | 291 | 792 |
| Java, trades | 208 | 459 | 1,250 |

```sh
gradle serviceTest                  # also part of gradle check
gradle serviceBench                 # also writes the messages for the C++ version
build/cpp/service_bench build/golden
```

## Running

```sh
gradle check                        # all tests
gradle rulesTest -Pseed=123         # fuzz other cases; without a seed they are always the same
gradle jmh -Pargs="Conditions"      # 100 rules by size and data, about 4 minutes
gradle jmh -Pargs="OneRule"
gradle jmh -Pargs="Mixed"           # rules of eight shapes with different numbers
gradle jmh -Pargs="Scale -p version=INTERPRETED,COMPILED_SHARED,HANDWRITTEN,BATCHED"
gradle jmh -Pargs="Scale -p version=COMPILED -wi 8 -w 2500ms"   # needs a long warm-up
```

JMH writes `build/jmh.json`. Its `sample` rows give the percentiles. Do not run anything else heavy meanwhile.

GitHub runs all Java and C++ tests and the checked replays on Linux after every push (`.github/workflows/tests.yml`), but not the benchmarks. The workflow also shows how to build the C++ version on Linux, where CMake needs `-DANTLR_JAR=` with the path of the ANTLR tool.

## Reading the results

- Updates are made by the test and are ready in memory. Decoding, network and queueing are not included.
- The clock on Apple silicon moves in steps of about 42 ns, so small differences are not real. `OneRule` therefore times 256 updates at a time, which hides single slow updates.
- In `Conditions` and `Scale` the rules differ in little but one number, which is the best case for `BATCHED`. `Mixed` is the fairer comparison. With `reversed=true` its rules mean the same, but their most selective conditions are mostly written last; the handwritten rules stay the same.
- The update data is regular, so the processor predicts branches better than it would on a real market.
- With 10,000 `COMPILED` rules the JVM had fully optimised only 13 % of the classes after 25 s, so those figures are not its final speed.

## Decisions the design document leaves open

- Prices are whole numbers of 1/10,000 currency unit and offsets whole millionths, so comparisons are exact.
- Limit prices are rounded to the tick size: down for a buy, up for a sell.
- A window includes its start and excludes its end, by the update's own time.

## The C++ version

`src/main/cpp/` holds the same engine in C++. The WebAssembly versions are only for comparison; without wasmtime, or with `-DWASM=OFF`, they are left out.

| Version | What it is |
| --- | --- |
| `INTERPRETED` | Walks the syntax tree, in native C++. |
| `WASM_OWN` | One WebAssembly function per rule, all called from one function per instrument. |
| `WASM_SHARED` | One function per shape of rule, which loops over the rules' numbers. One call into the sandbox per update when an instrument's rules have the same shape. |
| `WASM_PER_RULE` | As `WASM_SHARED`, but with one call into the sandbox per rule, to show what a call costs. |
| `HANDWRITTEN` | What a developer would write, in native C++. |
| `WASM_BATCHED` | As Java's `BATCHED`, with one call into the sandbox per update. |
| `WASM_BATCHED_SAMPLED` | As Java's `BATCHED_SAMPLED`. |
| `NATIVE_SHARED` | As `WASM_SHARED`, but translated to C++, compiled with `clang++ -O3` and loaded into the engine's process. It also writes numbers that all rules of a shape share into the code, and compares them once for all rules when there are at least eight in a row. Nothing isolates its code from the engine. |
| `NATIVE_BATCHED` | As `WASM_BATCHED`, with the same batches and sorting (`plan.h`), but in generated C++. |
| `NATIVE_BATCHED_SAMPLED` | As `WASM_BATCHED_SAMPLED`, in generated C++. |

```sh
brew install antlr antlr4-cpp-runtime
brew install wasmtime               # only for the versions in WebAssembly
gradle check                        # writes the cases and results that the C++ tests compare with
cmake -B build/cpp && cmake --build build/cpp
ctest --test-dir build/cpp -j 4 --output-on-failure   # or build/cpp/rules_test build/golden and build/cpp/wasm_test build/golden
src/bench/cpp/bench.py                        # about 6 minutes; --smoke for a quick try. Writes build/results/cpp.json
src/bench/cpp/bench.py WASM_SHARED WASM_BATCHED   # only these; writes build/results/cpp-some.json
src/bench/cpp/bench.py --mixed                # only the mixed rules as written; writes build/results/cpp-some.json
```

- The WebAssembly module imports nothing and has its own memory. The engine checks the matches it returns, so faulty rule code cannot write to the engine's memory. It can still send wrong orders at wrong prices, but only within each rule's window, daily count and spacing. Nothing stops a faulty module that never returns; wasmtime can interrupt one, which this test does not use or measure.
- `WASM_BATCHED` returns a bit per rule. The other WebAssembly versions return the matches in a list, so its orders are sent in a second pass over them. The native versions, like the Java ones, send them in the first pass.
- The clock is the one that Java uses, and the updates are the same (a test checks this). JMH is replaced by `bench.h`, which times every update where JMH picks some, so it has far more samples.

### Safety limits

`Safety.java` and `safety.h` hold what the engines check whatever the rules say. The limits are the same in both languages, and a test checks that both send the same orders on damaged updates. The benchmarks run without them, unless `bench.py --safe` or `gradle jmh -Pargs="Mixed -p safe=true"` is used.

- **Largest quantity** of one order, 10,000 shares by default.
- **Largest distance** between the limit price and the last price, 5 % by default. Without a last price the order is refused.
- **Stop button** that any thread may press. It stays pressed until it is released.
- **Impossible values:** a value so large that a calculation could overflow is taken as missing.

A refused order does not count as sent, so the rule may try again on the next update.

### Time zones

A rule's window is in the local time of its market. The markets a rule can name are in `Markets.java` and `markets.h`, and a test checks that they are the same. To add a market, add it to both.

Java takes the time zones from the JDK, and C++ from the system's files in `/usr/share/zoneinfo`. If one is older than the other, a rule's window can open and close at different times in the two. Update both to compare them.

On 2026-12-28, OpenJDK 25.0.1 (zone data 2025b) and macOS (2026f) were compared for all zones. For part of 2026 they gave different times in:

- **Canada:** `America/Vancouver`, `America/Edmonton`, `America/Yellowknife`, `America/Inuvik`, `America/Winnipeg`, `America/Rainy_River`, `Canada/Pacific`, `Canada/Mountain` and `Canada/Central`
- **Elsewhere:** `America/Havana`, `Africa/Casablanca`, `Africa/El_Aaiun`, `Europe/Chisinau` and `Europe/Tiraspol`

The other zones agreed. A test checks ten of them, among them Stockholm, London, New York and Tokyo.

### Replaying trading days

`replay` runs the native versions and the interpreter side by side, update by update. It stops at the first update where their orders differ, or where an order breaks its rule's window, daily count or spacing or a safety limit, and prints the rule, the update and the seed. Build it with `CHECKED` to also stop at memory faults and overflow, in the engine and in the generated code.

```sh
cmake -B build/cpp-checked -DCHECKED=ON && cmake --build build/cpp-checked --target replay service_test
ctest --test-dir build/cpp-checked -R "replay|service" -j 4 --output-on-failure
build/cpp-checked/replay my.rules --seed 7 --days 10     # simulated days, on market XSTO, instruments S0 and on
build/cpp-checked/replay my.rules --updates history.csv    # recorded updates; feed.h describes the file
```

- The simulated days have price jumps, instruments that have not traded yet, the change to summer time, and updates at the edges of the windows. Some values are missing, negative, enormous, or next to a number in a rule. The stop button is pressed halfway through the second day.
- The interpreter runs in the same engine as the native versions, so the comparison only covers the rules. The engine is covered by the separate check of each order.
- `TRADERULES_KEEP_CODE=FILE` makes the checked build write the generated C++ to a file. `/dev/stdout` prints it.
- The memory check for vectors shared with ANTLR's library is off, as that library is not built with it.

## License

Copyright 2026 Fredrik Dahlberg. Licensed under the [Apache License, Version 2.0](LICENSE); see also [NOTICE](NOTICE).

ANTLR, JMH and wasmtime have their own licenses. They are downloaded for building and are not part of this repository.
