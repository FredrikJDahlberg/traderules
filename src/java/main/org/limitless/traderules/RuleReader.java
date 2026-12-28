package org.limitless.traderules;

import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.antlr.v4.runtime.*;
import org.limitless.traderules.Rule.*;

/** Parses rule text, checks its units and resolves instrument names. */
public final class RuleReader {
    public static final class RuleException extends RuntimeException {
        RuleException(String m) { super(m); }
    }

    private enum Unit { PRICE, SHARES }
    private record Typed(Operand operand, Unit unit) { }
    private static final long PRICE_UNITS = 10_000;
    /** Reading text and evaluating it both go deeper for each "not" and bracket, and must not run out of stack. */
    static final int MAX_NESTING = 10;

    private final Map<String, Integer> instruments;
    private final String currency;

    /** Instruments are named with their market, as in ERICB@XSTO. All of this test trade in one currency. */
    public RuleReader(Map<String, Integer> instruments, String currency) {
        this.instruments = instruments;
        this.currency = currency;
    }

    public List<Rule> read(String text) {
        var fail = new BaseErrorListener() {
            @Override public void syntaxError(Recognizer<?, ?> r, Object s, int line, int col, String m, RecognitionException e) {
                throw new RuleException("line " + line + ":" + col + " " + m);
            }
        };
        var lexer = new TradeRulesPerfLexer(CharStreams.fromString(text));
        lexer.removeErrorListeners();
        lexer.addErrorListener(fail);
        var tokens = new CommonTokenStream(lexer);
        checkNesting(tokens);
        var parser = new TradeRulesPerfParser(tokens);
        parser.removeErrorListeners();
        parser.addErrorListener(fail);
        var rules = new ArrayList<Rule>();
        for (var r : parser.ruleFile().tradeRule()) rules.add(rule(r));
        return rules;
    }

    /** Before parsing, as the parser itself would run out of stack. */
    private static void checkNesting(CommonTokenStream tokens) {
        tokens.fill();
        var open = new ArrayList<Integer>();  // for each bracket, itself and the "not"s before it
        int depth = 0, nots = 0;
        for (Token t : tokens.getTokens()) {
            String text = t.getText();
            if (text.equals("not")) {
                nots++;
            } else {
                if (text.equals("(")) {
                    open.add(nots + 1);
                    depth += nots + 1;
                } else if (text.equals(")") && !open.isEmpty()) {
                    depth -= open.removeLast();
                }
                nots = 0;
            }
            if (depth + nots > MAX_NESTING) throw error(t, "more than " + MAX_NESTING + " brackets and \"not\"s inside each other");
        }
    }

    private Rule rule(TradeRulesPerfParser.TradeRuleContext c) {
        String market = c.name(0).getText(), zone = Markets.ZONES.get(market);
        if (zone == null) throw error(c.name(0).start, "unknown market " + market);
        int[] ids = c.name().stream().skip(1).mapToInt(i -> {
            Integer id = instruments.get(i.getText() + "@" + market);
            if (id == null) throw error(i.start, "unknown instrument " + i.getText() + " on " + market);
            return id;
        }).toArray();
        if (java.util.Arrays.stream(ids).distinct().count() != ids.length) throw error(c.start, "instrument named twice");
        LocalTime from = time(c.TIME(0).getSymbol()), to = time(c.TIME(1).getSymbol());
        if (!from.isBefore(to)) throw error(c.TIME(1).getSymbol(), "the window must end after it starts");
        int daily = Math.toIntExact(integer(c.INT(0).getSymbol()));
        long minutes = c.INT().size() > 1 ? integer(c.INT(1).getSymbol()) : 0;
        if (daily < 1) throw error(c.INT(0).getSymbol(), "daily must be at least 1");
        if (daily > 1 && minutes < 1) throw error(c.INT(0).getSymbol(), "a daily count above 1 needs a spacing");
        if (minutes > 24 * 60) throw error(c.INT(1).getSymbol(), "the spacing cannot exceed a day");
        var a = c.action();
        long quantity = integer(a.INT().getSymbol());
        if (quantity < 1) throw error(a.INT().getSymbol(), "quantity must be at least 1 share");
        Typed limit = level(a.level());
        if (limit.unit != Unit.PRICE) throw error(a.level().start, "the limit must be a price");
        String name = c.STRING().getText();
        return new Rule(name.substring(1, name.length() - 1), ids, from, to, ZoneId.of(zone), condition(c.condition()),
                a.start.getText().equals("buy"), quantity, limit.operand, daily, minutes * 60_000_000_000L);
    }

