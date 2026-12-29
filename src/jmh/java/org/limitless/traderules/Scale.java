package org.limitless.traderules;

import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.Blackhole;
import org.limitless.traderules.Workload.*;

/** Medium rules with every comparison evaluated, for different numbers of rules and instruments. */
@State(Scope.Thread)
@BenchmarkMode(Mode.SampleTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 2, time = 1)
@Fork(2)
public class Scale {
    @Param public Version version;
    @Param({"10000x1", "10000x100"}) public String rulesByInstruments;
    private BenchState state;

    @Setup public void setup(Blackhole b) {
        String[] n = rulesByInstruments.split("x");
        state = new BenchState(version, Size.MEDIUM, Data.ALL_EVALUATED, Integer.parseInt(n[0]), Integer.parseInt(n[1]), b);
    }
    @Setup(Level.Invocation) public void prepare() { state.prepare(1); }
    @TearDown public void verify() { state.verify(Data.ALL_EVALUATED); }
    @Benchmark public void update() { state.update(); }
}
