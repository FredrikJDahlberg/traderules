package org.limitless.traderules;

import java.io.*;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.nio.file.*;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.stream.IntStream;

import org.limitless.traderules.Workload.*;

/**
 * Plain checks without a test framework, so that the project needs nothing but ANTLR.
 */
public final class RulesTest {
    private static int checks;

    /**
     * With -Dgolden=folder, the cases and the interpreter's results are written there for the C++ version.
     */
    private static final String GOLDEN = System.getProperty("golden");
    private static final List<String> INVALID = new ArrayList<>();

    private static DataOutputStream golden(String name) throws IOException {
        return new DataOutputStream(GOLDEN == null ? OutputStream.nullOutputStream()
            : new BufferedOutputStream(Files.newOutputStream(Path.of(GOLDEN, name)), 1 << 16));
    }

    private static void write(DataOutputStream out, Values t) throws IOException {
        for (int f = 0; f < Values.FIELDS.length; f++) out.writeLong(t.get(f));
    }

    private static void check(boolean ok, String what) {
        checks++;
        if (!ok) throw new AssertionError(what);
    }

    private static String rule(String when, String limit, String daily) {
        return "rule \"r\" { market: XSTO; instruments: S0; window: 09:00 .. 17:25; when: " + when
            + "; then: " + limit + "; daily: " + daily + "; }\n";
    }

    private static final String BUY = "buy { quantity: 500 shares, limit: last price }";

    private static void rejects(String text, String message) {
        INVALID.add(text);
        try {
            Workload.reader(1).read(text);
        }
        catch (RuleReader.RuleException e) {
            check(e.getMessage().contains(message), "wrong message: " + e.getMessage());
            return;
        }
        throw new AssertionError("accepted, expected: " + message);
    }

    private static boolean[] both(String when, Values t) {
        var r = Workload.reader(1).read(rule(when, BUY, "1"));
        return new boolean[]{new Interpreter(r.get(0)).test(t), RuleCompiler.compile(r, false)[0].test(t),
            RuleCompiler.compile(r, true)[0].test(t)};
    }

    private static void holds(String when, Values t, boolean expected) {
        for (boolean b : both(when, t)) check(b == expected, when + " should be " + expected);
    }

    private static Values values() {
        var t = new Values();
        t.last = 995_000;
        t.bid = 994_000;
        t.ask = 996_000;
        t.spread = 2_000;
        t.position = 100;
        t.vwap = 1_000_000;
        t.volume = 50_000;
        t.openOrders = 300;
        return t;
    }

    private static void semantics() {
        var t = values();
        holds("last price < 0.5 % below today.vwap", t, false);
        holds("last price <= 0.5 % below today.vwap", t, true);
        holds("last price = 50 bps below today.vwap", t, true);
        holds("last price < 0.4999 % below today.vwap", t, true);
        holds("spread <= 0.20 SEK and position = 100 shares", t, true);
        holds("open orders = 300 shares and position < open orders", t, true);
        holds("not (bid > 99.5 SEK or ask < 99 SEK)", t, true);
        t.vwap = Values.MISSING;
        holds("last price < today.vwap", t, false);
        holds("not last price < today.vwap", t, false);
        holds("last price < today.vwap or bid > 1 SEK", t, true);
        holds("not (last price < today.vwap and bid < 1 SEK)", t, true);
    }

    private static void errors() {
        rejects(rule("bid < 500 shares", BUY, "1"), "cannot compare");
        rejects(rule("bid < 5 EUR", BUY, "1"), "trades in SEK");
        rejects(rule("bid < 5 SEK", BUY, "3"), "needs a spacing");
        rejects(rule("bid < 5 SEK", BUY, "3, 1441 minutes apart"), "cannot exceed a day");
        rejects(rule("bid < 5 SEK", BUY, "3, 2000000000 minutes apart"), "cannot exceed a day");
        check(Workload.reader(1).read(rule("bid < 5 SEK", BUY, "3, 1440 minutes apart")).get(0).spacingNanos() == 86_400_000_000_000L, "a spacing of a day");
        rejects(rule("bid < 5 SEK", BUY, "0"), "at least 1");
        rejects(rule("bid < 101 % below ask", BUY, "1"), "100 %");
        rejects(rule("bid < 0.00001 SEK", BUY, "1"), "too many decimals");
        rejects(rule("bid < 5 SEK", "buy { quantity: 1 shares, limit: position }", "1"), "must be a price");
        rejects(rule("bid < 5 SEK", BUY, "1").replace("S0", "S9"), "unknown instrument");
        rejects(rule("bid < 5 SEK", BUY, "1").replace("17:25", "25:99"), "not a time");
        rejects(rule("bid < 5 SEK", BUY, "1").replace("17:25", "08:00"), "must end after");
        rejects(rule("bid < 5 SEK", BUY, "1").replace("XSTO", "NONE"), "unknown market NONE");
        rejects(rule("bid < 5 SEK", BUY, "1").replace("XSTO", "XLON"), "unknown instrument S0 on XLON");
        rejects(rule("bid < 5 SEK", BUY, "1").replace("market: XSTO; ", ""), "'market'");
        rejects(rule("bid < 5 SEK", BUY, "1").replace("S0;", "S0@XSTO;"), "token recognition");
        rejects(rule("bid < 5 SEK", BUY, "1").replace("17:25;", "17:25, Europe/Stockholm;"), "token recognition");
        rejects(rule("last price crosses below today.vwap", BUY, "1"), "token recognition");
    }

