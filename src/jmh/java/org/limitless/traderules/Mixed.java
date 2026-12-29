package org.limitless.traderules;

import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.Blackhole;
import org.limitless.traderules.Workload.*;

/** Rules of eight shapes whose numbers nearly all differ, on prices that wander, so that a few rules match. */
@State(Scope.Thread)
@BenchmarkMode(Mode.SampleTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 2, time = 1)
@Fork(2)
public class Mixed {
    @Param({"INTERPRETED", "COMPILED_SHARED", "HANDWRITTEN", "BATCHED", "BATCHED_SAMPLED"}) public Version version;
    @Param({"100x1", "10000x1", "10000x100"}) public String rulesByInstruments;
    /** Whether the conditions of each rule are written in the opposite order, with the most selective ones mostly last. The handwritten rules stay the same. */
    @Param({"false", "true"}) public boolean reversed;
    /** Whether the engine also checks its safety limits. */
    @Param("false") public boolean safe;
    private BenchState state;

    @Setup public void setup(Blackhole b) {
        String[] n = rulesByInstruments.split("x");
        state = BenchState.mixed(version, Integer.parseInt(n[0]), Integer.parseInt(n[1]), reversed, safe, b);
    }
    @Setup(Level.Invocation) public void prepare() { state.prepare(1); }
    @TearDown public void verify() { state.verify(Data.FIRES); }
    @Benchmark public void update() { state.update(); }
}