    private Cond condition(TradeRulesPerfParser.ConditionContext c) {
        var parts = c.conjunction().stream().map(this::conjunction).toArray(Cond[]::new);
        return parts.length == 1 ? parts[0] : new Or(parts);
    }

    private Cond conjunction(TradeRulesPerfParser.ConjunctionContext c) {
        var parts = c.term().stream().map(this::term).toArray(Cond[]::new);
        return parts.length == 1 ? parts[0] : new And(parts);
    }

    private Cond term(TradeRulesPerfParser.TermContext c) {
        if (c.term() != null) return new Not(term(c.term()));
        if (c.condition() != null) return condition(c.condition());
        var cmp = c.comparison();
        Typed l = operand(cmp.operand(0)), r = operand(cmp.operand(1));
        if (l.unit != r.unit) throw error(cmp.start, "cannot compare a price with a number of shares");
        Op op = switch (cmp.getChild(1).getText()) {
            case "<" -> Op.LT;
            case "<=" -> Op.LE;
            case ">" -> Op.GT;
            case ">=" -> Op.GE;
            default -> Op.EQ;
        };
        return new Cmp(op, l.operand, r.operand);
    }

    private Typed operand(TradeRulesPerfParser.OperandContext c) {
        if (c.level() != null) return level(c.level());
        boolean price = c.CURRENCY() != null;
        if (price && !c.CURRENCY().getText().equals(currency)) throw error(c.start, "the instrument trades in " + currency);
        long units = whole(c.number(), price ? PRICE_UNITS : 1);
        if (units > Long.MAX_VALUE / (2 * Rule.SCALE)) throw error(c.start, "number too large");
        return new Typed(new Operand(Rule.CONSTANT, units * Rule.SCALE), price ? Unit.PRICE : Unit.SHARES);
    }

    private Typed level(TradeRulesPerfParser.LevelContext c) {
        String f = c.field().stop.getText();
        int field = f.equals("price") ? 0 : List.of(Tick.FIELDS).indexOf(f);
        Unit unit = f.equals("position") || f.equals("volume") ? Unit.SHARES : Unit.PRICE;
        long factor = Rule.SCALE;
        if (c.number() != null) {
            long offset = whole(c.number(), c.getChild(1).getText().equals("%") ? 10_000 : 100);
            if (offset > Rule.SCALE) throw error(c.start, "an offset cannot exceed 100 %");
            factor += c.getChild(2).getText().equals("above") ? offset : -offset;
        }
        return new Typed(new Operand(field, factor), unit);
    }

    private static long whole(TradeRulesPerfParser.NumberContext c, long units) {
        try {
            return new BigDecimal(c.getText()).multiply(BigDecimal.valueOf(units)).longValueExact();
        } catch (ArithmeticException e) {
            throw error(c.start, c.getText() + " is too large or has too many decimals");
        }
    }

    private static long integer(Token t) {
        try {
            return Integer.parseInt(t.getText());
        } catch (NumberFormatException e) {
            throw error(t, t.getText() + " is too large");
        }
    }

    private static LocalTime time(Token t) {
        try {
            return LocalTime.parse(t.getText());
        } catch (DateTimeException e) {
            throw error(t, t.getText() + " is not a time of day");
        }
    }

    private static RuleException error(Token t, String m) {
        return new RuleException("line " + t.getLine() + ":" + t.getCharPositionInLine() + " " + m);
    }
}