    private static void nesting() {
        int most = RuleReader.MAX_NESTING;
        for (int n : new int[] {most + 1, 50_000}) {
            rejects(rule("(".repeat(n) + "bid > 1 SEK" + ")".repeat(n), BUY, "1"), "inside each other");
            rejects(rule("not ".repeat(n) + "bid > 1 SEK", BUY, "1"), "inside each other");
            rejects(rule("not (".repeat(n / 2 + 1) + "bid > 1 SEK" + ")".repeat(n / 2 + 1), BUY, "1"), "inside each other");
        }
        holds("(".repeat(most) + "bid > 1 SEK" + ")".repeat(most), values(), true);
        holds("not ".repeat(most) + "bid > 1 SEK", values(), most % 2 == 0);
        holds("not (".repeat(most / 2) + "bid > 1 SEK" + ")".repeat(most / 2), values(), most / 2 % 2 == 0);
        holds(String.join(" and ", Collections.nCopies(3 * most, "not (bid < 1 SEK)")), values(), true);  // beside each other
    }

    /** Local times, for the C++ version, which reads the zones itself. The later years are beyond the changes listed in the zones' files. */
    private static void zones() throws IOException {
        if (GOLDEN == null) return;
        var lines = new ArrayList<String>();
        for (String zone : List.of("Europe/Stockholm", "Europe/London", "Europe/Dublin", "America/New_York", "America/Chicago", "America/Nuuk",
                "Asia/Tokyo", "Asia/Kolkata", "Australia/Sydney", "Australia/Lord_Howe"))
            for (int year : new int[] {2026, 2045})
                for (var day = LocalDate.of(year, 1, 1); day.getYear() == year; day = day.plusDays(1))
                    for (int minute = 0; minute < 24 * 60; minute += 90)
                        lines.add(zone + " " + year + " " + day.getMonthValue() + " " + day.getDayOfMonth() + " " + minute + " "
                                + Engine.nanos(day.atTime(minute / 60, minute % 60).atZone(ZoneId.of(zone))));
        Files.write(Path.of(GOLDEN, "zones.txt"), lines);
    }

    /** The window is in the time of the rule's market. An instrument can look like a currency or a number. */
    private static void markets() throws IOException {
        for (String zone : Markets.ZONES.values()) ZoneId.of(zone);
        String text = "";
        for (String i : List.of("XSTO; instruments: SEB", "XLON; instruments: 700", "XNYS; instruments: 1C"))
            text += "rule \"r\" { market: " + i + "; window: 09:00 .. 17:25; when: bid > 1 SEK; "
                + "then: buy { quantity: 1 shares, limit: bid }; daily: 1000, 5 minutes apart; }\n";
        var names = Map.of("SEB@XSTO", 0, "700@XLON", 1, "1C@XNYS", 2);
        var rules = new RuleReader(names, "SEK").read(text);
        List<String> first = null;
        for (var version : List.of(Version.INTERPRETED, Version.COMPILED, Version.COMPILED_SHARED, Version.BATCHED)) {
            var orders = new ArrayList<String>();
            long[] now = {0};
            var opens = new TreeMap<String, Long>();
            var engine = Workload.runner(version, null, rules, 3, (r, i, b, q, l) -> {
                orders.add(r + " " + i + " " + b + " " + q + " " + l);
                opens.putIfAbsent(r + " " + i, now[0]);
            });
            var day = LocalDate.of(2026, 3, 27);  // in New York, but not in Europe, it is already summer time
            engine.startDay(day);
            long midnight = Engine.nanos(day.atStartOfDay(ZoneId.of("UTC")));
            for (int minute = 0; minute < 24 * 60; minute += 5)
                for (int i = 0; i < 3; i++) {
                    var t = values();
                    t.instrument = i;
                    t.bid = 995_000;
                    now[0] = minute;
                    engine.onUpdate(midnight + minute * 60_000_000_000L, t);
                }
            check(opens.equals(Map.of("0 0", 480L, "1 1", 540L, "2 2", 780L)), version + ": the markets open at " + opens);
            if (first == null) first = orders;
            check(orders.equals(first) && orders.size() == 3 * 101, version + ": " + orders.size() + " orders on the markets");
        }
        if (GOLDEN == null) return;
        Files.writeString(Path.of(GOLDEN, "markets.rules"), text);
        Files.write(Path.of(GOLDEN, "markets.orders"), first);
        Files.write(Path.of(GOLDEN, "markets.txt"), Markets.ZONES.entrySet().stream().map(e -> e.getKey() + " " + e.getValue()).toList());
    }

