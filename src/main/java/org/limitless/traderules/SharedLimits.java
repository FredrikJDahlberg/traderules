package org.limitless.traderules;

import java.util.Arrays;

/**
 * Limits on the orders of all rules together: how many in any one second, and their value in a day, separately for each
 * currency. Every order sent counts, buys and sells alike, also if it is later cancelled or rejected. The same as the C++
 * version's SharedLimits. Allocates nothing per order.
 */
final class SharedLimits {
    private static final long SECOND = 1_000_000_000, PRICE_UNITS = 10_000;

    private final long maxValue;
    private final long[] left;   // of the day's value, by currency, in 1/10,000
    private final long[] times;  // of the latest orders, as many as may be sent in a second
    private int oldest;          // the place in times of the earliest

    /** @param maxDailyValue in whole units of each currency */
    SharedLimits(int maxPerSecond, long maxDailyValue, int currencies) {
        if (maxPerSecond < 1 || maxPerSecond > 1_000_000 || maxDailyValue < 1 || maxDailyValue > Long.MAX_VALUE / PRICE_UNITS)
            throw new IllegalArgumentException("shared limits");
        maxValue = maxDailyValue * PRICE_UNITS;
        left = new long[currencies];
        times = new long[maxPerSecond];
        startDay();
    }

    void startDay() {
        Arrays.fill(left, maxValue);
        Arrays.fill(times, Long.MIN_VALUE);
        oldest = 0;
    }

    boolean allowsTime(long time) { return time - SECOND >= times[oldest]; }

    /** Divides, as the product could overflow. */
    boolean allowsValue(int currency, long quantity, long price) { return price > 0 && quantity <= left[currency] / price; }

    /** Counts an order. One from before a restart may be over the limits, and then nothing is left. */
    void sent(int currency, long quantity, long price, long time) {
        left[currency] = allowsValue(currency, quantity, price) ? left[currency] - quantity * price : 0;
        times[oldest] = time;
        oldest = oldest + 1 == times.length ? 0 : oldest + 1;
    }
}
