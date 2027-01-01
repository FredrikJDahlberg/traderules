package org.limitless.traderules;

import org.limitless.traderules.Rule.*;

/**
 * What rules can read, in the order of the fields of {@link Values}. The same as in the C++ version's measure.h. To add a
 * measure, add it to both, with a field in Values, a word in the grammar, and its calculation in the rule service.
 */
enum Measure {
    LAST(true, Input.TRADES),
    BID(true, Input.ORDERS),
    ASK(true, Input.ORDERS),
    SPREAD(true, Input.ORDERS),
    POSITION(false, Input.OWN_TRADES),
    VWAP(true, Input.TRADES),
    VOLUME(false, Input.TRADES),
    OPEN_ORDERS(false, Input.OWN_ORDERS);

    /** What a measure is calculated from. The rule service ignores what no rule needs. */
    enum Input { TRADES, ORDERS, OWN_TRADES, OWN_ORDERS }

    /** A price, or else a number of shares. */
    final boolean price;
    final Input input;

    Measure(boolean price, Input input) {
        this.price = price;
        this.input = input;
    }

    int bit() { return 1 << ordinal(); }

    static int bits(Input input) {
        int bits = 0;
        for (Measure m : values()) if (m.input == input) bits |= m.bit();
        return bits;
    }

    /** The measures that a rule reads, a bit for each. */
    static int usedBy(Rule r) { return usedBy(r.when()) | usedBy(r.limit()); }

    private static int usedBy(Operand o) { return o.field() == Rule.CONSTANT ? 0 : 1 << o.field(); }

    private static int usedBy(Cond c) {
        return switch (c) {
            case Not n -> usedBy(n.part());
            case Or o -> usedBy(o.parts());
            case And a -> usedBy(a.parts());
            case Cmp k -> usedBy(k.left()) | usedBy(k.right());
        };
    }

    private static int usedBy(Cond[] parts) {
        int bits = 0;
        for (Cond c : parts) bits |= usedBy(c);
        return bits;
    }
}