    private static void rounding() {
        for (String side : List.of("buy", "sell")) {
            var r = Workload.reader(1).read(rule("bid > 1 SEK", side + " { quantity: 1 shares, limit: 0.5 % below last price }", "1"));
            var t = values();
            t.last = 1_013_700;  // 101.37 less 0.5 % is 100.86315
            for (Evaluator e : List.of(new Interpreter(r.get(0)), RuleCompiler.compile(r, false)[0], RuleCompiler.compile(r, true)[0])) {
                check(e.limit(t, 100) == (side.equals("buy") ? 1_008_600 : 1_008_700), side + " rounding");
                long last = t.last;
                t.last = Values.MISSING;
                check(e.limit(t, 100) == Values.MISSING, "missing limit");
                t.last = last;
            }
        }
    }

    private static void counting() {
        var rules = Workload.reader(1).read(rule("bid > 1 SEK", BUY, "2, 10 minutes apart"));
        for (var version : List.of(Version.COMPILED, Version.BATCHED)) counting(rules, version);
    }

    private static void counting(List<Rule> rules, Version version) {
        int[] orders = {0};
        var engine = Workload.runner(version, null, rules, 1, (r, i, b, q, l) -> orders[0]++);
        var day = LocalDate.of(2026, 3, 27);  // the clocks change on 29 March
        long minute = 60_000_000_000L;
        for (int d = 0; d < 4; d++) {
            orders[0] = 0;
            engine.startDay(day.plusDays(d));
            long open = Engine.nanos(day.plusDays(d).atTime(9, 0).atZone(ZoneId.of("Europe/Stockholm")));
            engine.onUpdate(open - 1, values());
            check(orders[0] == 0, "before the window");
            engine.onUpdate(open, values());
            engine.onUpdate(open + 10 * minute - 1, values());
            check(orders[0] == 1, "first order, then spacing");
            engine.onUpdate(open + 505 * minute, values());
            check(orders[0] == 1, "the window's end is outside it");
            engine.onUpdate(open + 10 * minute, values());
            engine.onUpdate(open + 30 * minute, values());
            check(orders[0] == 2, "daily count");
        }
    }

    /**
     * Random rules on random updates near the thresholds, with missing values: compiled must equal interpreted.
     * A failure prints the rule and the update, which is enough to write a fixed test. The seed alone would
     * repeat it only until this generator changes.
     */
    private static void fuzz(long seed) throws IOException {
        var random = new Random(seed);
        var texts = new ArrayList<String>();
        for (int i = 0; i < 1_000; i++)
            texts.add(rule(condition(random, 3), (random.nextBoolean() ? "buy" : "sell") + " { quantity: 1 shares, limit: " + level(random, true) + " }", "1"));
        var rules = Workload.reader(1).read(String.join("", texts));
        var compiled = RuleCompiler.compile(rules, false);
        var shared = RuleCompiler.compile(rules, true);
        int yes = 0, no = 0;
        var out = golden("fuzz.bin");
        for (int i = 0; i < rules.size(); i++) {
            var interpreter = new Interpreter(rules.get(i));
            for (int k = 0; k < 500; k++) {
                var t = new Values();
                for (int f = 0; f < Values.FIELDS.length; f++)
                    t.set(f, random.nextInt(8) == 0 ? Values.MISSING : 9_900 + random.nextInt(200));
                boolean expected = interpreter.test(t);
                long limit = interpreter.limit(t, 100);
                if (expected) yes++;
                else no++;
                write(out, t);
                out.writeLong(expected ? 1 : 0);
                out.writeLong(limit);
                String where = texts.get(i);
                same("compiled test", expected, compiled[i].test(t), seed, where, t);
                same("shared test", expected, shared[i].test(t), seed, where, t);
                same("compiled limit", limit, compiled[i].limit(t, 100), seed, where, t);
                same("shared limit", limit, shared[i].limit(t, 100), seed, where, t);
            }
        }
        out.close();
        if (GOLDEN != null) {
            Files.writeString(Path.of(GOLDEN, "fuzz.txt"), String.join("", texts));
            Files.writeString(Path.of(GOLDEN, "invalid.txt"), String.join("", INVALID));
        }
        check(yes > 50_000 && no > 50_000, "one-sided fuzz: " + yes + " true, " + no + " false");
        System.out.println("fuzz with seed " + seed + ": " + yes + " true, " + no + " false");
    }

