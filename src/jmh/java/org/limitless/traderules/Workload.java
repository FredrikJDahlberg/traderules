package org.limitless.traderules;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.stream.Collectors;

/** The rules and updates of the benchmark. */
public final class Workload {
    public enum Size { SMALL, MEDIUM, LARGE }
    public enum Data { FIRST_FAILS, ALL_EVALUATED, FIRES }
    public enum Version { INTERPRETED, COMPILED, COMPILED_SHARED, HANDWRITTEN, BATCHED, BATCHED_SAMPLED }

    private Workload() { }

    public static RuleReader reader(int instruments) {
        Map<String, Integer> names = new HashMap<>();
        for (int i = 0; i < instruments; i++) names.put("S" + i + "@XSTO", i);
        return new RuleReader(names, "SEK");
    }

    /** Offsets in millionths. They differ between rules, so that every compiled rule is different code. */
    static long[] offsets(Size size, int rule) {
        long first = 5_000 + rule % 1_000;
        return size == Size.LARGE ? new long[] {first, first + 2_500, first + 5_000, first + 10_000} : new long[] {first};
    }

    static String condition(Size size, long offset) {
        String s = String.format(Locale.ROOT, "last price < %.4f %% below today.vwap", offset / 10_000.0);
        return size == Size.SMALL ? s
                : s + " and spread <= 0.10 SEK and position < 5000 shares and today.volume > 100000 shares";
    }

    public static String text(Size size, int rule, int instrument) {
        String when = java.util.Arrays.stream(offsets(size, rule)).mapToObj(o -> condition(size, o))
                .collect(Collectors.joining(") or (", "(", ")"));
        return "rule \"r" + rule + "\" { market: XSTO; instruments: S" + instrument + "; window: 09:00 .. 17:25; when: "
                + when + "; then: buy { quantity: 500 shares, limit: last price }; daily: 1000, 1 minutes apart; }\n";
    }

    public static List<Rule> rules(Size size, int rules, int instruments) {
        var b = new StringBuilder();
        for (int i = 0; i < rules; i++) b.append(text(size, i, i % instruments));
        return reader(instruments).read(b.toString());
    }

    public static RuleRunner runner(Version version, Size size, List<Rule> rules, int instruments, Engine.OrderSink sink) {
        return runner(version, size, rules, instruments, sink, new Values[0]);
    }

    /** Only BATCHED_SAMPLED uses the sample. Without one it is the same as BATCHED. */
    public static RuleRunner runner(Version version, Size size, List<Rule> rules, int instruments, Engine.OrderSink sink, Values[] sample) {
        return runner(version, size, rules, instruments, sink, sample, null);
    }

    /** With safety limits, unless they are null. */
    public static RuleRunner runner(Version version, Size size, List<Rule> rules, int instruments, Engine.OrderSink sink, Values[] sample, Safety safety) {
        return version == Version.BATCHED ? new BatchEngine(rules, instruments, 100, sink, new Values[0], safety)
                : version == Version.BATCHED_SAMPLED ? new BatchEngine(rules, instruments, 100, sink, sample, safety)
                : new Engine(rules, evaluators(version, size, rules), instruments, 100, sink, safety);
    }

    /** The mixed rules have no size. */
    static Evaluator[] evaluators(Version version, Size size, List<Rule> rules) {
        if (version == Version.COMPILED) return RuleCompiler.compile(rules, false);
        if (version == Version.COMPILED_SHARED) return RuleCompiler.compile(rules, true);
        if (version == Version.INTERPRETED) return rules.stream().map(Interpreter::new).toArray(Evaluator[]::new);
        if (size == null) return mixedNumbers(rules.size()).stream().map(Handwritten::mixed).toArray(Evaluator[]::new);
        var result = new ArrayList<Evaluator>();
        for (int i = 0; i < rules.size(); i++) {
            long[] f = java.util.Arrays.stream(offsets(size, i)).map(o -> Rule.SCALE - o).toArray();
            result.add(switch (size) {
                case SMALL -> new Handwritten.Small(f[0]);
                case MEDIUM -> new Handwritten.Medium(f[0]);
                case LARGE -> new Handwritten.Large(f[0], f[1], f[2], f[3]);
            });
        }
        return result.toArray(Evaluator[]::new);
    }

    /** The kind and the numbers of a mixed rule: factors and prices as in Rule and Values. */
    record Numbers(int shape, long below, long above, long price, long spread, long position, long volume) { }

    static List<Numbers> mixedNumbers(int rules) {
        var random = new Random(11);
        var result = new ArrayList<Numbers>();
        for (int i = 0; i < rules; i++) {
            long below = Rule.SCALE - percent(random), above = Rule.SCALE + percent(random);
            long price = 10_000L * (97 + random.nextInt(6)) + 100 * random.nextInt(100), spread = 100 * (1 + random.nextInt(20));
            long position = 100 * (1 + random.nextInt(100)), volume = 1_000 * (1 + random.nextInt(1_000));
            result.add(new Numbers(random.nextInt(8), below, above, price, spread, position, volume));
        }
        return result;
    }

