package org.limitless.traderules;

import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;

/** Runs the rules of each instrument on its updates. Single-threaded, and allocates nothing per update. */
public final class Engine implements RuleRunner {
    public interface OrderSink {
        void order(int rule, int instrument, boolean buy, long quantity, long limit);

        /** Whether an order may be sent, for limits that the rules share. If not, it does not count as sent. */
        default boolean allows(int instrument, long quantity, long limit, long time) { return true; }
    }

    static final class Active {
        final int id;
        final Rule rule;
        final Evaluator evaluator;
        final boolean buy;
        final long quantity, spacing;
        final int daily;
        final TickSizes tickSizes;  // or null if the limits are already rounded
        long from, to, earliest;
        int sent;

        Active(int id, Rule rule, Evaluator evaluator, TickSizes tickSizes) {
            this.tickSizes = tickSizes;
            this.id = id;
            this.rule = rule;
            this.evaluator = evaluator;
            buy = rule.buy();
            quantity = rule.quantity();
            spacing = rule.spacingNanos();
            daily = rule.daily();
        }

        void startDay(LocalDate day) {
            from = nanos(day.atTime(rule.from()).atZone(rule.zone()));
            to = nanos(day.atTime(rule.to()).atZone(rule.zone()));
            earliest = Long.MIN_VALUE;
            sent = 0;
        }

        void sent(long time) {
            sent++;
            earliest = time + spacing;
        }

        /** A refused order does not count as sent, so the rule may try again on the next update. */
        void send(long time, Values t, long limit, Safety safety, OrderSink sink) {
            if (tickSizes != null) limit = tickSizes.round(limit, buy);
            if (safety != null && !safety.allows(quantity, limit, t)) return;
            if (!sink.allows(t.instrument, quantity, limit, time)) return;
            sent(time);
            sink.order(id, t.instrument, buy, quantity, limit);
        }
    }

    private final Active[][] byInstrument;
    private final long tickSize;
    private final OrderSink sink;
    private final Safety safety;

    public Engine(List<Rule> rules, Evaluator[] evaluators, int instruments, long tickSize, OrderSink sink) {
        this(rules, evaluators, instruments, tickSize, sink, null);
    }

    /** The safety limits are optional, as the benchmarks have none. */
    public Engine(List<Rule> rules, Evaluator[] evaluators, int instruments, long tickSize, OrderSink sink, Safety safety) {
        this.safety = safety;
        this.tickSize = tickSize;
        this.sink = sink;
        byInstrument = lists(rules, instruments).stream()
                .map(l -> l.stream().map(i -> new Active(i, rules.get(i), evaluators[i], null)).toArray(Active[]::new)).toArray(Active[][]::new);
    }

    /** For each instrument, the numbers of its rules. */
    static List<List<Integer>> lists(List<Rule> rules, int instruments) {
        var lists = new ArrayList<List<Integer>>();
        for (int i = 0; i < instruments; i++) lists.add(new ArrayList<>());
        for (int i = 0; i < rules.size(); i++)
            for (int instrument : rules.get(i).instruments()) lists.get(instrument).add(i);
        return lists;
    }

    @Override public void startDay(LocalDate day) {
        for (Active[] rules : byInstrument)
            for (Active a : rules) a.startDay(day);
    }

    @Override public void sent(int rule, int instrument, long time) { sent(byInstrument[instrument], rule, time); }

    static void sent(Active[] rules, int rule, long time) {
        for (Active a : rules) if (a.id == rule) a.sent(time);
    }

    public static long nanos(ZonedDateTime t) { return t.toEpochSecond() * 1_000_000_000L; }

    /** The window includes its start and excludes its end. The time is the update's own. */
    @Override public void onUpdate(long time, Values t) {
        if (safety != null) {
            if (safety.stopped()) return;
            t = safety.clean(t);
        }
        for (Active a : byInstrument[t.instrument]) {
            if (a.sent >= a.daily || time < a.from || time >= a.to || time < a.earliest) continue;
            if (!a.evaluator.test(t)) continue;
            long limit = a.evaluator.limit(t, tickSize);
            if (limit == Values.MISSING) continue;
            a.send(time, t, limit, safety, sink);
        }
    }
}