    private static void same(String what, Object interpreted, Object actual, long seed, String rule, Values t) {
        checks++;
        if (interpreted.equals(actual)) return;
        var b = new StringBuilder(what).append(" gives ").append(actual).append(", the interpreter ").append(interpreted)
            .append("\nseed: ").append(seed).append("\nrule: ").append(rule).append("update:");
        for (int f = 0; f < Values.FIELDS.length; f++)
            b.append(' ').append(Values.FIELDS[f]).append('=').append(t.get(f) == Values.MISSING ? "missing" : t.get(f));
        throw new AssertionError(b);
    }

    private static String level(Random r, boolean price) {
        String offset = r.nextBoolean() ? "" : r.nextInt(100) + (r.nextBoolean() ? " bps " : "." + r.nextInt(10) + " bps ") + (r.nextBoolean() ? "above " : "below ");
        return offset + (price ? List.of("last price", "bid", "ask", "spread", "today.vwap").get(r.nextInt(5))
            : List.of("position", "today.volume", "open orders").get(r.nextInt(3)));
    }

    private static String condition(Random r, int depth) {
        if (depth == 0 || r.nextInt(4) == 0) {
            boolean price = r.nextInt(3) > 0;
            String right = r.nextBoolean() ? level(r, price)
                : price ? String.format(Locale.ROOT, "%.4f SEK", (9_900 + r.nextInt(200)) / 10_000.0) : 9_900 + r.nextInt(200) + " shares";
            return level(r, price) + " " + List.of("<", "<=", ">", ">=", "=").get(r.nextInt(5)) + " " + right;
        }
        return switch (r.nextInt(3)) {
            case 0 -> "not (" + condition(r, depth - 1) + ")";
            case 1 -> "(" + condition(r, depth - 1) + ") and (" + condition(r, depth - 1) + ")";
            default -> "(" + condition(r, depth - 1) + ") or (" + condition(r, depth - 1) + ")";
        };
    }

    /**
     * Long rules must give the right results, and no method that the JVM refuses to optimise.
     */
    private static void longRules() throws IOException {
        var random = new Random(9);
        for (int n : new int[]{30, 40, 200, 600})
            for (int kind = 0; kind < 4; kind++)
                for (int copies : new int[]{3, 140}) {
                    if (copies == 140 && n > 40) continue;  // only to have batches of both sizes
                    var b = new StringBuilder();
                    int k = kind;
                    for (int r = 0; r < copies; r++) {
                        // Numbers near the prices, so that a few comparisons decide. The second half is the same in all rules.
                        var parts = IntStream.range(0, n).mapToObj(i -> String.format(Locale.ROOT, "(last price %s %.4f SEK and bid > %.4f SEK)", k == 2 ? ">" : "<",
                            (i < n / 2 ? (k == 2 ? 9_700 : 9_900) + random.nextInt(200) : (k == 2 ? 9_700 : 9_900) + i % 100) / 10_000.0, 0.97 + i % 7 / 1_000.0)).toList();
                        String or = String.join(" or ", parts);
                        b.append(rule(switch (k) {
                            case 0 -> or;
                            case 1 -> "spread < " + (9_900 + r % 200) + " SEK and (" + or + ")";
                            case 2 -> String.join(" and ", parts);
                            default -> "not (" + or + ") or ask < 0.99 SEK";
                        }, BUY, "1"));
                    }
                    var rules = Workload.reader(1).read(b.toString());
                    var batches = BatchCompiler.compile(rules, Engine.lists(rules, 1), new Values[0])[0];
                    var evaluators = List.of(RuleCompiler.compile(rules, false), RuleCompiler.compile(rules, true));
                    for (var batch : batches) checkMethods(batch.getClass());
                    for (var e : evaluators) checkMethods(e[0].getClass());
                    long[] limits = new long[copies];
                    int yes = 0, no = 0;
                    for (int j = 0; j < 300; j++) {
                        var t = new Values();
                        for (int f = 0; f < Values.FIELDS.length; f++)
                            t.set(f, random.nextInt(20) == 0 ? Values.MISSING : 9_700 + random.nextInt(500));
                        long[] bits = new long[(copies + 63) / 64];
                        for (var batch : batches) batch.evaluate(t, 100, bits, limits);
                        for (int r = 0; r < copies; r++) {
                            boolean expected = new Interpreter(rules.get(r)).test(t);
                            if (expected) yes++;
                            else no++;
                            check((bits[r >> 6] >> r & 1) == 1 == expected, "a long rule, batched, of kind " + kind + " with " + n + " parts");
                            for (var e : evaluators)
                                check(e[r].test(t) == expected, "a long rule of kind " + kind + " with " + n + " parts");
                        }
                    }
                    check(yes > 0 && no > 0, "one-sided long rules of kind " + kind + ": " + yes + " true, " + no + " false");
                }
    }

