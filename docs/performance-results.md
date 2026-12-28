# traderules: performance test results

Dec 28, 2026 · Fredrik Dahlberg

Writing rules in the rule language costs little if they are compiled to Java or native C++. With 10,000 varied rules on one instrument, compiled Java takes 4 % longer per tick at p50 than handwritten Java, and generated C++ 11 % longer than handwritten C++. WebAssembly takes about 4 times as long as handwritten C++, unless the rules are batched.

All rules of an instrument should be evaluated together, in one batch per tick. With 10,000 varied rules on one instrument, this cuts a tick in Java from 116 to 7.3 µs at p50, in WebAssembly from 316 to 9.1 µs and in generated native C++ from 86 to 6.1 µs. In Java it was slower than shared classes only when all rules fired on the same tick. Cases between a few and all were not measured.

Without batching, compiled rules should share one class if they differ only in their numbers. With 10,000 rules on one instrument, a tick then takes 26 µs at p50, against 1,511 µs with one class per rule and 1,880 µs interpreted. A C++ engine that runs the rules as WebAssembly in a sandbox takes 28 µs.

The language and its test grammar are described in [traderules: a rule language for traders](design.md).

## Java versions compared

| Version | What it is |
| --- | --- |
| Interpreted | Walks the syntax tree; the reference for correct results |
| One class per rule | A generated Java class for each rule, with its numbers in the code |
| Shared class | One generated class for all rules of the same shape, with the numbers in fields |
| Handwritten | What a developer would write for one rule at a time |

Windows, daily counts, spacing and order sending use the same code in all four. The next three sections are about Java.

## Many rules

Latency per tick in µs, as p50 / p99 / p99.9. The rules are medium size, with every comparison evaluated.

| Version | 10,000 rules, 1 instrument | 10,000 rules, 100 instruments |
| --- | --- | --- |
| Interpreted | 1,880 / 2,396 / – | 20.9 / 45.2 / 73.6 |
| One class per rule | 1,511 / 2,038 / – | 14.2 / 18.8 / 39.9 |
| Shared class | 25.8 / 31.8 / 42.8 | 0.33 / 0.42 / 3.3 |
| Handwritten | 20.8 / 27.5 / 45.0 | 0.25 / 0.29 / 1.1 |

A dash means fewer than 10,000 samples, too few for p99.9.

One class per rule is slow because the JVM has to optimise each class separately. In a separate check, only 13 % of the 10,000 classes were fully optimised after 25 seconds. These figures are therefore not its final speed, but a trading system would face the same warm-up after each restart.

## Rule size and data

Latency per tick in ns for 100 rules on one instrument, as p50 / p99 / p99.9.

| Rule and data | Interpreted | One class per rule | Shared class | Handwritten |
| --- | --- | --- | --- | --- |
| Small, first comparison fails | 500 / 542 / 5,849 | 417 / 459 / 625 | 166 / 167 / 871 | 166 / 167 / 714 |
| Small, fires | 750 / 875 / 5,716 | 792 / 917 / 3,347 | 208 / 250 / 416 | 208 / 250 / 1,929 |
| Medium, first comparison fails | 708 / 833 / 14,712 | 417 / 500 / 3,548 | 166 / 208 / 459 | 166 / 167 / 292 |
| Medium, all evaluated | 3,124 / 3,540 / 17,058 | 500 / 542 / 1,416 | 208 / 209 / 334 | 166 / 167 / 292 |
| Medium, fires | 3,872 / 4,368 / 21,794 | 834 / 959 / 10,652 | 291 / 333 / 3,124 | 208 / 250 / 1,759 |
| Large, first comparison fails | 5,624 / 6,576 / 22,564 | 458 / 500 / 6,237 | 375 / 417 / 4,935 | 208 / 209 / 334 |
| Large, all evaluated | 15,616 / 27,232 / 57,492 | 542 / 667 / 8,926 | 625 / 667 / 6,208 | 208 / 250 / 334 |
| Large, fires | 5,120 / 6,331 / 24,718 | 834 / 1,000 / 6,875 | 625 / 708 / 6,099 | 208 / 250 / 1,398 |

