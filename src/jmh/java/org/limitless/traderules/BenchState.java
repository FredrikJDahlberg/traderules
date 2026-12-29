package org.limitless.traderules;

import java.time.LocalDate;
import java.time.ZoneId;
import org.openjdk.jmh.infra.Blackhole;
import org.limitless.traderules.Workload.*;

/** An engine, its updates and a clock that stays inside the trading window. */
final class BenchState {
    private static final ZoneId ZONE = ZoneId.of("Europe/Stockholm");
    private static final long MINUTE = 60_000_000_000L;

    private final RuleRunner engine;
    private final Values[] updates;
    private final long step;
    private LocalDate day = LocalDate.of(2026, 1, 1);
    private long time, end;
    private int next;
    private long orders;

    BenchState(Version version, Size size, Data data, int rules, int instruments, Blackhole blackhole) {
        // Rules may act once a minute, so with updates a minute apart every rule fires on every update.
        this(version, size, Workload.rules(size, rules, instruments), Workload.updates(data, 4096, instruments), instruments,
                data == Data.FIRES ? MINUTE * instruments : 1_000, blackhole, new Values[0], null);
    }

    /** The mixed rules, with ten updates a second. */
    static BenchState mixed(Version version, int rules, int instruments, boolean reversed, boolean safe, Blackhole blackhole) {
        return new BenchState(version, null, Workload.reader(instruments).read(Workload.mixedTexts(rules, instruments, reversed)),
                Workload.mixedUpdates(4096, instruments), instruments, 100_000_000, blackhole, Workload.mixedSample(instruments), safe ? new Safety() : null);
    }

    private BenchState(Version version, Size size, java.util.List<Rule> rules, Values[] updates, int instruments, long step, Blackhole blackhole, Values[] sample, Safety safety) {
        this.updates = updates;
        this.step = step;
        engine = Workload.runner(version, size, rules, instruments, (r, i, b, q, l) -> {
            orders++;
            blackhole.consume(r);
            blackhole.consume(l);
        }, sample, safety);
    }

    /** Starts a new day if the coming updates would pass the window's end. Not part of the measured time. */
    void prepare(int count) {
        if (time + count * step <= end) return;
        day = day.plusDays(1);
        engine.startDay(day);
        time = Engine.nanos(day.atTime(9, 0).atZone(ZONE));
        end = Engine.nanos(day.atTime(17, 25).atZone(ZONE));
    }

    void update() {
        engine.onUpdate(time, updates[next]);
        time += step;
        next = next + 1 & updates.length - 1;
    }

    /** A benchmark whose rules do not fire as intended measures the wrong thing. */
    void verify(Data data) {
        if (orders > 0 != (data == Data.FIRES)) throw new IllegalStateException(data + " sent " + orders + " orders");
    }
}