    private static void checkMethods(Class<?> c) throws IOException {
        try (var in = c.getClassLoader().getResourceAsStream(c.getName().replace('.', '/') + ".class")) {
            for (var m : ClassFile.of().parse(in.readAllBytes()).methods()) {
                if (m.methodName().equalsString("<init>")) continue;  // runs once
                int size = m.findAttribute(Attributes.code()).orElseThrow().codeLength();
                check(size < 8_000, c.getName() + "." + m.methodName() + " has " + size + " bytes");
            }
        }
    }

    private static void sharing() {
        var evaluators = RuleCompiler.compile(Workload.rules(Size.LARGE, 50, 1), true);
        check(Arrays.stream(evaluators).map(Object::getClass).distinct().count() == 1, "one shape, one class");
        evaluators = RuleCompiler.compile(Workload.rules(Size.LARGE, 50, 1), false);
        check(Arrays.stream(evaluators).map(Object::getClass).distinct().count() == 50, "one class per rule");
    }

    /**
     * The benchmark's own rules: all versions must send the same orders.
     */
    private static void workload() throws IOException {
        for (var size : Size.values())
            for (var data : Data.values()) {
                var rules = Workload.rules(size, 50, 5);
                var updates = Workload.updates(data, 5_000, 5);
                var out = golden(size + "-" + data + ".bin");
                for (var t : updates) write(out, t);  // as the benchmark uses them, before the changes below
                var random = new Random(3);
                for (var t : updates) {
                    if (random.nextInt(4) == 0) t.set(random.nextInt(Values.FIELDS.length), Values.MISSING);
                    if (random.nextInt(4) == 0 && t.vwap != Values.MISSING)
                        t.last = t.vwap - t.vwap * random.nextInt(20_000) / 1_000_000;
                }
                for (var t : updates) write(out, t);
                List<String> first = null;
                for (var version : Version.values()) {
                    var orders = new ArrayList<String>();
                    var engine = Workload.runner(version, size, rules, 5,
                        (r, i, b, q, l) -> orders.add(r + " " + i + " " + b + " " + q + " " + l));
                    var day = LocalDate.of(2026, 1, 2);
                    engine.startDay(day);
                    long time = Engine.nanos(day.atTime(9, 0).atZone(ZoneId.of("Europe/Stockholm")));
                    for (var t : updates) engine.onUpdate(time += 5_000_000_000L, t);
                    if (first == null) {
                        first = orders;
                        out.close();
                        if (GOLDEN != null) {
                            Files.write(Path.of(GOLDEN, size + "-" + data + ".orders"), orders);
                            var b = new StringBuilder();
                            for (int i = 0; i < 50; i++) b.append(Workload.text(size, i, i % 5));
                            Files.writeString(Path.of(GOLDEN, size + "-" + data + ".rules"), b);
                        }
                    }
                    check(!orders.isEmpty() || data != Data.FIRES, "no orders");
                    check(orders.equals(first), version + " " + size + " " + data + " differs");
                }
            }
    }

    private static final long NO_MATCH = Values.MISSING + 1;

