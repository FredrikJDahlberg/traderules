package org.limitless.traderules;

/** Market and position values for one instrument. Prices are in 1/10,000 of the currency unit. */
public final class Values {
    public static final long MISSING = Long.MIN_VALUE;
    public static final String[] FIELDS = {"last", "bid", "ask", "spread", "position", "vwap", "volume", "openOrders"};

    public int instrument;
    public long last = MISSING, bid = MISSING, ask = MISSING, spread = MISSING;
    public long position = MISSING, vwap = MISSING, volume = MISSING, openOrders = MISSING;

    public long get(int field) {
        return switch (field) {
            case 0 -> last;
            case 1 -> bid;
            case 2 -> ask;
            case 3 -> spread;
            case 4 -> position;
            case 5 -> vwap;
            case 6 -> volume;
            case 7 -> openOrders;
            default -> throw new IllegalArgumentException("field " + field);
        };
    }

    public void set(int field, long v) {
        switch (field) {
            case 0 -> last = v;
            case 1 -> bid = v;
            case 2 -> ask = v;
            case 3 -> spread = v;
            case 4 -> position = v;
            case 5 -> vwap = v;
            case 6 -> volume = v;
            case 7 -> openOrders = v;
            default -> throw new IllegalArgumentException("field " + field);
        }
    }
}