Small, medium and large rules have 1, 4 and 16 comparisons. For large rules the shared class takes two to three times as long as handwritten code. The generated code checks for missing values in every comparison and the handwritten code only once for the prices, which probably explains part of the gap.

## One rule

Latency per tick in ns, as p50 / p99 / p99.9, for one medium rule with every comparison evaluated.

| Version | Latency |
| --- | --- |
| Interpreted | 36 / 39 / 106 |
| One class per rule | 4 / 5 / 34 |
| Shared class | 5 / 6 / 62 |
| Handwritten | 4 / 5 / 6 |

Each sample is 256 ticks divided by 256, because one tick is shorter than a step of the clock. This hides single slow ticks.

## C++ and WebAssembly

With 10,000 rules on one instrument, shared WebAssembly functions are nearly as fast as shared Java classes: 28.3 against 25.8 µs at p50. The engine is native C++. It compiles the rules to WebAssembly and runs them in wasmtime, inside its own process.

| Version | What it is |
| --- | --- |
| C++ interpreter | Walks the syntax tree in native code |
| WebAssembly, one function per rule | The numbers are in the code; one call into the sandbox per tick |
| WebAssembly, shared function | One function for all rules of the same shape, looping over their numbers; one call per tick |
| WebAssembly, one call per rule | The shared function called separately for each rule, to show what a call costs |
| C++ handwritten | What a developer would write in native code for one rule at a time |

### Many rules in C++ and WebAssembly

Latency per tick in µs, as p50 / p99 / p99.9, for medium rules with every comparison evaluated.

| Version | 10,000 rules, 1 instrument | 10,000 rules, 100 instruments |
| --- | --- | --- |
| C++ interpreter | 150.6 / 172.9 / 199.3 | 1.54 / 1.79 / 3.92 |
| WebAssembly, one function per rule | 179.7 / 229.7 / 617.0 | 2.17 / 2.38 / 2.83 |
| WebAssembly, shared function | 28.3 / 34.3 / 62.5 | 0.33 / 0.38 / 0.46 |
| WebAssembly, one call per rule | 225.0 / 264.5 / 385.8 | 2.29 / 2.63 / 11.2 |
| C++ handwritten | 19.8 / 21.5 / 34.8 | 0.21 / 0.25 / 0.33 |

- **Sharing matters here too.** With 10,000 rules and one function for each, WebAssembly is slower than the C++ interpreter. With 100 medium or large rules it is faster.
- **Compiling happens before trading starts.** 10,000 rules take about 0.04 seconds with shared functions and 0.5 seconds with one function each.
- **One gap is unexplained.** The C++ interpreter is about 12 times as fast as the Java one with 10,000 rules on one instrument, but only about twice as fast with 100 medium rules.

### Rule size and data in C++ and WebAssembly

Latency per tick in ns for 100 rules on one instrument, as p50 / p99 / p99.9.

