package org.limitless.traderules;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.util.*;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.tools.*;
import org.limitless.traderules.Rule.*;

/**
 * Generates Java classes from rules and compiles them in memory: one class per rule with its numbers in the code,
 * or, when shared, one class for all rules that differ only in their numbers, with the numbers in fields.
 *
 * "not" is pushed down to the comparisons, and every comparison also requires its values to be present.
 * The result is true exactly when three-valued logic gives true, with plain boolean code.
 */
public final class RuleCompiler {
    private static final int PER_FILE = 250;

    /**
     * The longest text of one generated method. The JVM never optimises a method of more than 8,000 bytes, and refuses one
     * of more than 64 KB. The text is longer than its bytecode.
     */
    static final int MAX_TEXT = 8_000;

    /** The numbers of the rule being generated, or null to write them into the code. */
    private final List<Long> numbers;
    private final StringBuilder methods = new StringBuilder();
    private int methodCount;

    private RuleCompiler(boolean shared) { numbers = shared ? new ArrayList<>() : null; }

    public static Evaluator[] compile(List<Rule> rules, boolean shared) {
        var shapes = new LinkedHashMap<String, Integer>();
        int[] shape = new int[rules.size()];
        long[][] numbers = new long[rules.size()][];
        for (int i = 0; i < shape.length; i++) {
            var c = new RuleCompiler(shared);
            String body = c.body(rules.get(i));
            shape[i] = shapes.computeIfAbsent(shared ? body : i + body, k -> shapes.size());
            numbers[i] = shared ? c.numbers.stream().mapToLong(Long::longValue).toArray() : new long[0];
        }
        var bodies = shapes.keySet().stream().map(b -> b.substring(b.indexOf(' '))).toList();
        var code = new ArrayList<String>();
        for (int i = 0; i < bodies.size(); i++) code.add("    public NAME(long[] n) {" + assignments(numbers, shape, i) + " }\n" + bodies.get(i));
        var classes = load("R", code);
        var result = new Evaluator[rules.size()];
        try {
            for (int i = 0; i < result.length; i++)
                result[i] = (Evaluator) classes.get(shape[i]).getConstructor(long[].class).newInstance((Object) numbers[i]);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        return result;
    }

    /** Compiles class bodies, in which NAME stands for the class's name, and loads them. Prefix R gives rules, B batches. */
    static List<Class<?>> load(String prefix, List<String> bodies) {
        String type = prefix.equals("R") ? "implements Evaluator" : "extends Batch";
        var sources = new ArrayList<JavaFileObject>();
        for (int f = 0; f * PER_FILE < bodies.size(); f++) {
            var s = new StringBuilder("package org.limitless.traderules.generated;\nimport org.limitless.traderules.*;\npublic final class G").append(f).append(" {\n");
            for (int i = f * PER_FILE; i < Math.min(bodies.size(), (f + 1) * PER_FILE); i++)
                s.append("  public static final class ").append(prefix).append(i).append(' ').append(type).append(" {\n")
                        .append(bodies.get(i).replace("NAME", prefix + i)).append("  }\n");
            String text = s.append("}\n").toString();
            sources.add(new SimpleJavaFileObject(URI.create("string:///org/limitless/traderules/generated/G" + f + ".java"), JavaFileObject.Kind.SOURCE) {
                @Override public CharSequence getCharContent(boolean b) { return text; }
            });
        }
        var classes = new HashMap<String, ByteArrayOutputStream>();
        var javac = ToolProvider.getSystemJavaCompiler();
        var problems = new DiagnosticCollector<JavaFileObject>();
        var files = new ForwardingJavaFileManager<JavaFileManager>(javac.getStandardFileManager(problems, null, null)) {
            @Override public JavaFileObject getJavaFileForOutput(Location l, String name, JavaFileObject.Kind k, FileObject sibling) {
                return new SimpleJavaFileObject(URI.create("mem:///" + name.replace('.', '/') + ".class"), k) {
                    @Override public OutputStream openOutputStream() {
                        var out = new ByteArrayOutputStream();
                        classes.put(name, out);
                        return out;
                    }
                };
            }
        };
        var options = List.of("-proc:none", "-classpath", System.getProperty("java.class.path"));
        if (!javac.getTask(null, files, problems, options, null, sources).call())
            throw new IllegalStateException("generated code does not compile: " + problems.getDiagnostics());
        var loader = new ClassLoader(RuleCompiler.class.getClassLoader()) {
            @Override protected Class<?> findClass(String name) throws ClassNotFoundException {
                var b = classes.get(name);
                if (b == null) throw new ClassNotFoundException(name);
                return defineClass(name, b.toByteArray(), 0, b.size());
            }
            @Override public InputStream getResourceAsStream(String name) {
                var b = name.endsWith(".class") ? classes.get(name.substring(0, name.length() - 6).replace('/', '.')) : null;
                return b == null ? super.getResourceAsStream(name) : new ByteArrayInputStream(b.toByteArray());
            }
        };
        var result = new ArrayList<Class<?>>();
        try {
            for (int i = 0; i < bodies.size(); i++) result.add(loader.loadClass("org.limitless.traderules.generated.G" + i / PER_FILE + "$" + prefix + i));
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException(e);
        }
        return result;
    }

    private static String assignments(long[][] numbers, int[] shape, int s) {
        int rule = 0;
        while (shape[rule] != s) rule++;
        var b = new StringBuilder();
        for (int k = 0; k < numbers[rule].length; k++) b.append(" n").append(k).append(" = n[").append(k).append("];");
        return b.toString();
    }

    private String body(Rule r) {
        Operand l = r.limit();
        String code = "    public boolean test(Values t) {\n      return " + code(r.when(), false) + ";\n    }\n"
                + "    public long limit(Values t, long tickSize) {\n"
                + "      return " + present(l).findFirst().orElseThrow() + " ? Evaluator.round(" + value(l) + ", tickSize, " + r.buy()
                + ") : Values.MISSING;\n    }\n" + methods;
        for (int k = 0; numbers != null && k < numbers.size(); k++) code = "    private final long n" + k + ";\n" + code;
        return code;
    }

    private String number(long v) {
        if (numbers == null || v == Rule.SCALE) return v + "L";
        numbers.add(v);
        return "n" + (numbers.size() - 1);
    }

    private String code(Cond c, boolean negated) {
        return switch (c) {
            case Not n -> code(n.part(), !negated);
            case Or o -> join(o.parts(), negated, negated ? " && " : " || ");
            case And a -> join(a.parts(), negated, negated ? " || " : " && ");
            case Cmp k -> {
                String test = value(k.left()) + " " + k.op().java + " " + value(k.right());
                yield Stream.concat(Stream.of(k.left(), k.right()).flatMap(RuleCompiler::present).distinct(),
                        Stream.of(negated ? "!(" + test + ")" : test)).collect(Collectors.joining(" && ", "(", ")"));
            }
        };
    }

    private String join(Cond[] parts, boolean negated, String operator) {
        return join(Arrays.stream(parts).map(p -> code(p, negated)).toList(), operator, this::method);
    }

    /** Moves a condition to a method of its own, and returns the call. */
    private String method(String condition) {
        String call = "x" + methodCount++ + "(t)";
        methods.append("    private boolean ").append(call.replace("(t)", "(Values t)")).append(" { return ").append(condition).append("; }\n");
        return call;
    }

    /** Joins conditions. If the result is too long for one method, groups of them are moved to methods. */
    static String join(List<String> parts, String operator, UnaryOperator<String> method) {
        String all = parts.stream().collect(Collectors.joining(operator, "(", ")"));
        if (all.length() <= MAX_TEXT) return all;
        var calls = new ArrayList<String>();
        for (var group : groups(parts)) calls.add(method.apply(group.stream().collect(Collectors.joining(operator, "(", ")"))));
        return join(calls, operator, method);
    }

    /** Neighbouring parts together, as many as fit in one method. */
    static List<List<String>> groups(List<String> parts) {
        var groups = new ArrayList<List<String>>();
        int length = MAX_TEXT;
        for (String p : parts) {
            length += p.length() + 4;
            if (length > MAX_TEXT) {
                groups.add(new ArrayList<>());
                length = p.length() + 4;
            }
            groups.getLast().add(p);
        }
        return groups;
    }

    private static Stream<String> present(Operand o) {
        return o.field() == Rule.CONSTANT ? Stream.empty() : Stream.of("t." + Values.FIELDS[o.field()] + " != Values.MISSING");
    }

    private String value(Operand o) {
        return o.field() == Rule.CONSTANT ? number(o.value()) : "t." + Values.FIELDS[o.field()] + " * " + number(o.value());
    }
}
