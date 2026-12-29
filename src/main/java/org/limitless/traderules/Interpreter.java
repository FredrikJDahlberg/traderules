package org.limitless.traderules;

import org.limitless.traderules.Rule.*;

/** Walks the syntax tree with three-valued logic, as the document defines it. The reference version. */
public final class Interpreter implements Evaluator {
    private static final int FALSE = 0, UNKNOWN = 1, TRUE = 2;
    private final Cond when;
    private final Operand limit;
    private final boolean buy;

    public Interpreter(Rule r) {
        when = r.when();
        limit = r.limit();
        buy = r.buy();
    }

    @Override public boolean test(Values t) { return eval(when, t) == TRUE; }

    @Override public long limit(Values t, long tickSize) {
        long v = value(limit, t);
        return v == Values.MISSING ? v : Evaluator.round(v, tickSize, buy);
    }

    private static int eval(Cond c, Values t) {
        return switch (c) {
            case Or or -> {
                int r = FALSE;
                for (Cond p : or.parts()) {
                    r = Math.max(r, eval(p, t));
                    if (r == TRUE) break;
                }
                yield r;
            }
            case And and -> {
                int r = TRUE;
                for (Cond p : and.parts()) {
                    r = Math.min(r, eval(p, t));
                    if (r == FALSE) break;
                }
                yield r;
            }
            case Not not -> TRUE - eval(not.part(), t);
            case Cmp cmp -> {
                long l = value(cmp.left(), t), r = value(cmp.right(), t);
                if (l == Values.MISSING || r == Values.MISSING) yield UNKNOWN;
                yield switch (cmp.op()) {
                    case LT -> l < r;
                    case LE -> l <= r;
                    case GT -> l > r;
                    case GE -> l >= r;
                    case EQ -> l == r;
                } ? TRUE : FALSE;
            }
        };
    }

    private static long value(Operand o, Values t) {
        if (o.field() == Rule.CONSTANT) return o.value();
        long v = t.get(o.field());
        return v == Values.MISSING ? v : v * o.value();
    }
}