    /**
     * Rules of a few random shapes on one instrument, with some numbers that differ between rules and some that do not:
     * evaluating them together must find the same rules and limits as interpreting each.
     */
    private static void batches(long seed, int instruments, int copies) throws IOException {
        var random = new Random(seed);
        int shapes = 3;
        var texts = new ArrayList<String>();
        for (int i = 0; i < instruments; i++) {
            var own = new ArrayList<String>();
            for (int s = 0; s < shapes; s++) {
                String shape = rule(condition(random, 2), (random.nextBoolean() ? "buy" : "sell") + " { quantity: 1 shares, limit: " + level(random, true) + " }", "1")
                    .replace("S0;", "S" + i + ";");
                long same = random.nextLong();  // a bit for each number, whether all copies keep it
                for (int c = 0; c < copies; c++) {
                    int[] k = {0};
                    own.add(java.util.regex.Pattern.compile("[0-9.]+(?= bps| SEK|(?<![:] 1) shares)").matcher(shape).replaceAll(m -> {
                        if ((same >> k[0]++ & 1) == 1) return m.group();
                        return !m.group().contains(".") ? shape.startsWith(" bps", m.end()) ? "" + (1 + random.nextInt(99)) : "" + (9_900 + random.nextInt(200))
                            : shape.startsWith(" SEK", m.end()) ? String.format(Locale.ROOT, "%.4f", (9_900 + random.nextInt(200)) / 10_000.0)
                            : random.nextInt(100) + "." + (1 + random.nextInt(9));
                    }));
                }
            }
            Collections.shuffle(own, random);
            texts.addAll(own);
        }
        var rules = Workload.reader(instruments).read(String.join("", texts));
        var lists = Engine.lists(rules, instruments);
        var batches = BatchCompiler.compile(rules, lists, new Values[0]);
        var sample = new Values[instruments * 10];
        for (int i = 0; i < sample.length; i++) {
            sample[i] = new Values();
            sample[i].instrument = i % instruments;
            for (int f = 0; f < Values.FIELDS.length; f++) sample[i].set(f, 9_900 + random.nextInt(200));
        }
        var sampled = BatchCompiler.compile(rules, lists, sample);
        int yes = 0, no = 0, some = 0;
        var out = golden("batch-" + copies + ".bin");
        for (int i = 0; i < instruments; i++) {
            var list = lists.get(i);
            var interpreters = list.stream().map(r -> new Interpreter(rules.get(r))).toList();
            long[] bits = new long[(list.size() + 63) / 64], limits = new long[list.size()];
            long[] sampledBits = new long[bits.length], sampledLimits = new long[limits.length];
            for (int k = 0; k < 200; k++) {
                var t = new Values();
                for (int f = 0; f < Values.FIELDS.length; f++)
                    t.set(f, random.nextInt(16) == 0 ? Values.MISSING : random.nextInt(50) == 0 ? -random.nextInt(3) : 9_900 + random.nextInt(200));
                Arrays.fill(bits, 0);
                Arrays.fill(sampledBits, 0);
                for (Batch b : sampled[i]) b.evaluate(t, 100, sampledBits, sampledLimits);
                boolean any = false;
                for (Batch b : batches[i]) any |= b.evaluate(t, 100, bits, limits);
                write(out, t);
                int matches = 0;
                for (int p = 0; p < list.size(); p++) {
                    boolean expected = interpreters.get(p).test(t);
                    long limit = expected ? interpreters.get(p).limit(t, 100) : NO_MATCH;
                    if (expected) matches++;
                    out.writeLong(limit);
                    same("sampled", limit, (sampledBits[p >> 6] >> p & 1) == 1 ? sampledLimits[p] : NO_MATCH, seed, texts.get(list.get(p)), t);
                    same("batched", limit, (bits[p >> 6] >> p & 1) == 1 ? limits[p] : NO_MATCH, seed, texts.get(list.get(p)), t);
                }
                check(any == matches > 0, "any match");
                yes += matches;
                no += list.size() - matches;
                if (matches > 0 && matches < list.size()) some++;
            }
        }
        out.close();
        if (GOLDEN != null) Files.writeString(Path.of(GOLDEN, "batch-" + copies + ".txt"), String.join("", texts));
        check(yes > (yes + no) / 10 && no > (yes + no) / 10 && some > instruments * 200 / 2, "one-sided batches: " + yes + " true, " + no + " false, " + some + " mixed");
        System.out.println("batches of " + copies + " with seed " + seed + ": " + yes + " true, " + no + " false; " + some + " updates with some rules true");
    }

    /**
     * The benchmark's mixed rules: evaluated together they must send the same orders. Also writes the files that the C++ benchmark reads.
     */
    private static int sent(Version version, Safety safety, long quantity, String limit, Values t) {
        var rules = Workload.reader(1).read(rule("last price < today.vwap", "buy { quantity: " + quantity + " shares, limit: " + limit + " }", "1"));
        int[] orders = {0};
        var engine = Workload.runner(version, null, rules, 1, (r, i, b, q, l) -> orders[0]++, new Values[0], safety);
        engine.startDay(LocalDate.of(2026, 1, 2));
        engine.onUpdate(TEN, t);
        return orders[0];
    }

    private static final long TEN = Engine.nanos(LocalDate.of(2026, 1, 2).atTime(10, 0).atZone(ZoneId.of("Europe/Stockholm")));

