package org.limitless.traderules;

import java.io.IOException;
import java.nio.file.*;
import java.time.LocalDate;
import java.util.*;
import org.agrona.concurrent.UnsafeBuffer;
import org.limitless.traderules.RuleServiceTest.Messages;
import org.limitless.traderules.sbe.*;

/**
 * The latency of the rule service per message, with the 10,000 mixed rules on 100 instruments. Made messages: mostly orders
 * near the best prices, and some trades. Writes them for the C++ version's service_bench, which measures the same.
 */
public final class ServiceBench {
    private static final int INSTRUMENTS = 100, MESSAGES = 500_000, WARM_UP = 8, PASSES = 8;

    private record Order(long id, long price, Side side) { }

    private static byte[] messages() {
        var random = new Random(21);
        var m = new Messages();
        m.currency(1, "SEK");
        for (int i = 0; i < INSTRUMENTS; i++) m.instrument(i + 1, 1, "XSTO", "S" + i, 0, 100);
        m.day(LocalDate.of(2026, 12, 28));
        for (int i = 0; i < INSTRUMENTS; i++) m.phase(i + 1, Phase.CONTINUOUS, true);
        var orders = new ArrayList<List<Order>>();
        long[] middle = new long[INSTRUMENTS];
        for (int i = 0; i < INSTRUMENTS; i++) {
            orders.add(new ArrayList<>());
            middle[i] = 1_000_000;
            m.position(i + 1, random.nextInt(10_000), true);
        }
        long next = 1;
        for (int n = 0; n < MESSAGES; n++) {
            // Some instruments are far more active than others.
            int i = (int) (INSTRUMENTS * Math.pow(random.nextDouble(), 3));
            var own = orders.get(i);
            m.time += random.nextInt(40_000);
            int kind = random.nextInt(100);
            if (random.nextInt(50) == 0) middle[i] += 100 * (random.nextInt(3) - 1);
            if (kind < 10) {
                m.trade(i + 1, middle[i] + 100 * (random.nextInt(3) - 1), 1 + random.nextInt(500), random.nextInt(20) == 0 ? 7 : 0, 0, true, true, true);
            } else if (own.size() < 30 || kind < 55 && own.size() < 200) {
                var side = random.nextBoolean() ? Side.BUY : Side.SELL;
                long away = 100 * (1 + (long) (-6 * Math.log(1 - random.nextDouble())));
                var o = new Order(next++, middle[i] + (side == Side.BUY ? -away : away), side);
                own.add(o);
                m.add(i + 1, o.id, o.side, o.price, 100, 0, true);
            } else {
                int k = random.nextInt(own.size());
                var o = own.get(k);
                own.set(k, own.getLast());
                own.removeLast();
                m.remove(i + 1, o.id, true);
            }
        }
        return m.all.toByteArray();
    }

    /** In steps of the clock, so few that every latency below 1 ms has its own place. */
    private static void print(String what, long[] counts, long total) {
        var line = new StringBuilder(String.format(Locale.ROOT, "%-22s", what));
        for (double p : new double[] {0.5, 0.99, 0.999}) {
            long rest = (long) Math.ceil(total * p);
            int ns = 0;
            while ((rest -= counts[ns]) > 0) ns++;
            line.append(String.format(Locale.ROOT, "%8d", ns));
        }
        System.out.println(line.append("   n=").append(total));
    }

    public static void main(String[] args) throws IOException {
        byte[] bytes = messages();
        var golden = Path.of(args[0]);
        Files.write(golden.resolve("service-bench.in"), bytes);
        var buffer = new UnsafeBuffer(java.nio.ByteBuffer.allocateDirect(bytes.length));
        buffer.putBytes(0, bytes);
        long[] orders = {0};
        var service = new RuleService(new RuleService.Settings(RuleService.Orders.ALL, false, new int[] {7}, 100_000, 1_000, 1_000_000_000_000L, 900, 900), new Safety(), (b, o, l) -> orders[0]++);
        int at = 0;
        while (buffer.getShort(at + 4 + 2) != StartOfDayDecoder.TEMPLATE_ID) {
            service.onMessage(buffer, at + 4, buffer.getInt(at));
            at += 4 + buffer.getInt(at);
        }
        service.load(Files.readString(golden.resolve("MIXED-10000x100.rules")));
        int start = at;
        long[][] counts = new long[2][1_000_001];
        long[] totals = new long[2];
        for (int pass = 0; pass < WARM_UP + PASSES; pass++) {
            for (at = start; at < bytes.length; ) {
                int length = buffer.getInt(at), trade = buffer.getShort(at + 4 + 2) == TradeDecoder.TEMPLATE_ID ? 1 : 0;
                long before = System.nanoTime();
                service.onMessage(buffer, at + 4, length);
                long ns = System.nanoTime() - before;
                at += 4 + length;
                if (pass < WARM_UP) continue;
                counts[trade][(int) Math.min(ns, 1_000_000)]++;
                totals[trade]++;
            }
        }
        System.out.println("Java, ns per message        p50     p99   p99.9   " + orders[0] / (WARM_UP + PASSES) + " orders a pass, " + service.refused() + " refused");
        print("orders in the market", counts[0], totals[0]);
        print("trades", counts[1], totals[1]);
    }
}
