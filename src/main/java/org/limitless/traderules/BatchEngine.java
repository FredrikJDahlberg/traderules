package org.limitless.traderules;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import org.limitless.traderules.Engine.Active;

/**
 * Evaluates all rules of an instrument together, and checks windows, daily counts and spacing only for the rules whose
 * condition is true. Sends the same orders in the same order as {@link Engine}. Allocates nothing per update.
 */
public final class BatchEngine implements RuleRunner {
    private static final class Instrument {
        Batch[] batches;
        Active[] rules;
        long[] bits, limits;
        long from, to;  // the earliest start and the latest end of its rules' windows
    }

    private final Instrument[] instruments;
    private final long tickSize;
    private final Engine.OrderSink sink;
    private final Safety safety;

    public BatchEngine(List<Rule> rules, int instruments, long tickSize, Engine.OrderSink sink, Values[] sample) {
        this(rules, instruments, tickSize, sink, sample, null, null);
    }

    /** The safety limits are optional, as the benchmarks have none. */
    public BatchEngine(List<Rule> rules, int instruments, long tickSize, Engine.OrderSink sink, Values[] sample, Safety safety) {
        this(rules, instruments, tickSize, sink, sample, safety, null);
    }

    /** @param tickSizes by instrument, for limits that the tick size, which must divide them, does not round enough; or null */
    BatchEngine(List<Rule> rules, int instruments, long tickSize, Engine.OrderSink sink, Values[] sample, Safety safety, TickSizes[] tickSizes) {
        this.safety = safety;
        this.tickSize = tickSize;
        this.sink = sink;
        this.instruments = new Instrument[instruments];
        var lists = Engine.lists(rules, instruments);
        var batches = BatchCompiler.compile(rules, lists, sample);
        for (int i = 0; i < instruments; i++) {
            var in = this.instruments[i] = new Instrument();
            in.batches = batches[i];
            var sizes = tickSizes == null ? null : tickSizes[i];
            in.rules = lists.get(i).stream().map(r -> new Active(r, rules.get(r), null, sizes)).toArray(Active[]::new);
            in.bits = new long[(in.rules.length + 63) / 64];
            in.limits = new long[in.rules.length];
        }
    }

    @Override public void startDay(LocalDate day) {
        for (var in : instruments) {
            in.from = Long.MAX_VALUE;
            in.to = Long.MIN_VALUE;
            for (Active a : in.rules) {
                a.startDay(day);
                in.from = Math.min(in.from, a.from);
                in.to = Math.max(in.to, a.to);
            }
        }
    }

    @Override public void sent(int rule, int instrument, long time) { Engine.sent(instruments[instrument].rules, rule, time); }

    @Override public void onUpdate(long time, Values t) {
        if (safety != null) {
            if (safety.stopped()) return;
            t = safety.clean(t);
        }
        var in = instruments[t.instrument];
        if (time < in.from || time >= in.to) return;
        try {
            evaluate(in, time, t);
        } catch (Throwable e) {
            // What is left of this update's matches must not be sent on a later one.
            Arrays.fill(in.bits, 0);
            throw e;
        }
    }

    private void evaluate(Instrument in, long time, Values t) {
        boolean any = false;
        for (Batch b : in.batches) any |= b.evaluate(t, tickSize, in.bits, in.limits);
        if (!any) return;
        for (int w = 0; w < in.bits.length; w++) {
            long bits = in.bits[w];
            if (bits == 0) continue;
            in.bits[w] = 0;
            for (; bits != 0; bits &= bits - 1) {
                int i = w * 64 + Long.numberOfTrailingZeros(bits);
                Active a = in.rules[i];
                if (a.sent >= a.daily || time < a.from || time >= a.to || time < a.earliest) continue;
                long limit = in.limits[i];
                if (limit == Values.MISSING) continue;
                a.send(time, t, limit, safety, sink);
            }
        }
    }
}
