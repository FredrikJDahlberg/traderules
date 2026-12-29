package org.limitless.traderules;

import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.Blackhole;
import org.limitless.traderules.Workload.*;

/**
 * One rule on one instrument. An update takes less time than one step of the clock (about 42 ns on Apple silicon),
 * so each sample is 256 updates divided by 256, which hides single slow updates.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.SampleTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 2, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 2, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Fork(2)
public class OneRule {
    private static final int BATCH = 256;
    @Param public Version version;
    private BenchState state;

    @Setup public void setup(Blackhole b) { state = new BenchState(version, Size.MEDIUM, Data.ALL_EVALUATED, 1, 1, b); }
    @Setup(Level.Invocation) public void prepare() { state.prepare(BATCH); }
    @TearDown public void verify() { state.verify(Data.ALL_EVALUATED); }
    @Benchmark @OperationsPerInvocation(BATCH) public void update() {
        for (int i = 0; i < BATCH; i++) state.update();
    }
}