    /**
     * The limits that the engine keeps whatever the rules say.
     */
    private static void safety() {
        for (var v : List.of(Version.COMPILED_SHARED, Version.BATCHED)) {
            var s = new Safety();
            var good = values();
            good.last = 990_000;
            check(sent(v, s, 500, "last price", good) == 1, "an order within the limits");
            check(sent(v, s, 500, "5 % above last price", good) == 1 && sent(v, s, 500, "5 % below last price", good) == 1
                && s.badPrices() == 0, "exactly 5 % away");
            check(sent(v, s, 500, "5.02 % above last price", good) == 0 && sent(v, s, 500, "5.0001 % below last price", good) == 0
                && s.badPrices() == 2, "more than 5 % away, after rounding");
            check(sent(v, s, 10_000, "last price", good) == 1, "the largest quantity");
            check(sent(v, s, 10_001, "last price", good) == 0 && s.badQuantities() == 1, "more than the largest quantity");
            s.stop();
            check(sent(v, s, 500, "last price", good) == 0, "stopped");
            s.release();
            check(sent(v, s, 500, "last price", good) == 1, "released");
            var t = values();
            t.vwap = Safety.MAX_VALUE;
            check(sent(v, s, 500, "last price", t) == 1 && s.badValues() == 0, "the largest value");
            for (long impossible : new long[]{Safety.MAX_VALUE + 1, Long.MAX_VALUE}) {
                t.vwap = impossible;
                check(sent(v, s, 500, "last price", t) == 0, "acted on an impossible value");
                check(t.vwap == impossible, "the caller's values were changed");
            }
            check(s.badValues() == 2, "impossible values");
            t = values();
            t.last = -1;
            check(sent(v, s, 500, "last price", t) == 0 && s.badPrices() == 3, "acted on a negative price");
            t.last = 1;
            t.vwap = Safety.MAX_VALUE;
            check(sent(v, s, 500, "100 % above today.vwap", t) == 0 && s.badPrices() == 4, "an enormous limit");

            // Pressing the button while the orders of an update are being sent stops the rest of them, also for later.
            var rules = Workload.rules(Size.SMALL, 100, 1);
            int[] orders = {0};
            var engine = Workload.runner(v, Size.SMALL, rules, 1, (r, i, b, q, l) -> {
                if (++orders[0] == 3) s.stop();
            }, new Values[0], s);
            engine.startDay(LocalDate.of(2026, 1, 2));
            engine.onUpdate(TEN, good);
            check(orders[0] == 3, "orders after the button was pressed: " + orders[0]);
            s.release();
            var nothing = values();
            nothing.last = nothing.vwap;
            engine.onUpdate(TEN + 1, nothing);
            check(orders[0] == 3, "the stopped orders were sent on a later update");
        }
        for (long[] bad : new long[][]{{0, 1}, {1, -1}, {1, 2_000_001}}) {
            boolean thrown = false;
            try {
                new Safety(bad[0], bad[1]);
            }
            catch (IllegalArgumentException e) {
                thrown = true;
            }
            check(thrown, "accepted impossible limits");
        }
    }

    /**
     * If an order cannot be sent, the rest of the update's matches must not be sent on a later update, of any instrument.
     */
    private static void failing() {
        var rules = Workload.rules(Size.SMALL, 400, 2);
        for (var version : Version.values()) {
            var orders = new ArrayList<String>();
            var early = values();
            early.last = 900_000;
            Workload.runner(version, Size.SMALL, rules, 2, (r, i, b, q, l) -> { throw new AssertionError("an order before the first day"); }).onUpdate(TEN, early);
            boolean[] fails = {true};
            var engine = Workload.runner(version, Size.SMALL, rules, 2, (r, i, b, q, l) -> {
                if (fails[0]) throw new IllegalStateException("cannot send");
                orders.add(r + " " + i + " " + l);
            });
            engine.startDay(LocalDate.of(2026, 1, 2));
            var t = values();
            t.last = 900_000;  // all rules are true
            boolean thrown = false;
            try {
                engine.onUpdate(TEN, t);
            }
            catch (IllegalStateException e) {
                thrown = true;
            }
            check(thrown, version + " hid that an order could not be sent");
            fails[0] = false;
            t.last = 994_998;  // only the first rule of each instrument is true
            t.instrument = 1;
            engine.onUpdate(TEN + 120_000_000_000L, t);
            t.instrument = 0;
            engine.onUpdate(TEN + 120_000_000_000L, t);
            check(orders.equals(List.of("1 1 994900", "0 0 994900")), version + " sent " + orders + " after a failure");
        }
    }

    /**
     * Damaged updates with the limits on and the button pressed for a while. The C++ engine must send the same orders.
     */
    private static void damaged() throws IOException {
        for (int[] n : new int[][]{{100, 1}, {10_000, 100}}) {
            String name = "SAFE-" + n[0] + "x" + n[1];
            var rules = Workload.reader(n[1]).read(Workload.mixedTexts(n[0], n[1], false));
            var updates = Workload.mixedUpdates(4096, n[1]);
            var random = new Random(17);
            long[] odd = {Values.MISSING, 0, -1, Long.MAX_VALUE, -Long.MAX_VALUE, Safety.MAX_VALUE, Safety.MAX_VALUE + 1, -Safety.MAX_VALUE,
                900_000, 1_100_000};
            for (var t : updates) if (random.nextInt(3) == 0) t.set(random.nextInt(Values.FIELDS.length), odd[random.nextInt(odd.length)]);
            try (var out = golden(name + ".bin")) {
                for (var t : updates) write(out, t);
            }
            List<String> first = null;
            for (var version : List.of(Version.INTERPRETED, Version.COMPILED, Version.COMPILED_SHARED, Version.HANDWRITTEN, Version.BATCHED,
                Version.BATCHED_SAMPLED)) {
                var orders = new ArrayList<String>();
                var safety = new Safety();
                var engine = Workload.runner(version, null, rules, n[1], (r, i, b, q, l) -> orders.add(r + " " + i + " " + b + " " + q + " " + l),
                    updates, safety);
                engine.startDay(LocalDate.of(2026, 1, 2));
                long time = TEN;
                for (int i = 0; i < updates.length; i++) {
                    if (i == 2_000) safety.stop();
                    if (i == 2_500) safety.release();
                    int before = orders.size();
                    engine.onUpdate(time += 100_000_000, updates[i]);
                    check(!safety.stopped() || orders.size() == before, "an order while stopped");
                }
                orders.add("refused " + safety.badValues() + " " + safety.badPrices());
                if (first == null) {
                    first = orders;
                    if (GOLDEN != null) Files.write(Path.of(GOLDEN, name + ".orders"), orders);
                    System.out.println(name + ": " + (orders.size() - 1) + " orders, " + orders.getLast());
                }
                check(orders.size() > 1 && safety.badValues() > 0 && safety.badPrices() > 0 && orders.equals(first), version + " " + name + " differs");
            }
        }
    }

