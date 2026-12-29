package org.limitless.traderules;

/** The benchmark rules as a developer would write them, with their numbers as parameters. */
public final class Handwritten {
    private Handwritten() { }

    private static final long M = Values.MISSING, SCALE = Rule.SCALE;

    private abstract static class BuyAtLast implements Evaluator {
        @Override public final long limit(Values t, long tickSize) {
            return t.last == M ? M : Evaluator.round(t.last * SCALE, tickSize, true);
        }
    }

    public static final class Small extends BuyAtLast {
        private final long factor;
        public Small(long factor) { this.factor = factor; }
        @Override public boolean test(Values t) {
            return t.last != M && t.vwap != M && t.last * SCALE < t.vwap * factor;
        }
    }

    private static boolean rest(Values t) {
        return t.spread != M && t.spread <= 1_000 && t.position != M && t.position < 5_000
                && t.volume != M && t.volume > 100_000;
    }

    public static final class Medium extends BuyAtLast {
        private final long factor;
        public Medium(long factor) { this.factor = factor; }
        @Override public boolean test(Values t) {
            return t.last != M && t.vwap != M && t.last * SCALE < t.vwap * factor && rest(t);
        }
    }

    /** Like the other versions, repeats the shared conditions for each offset. */
    public static final class Large extends BuyAtLast {
        private final long a, b, c, d;
        public Large(long a, long b, long c, long d) {
            this.a = a;
            this.b = b;
            this.c = c;
            this.d = d;
        }
        @Override public boolean test(Values t) {
            if (t.last == M || t.vwap == M) return false;
            long last = t.last * SCALE;
            return last < t.vwap * a && rest(t) || last < t.vwap * b && rest(t)
                    || last < t.vwap * c && rest(t) || last < t.vwap * d && rest(t);
        }
    }

    /** The rules of the benchmark Mixed. The numbers are copied to fields, so that a rule reads only its own object. */
    static Evaluator mixed(Workload.Numbers n) {
        return switch (n.shape()) {
            case 0 -> new Mixed0(n);
            case 1 -> new Mixed1(n);
            case 2 -> new Mixed2(n);
            case 3 -> new Mixed3(n);
            case 4 -> new Mixed4(n);
            case 5 -> new Mixed5(n);
            case 6 -> new Mixed6(n);
            default -> new Mixed7(n);
        };
    }

    private abstract static class Buy implements Evaluator {
        @Override public final long limit(Values t, long tickSize) {
            return t.ask == M ? M : Evaluator.round(t.ask * SCALE, tickSize, true);
        }
    }

    private abstract static class Sell implements Evaluator {
        @Override public final long limit(Values t, long tickSize) {
            return t.bid == M ? M : Evaluator.round(t.bid * SCALE, tickSize, false);
        }
    }

    private static final class Mixed0 extends Buy {
        private final long below, spread, position;
        Mixed0(Workload.Numbers n) {
            below = n.below();
            spread = n.spread();
            position = n.position();
        }
        @Override public boolean test(Values t) {
            return t.last != M && t.vwap != M && t.last * SCALE < t.vwap * below && t.spread != M && t.spread <= spread
                    && t.position != M && t.position < position;
        }
    }

    private static final class Mixed1 extends Sell {
        private final long above, position;
        Mixed1(Workload.Numbers n) {
            above = n.above();
            position = n.position();
        }
        @Override public boolean test(Values t) {
            return t.last != M && t.vwap != M && t.last * SCALE > t.vwap * above && t.position != M && t.position > position;
        }
    }

    private static final class Mixed2 extends Sell {
        private final long price, volume;
        Mixed2(Workload.Numbers n) {
            price = n.price();
            volume = n.volume();
        }
        @Override public boolean test(Values t) {
            return t.bid != M && t.bid >= price && t.volume != M && t.volume > volume && t.spread != M && t.spread <= 500;
        }
    }

    private static final class Mixed3 extends Buy {
        private final long position, price, below;
        Mixed3(Workload.Numbers n) {
            position = n.position();
            price = n.price();
            below = n.below();
        }
        @Override public boolean test(Values t) {
            return t.position != M && t.position < position && (t.ask != M && t.ask <= price
                    || t.last != M && t.vwap != M && t.last * SCALE < t.vwap * below);
        }
    }

    private static final class Mixed4 extends Buy {
        private final long spread, volume;
        Mixed4(Workload.Numbers n) {
            spread = n.spread();
            volume = n.volume();
        }
        @Override public boolean test(Values t) {
            return t.spread != M && t.spread >= spread && t.last != M && t.vwap != M && t.last < t.vwap
                    && t.volume != M && t.volume > volume;
        }
    }

    private static final class Mixed5 extends Buy {
        private final long below, position;
        Mixed5(Workload.Numbers n) {
            below = n.below();
            position = n.position();
        }
        @Override public boolean test(Values t) {
            return t.last != M && t.vwap != M && t.last * SCALE <= t.vwap * below && t.position != M && t.position < position;
        }
    }

    private static final class Mixed6 extends Buy {
        private final long below, above, spread;
        Mixed6(Workload.Numbers n) {
            below = n.below();
            above = n.above();
            spread = n.spread();
        }
        @Override public boolean test(Values t) {
            if (t.last == M || t.vwap == M) return false;
            long last = t.last * SCALE;
            return (last < t.vwap * below || last > t.vwap * above) && t.spread != M && t.spread <= spread;
        }
    }

    private static final class Mixed7 extends Buy {
        private final long price, volume, position;
        Mixed7(Workload.Numbers n) {
            price = n.price();
            volume = n.volume();
            position = n.position();
        }
        @Override public boolean test(Values t) {
            return t.ask != M && t.ask < price && t.volume != M && t.volume > volume && t.position != M && t.position < position;
        }
    }
}
