package org.limitless.traderules;

import java.time.LocalDate;

/** Runs rules on ticks: {@link Engine} one rule at a time, {@link BatchEngine} all rules of an instrument together. */
public interface RuleRunner {
    /** Sets the day's windows and clears the counts. Called before the open, not per tick. */
    void startDay(LocalDate day);

    void onTick(long time, Tick t);
}