    private static void mixed() throws IOException {
        for (int[] n : new int[][]{{100, 1}, {10_000, 1}, {10_000, 100}}) {
            String name = "MIXED-" + n[0] + "x" + n[1], text = Workload.mixedTexts(n[0], n[1], false);
            List<Rule> rules;
            var updates = Workload.mixedUpdates(4096, n[1]);
            if (GOLDEN != null) {
                Files.writeString(Path.of(GOLDEN, name + ".rules"), text);
                Files.writeString(Path.of(GOLDEN, name + ".reversed.rules"), Workload.mixedTexts(n[0], n[1], true));
            }
            try (var out = golden(name + ".numbers.bin")) {
                for (var r : Workload.mixedNumbers(n[0]))
                    for (long v : new long[]{r.shape(), r.below(), r.above(), r.price(), r.spread(), r.position(), r.volume()})
                        out.writeLong(v);
            }
            try (var out = golden(name + ".sample.bin")) {
                for (var t : Workload.mixedSample(n[1])) write(out, t);
            }
            try (var out = golden(name + ".bin")) {
                for (var t : updates) write(out, t);
            }
            List<String> first = null;
            for (boolean reversed : new boolean[]{false, true}) {
                rules = Workload.reader(n[1]).read(Workload.mixedTexts(n[0], n[1], reversed));
                for (var version : List.of(Version.INTERPRETED, Version.COMPILED_SHARED, Version.HANDWRITTEN, Version.BATCHED, Version.BATCHED_SAMPLED)) {
                    var orders = new ArrayList<String>();
                    var engine = Workload.runner(version, null, rules, n[1], (r, i, b, q, l) -> orders.add(r + " " + i + " " + b + " " + q + " " + l),
                        Workload.mixedSample(n[1]));
                    engine.startDay(LocalDate.of(2026, 1, 2));
                    long time = Engine.nanos(LocalDate.of(2026, 1, 2).atTime(9, 0).atZone(ZoneId.of("Europe/Stockholm")));
                    for (var t : updates) engine.onUpdate(time += 100_000_000, t);
                    if (first == null) {
                        first = orders;
                        if (GOLDEN != null) Files.write(Path.of(GOLDEN, name + ".orders"), orders);
                        System.out.println(name + ": " + orders.size() + " orders on 4096 updates");
                    }
                    check(!orders.isEmpty() && orders.equals(first), version + " " + name + (reversed ? " reversed" : "") + " differs");
                }
                var random = new Random(5);
                var interpreted = Workload.evaluators(Version.INTERPRETED, null, rules);
                var handwritten = Workload.evaluators(Version.HANDWRITTEN, null, rules);
                for (int i = 0; i < 100_000; i++) {  // with a missing value
                    var t = new Values();
                    for (int f = 0; f < Values.FIELDS.length; f++) t.set(f, updates[i % updates.length].get(f));
                    t.set(random.nextInt(Values.FIELDS.length), Values.MISSING);
                    int r = i % n[0];
                    boolean match = interpreted[r].test(t);
                    check(match == handwritten[r].test(t) && interpreted[r].limit(t, 100) == handwritten[r].limit(t, 100),
                        "HANDWRITTEN " + name + " differs on update " + i + " without a value, rule " + r);
                }
            }
        }
    }

    public static void main(String[] a) throws IOException {
        semantics();
        errors();
        nesting();
        zones();
        markets();
        rounding();
        counting();
        workload();
        sharing();
        longRules();
        fuzz(a.length > 0 ? Long.parseLong(a[0]) : 7);
        long seed = a.length > 0 ? Long.parseLong(a[0]) : 7;
        check(24 <= BatchCompiler.LINEAR_UP_TO && 150 > BatchCompiler.LINEAR_UP_TO, "batches for both ways of searching");
        batches(seed, 150, 24);
        batches(seed, 24, 150);
        safety();
        failing();
        damaged();
        mixed();
        System.out.println(checks + " checks passed");
    }
}
