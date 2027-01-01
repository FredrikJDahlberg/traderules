package org.limitless.traderules;

/**
 * What the engine checks whatever the rules say. A rule that is wrong but valid is stopped only here. The same as the
 * C++ version's Safety. Allocates nothing per update.
 */
public final class Safety {
    /**
     * Rules multiply a value by at most 2 * SCALE, so nothing overflows up to here. The reader has the same limit for the
     * numbers in rules.
     */
    public static final long MAX_VALUE = Long.MAX_VALUE / (2 * Rule.SCALE);

    private final long maxQuantity, maxAway;
    private volatile boolean stopped;
    private final Values cleaned = new Values();
    private long badValues, badQuantities, badPrices;

    /** At most 10,000 shares, and at most 5 % away from the last price. */
    public Safety() { this(10_000, 50_000); }

    /**
     * @param maxQuantity the largest quantity of one order, in shares
     * @param maxAway how far a limit price may be from the last price, in millionths of the last price, up to 200 %
     */
    public Safety(long maxQuantity, long maxAway) {
        if (maxQuantity < 1 || maxAway < 0 || maxAway > 2 * Rule.SCALE) throw new IllegalArgumentException("safety limits");
        this.maxQuantity = maxQuantity;
        this.maxAway = maxAway;
    }

    /** The stop button. Any thread may press it. It stays pressed until it is released, also over a new day. */
    public void stop() { stopped = true; }
    public void release() { stopped = false; }
    public boolean stopped() { return stopped; }

    // What has been refused, for the engine's own thread.
    public long badValues() { return badValues; }
    public long badQuantities() { return badQuantities; }
    public long badPrices() { return badPrices; }

    private static boolean real(long v) { return v >= -MAX_VALUE && v <= MAX_VALUE; }

    /**
     * The values, with those that cannot be real taken as missing, so that no rule acts on them. The result is the same
     * object, or one that is valid until the next call.
     */
    Values clean(Values t) {
        if (real(t.last) && real(t.bid) && real(t.ask) && real(t.spread) && real(t.position) && real(t.vwap) && real(t.volume)
                && real(t.openOrders)) return t;
        badValues += copy(t, cleaned);
        return cleaned;
    }

    /** A new update without the values that cannot be real. */
    static Values cleanCopy(Values t) {
        var result = new Values();
        copy(t, result);
        return result;
    }

    /** Returns how many values were not real. */
    private static int copy(Values from, Values to) {
        int bad = 0;
        to.instrument = from.instrument;
        for (int f = 0; f < Values.FIELDS.length; f++) {
            long v = from.get(f);
            if (!real(v) && v != Values.MISSING) bad++;
            to.set(f, real(v) ? v : Values.MISSING);
        }
        return bad;
    }

    /** Whether an order may be sent. Without a last price, there is nothing to compare the limit with, so it is refused. */
    boolean allows(long quantity, long limit, Values t) {
        if (stopped) return false;
        if (quantity > maxQuantity) {
            badQuantities++;
            return false;
        }
        // The last price has passed clean, so the product cannot overflow.
        boolean near = t.last > 0 && limit > 0 && Math.abs(limit - t.last) <= t.last * maxAway / Rule.SCALE;
        if (!near) badPrices++;
        return near;
    }
}