| Rule and data | C++ interpreter | WebAssembly, one function per rule | WebAssembly, shared function | WebAssembly, one call per rule | C++ handwritten |
| --- | --- | --- | --- | --- | --- |
| Small, first comparison fails | 375 / 417 / 500 | 334 / 417 / 500 | 250 / 292 / 375 | 2,167 / 2,458 / 10,667 | 166 / 291 / 500 |
| Small, fires | 583 / 667 / 750 | 791 / 875 / 1,000 | 542 / 625 / 750 | 2,500 / 2,792 / 7,541 | 250 / 291 / 375 |
| Medium, first comparison fails | 500 / 542 / 708 | 375 / 417 / 542 | 250 / 292 / 375 | 2,209 / 2,417 / 4,125 | 125 / 167 / 250 |
| Medium, all evaluated | 1,458 / 1,625 / 6,125 | 875 / 1,000 / 1,125 | 292 / 375 / 459 | 2,334 / 2,709 / 16,625 | 208 / 250 / 334 |
| Medium, fires | 1,583 / 1,833 / 10,500 | 875 / 1,042 / 2,667 | 667 / 750 / 875 | 2,667 / 2,959 / 13,291 | 292 / 333 / 417 |
| Large, first comparison fails | 2,459 / 2,750 / 8,292 | 542 / 625 / 750 | 375 / 459 / 583 | 2,375 / 2,708 / 10,708 | 167 / 209 / 292 |
| Large, all evaluated | 6,750 / 7,583 / 18,625 | 1,166 / 1,291 / 1,417 | 667 / 750 / 917 | 2,750 / 3,000 / 6,625 | 167 / 209 / 333 |
| Large, fires | 1,750 / 1,916 / 2,333 | 958 / 1,042 / 1,208 | 708 / 791 / 875 | 2,708 / 2,917 / 6,875 | 292 / 334 / 458 |

When small or medium rules fire, the shared WebAssembly function takes more than twice as long as the shared Java class. Part of this is the list of matches that the sandbox returns, because the engine has to go through it to send the orders. In handwritten C++, the same extra pass cost about 170 ns per 100 orders.

### One rule in C++ and WebAssembly

Latency per tick in ns, measured in the same way as for Java.

| Version | p50 / p99 / p99.9 |
| --- | --- |
| C++ interpreter | 18 / 19 / 22 |
| WebAssembly, one function per rule | 27 / 29 / 54 |
| WebAssembly, shared function | 28 / 30 / 48 |
| WebAssembly, one call per rule | 28 / 30 / 85 |
| C++ handwritten | 3 / 4 / 4 |

A call into the sandbox costs about 20 ns, which is most of the time for a single rule. The engine should therefore make one call per tick, not one per rule.

### What the sandbox protects against

Faulty rule code cannot write to the engine’s memory, because the sandbox has its own and the engine checks the matches it returns. The code can still cause wrong orders, but only within each rule’s window, daily count and spacing. Rule code that never finishes would hang the engine. Wasmtime can interrupt such code, but that is neither built nor measured here.

## Generated native C++

With 100 or more similar rules, generated native C++ is at least as fast as handwritten C++ when no rules fire. With 10,000 medium rules it takes less than half the time. A single rule takes 6 ns instead of 3.

The rules are translated to C++, compiled with `clang++ -O3` and loaded into the engine. As in the shared WebAssembly function, rules of the same shape share a function. Two things are done only in C++:

- **Numbers that all rules of a shape share are written into the code.** Only those that differ are read from memory.
- **Comparisons of only such numbers are made once, before the loop,** if there are at least eight rules of the shape in a row.

All three versions were measured in the same run.

### Original rules in generated native C++

Latency per tick in ns, as p50 / p99 / p99.9:

| Rules and data | C++ handwritten | C++ generated | WebAssembly, shared function |
| --- | --- | --- | --- |
| 1 medium, all evaluated | 3 / 4 / 4 | 6 / 6 / 7 | 28 / 31 / 82 |
| 100 small, first comparison fails | 125 / 167 / 250 | 125 / 167 / 250 | 250 / 250 / 375 |
| 100 small, all fire | 250 / 250 / 334 | 375 / 417 / 500 | 542 / 625 / 750 |
| 100 medium, first comparison fails | 167 / 167 / 292 | 83 / 125 / 167 | 250 / 292 / 375 |
| 100 medium, all evaluated | 208 / 250 / 375 | 83 / 125 / 125 | 292 / 334 / 458 |
| 100 medium, all fire | 292 / 334 / 458 | 375 / 417 / 500 | 667 / 750 / 875 |
| 100 large, first comparison fails | 167 / 209 / 291 | 167 / 208 / 292 | 375 / 417 / 542 |
| 100 large, all evaluated | 167 / 209 / 291 | 167 / 208 / 292 | 708 / 791 / 916 |
| 100 large, all fire | 333 / 375 / 459 | 375 / 458 / 542 | 667 / 791 / 875 |
| 10,000 medium on 1 instrument, all evaluated | 20,958 / 25,208 / 38,875 | 9,708 / 10,667 / 24,125 | 28,292 / 32,042 / 45,958 |
| 10,000 medium on 100 instruments, all evaluated | 208 / 250 / 334 | 125 / 167 / 208 | 333 / 375 / 459 |

