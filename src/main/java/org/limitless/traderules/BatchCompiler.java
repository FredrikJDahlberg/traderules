package org.limitless.traderules;

import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.limitless.traderules.Rule.*;

/**
 * Generates one class per kind of batch. A batch is the rules of one instrument with the same shape.
 *
 * The condition is split at its outer "or"s, and each alternative at its outer "and"s. For each alternative:
 * 1. what is the same for all rules of the batch is checked once;
 * 2. the rules are sorted by a number that differs between them in an inequality, which is then true for the rules at
 *    one end only. If there are several such inequalities, it is the one that leaves the fewest rules on sample updates,
 *    or without a sample the first. In a small batch the loop starts at that end and stops at the first rule for which it is
 *    false. In a large one that rule is found by binary search, which saves the comparison for each rule before it;
 * 3. what remains is checked for each of the rules visited.
 */
public final class BatchCompiler {
    private static final int LITERAL = -1;

    /** Measured with the benchmark Mixed: the two are equal somewhere between 125 and 250 rules. */
    static final int LINEAR_UP_TO = 128;

    /** A condition with more comparisons may need methods of its own, which cannot use what is computed before the loop. */
    private static final int INLINE_UP_TO = 50;

    /** A condition with "not" pushed down. Kind is '|', '&' or '?' for a comparison; the slots number the rule's numbers. */
    private record Node(char kind, List<Node> parts, String op, Operand left, int leftSlot, Operand right, int rightSlot) { }

    /** A rule with its numbers taken out. */
    private static final class Shape {
        final List<Long> numbers = new ArrayList<>();
        final StringBuilder text = new StringBuilder();
        final Node when;
        final int limitSlot;

        Shape(Rule r) {
            when = node(r.when(), false);
            text.append(r.buy() ? "buy" : "sell");
            limitSlot = slot(r.limit());
        }

        private Node node(Cond c, boolean negated) {
            return switch (c) {
                case Not n -> node(n.part(), !negated);
                case Or o -> join(o.parts(), negated ? '&' : '|', negated);
                case And a -> join(a.parts(), negated ? '|' : '&', negated);
                case Cmp k -> {
                    String op = !negated ? k.op().java : switch (k.op()) {
                        case LT -> ">=";
                        case LE -> ">";
                        case GT -> "<=";
                        case GE -> "<";
                        case EQ -> "!=";
                    };
                    int l = slot(k.left());
                    text.append(op);
                    yield new Node('?', List.of(), op, k.left(), l, k.right(), slot(k.right()));
                }
            };
        }

        private Node join(Cond[] parts, char kind, boolean negated) {
            text.append('(').append(kind);
            var nodes = Arrays.stream(parts).map(p -> node(p, negated)).toList();
            text.append(')');
            return new Node(kind, nodes, null, null, LITERAL, null, LITERAL);
        }

        private int slot(Operand o) {
            boolean literal = o.field() != Rule.CONSTANT && o.value() == Rule.SCALE;
            text.append(o.field()).append(literal ? "." : "#");
            if (literal) return LITERAL;
            numbers.add(o.value());
            return numbers.size() - 1;
        }
    }

    private record Column(int alternative, int slot) { }

    private final Rule rule;
    private final Shape shape;
    private final List<Values> sample;
    private final long[][] numbers;  // by rule of the batch, then slot
    private final boolean[] varies;
    private final Map<Long, Integer> shared = new LinkedHashMap<>();
    private final Map<Column, Integer> columns = new LinkedHashMap<>();
    private final List<Integer[]> orders = new ArrayList<>();
    private final Set<String> fields = new TreeSet<>();
    private final StringBuilder hoisted = new StringBuilder();
    private int hoists;
    private final List<String> methods = new ArrayList<>();
    private boolean inMethod;
    private final String code;

    private BatchCompiler(Rule rule, Shape shape, long[][] numbers, List<Values> sample) {
        this.sample = sample;
        this.rule = rule;
        this.shape = shape;
        this.numbers = numbers;
        varies = new boolean[shape.numbers.size()];
        for (int k = 0; k < varies.length; k++)
            for (long[] n : numbers) varies[k] |= n[k] != numbers[0][k];
        code = code();
    }

