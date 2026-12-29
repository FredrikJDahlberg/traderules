package org.limitless.traderules;

/** The part of a rule that differs between the interpreted, compiled and handwritten versions. */
public interface Evaluator {
    /** True only if the condition is certainly true; an unknown condition is not. */
    boolean test(Values t);

    /** The order's limit price, or {@link Values#MISSING}. */
    long limit(Values t, long tickSize);

    /** Rounds a price scaled by {@link Rule#SCALE} to the tick size: down for a buy, up for a sell. */
    static long round(long scaled, long tickSize, boolean buy) {
        long unit = Rule.SCALE * tickSize;
        return (buy ? Math.floorDiv(scaled, unit) : Math.ceilDiv(scaled, unit)) * tickSize;
    }
}