- **WebAssembly takes 1.4 to 4.2 times as long as native code** with 100 or more of these rules. Part of this is that the shared numbers are only written into the C++ code. Without that, it took 1.3 to 2 times as long.
- **The shared numbers matter most for large rules.** Before they were written into the code, 100 large rules with every comparison evaluated took 542 ns at p50, 3.2 times as long as handwritten code.
- **Firing costs more than in handwritten code,** 1.1 to 1.5 times as long for 100 rules. Generated rules return a list of matches, which the engine then goes through to send the orders.
- **Compiling takes 0.2 to 0.3 seconds,** even for one rule, because it starts the C++ compiler. WebAssembly takes 0.001 to 0.04 seconds. The engine’s computer also needs a C++ compiler, or the library must be built elsewhere.
- **Nothing isolates the rules from the engine.** An error in the code generator could damage the engine’s memory.

### Varied rules against handwritten code

With 10,000 varied rules on one instrument, compiled Java takes 4 % longer than handwritten code, and generated native C++ 11 % longer. The handwritten rules evaluate one rule at a time, like the script versions, with each of the eight kinds of rule written by hand. The Java versions were measured in one run and the C++ versions in another, right after each other. Latency per tick, as p50 / p99 / p99.9:

| Version | 10,000 rules, 1 instrument (µs) | 10,000 rules, 100 instruments (ns) | 100 rules, 1 instrument (ns) |
| --- | --- | --- | --- |
| Java, handwritten | 110.0 / 132.9 / 145.4 | 1,750 / 2,080 / 11,630 | 334 / 500 / 1,542 |
| Java, shared class | 114.7 / 141.3 / 165.7 | 1,874 / 2,248 / 12,149 | 334 / 459 / 2,910 |
| C++ handwritten | 77.1 / 102.1 / 121.8 | 1,167 / 1,459 / 1,667 | 250 / 333 / 375 |
| C++ generated | 85.7 / 103.2 / 124.7 | 917 / 1,208 / 1,334 | 458 / 542 / 625 |
| C++ interpreter | 132.4 / 175.3 / 208.0 | 1,875 / 2,333 / 5,209 | 459 / 625 / 709 |
| WebAssembly, shared function | 313.9 / 349.7 / – | 3,250 / 3,666 / 10,667 | 2,291 / 2,583 / 7,417 |

How many times the handwritten latency in the same language that is, at p50:

| Version | 10,000 rules, 1 instrument | 10,000 rules, 100 instruments | 100 rules, 1 instrument |
| --- | --- | --- | --- |
| Java, shared class | 1.04 | 1.07 | 1.0 |
| C++ generated | 1.11 | 0.79 | 1.8 |
| C++ interpreter | 1.7 | 1.6 | 1.8 |
| WebAssembly, shared function | 4.1 | 2.8 | 9.2 |

- **The 11 % for C++ is uncertain.** Generated code took 84 to 86 µs in every run, but handwritten code between 70 and 83 µs, for reasons not known. That makes the difference 3 to 21 %.
- **WebAssembly is slower than the C++ interpreter here.** Neighbouring rules have different shapes, so nearly every rule needs its own call into the sandbox. A call to native code costs much less.
- **Handwritten code is also slower with varied rules,** about 4 times as slow as with 10,000 similar rules in C++. The processor probably predicts less well which conditions are true, but this was not checked.
- **The handwritten rules are not batched.** The batched versions use a different method, which could also be written by hand, so they do not show the cost of the rule language.

