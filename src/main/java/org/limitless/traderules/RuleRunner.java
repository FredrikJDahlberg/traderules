package org.limitless.traderules;

import java.time.LocalDate;

/** Runs rules on updates: {@link Engine} one rule at a time, {@link BatchEngine} all rules of an instrument together. */
public interface RuleRunner {
    /** Sets the day's windows and clears the counts. Called before the open, not per update. */
    void startDay(LocalDate day);

    void onUpdate(long time, Values t);

    /** Counts an order that the rule sent earlier in the day, before a restart. */
    void sent(int rule, int instrument, long time);
}
