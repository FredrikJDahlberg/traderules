package org.limitless.traderules;

import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.Blackhole;
import org.limitless.traderules.Workload.*;

/** One update evaluated by 100 rules on one instrument, for each rule size and data set. */
@State(Scope.Thread)
@BenchmarkMode(Mode.SampleTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 2, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 2, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Fork(2)
public class Conditions {
    @Param public Version version;
    /** A small rule has one comparison, so it cannot evaluate all of them and still not fire on the last. */
    @Param({"SMALL FIRST_FAILS", "SMALL FIRES", "MEDIUM FIRST_FAILS", "MEDIUM ALL_EVALUATED", "MEDIUM FIRES",
            "LARGE FIRST_FAILS", "LARGE ALL_EVALUATED", "LARGE FIRES"})
    public String rule;
    private Data data;
    private BenchState state;

    @Setup public void setup(Blackhole b) {
        String[] r = rule.split(" ");
        data = Data.valueOf(r[1]);
        state = new BenchState(version, Size.valueOf(r[0]), data, 100, 1, b);
    }
    @Setup(Level.Invocation) public void prepare() { state.prepare(1); }
    @TearDown public void verify() { state.verify(data); }
    @Benchmark public void update100Rules() { state.update(); }
}