### Batched rules in generated native C++

Batching removes most of the difference between WebAssembly and native code. With batched varied rules WebAssembly takes about 1.5 to 1.7 times as long as native C++, instead of 3 to 5 times when the rules are evaluated one at a time. Both versions use the same batches, sorted by the same conditions, and were measured in the same run. Latency per tick, as p50 / p99 / p99.9:

| Version | 10,000 rules, 1 instrument (µs) | 10,000 rules, 100 instruments (ns) | 100 rules, 1 instrument (ns) |
| --- | --- | --- | --- |
| C++ generated, batched | 6.1 / 12.6 / 15.1 | 167 / 292 / 375 | 125 / 167 / 250 |
| WebAssembly, batched | 9.0 / 16.7 / 19.1 | 250 / 458 / 541 | 208 / 333 / 375 |

- **Original rules:** when none fire, a tick takes at most one clock step (42 ns) at p50 in both. A single rule takes 4 ns in native C++ and 26 ns in WebAssembly. When all 100 fire, the two are within 10 % of each other.
- **Most selective condition:** choosing it helps native C++ as much as WebAssembly. With the conditions in the opposite order, it cuts a tick with 10,000 rules on one instrument from 8.0 to 6.3 µs at p50.
- **Compiling** takes 0.20 to 0.27 seconds in native C++, and at most 0.04 seconds in WebAssembly.
- **Handwritten batched rules** do not exist, so the cost of the rule language is only known for rules evaluated one at a time.

## Batched rules

With varied rules, batching is between 2 and 16 times as fast as shared Java classes at p50, and between 11 and 35 times as fast as shared WebAssembly functions. A batch is all rules of one instrument that have the same shape. For each batch, the engine:

1. Checks once what is the same for all its rules.
2. Finds the rules that match one of the inequalities. The rules are sorted by their number in it, so the matching ones are at one end. Batches of up to 128 rules are walked from that end until a rule does not match; larger ones use binary search.
3. Checks the rest of the condition only for those rules.
4. Checks windows, daily counts and spacing only for rules whose whole condition is true.

Each rule keeps its own daily count, spacing and order. The orders are sent in the same sequence as without batching.

### Varied rules

These rules have eight shapes, and nearly all their numbers differ. Prices wander around the VWAP, so a few rules match on each tick. Latency per tick, as p50 / p99 / p99.9:

| Version | 10,000 rules, 1 instrument (µs) | 10,000 rules, 100 instruments (ns) | 100 rules, 1 instrument (ns) |
| --- | --- | --- | --- |
| Java, interpreted | 244.7 / 345.1 / 455.2 | 6,248 / 12,112 / 26,171 | 791 / 1,042 / 7,031 |
| Java, shared class | 116.1 / 150.3 / 179.5 | 1,874 / 2,208 / 9,883 | 334 / 500 / 11,661 |
| Java, batched | 7.3 / 14.8 / 21.4 | 333 / 542 / 4,950 | 167 / 333 / 2,000 |
| C++ interpreter | 134.5 / 170.9 / 193.0 | 1,959 / 2,417 / 5,250 | 500 / 666 / 792 |
| WebAssembly, shared function | 316.5 / 351.1 / – | 3,209 / 3,583 / 8,375 | 2,291 / 2,542 / 4,291 |
| WebAssembly, batched | 9.1 / 17.1 / 25.0 | 291 / 459 / 583 | 208 / 333 / 375 |

The shared WebAssembly function is slow here because neighbouring rules have different shapes, so nearly every rule needs its own call into the sandbox. The batched version always makes one call per tick.

### Linear or binary search

Walking the rules one by one is as fast or faster in small batches, and binary search is faster in large ones. They are equal somewhere between 125 and 250 rules. Latency per tick in ns at p50, for batched Java with varied rules on one instrument:

| Rules per batch, about | Linear | Binary |
| --- | --- | --- |
| 12 | 167 | 208 |
| 30 | 291 | 292 |
| 60 | 375 | 416 |
| 125 | 708 | 708 |
| 250 | 1,332 | 1,250 |
| 500 | 2,748 | 2,500 |
| 1,250 | 7,536 | 7,208 |

### Choosing the most selective condition

Sorting by the condition that fewest rules pass makes the speed independent of how the rules are written. In the varied rules that condition mostly comes first already, so choosing it changes nothing. With the conditions written in the opposite order, it saves about 20 % at p50 with 10,000 rules on one instrument.

The choice is made when the rules are compiled. For each inequality whose number differs between the rules, the compiler counts how many rules pass it on sample ticks, and takes the one with the fewest. The sample was made with the same method as the measured ticks, but with other random numbers. A live system could use the day before’s ticks.

Latency per tick for the varied rules in the opposite order, as p50 / p99 / p99.9:

| Version | 10,000 rules, 1 instrument (µs) | 10,000 rules, 100 instruments (ns) | 100 rules, 1 instrument (ns) |
| --- | --- | --- | --- |
| Java, first condition | 9.1 / 23.0 / 43.0 | 375 / 750 / 4,744 | 208 / 334 / 500 |
| Java, most selective | 7.3 / 15.2 / 26.9 | 333 / 667 / 14,080 | 167 / 292 / 375 |
| WebAssembly, first condition | 11.8 / 26.4 / 46.7 | 334 / 625 / 834 | 250 / 375 / 459 |
| WebAssembly, most selective | 9.2 / 18.3 / 40.0 | 291 / 459 / 583 | 208 / 292 / 375 |

The batched figures in the other tables use the first condition.

### The same rules as in the earlier sections

These rules differ in little but one number, which is the best case for batching. Latency per tick in ns, as p50 / p99 / p99.9. ≤42 means one step of the clock or less.

| Rules and data | Java, shared class | Java, batched | WebAssembly, shared function | WebAssembly, batched |
| --- | --- | --- | --- | --- |
| 100 small, first comparison fails | 167 / 167 / 292 | ≤42 / ≤42 / 84 | 250 / 291 / 375 | ≤42 / ≤42 / 125 |
| 100 small, all fire | 208 / 250 / 1,192 | 458 / 541 / 3,323 | 542 / 625 / 709 | 417 / 500 / 750 |
| 100 medium, first comparison fails | 166 / 167 / 375 | ≤42 / ≤42 / 84 | 250 / 291 / 375 | ≤42 / ≤42 / 84 |
| 100 medium, all evaluated | 208 / 209 / 334 | ≤42 / ≤42 / 84 | 292 / 375 / 458 | ≤42 / ≤42 / 125 |
| 100 medium, all fire | 291 / 333 / 3,916 | 417 / 500 / 2,845 | 667 / 792 / 1,500 | 417 / 500 / 625 |
| 100 large, first comparison fails | 375 / 417 / 2,861 | ≤42 / ≤42 / 84 | 375 / 458 / 583 | ≤42 / ≤42 / 125 |
| 100 large, all evaluated | 625 / 667 / 5,708 | ≤42 / ≤42 / 84 | 708 / 833 / 1,042 | ≤42 / ≤42 / 83 |
| 100 large, all fire | 625 / 709 / 6,438 | 958 / 1,082 / 7,041 | 708 / 791 / 875 | 1,000 / 1,084 / 1,209 |
| 10,000 medium on 1 instrument, all evaluated | 26,976 / 30,816 / 45,315 | ≤42 / ≤42 / 84 | 28,292 / 33,875 / 47,208 | ≤42 / ≤42 / ≤42 |
| 10,000 medium on 100 instruments, all evaluated | 250 / 292 / 1,582 | ≤42 / ≤42 / 84 | 333 / 417 / 500 | ≤42 / ≤42 / 125 |
| 1 medium, all evaluated | 5 / 6 / 57 | 5 / 5 / 48 | 28 / 31 / 99 | 26 / 27 / 79 |

