package org.limitless.traderules;

/** The tick sizes of one instrument, by price. */
final class TickSizes {
    private final long[] from, size;

    /**
     * @param from the prices from which the tick sizes apply, rising from 0. Each must be on both its own tick size and the
     *     one before, so that rounding within one never gives a price that is wrong in the next.
     */
    TickSizes(long[] from, long[] size) {
        if (from.length == 0 || from.length != size.length || from[0] != 0) throw new IllegalArgumentException("tick sizes must start at price 0");
        for (int i = 0; i < from.length; i++) {
            boolean good = size[i] > 0 && size[i] <= Safety.MAX_VALUE && from[i] <= Safety.MAX_VALUE;
            if (good && i > 0) good = from[i] > from[i - 1] && from[i] % size[i] == 0 && from[i] % size[i - 1] == 0;
            if (!good) throw new IllegalArgumentException("tick size " + size[i] + " from price " + from[i]);
        }
        this.from = from;
        this.size = size;
    }

    /** Rounds a price down for a buy, up for a sell. */
    long round(long price, boolean buy) {
        int i = from.length - 1;
        while (i > 0 && price < from[i]) i--;
        long down = Math.floorDiv(price, size[i]) * size[i];
        return buy || down == price ? down : down + size[i];
    }
}