    /** From 0.20 % to 3.19 %, in millionths. */
    private static long percent(Random random) { return 100 * (20 + random.nextInt(300)); }

    /**
     * Rules of eight shapes whose numbers nearly all differ, for the benchmark Mixed. The other rules have only one
     * number that differs, which is the best case for evaluating them together.
     * Most start with a condition on the price, which few rules pass. Reversed, they mean the same but end with it.
     */
    public static String mixedTexts(int rules, int instruments, boolean reversed) {
        var numbers = mixedNumbers(rules);
        var b = new StringBuilder();
        for (int i = 0; i < rules; i++) {
            var n = numbers.get(i);
            String below = String.format(Locale.ROOT, "%.2f %% below today.vwap", (Rule.SCALE - n.below) / 10_000.0);
            String above = String.format(Locale.ROOT, "%.2f %% above today.vwap", (n.above - Rule.SCALE) / 10_000.0);
            String price = String.format(Locale.ROOT, "%.2f SEK", n.price / 10_000.0), spread = String.format(Locale.ROOT, "%.2f SEK", n.spread / 10_000.0);
            String position = n.position + " shares", volume = n.volume + " shares";
            int shape = n.shape;
            var parts = switch (shape) {
                case 0 -> List.of("last price < " + below, "spread <= " + spread, "position < " + position);
                case 1 -> List.of("last price > " + above, "position > " + position);
                case 2 -> List.of("bid >= " + price, "today.volume > " + volume, "spread <= 0.05 SEK");
                case 3 -> List.of("position < " + position, "(ask <= " + price + " or last price < " + below + ")");
                case 4 -> List.of("spread >= " + spread, "last price < today.vwap", "today.volume > " + volume);
                case 5 -> List.of("last price > " + below, "position >= " + position);
                case 6 -> List.of("(last price < " + below + " or last price > " + above + ")", "spread <= " + spread);
                default -> List.of("ask < " + price, "today.volume > " + volume, "position < " + position);
            };
            if (reversed) parts = parts.reversed();
            String when = shape == 5 ? "not (" + String.join(" or ", parts) + ")" : String.join(" and ", parts);
            boolean sell = shape == 1 || shape == 2;
            b.append("rule \"m").append(i).append("\" { market: XSTO; instruments: S").append(i % instruments)
                    .append("; window: 09:00 .. 17:25; when: ").append(when).append("; then: ")
                    .append(sell ? "sell { quantity: 500 shares, limit: bid }" : "buy { quantity: 500 shares, limit: ask }")
                    .append("; daily: 1000, 1 minutes apart; }\n");
        }
        return b.toString();
    }

    /** Prices that wander around the VWAP, about 0.4 % away from it on average. */
    public static Values[] mixedUpdates(int count, int instruments) { return mixedUpdates(count, instruments, 12); }

    /** Other updates of the same kind, for choosing how to search. */
    public static Values[] mixedSample(int instruments) { return mixedUpdates(Math.max(512, 40 * instruments), instruments, 13); }

    private static Values[] mixedUpdates(int count, int instruments, long seed) {
        var random = new Random(seed);
        var updates = new Values[count];
        long[] away = new long[instruments];
        for (int i = 0; i < count; i++) {
            var t = updates[i] = new Values();
            t.instrument = i % instruments;
            away[t.instrument] = away[t.instrument] * 99 / 100 + random.nextInt(2_001) - 1_000;
            t.vwap = 1_000_000 + random.nextInt(100);
            t.last = t.vwap + t.vwap * away[t.instrument] / 1_000_000;
            t.spread = 100 * (1 + random.nextInt(15));
            t.bid = t.last - t.spread / 2;
            t.ask = t.bid + t.spread;
            t.position = random.nextInt(10_000);
            t.volume = random.nextInt(1_000_000);
        }
        return updates;
    }

    /** ALL_EVALUATED passes the first three comparisons of each group and fails the last, on volume. */
    public static Values[] updates(Data data, int count, int instruments) {
        var random = new Random(42);
        var updates = new Values[count];
        for (int i = 0; i < count; i++) {
            var t = updates[i] = new Values();
            t.instrument = i % instruments;
            t.vwap = 1_000_000 + random.nextInt(1_000_000);
            t.last = data == Data.FIRST_FAILS ? t.vwap + random.nextInt(10_000) : t.vwap * 9 / 10 - random.nextInt(10_000);
            t.spread = 100 * (1 + random.nextInt(10));
            t.bid = t.last - t.spread;
            t.ask = t.last;
            t.position = random.nextInt(5_000);
            t.volume = data == Data.FIRES ? 100_001 + random.nextInt(1_000_000) : random.nextInt(100_001);
        }
        return updates;
    }
}