When all rules fire, batched Java takes 1.4 to 2.2 times as long as shared classes, because it first marks the matches and then goes through them to send the orders. A large rule can also be marked several times, once for each part of its “or”. Avoiding that is not built.

The shared versions were measured again on the same evening as the batched ones, so their figures differ slightly from those in the earlier sections.

## Cost of the safety limits

The safety limits add no measurable latency at p50 to batched rules, in Java or in generated native C++. The only clear increase was 9 % in Java, for rules evaluated one at a time with 10,000 rules on 100 instruments.

The engine checks these limits whatever the rules say:

- **Largest quantity** of one order: 10,000 shares by default.
- **Largest distance** between the limit price and the last price: 5 % by default. Without a last price, the order is refused.
- **Stop button:** no orders are sent while it is pressed.
- **Impossible values:** a value so large that a calculation could overflow is taken as missing.

Latency per tick for the varied rules, as p50 / p99 / p99.9. The batched versions sort by the most selective condition.

| Version | Limits | 10,000 rules, 1 instrument (µs) | 10,000 rules, 100 instruments (ns) |
| --- | --- | --- | --- |
| Java, shared class | Off | 118.0 / 160.8 / 223.5 | 1,874 / 2,292 / 14,824 |
| Java, shared class | On | 116.2 / 154.6 / 206.8 | 2,040 / 2,500 / 14,503 |
| Java, batched | Off | 7.5 / 16.3 / 31.0 | 333 / 583 / 7,300 |
| Java, batched | On | 7.4 / 17.0 / 34.1 | 333 / 542 / 5,666 |
| C++ generated | Off | 84.1 / 97.6 / 110.2 | 917 / 1,167 / 1,334 |
| C++ generated | On | 85.0 / 104.0 / 146.3 | 917 / 1,208 / 1,375 |
| C++ generated, batched | Off | 6.3 / 13.3 / 22.3 | 167 / 333 / 416 |
| C++ generated, batched | On | 6.3 / 13.3 / 21.8 | 167 / 333 / 416 |

With 100 rules on one instrument, measured only in C++, p50 and p99 were the same with and without the limits.

The higher p99.9 for generated C++ on one instrument, 146 against 110 µs, comes from only about 23 ticks in each case. It may be chance, and was not measured again.

The figures in all other sections are without the limits.

## Java with the Graal compiler

Graal does not make batched rules measurably faster at p50. For rules evaluated one at a time, it nearly halves the latency with 10,000 varied rules on one instrument, from 117 to 60 µs for the shared class. With 100 similar rules it is mostly slower.

**Conclusion:** for Java, use batched rules on OpenJDK. At p50 with 10,000 varied rules, they are about 8 times as fast on one instrument as rules evaluated one at a time on Graal, and between 5 and 6 times as fast on 100 instruments. Graal would only matter if it made batched rules faster.

Graal replaces C2, the compiler that the JVM normally uses for its most optimised code. The rules and the engine are the same. GraalVM was also measured with C2, to separate the compiler from the JVM: those figures are close to OpenJDK’s, so the differences come from Graal.

Latency per tick for 10,000 varied rules, as p50 / p99 / p99.9:

| Rules | Version | OpenJDK, C2 | GraalVM, C2 | GraalVM, Graal |
| --- | --- | --- | --- | --- |
| 1 instrument (µs) | Handwritten | 109.2 / 134.9 / 145.6 | 110.3 / 137.5 / 160.3 | 52.5 / 95.4 / 157.3 |
| 1 instrument (µs) | Shared class | 117.1 / 145.7 / 263.7 | 114.7 / 140.0 / 153.6 | 60.3 / 101.0 / 130.8 |
| 1 instrument (µs) | Batched | 7.5 / 15.3 / 25.2 | 7.1 / 15.2 / 21.0 | 7.0 / 16.1 / 53.1 |
| 100 instruments (ns) | Handwritten | 1,750 / 2,124 / 13,048 | 1,750 / 2,084 / 9,692 | 1,458 / 1,832 / 7,879 |
| 100 instruments (ns) | Shared class | 1,874 / 2,164 / 7,416 | 1,874 / 2,164 / 6,370 | 1,624 / 2,000 / 6,230 |
| 100 instruments (ns) | Batched | 292 / 500 / 3,555 | 292 / 500 / 1,817 | 292 / 542 / 1,416 |

