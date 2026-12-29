package org.limitless.traderules;

/** Rules of one instrument that differ only in their numbers, evaluated together. Subclasses are generated. */
public abstract class Batch {
    /**
     * Sets the bit of each rule whose condition is certainly true, and its limit price or {@link Values#MISSING}.
     * Both arrays are indexed by the rule's position in the instrument's list. Returns whether any bit was set.
     */
    public abstract boolean evaluate(Values t, long tickSize, long[] bits, long[] limits);
}
