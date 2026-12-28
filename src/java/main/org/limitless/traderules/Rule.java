package org.limitless.traderules;

import java.time.LocalTime;
import java.time.ZoneId;

/** A parsed and type-checked rule. */
public record Rule(String name, int[] instruments, LocalTime from, LocalTime to, ZoneId zone,
                   Cond when, boolean buy, long quantity, Operand limit, int daily, long spacingNanos) {
    /** Offsets are whole millionths, so comparisons are exact integer arithmetic. */
    public static final long SCALE = 1_000_000;
    public static final int CONSTANT = -1;

    /** A field times a factor in millionths, or a constant already multiplied by SCALE. */
    public record Operand(int field, long value) { }

    public enum Op {
        LT("<"), LE("<="), GT(">"), GE(">="), EQ("==");
        public final String java;
        Op(String java) { this.java = java; }
    }

    public sealed interface Cond { }
    public record Or(Cond[] parts) implements Cond { }
    public record And(Cond[] parts) implements Cond { }
    public record Not(Cond part) implements Cond { }
    public record Cmp(Op op, Operand left, Operand right) implements Cond { }
}