Latency per tick in ns for 100 similar rules on one instrument, with every comparison evaluated:

| Rule size | Version | OpenJDK, C2 | GraalVM, C2 | GraalVM, Graal |
| --- | --- | --- | --- | --- |
| Medium | Handwritten | 166 / 167 / 292 | 166 / 167 / 334 | 292 / 334 / 917 |
| Medium | Shared class | 208 / 209 / 334 | 208 / 209 / 349 | 292 / 333 / 874 |
| Large | Handwritten | 208 / 209 / 375 | 208 / 209 / 416 | 333 / 375 / 1,993 |
| Large | Shared class | 625 / 750 / 11,367 | 584 / 667 / 5,389 | 500 / 542 / 3,332 |

- **Cost of the rule language:** with varied rules on Graal, the shared class takes 11 to 15 % longer than handwritten code at p50. With C2 it takes 4 to 7 % longer. Both are faster on Graal, but handwritten code gains more.
- **Possible reason:** in varied rules the processor cannot easily predict which conditions are true, and Graal may generate code that depends less on that. This was not checked.
- **Slow ticks:** p99.9 for batched rules on one instrument was 53 µs with Graal, against 21 to 25 µs with C2. It was not measured again.
- **Setup:** GraalVM Community Edition 25.0.5.1, with a warm-up of 5 seconds for varied rules and 2 seconds for similar ones on all three. Oracle’s GraalVM, which has its own version of the compiler, was not tested. All Java tests also pass on GraalVM.

## How it was measured

- **Setup:** Apple M1 Pro, OpenJDK 25.0.1 and JMH 1.37 in sample mode, with two JVMs for each configuration. For C++: Apple clang 21 and wasmtime 52.0.1, with two processes for each configuration, the same clock and the same ticks.
- **Warm-up per JVM:** 20 seconds for 10,000 rules with one class each, 3 seconds for the other 10,000-rule tests and 1 second for the rest. The C++ processes warm up for 0.2 seconds.
- **Same results:** the interpreted and both compiled versions agreed on 500,000 random cases, including missing values. All four versions sent the same orders on rules and ticks like the benchmark’s. The C++ interpreter and the WebAssembly versions passed the same random cases, and all five C++ and WebAssembly versions sent the same orders as Java. So did generated native C++, which also passed the random cases. The batched versions gave the same matches and limit prices as the interpreter in 4.32 million checks each on batches of random rules, small and large, and sent the same orders in the same sequence.

## Limits

- **Only rule evaluation is included.** Ticks are ready in memory, so network, decoding and queueing are left out.
- **The clock moves in steps of about 42 ns.** Smaller differences between single figures mean nothing.
- **The ticks are made up and regular.** The processor predicts them better than it would a real market.
- **Other programs were running** on the computer, which mostly affects p99.9. When six Java cases were repeated, p50 stayed about the same, but p99.9 for the shared class on firing medium rules fell from 3,124 to 417 ns. Do not compare p99.9 between Java and C++.

## Decisions the test had to make

The design leaves these open, and the results depend on them:

- **Numbers:** prices are whole numbers of 1/10,000 of the currency unit, so comparisons are exact.
- **Rounding:** a limit price is rounded to the tick size, down for a buy and up for a sell.
- **Window:** it includes its start and excludes its end, by the tick’s own time.
- **Daily count:** it is kept only in memory, although the design says it must survive a restart. Saving it would add time when a rule fires.