    /**
     * For each instrument, its batches. The lists hold the numbers of each instrument's rules. The sample may be empty;
     * otherwise it should be typical updates, such as the day before's, and only affects speed.
     */
    public static Batch[][] compile(List<Rule> rules, List<List<Integer>> lists, Values[] sample) {
        var samples = Arrays.stream(sample).map(Safety::cleanCopy).collect(Collectors.groupingBy(t -> t.instrument));
        var shapes = rules.stream().map(Shape::new).toList();
        var kinds = new LinkedHashMap<String, Integer>();
        var made = new ArrayList<List<BatchCompiler>>();
        var positions = new ArrayList<List<List<Integer>>>();
        for (int i = 0; i < lists.size(); i++) {
            var list = lists.get(i);
            var own = samples.getOrDefault(i, List.of());
            var groups = new LinkedHashMap<String, List<Integer>>();
            for (int p = 0; p < list.size(); p++)
                groups.computeIfAbsent(shapes.get(list.get(p)).text.toString(), k -> new ArrayList<>()).add(p);
            positions.add(List.copyOf(groups.values()));
            made.add(groups.values().stream().map(g -> {
                long[][] numbers = g.stream().map(p -> shapes.get(list.get(p)).numbers.stream().mapToLong(Long::longValue).toArray()).toArray(long[][]::new);
                var c = new BatchCompiler(rules.get(list.get(g.get(0))), shapes.get(list.get(g.get(0))), numbers, own);
                kinds.putIfAbsent(c.code, kinds.size());
                return c;
            }).toList());
        }
        var classes = RuleCompiler.load("B", kinds.keySet().stream().toList());
        var result = new Batch[lists.size()][];
        try {
            for (int i = 0; i < result.length; i++) {
                result[i] = new Batch[made.get(i).size()];
                for (int b = 0; b < result[i].length; b++)
                    result[i][b] = made.get(i).get(b).create(classes.get(kinds.get(made.get(i).get(b).code)), positions.get(i).get(b));
            }
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        return result;
    }

    private Batch create(Class<?> type, List<Integer> positions) throws ReflectiveOperationException {
        long[] s = shared.keySet().stream().mapToLong(Long::longValue).toArray();
        long[][] c = columns.keySet().stream().map(k -> Arrays.stream(orders.get(k.alternative)).mapToLong(r -> numbers[r][k.slot]).toArray()).toArray(long[][]::new);
        int[][] p = orders.stream().map(o -> Arrays.stream(o).mapToInt(positions::get).toArray()).toArray(int[][]::new);
        return (Batch) type.getConstructor(int.class, long[].class, long[][].class, int[][].class).newInstance(numbers.length, s, c, p);
    }

    private String code() {
        var blocks = new ArrayList<String>();
        var alternatives = split(shape.when, '|').toList();
        for (int a = 0; a < alternatives.size(); a++) blocks.add(alternative(a, split(alternatives.get(a), '&').toList()));
        var b = new StringBuilder("    private final int n;\n");
        var set = new StringBuilder(" this.n = n;");
        for (int i = 0; i < shared.size(); i++) {
            b.append("    private final long s").append(i).append(";\n");
            set.append(" s").append(i).append(" = s[").append(i).append("];");
        }
        for (int i = 0; i < columns.size(); i++) {
            b.append("    private final long[] c").append(i).append(";\n");
            set.append(" c").append(i).append(" = c[").append(i).append("];");
        }
        for (int i = 0; i < orders.size(); i++) {
            b.append("    private final int[] p").append(i).append(";\n");
            set.append(" p").append(i).append(" = p[").append(i).append("];");
        }
        b.append("    public NAME(int n, long[] s, long[][] c, int[][] p) {").append(set).append(" }\n");
        String loads = fields.stream().map(f -> "      final long " + f + " = t." + f + ";\n").collect(Collectors.joining());
        String parameters = "(Values t, long tickSize, long[] bits, long[] limits) {\n      boolean any = false;\n";
        var groups = RuleCompiler.groups(blocks);
        b.append("    public boolean evaluate").append(parameters);
        if (groups.size() == 1) {
            b.append(loads).append(String.join("", blocks));
        } else {
            for (int g = 0; g < groups.size(); g++) b.append("      any |= g").append(g).append("(t, tickSize, bits, limits);\n");
        }
        b.append("      return any;\n    }\n");
        for (int g = 0; groups.size() > 1 && g < groups.size(); g++)
            b.append("    private boolean g").append(g).append(parameters).append(loads).append(String.join("", groups.get(g))).append("      return any;\n    }\n");
        for (int m = 0; m < methods.size(); m++)
            b.append("    private boolean x").append(m).append("(Values t, int i) {\n").append(loads).append("      return ").append(methods.get(m)).append(";\n    }\n");
        return b.toString();
    }

    private static Stream<Node> split(Node n, char kind) {
        return n.kind == kind ? n.parts.stream().flatMap(p -> split(p, kind)) : Stream.of(n);
    }

    private String alternative(int a, List<Node> parts) {
        hoisted.setLength(0);
        var once = new LinkedHashSet<String>();
        var each = new ArrayList<Node>();
        var shared = parts.stream().filter(p -> !varies(p)).toList();
        boolean many = comparisons(shared) > INLINE_UP_TO;
        if (many) once.add(condition(all(shared), a, null));
        for (Node p : parts) {
            if (!varies(p)) {
                if (!many) once.add(condition(p, a, null));
            } else {
                each.add(p);
                if (p.kind == '?') once.addAll(present(p));
            }
        }
        var typical = sample.stream().filter(t -> shared.stream().allMatch(p -> holds(p, t, numbers[0]))).toList();
        Node index = each.stream().filter(p -> p.kind == '?' && varies(p.leftSlot) != varies(p.rightSlot)
                && !p.op.equals("==") && !p.op.equals("!=")).min(Comparator.comparingLong(p -> visits(p, typical))).orElse(null);
        Integer[] order = IntStream.range(0, numbers.length).boxed().toArray(Integer[]::new);
        if (index != null) {
            int slot = varies(index.leftSlot) ? index.leftSlot : index.rightSlot;
            Arrays.sort(order, Comparator.comparingLong(r -> numbers[r][slot]));
            each.remove(index);
        }
        orders.add(order);

        var b = new StringBuilder();
        String start = "", stop = "";
        if (index != null && numbers.length > LINEAR_UP_TO) {
            start = """
                      final boolean atStart = %s;
                      if (atStart == %s) {
                        if (!atStart) break x;
                      } else {
                        int low = 0, high = n - 1;
                        while (high - low > 1) {
                          int m = low + high >>> 1;
                          if (%s == atStart) low = m; else high = m;
                        }
                        if (atStart) { left = high; } else { from = high; left = n - high; }
                      }
              """.formatted(compare(index, a, "0"), compare(index, a, "n - 1"), compare(index, a, "m"));
        } else if (index != null) {
            start = """
                      final boolean atStart = %s, atEnd = %s, all = atStart && atEnd;
                      if (!atStart && !atEnd) break x;
                      if (!atStart) { from = n - 1; step = -1; }
              """.formatted(compare(index, a, "0"), compare(index, a, "n - 1"));
            stop = "          if (!all && !" + compare(index, a, "i") + ") break;\n";
        }
        String rest = comparisons(each) > INLINE_UP_TO ? condition(all(each), a, "i") : each.stream().map(p -> p.kind == '?' ? compare(p, a, "i") : condition(p, a, "i")).collect(Collectors.joining(" && "));
        Operand l = rule.limit();
        String limit = value(l, shape.limitSlot, a, "i");
        limit = (l.field() == Rule.CONSTANT ? "" : name(l.field()) + " == Values.MISSING ? Values.MISSING : ") + "Evaluator.round(" + limit + ", tickSize, " + rule.buy() + ")";
        boolean ownLimit = varies(shape.limitSlot);
        b.append("      x: {\n");
        if (!once.isEmpty()) b.append("        if (!(").append(String.join(" && ", once)).append(")) break x;\n");
        b.append(hoisted).append("        int from = 0, step = 1, left = n;\n").append(start);
        if (!ownLimit) b.append("        final long limit = ").append(limit).append(";\n");
        b.append("        for (int i = from; left > 0; left--, i += step) {\n").append(stop);
        if (!rest.isEmpty()) b.append("          if (!(").append(rest).append(")) continue;\n");
        b.append("          int p = p").append(a).append("[i];\n          bits[p >> 6] |= 1L << p;\n          limits[p] = ")
                .append(ownLimit ? limit : "limit").append(";\n          any = true;\n        }\n      }\n");
        return b.toString();
    }

    /** How many rules the inequality leaves, summed over the updates. */
    private long visits(Node n, List<Values> updates) {
        long count = 0;
        for (Values t : updates)
            for (long[] own : numbers) if (holds(n, t, own)) count++;
        return count;
    }

    private static boolean holds(Node n, Values t, long[] own) {
        if (n.kind == '&') return n.parts.stream().allMatch(p -> holds(p, t, own));
        if (n.kind == '|') return n.parts.stream().anyMatch(p -> holds(p, t, own));
        long l = value(n.left, n.leftSlot, t, own), r = value(n.right, n.rightSlot, t, own);
        if (l == Values.MISSING || r == Values.MISSING) return false;
        return switch (n.op) {
            case "<" -> l < r;
            case "<=" -> l <= r;
            case ">" -> l > r;
            case ">=" -> l >= r;
            case "==" -> l == r;
            default -> l != r;
        };
    }

    private static long value(Operand o, int slot, Values t, long[] own) {
        long number = slot == LITERAL ? Rule.SCALE : own[slot];
        if (o.field() == Rule.CONSTANT) return number;
        long v = t.get(o.field());
        return v == Values.MISSING ? v : v * number;
    }

    private boolean varies(int slot) { return slot != LITERAL && varies[slot]; }

    private boolean varies(Node n) { return n.kind == '?' ? varies(n.leftSlot) || varies(n.rightSlot) : n.parts.stream().anyMatch(this::varies); }

    private String name(int field) {
        fields.add(Values.FIELDS[field]);
        return Values.FIELDS[field];
    }

    private List<String> present(Node n) {
        return Stream.of(n.left, n.right).filter(o -> o.field() != Rule.CONSTANT).map(o -> name(o.field()) + " != Values.MISSING").distinct().toList();
    }

    private static Node all(List<Node> parts) { return new Node('&', parts, null, null, LITERAL, null, LITERAL); }

    private static int comparisons(List<Node> nodes) { return nodes.stream().mapToInt(n -> n.kind == '?' ? 1 : comparisons(n.parts)).sum(); }

    /** With an index, what does not vary is computed before the loop, unless the condition is long. */
    private String condition(Node n, int a, String i) {
        if (i != null && !inMethod && !varies(n)) return hoist("boolean", condition(n, a, null));
        if (n.kind != '?') {
            boolean before = inMethod;
            inMethod |= comparisons(n.parts) > INLINE_UP_TO;
            String code = RuleCompiler.join(n.parts.stream().map(p -> condition(p, a, i)).toList(), n.kind == '&' ? " && " : " || ", c -> {
                methods.add(c);
                return "x" + (methods.size() - 1) + "(t, " + (i == null ? "0" : i) + ")";
            });
            inMethod = before;
            return code;
        }
        return Stream.concat(present(n).stream(), Stream.of(compare(n, a, i))).collect(Collectors.joining(" && ", "(", ")"));
    }

    private String compare(Node n, int a, String i) {
        return "(" + side(n.left, n.leftSlot, a, i) + " " + n.op + " " + side(n.right, n.rightSlot, a, i) + ")";
    }

    private String side(Operand o, int slot, int a, String i) {
        String v = value(o, slot, a, i);
        return i == null || inMethod || varies(slot) ? v : hoist("long", v);
    }

    private String value(Operand o, int slot, int a, String i) {
        String number = slot == LITERAL ? Rule.SCALE + "L"
                : varies(slot) ? "c" + columns.computeIfAbsent(new Column(a, slot), k -> columns.size()) + "[" + i + "]"
                : "s" + shared.computeIfAbsent(numbers[0][slot], k -> shared.size());
        return o.field() == Rule.CONSTANT ? number : name(o.field()) + " * " + number;
    }

    private String hoist(String type, String code) {
        String line = " = " + code + ";\n";
        int at = hoisted.indexOf(line);
        if (at >= 0) return hoisted.substring(hoisted.lastIndexOf(" ", at - 1) + 1, at);
        String name = "h" + hoists++;
        hoisted.append("        final ").append(type).append(' ').append(name).append(line);
        return name;
    }
}
