package org.limitless.traderules;

import java.io.*;
import java.nio.file.*;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.limitless.traderules.RuleService.Orders;
import org.limitless.traderules.RuleService.Settings;
import org.limitless.traderules.sbe.*;

/**
 * Checks the rule service with fixed cases, and with random messages against a model that calculates everything again from
 * the start for each event. The messages and orders are written for the C++ version, which must write the same bytes.
 */
public final class RuleServiceTest {
    private static final String GOLDEN = System.getProperty("golden");
    private static final long SEK = 10_000, MISSING = Values.MISSING;
    private static final LocalDate DAY = LocalDate.of(2026, 12, 28);
    private static final int DESK = 7, SYSTEM = 9, OTHER = 8;
    private static int checks;

    private static void check(boolean ok, String what) {
        checks++;
        if (!ok) throw new AssertionError(what);
    }

    private static void equal(Object got, Object wanted, String what) { check(got.equals(wanted), what + ": " + got + ", not " + wanted); }

    /** Makes messages, and keeps them for the C++ version. */
    static final class Messages {
        final UnsafeBuffer buffer = new UnsafeBuffer(new byte[4096]);
        final MessageHeaderEncoder header = new MessageHeaderEncoder();
        final ByteArrayOutputStream all = new ByteArrayOutputStream();
        RuleService service;
        long time = at(10, 0);

        static long at(int hour, int minute) { return Engine.nanos(DAY.atTime(hour, minute).atZone(ZoneId.of("Europe/Stockholm"))); }

        void raw(int length) {
            record(all, buffer, 0, length);
            if (service != null) service.onMessage(buffer, 0, length);
        }

        private void sent(int blockLength) { raw(MessageHeaderEncoder.ENCODED_LENGTH + blockLength); }

        void currency(int id, String code) {
            new CurrencyEncoder().wrapAndApplyHeader(buffer, 0, header).currencyId(id).code(code);
            sent(CurrencyEncoder.BLOCK_LENGTH);
        }
        void instrument(long id, int currency, String market, String symbol, long... sizes) {
            var e = new InstrumentEncoder().wrapAndApplyHeader(buffer, 0, header).instrumentId(id).currencyId(currency).market(market).symbol(symbol);
            var g = e.tickSizesCount(sizes.length / 2);
            for (int i = 0; i < sizes.length; i += 2) g.next().fromPrice(sizes[i]).tickSize(sizes[i + 1]);
            sent(e.encodedLength());
        }
        void day(LocalDate d) {
            new StartOfDayEncoder().wrapAndApplyHeader(buffer, 0, header).year(d.getYear()).month((short) d.getMonthValue()).day((short) d.getDayOfMonth());
            sent(StartOfDayEncoder.BLOCK_LENGTH);
        }
        void add(long instrument, long id, Side side, long price, long quantity, long origin, boolean end) {
            var e = new OrderAddedEncoder().wrapAndApplyHeader(buffer, 0, header).time(time).orderId(id).price(price).quantity(quantity)
                    .instrumentId(instrument).origin(origin).side(side);
            e.flags().clear().endOfEvent(end);
            sent(OrderAddedEncoder.BLOCK_LENGTH);
        }
        void reduce(long instrument, long id, long quantity, boolean end) {
            var e = new OrderReducedEncoder().wrapAndApplyHeader(buffer, 0, header).time(time).orderId(id).quantity(quantity).instrumentId(instrument);
            e.flags().clear().endOfEvent(end);
            sent(OrderReducedEncoder.BLOCK_LENGTH);
        }
        void remove(long instrument, long id, boolean end) {
            var e = new OrderRemovedEncoder().wrapAndApplyHeader(buffer, 0, header).time(time).orderId(id).instrumentId(instrument);
            e.flags().clear().endOfEvent(end);
            sent(OrderRemovedEncoder.BLOCK_LENGTH);
        }
        void replace(long instrument, long id, long newId, long price, long quantity, boolean end) {
            var e = new OrderReplacedEncoder().wrapAndApplyHeader(buffer, 0, header).time(time).orderId(id).newOrderId(newId).price(price)
                    .quantity(quantity).instrumentId(instrument);
            e.flags().clear().endOfEvent(end);
            sent(OrderReplacedEncoder.BLOCK_LENGTH);
        }
        void trade(long instrument, long price, long quantity, long buyer, long seller, boolean last, boolean totals, boolean end) {
            var e = new TradeEncoder().wrapAndApplyHeader(buffer, 0, header).time(time).price(price).quantity(quantity).instrumentId(instrument)
                    .buyOrigin(buyer).sellOrigin(seller);
            e.use().clear().last(last).totals(totals);
            e.flags().clear().endOfEvent(end);
            sent(TradeEncoder.BLOCK_LENGTH);
        }
        void cancel(long instrument, long price, long quantity, long buyer, long seller, boolean totals, boolean end) {
            var e = new TradeCancelledEncoder().wrapAndApplyHeader(buffer, 0, header).time(time).price(price).quantity(quantity)
                    .instrumentId(instrument).buyOrigin(buyer).sellOrigin(seller);
            e.use().clear().last(true).totals(totals);
            e.flags().clear().endOfEvent(end);
            sent(TradeCancelledEncoder.BLOCK_LENGTH);
        }
        void position(long instrument, long quantity, boolean end) {
            var e = new PositionEncoder().wrapAndApplyHeader(buffer, 0, header).time(time).quantity(quantity).instrumentId(instrument);
            e.flags().clear().endOfEvent(end);
            sent(PositionEncoder.BLOCK_LENGTH);
        }
        void reset(long instrument, boolean end) {
            var e = new MarketResetEncoder().wrapAndApplyHeader(buffer, 0, header).time(time).instrumentId(instrument);
            e.flags().clear().endOfEvent(end);
            sent(MarketResetEncoder.BLOCK_LENGTH);
        }
        void complete(long instrument, boolean end) {
            var e = new MarketCompleteEncoder().wrapAndApplyHeader(buffer, 0, header).time(time).instrumentId(instrument);
            e.flags().clear().endOfEvent(end);
            sent(MarketCompleteEncoder.BLOCK_LENGTH);
        }
        void totals(long instrument, long last, long volume, long turnover, boolean end) {
            var e = new DayTotalsEncoder().wrapAndApplyHeader(buffer, 0, header).time(time).last(last).volume(volume).turnover(turnover)
                    .instrumentId(instrument);
            e.flags().clear().endOfEvent(end);
            sent(DayTotalsEncoder.BLOCK_LENGTH);
        }
    }

    /** A length of 4 bytes, and the message. */
    private static void record(ByteArrayOutputStream out, DirectBuffer buffer, int offset, int length) {
        for (int i = 0; i < 4; i++) out.write(length >>> 8 * i);
        for (int i = 0; i < length; i++) out.write(buffer.getByte(offset + i));
    }

    private static String rule(String name, String market, String instruments, String when, String then, String daily) {
        return "rule \"" + name + "\" { market: " + market + "; instruments: " + instruments + "; window: 09:00 .. 17:25; when: " + when
                + "; then: " + then + "; daily: " + daily + "; }\n";
    }

    private static final List<Fixture> fixtures = new ArrayList<>();

    /** A service with ERICB (1) and VOLVB (2) in SEK, NOKIA (3) in EUR, and orders as text. */
    private static final class Fixture {
        final Messages in = new Messages();
        final List<String> orders = new ArrayList<>();
        final List<byte[]> raw = new ArrayList<>();
        final Safety safety = new Safety();
        final RuleService service;
        final String rules;
        final Orders quotes;
        boolean stopped;

        Fixture(String rules) { this(rules, Orders.ALL); }
        Fixture(String rules, Orders quotes) {
            this.rules = rules;
            this.quotes = quotes;
            var o = new NewOrderDecoder();
            var h = new MessageHeaderDecoder();
            service = new RuleService(new Settings(quotes, false, new int[] {DESK, SYSTEM}, 400), safety, (b, offset, length) -> {
                o.wrapAndApplyHeader(b, offset, h);
                byte[] copy = new byte[length];
                b.getBytes(offset, copy);
                raw.add(copy);
                orders.add(o.orderRef() + " " + o.instrumentId() + " " + o.side() + " " + o.quantity() + " " + o.limitPrice() + " " + o.rule());
            });
            in.service = service;
            in.currency(1, "SEK");
            in.currency(2, "EUR");
            in.instrument(1, 1, "XSTO", "ERICB", 0, 100, 100 * SEK, 500);
            in.instrument(2, 1, "XSTO", "VOLVB", 0, 100);
            in.instrument(3, 2, "XSTO", "NOKIA", 0, 10);
            in.instrument(4, 1, "XSTO", "NOTICK");
            service.load(rules);
            in.day(DAY);
            fixtures.add(this);
        }
        void expect(String what, String... wanted) {
            equal(orders, List.of(wanted), what);
            orders.clear();
        }
    }

    private static final String MINUTE = "50, 1 minutes apart";

    private static void measures() {
        var f = new Fixture(rule("dip", "XSTO", "ERICB, VOLVB", "last price < 0.5 % below today.vwap", "buy { quantity: 500 shares, limit: last price }", "1"));
        f.in.trade(1, 90 * SEK, 100, 0, 0, true, true, true);
        f.in.trade(1, 90 * SEK, 100, 0, 0, true, true, true);
        f.in.trade(1, 80 * SEK, 100, 0, 0, false, false, true);
        f.expect("a trade that does not count");
        f.in.trade(1, 89 * SEK, 100, 0, 0, true, false, true);
        f.expect("VWAP", "1 1 BUY 500 890000 dip");
        f.in.trade(1, 80 * SEK, 100, 0, 0, true, true, true);
        f.expect("the daily count");
        f.in.trade(2, 100 * SEK, 100, 0, 0, true, true, false);
        f.in.trade(2, 90 * SEK, 100, 0, 0, true, true, false);
        f.expect("an event that has not ended");
        f.in.trade(77, 1, 1, 0, 0, true, true, true);
        f.expect("the end of an event in an instrument that no rule uses", "2 2 BUY 500 900000 dip");

        f = new Fixture(rule("v", "XSTO", "ERICB", "today.volume >= 300 shares and today.volume < 400 shares", "buy { quantity: 1 shares, limit: last price }", MINUTE));
        f.in.trade(1, 90 * SEK, 200, 0, 0, true, true, true);
        f.in.trade(1, 90 * SEK, 250, 0, 0, true, true, true);
        f.expect("too large a volume");
        f.in.cancel(1, 90 * SEK, 150, 0, 0, true, true);
        f.expect("a cancelled trade", "1 1 BUY 1 900000 v");
        f.in.cancel(1, 90 * SEK, 5_000, 0, 0, true, true);
        equal(f.service.refused(), 1L, "more was cancelled than traded");
        f.in.time += 60_000_000_000L;
        f.in.totals(1, 91 * SEK, 350, 1, true);
        f.expect("the day's totals", "2 1 BUY 1 910000 v");
    }

    private static void books() {
        String rules = rule("s", "XSTO", "ERICB", "spread <= 0.10 SEK", "sell { quantity: 5 shares, limit: 0.03 % above bid }", MINUTE);
        var f = new Fixture(rules);
        f.in.trade(1, 100 * SEK, 1, 0, 0, true, true, true);
        f.in.add(1, 1, Side.BUY, 100 * SEK, 10, 0, true);
        f.in.add(1, 2, Side.SELL, 100 * SEK + 1_000, 10, 0, true);
        f.expect("a limit rounded up to the tick size at its price", "1 1 SELL 5 1000500 s");
        f.in.time += 60_000_000_000L;
        f.in.add(1, 3, Side.BUY, 99 * SEK, 10, 0, true);
        f.expect("an order behind the best");
        f.in.remove(1, 1, false);
        f.in.reduce(1, 2, 10, false);
        f.in.add(1, 4, Side.SELL, 99 * SEK + 1_000, 10, 0, true);
        f.expect("only the state after the event counts", "2 1 SELL 5 990300 s");

        f.in.time += 60_000_000_000L;
        f.in.remove(1, 77, true);
        equal(f.service.refused(), 1L, "an unknown order");
        f.in.replace(1, 4, 5, 99 * SEK + 500, 10, true);
        f.expect("a book that is wrong");
        f.in.reset(1, true);
        f.in.add(1, 1, Side.BUY, 100 * SEK, 10, 0, true);
        f.in.add(1, 2, Side.SELL, 100 * SEK + 500, 10, 0, true);
        f.in.totals(1, 100 * SEK, 5, 5, true);
        f.expect("a book that is not complete");
        f.in.complete(1, true);
        f.expect("a complete book", "3 1 SELL 5 1000500 s");

        f = new Fixture(rules, Orders.OWN);
        f.in.trade(1, 100 * SEK, 1, 0, 0, true, true, true);
        f.in.add(1, 1, Side.BUY, 100 * SEK, 10, OTHER, true);
        f.in.add(1, 2, Side.SELL, 100 * SEK, 10, 0, true);
        f.in.add(1, 3, Side.BUY, 90 * SEK, 10, DESK, true);
        f.expect("others' orders");
        f.in.add(1, 4, Side.SELL, 90 * SEK + 100, 10, SYSTEM, true);
        f.expect("too far from the last price");
        equal(f.safety.badPrices(), 1L, "the refused order");
        f.in.trade(1, 90 * SEK, 1, 0, 0, true, true, true);
        f.expect("a last price that no rule uses does not evaluate them");
        f.in.replace(1, 4, 5, 90 * SEK + 200, 3, true);
        f.expect("own orders", "1 1 SELL 5 900300 s");
        equal(f.service.refused(), 0L, "others' orders are no errors");
        equal(f.service.ownBook(1).depth(org.limitless.orderbook.Side.ASK), 1, "the own book");
    }

    private static void unrounded() {
        var f = new Fixture(rule("u", "XSTO", "NOTICK", "last price > 1 SEK", "buy { quantity: 5 shares, limit: 0.01 % below last price }", "1"));
        f.in.trade(4, 90 * SEK + 1, 1, 0, 0, true, true, true);
        f.expect("a limit without tick sizes, in 1/10,000", "1 4 BUY 5 899910 u");
    }

    private static void positions() {
        var f = new Fixture(rule("p", "XSTO", "ERICB", "position < 100 shares", "buy { quantity: 5 shares, limit: last price }", MINUTE));
        f.in.trade(1, 90 * SEK, 10, DESK, 0, true, true, true);
        f.expect("an unknown position");
        f.in.position(1, 150, true);
        f.in.trade(1, 90 * SEK, 10, 0, SYSTEM, true, true, true);
        f.in.trade(1, 90 * SEK, 30, DESK, SYSTEM, true, true, true);
        f.in.trade(1, 90 * SEK, 30, OTHER, 0, true, true, true);
        f.expect("140 shares");
        f.in.trade(1, 90 * SEK, 41, 0, DESK, true, true, true);
        f.expect("99 shares", "1 1 BUY 5 900000 p");
        f.in.time += 60_000_000_000L;
        f.in.cancel(1, 90 * SEK, 41, 0, DESK, true, true);
        f.expect("140 shares again");
        f.safety.stop();
        f.stopped = true;
        f.in.position(1, 0, true);
        f.expect("the stop button");
        f.safety.release();
        f.in.day(DAY);
        f.in.trade(1, 90 * SEK, 1, DESK, 0, true, true, true);
        f.expect("the position stays over a new day", "1 1 BUY 5 900000 p");
    }

    private static void restart() {
        String rules = rule("a", "XSTO", "ERICB", "last price > 1 SEK", "buy { quantity: 5 shares, limit: last price }", "3, 10 minutes apart")
                + rule("b å", "XSTO", "VOLVB, ERICB", "last price > 1 SEK", "sell { quantity: 5 shares, limit: last price }", "1");
        var f = new Fixture(rules);
        f.in.trade(1, 90 * SEK, 1, 0, 0, true, true, true);
        f.expect("before", "1 1 BUY 5 900000 a", "2 1 SELL 5 900000 b å");
        var g = new Fixture(rules);
        g.in.time = f.in.time;
        for (var o : f.raw) feed(g, o);
        g.in.time += 9 * 60_000_000_000L;
        g.in.trade(1, 90 * SEK + 1, 1, 0, 0, true, true, true);
        g.expect("the spacing and the count after a restart");
        g.in.time += 60_000_000_000L;
        g.in.trade(1, 90 * SEK, 1, 0, 0, true, true, true);
        g.expect("the next one and its number", "3 1 BUY 5 900000 a");
        for (var o : g.raw) feed(g, o);
        for (var o : f.raw) feed(g, o);
        g.in.time += 600_000_000_000L;
        g.in.trade(1, 91 * SEK, 1, 0, 0, true, true, true);
        g.expect("orders that come back are not counted twice", "4 1 BUY 5 910000 a");
        var h = new Fixture(rule("c", "XSTO", "ERICB", "last price > 1 SEK", "buy { quantity: 5 shares, limit: last price }", "1"));
        for (var o : f.raw) feed(h, o);
        equal(h.service.unknownOrders(), 2L, "orders of rules that are gone");
    }

    private static void feed(Fixture f, byte[] message) {
        f.in.buffer.putBytes(0, message);
        f.in.raw(message.length);
    }

    private static void rejects(String rules, String message) {
        try {
            new Fixture(rules);
        } catch (RuntimeException e) {
            check(e.getMessage().contains(message), "wrong message: " + e.getMessage());
            return;
        }
        throw new AssertionError("accepted, expected: " + message);
    }

    private static void errors() {
        String buy = "buy { quantity: 5 shares, limit: last price }";
        rejects(rule("a", "XSTO", "ERICB, NOKIA", "bid > 1 SEK", buy, "1"), "different currencies");
        rejects(rule("a", "XSTO", "NOKIA", "bid > 1 SEK", buy, "1"), "trades in EUR");
        rejects(rule("a", "XSTO", "ERICB", "bid > ask", buy, "1").repeat(2), "same name");
        new Fixture(rule("a", "XSTO", "ERICB, NOKIA", "bid > ask", buy, "1") + rule("b", "XSTO", "NOKIA", "bid > 1 EUR", buy, "1"));
        checks++;

        var f = new Fixture(rule("a", "XSTO", "ERICB", "bid > 1 SEK", buy, "1"));
        f.in.trade(1, 90 * SEK, 1, 0, 0, true, true, true);
        f.in.raw(3);                                                     // no header
        f.in.raw(20);                                                    // cut off
        f.in.buffer.putShort(2, (short) 99);
        f.in.raw(100);                                                   // unknown
        f.in.currency(5, "USD");                                         // too late
        f.in.day(DAY);
        f.in.buffer.putByte(10, (byte) 13);
        f.in.raw(12);                                                    // month 13
        f.in.add(1, 9, Side.BUY, 5_000, 1, 0, false);
        f.in.buffer.putShort(0, (short) (OrderAddedEncoder.BLOCK_LENGTH - 1));
        f.in.buffer.putLong(MessageHeaderEncoder.ENCODED_LENGTH + OrderAddedEncoder.orderIdEncodingOffset(), 10);
        f.in.raw(MessageHeaderEncoder.ENCODED_LENGTH + OrderAddedEncoder.BLOCK_LENGTH);  // too short a block
        equal(f.service.refused(), 6L, "damaged messages");
        f.in.trade(1, 90 * SEK, 1, 0, 0, true, true, true);
        f.in.add(1, 1, Side.BUY, 90 * SEK, 0, 0, true);
        equal(f.service.refused(), 7L, "an order of 0 shares");
        f.expect("nothing");

        for (long[] sizes : new long[][] {{}, {1, 1}, {0, 0}, {0, 100, 50, 10}, {0, 10, 15, 5}, {0, 10, 20, 30}, {0, 10, 0, 10}}) {
            try {
                long[] from = new long[sizes.length / 2], size = new long[from.length];
                for (int i = 0; i < from.length; i++) {
                    from[i] = sizes[2 * i];
                    size[i] = sizes[2 * i + 1];
                }
                new TickSizes(from, size);
            } catch (IllegalArgumentException e) {
                checks++;
                continue;
            }
            throw new AssertionError("tick sizes " + Arrays.toString(sizes));
        }
        var t = new TickSizes(new long[] {0, 1_000}, new long[] {10, 50});
        long[][] cases = {{999, 990, 1_000}, {1_000, 1_000, 1_000}, {1_001, 1_000, 1_050}, {5, 0, 10}, {-5, -10, 0}};
        for (long[] c : cases) check(t.round(c[0], true) == c[1] && t.round(c[0], false) == c[2], "rounding of " + c[0]);
    }

    /** If the orders cannot be written, no instrument may be left behind. */
    private static void failingOutput() {
        boolean[] fail = {true};
        var sent = new ArrayList<Long>();
        var in = new Messages();
        var d = new NewOrderDecoder();
        var s = new RuleService(new Settings(Orders.ALL, false, new int[0], 10), new Safety(), (b, o, l) -> {
            if (fail[0]) throw new IllegalStateException("output");
            sent.add(d.wrapAndApplyHeader(b, o, new MessageHeaderDecoder()).instrumentId());
        });
        in.service = s;
        in.currency(1, "SEK");
        in.instrument(1, 1, "XSTO", "ERICB", 0, 100);
        in.instrument(2, 1, "XSTO", "VOLVB", 0, 100);
        s.load(rule("a", "XSTO", "ERICB, VOLVB", "last price > 1 SEK", "buy { quantity: 5 shares, limit: last price }", "1"));
        in.day(DAY);
        in.trade(1, 90 * SEK, 1, 0, 0, true, true, false);
        try {
            in.trade(2, 90 * SEK, 1, 0, 0, true, true, true);
            throw new AssertionError("no exception");
        } catch (IllegalStateException e) {
            fail[0] = false;
        }
        in.trade(1, 91 * SEK, 1, 0, 0, true, true, true);
        equal(sent, List.of(2L), "the instrument that was left, but not the order that counts as sent");
    }

    // The model.

    private record Order(int instrument, Side side, long price, long quantity, boolean own) { }

    /** All that has happened to an instrument since the start of the day or the last reset, and what the messages mean. */
    private static final class State {
        final Map<Long, Order> all = new LinkedHashMap<>(), own = new LinkedHashMap<>();
        boolean complete, allWrong, ownWrong, totalsKnown;
        long last = MISSING, position = MISSING;
        long volume, turnover;
        long[] before = {MISSING, MISSING, MISSING, MISSING, MISSING, MISSING, MISSING};

        void clear(boolean complete) {
            all.clear();
            own.clear();
            this.complete = totalsKnown = complete;
            allWrong = ownWrong = false;
            last = MISSING;
            volume = turnover = 0;
        }

        long[] values(boolean ownQuotes) {
            long[] v = new long[7];
            Arrays.fill(v, MISSING);
            if (!complete) return v;
            v[0] = last;
            if (ownQuotes ? !ownWrong : !allWrong) {
                var orders = (ownQuotes ? own : all).values();
                v[1] = orders.stream().filter(o -> o.side == Side.BUY).mapToLong(Order::price).max().orElse(MISSING);
                v[2] = orders.stream().filter(o -> o.side == Side.SELL).mapToLong(Order::price).min().orElse(MISSING);
                if (v[1] != MISSING && v[2] != MISSING) v[3] = v[2] - v[1];
            }
            v[4] = position;
            if (totalsKnown) {
                v[6] = volume;
                if (volume > 0) v[5] = Math.floorDiv(turnover, volume);
            }
            return v;
        }
    }

    /**
     * Random messages of a few days, with errors, resets and several instruments in one event. The rules are made to be
     * true now and then, so that the values matter.
     */
    private static int random(long seed, Orders quotes, boolean ownBooks, boolean keep) throws IOException {
        var random = new Random(seed);
        int instruments = 5;  // of which the last has no rule
        var in = new Messages();
        in.currency(1, "SEK");
        long[] ids = new long[instruments];
        for (int i = 0; i < instruments; i++) in.instrument(ids[i] = 1_000_003L * (i + 1), 1, "XSTO", "S" + i, 0, 10, 100 * SEK, 50, 101 * SEK, 100);
        String[] operands = {"last price", "bid", "ask", "today.vwap", "spread", "position", "today.volume"};
        var text = new StringBuilder();
        for (int r = 0; r < 24; r++) {
            var when = new StringBuilder();
            for (int k = random.nextInt(3); k >= 0; k--) {
                String op = random.nextBoolean() ? " < " : " >= ";
                int a = random.nextInt(7);
                if (a < 4) when.append("0.").append(random.nextInt(90) + 10).append(random.nextBoolean() ? " % above " : " % below ").append(operands[a]).append(op).append(operands[random.nextInt(4)]);
                else if (a == 4) when.append("spread").append(op).append("0.").append(random.nextInt(9) + 1).append(" SEK");
                else when.append(operands[a]).append(op).append(random.nextInt(a == 5 ? 300 : 20_000)).append(" shares");
                if (k > 0) when.append(random.nextInt(3) == 0 ? " or " : " and ");
            }
            var names = new StringJoiner(", ");
            int first = random.nextInt(4);
            names.add("S" + first);
            if (random.nextBoolean()) names.add("S" + (first + 1) % 4);
            text.append(rule("r" + r, "XSTO", names.toString(), when.toString(), (random.nextBoolean() ? "buy" : "sell") + " { quantity: " + (r + 1)
                    + " shares, limit: 0." + (random.nextInt(90) + 10) + " % " + (random.nextBoolean() ? "above " : "below ") + operands[random.nextInt(4)] + " }",
                    "400, 1 minutes apart"));
        }
        var orders = new ByteArrayOutputStream();
        var got = new ArrayList<String>();
        var decoder = new NewOrderDecoder();
        var h = new MessageHeaderDecoder();
        var service = new RuleService(new Settings(quotes, ownBooks, new int[] {DESK, SYSTEM}, 400), new Safety(), (b, o, l) -> {
            record(orders, b, o, l);
            decoder.wrapAndApplyHeader(b, o, h);
            got.add(decoder.orderRef() + " " + decoder.time() + " " + decoder.instrumentId() + " " + decoder.side() + " " + decoder.quantity() + " " + decoder.limitPrice() + " " + decoder.rule());
        });
        // Defines the instruments, whose messages were made before there was a service.
        byte[] defined = in.all.toByteArray();
        for (int at = 0; at < defined.length; ) {
            int length = new UnsafeBuffer(defined).getInt(at);
            service.onMessage(new UnsafeBuffer(defined), at + 4, length);
            at += 4 + length;
        }
        service.load(text.toString());
        in.service = service;

        var names = new HashMap<String, Integer>();
        for (int i = 0; i < instruments; i++) names.put("S" + i + "@XSTO", i);
        var rules = new RuleReader(names, "SEK").read(text.toString());
        var evaluators = rules.stream().map(Interpreter::new).toArray(Evaluator[]::new);
        var wanted = new ArrayList<String>();
        long[] ref = {0};
        // The model's engine rounds its limits here, in the plainest way, before the safety limits.
        var limited = new Evaluator[evaluators.length];
        for (int r = 0; r < limited.length; r++) {
            var e = evaluators[r];
            boolean buy = rules.get(r).buy();
            limited[r] = new Evaluator() {
                @Override public boolean test(Values t) { return e.test(t); }
                @Override public long limit(Values t, long tickSize) {
                    long limit = e.limit(t, 1);
                    if (limit == MISSING) return limit;
                    long size = limit < 100 * SEK ? 10 : limit < 101 * SEK ? 50 : 100;
                    while (limit % size != 0) limit += buy ? -1 : 1;
                    return limit;
                }
            };
        }
        var engine = new Engine(rules, limited, instruments, 1, (r, i, buy, q, limit) ->
                wanted.add(++ref[0] + " " + in.time + " " + ids[i] + " " + (buy ? Side.BUY : Side.SELL) + " " + q + " " + limit + " " + rules.get(r).name()), new Safety());
        int[] uses = new int[instruments];
        for (var r : rules) for (int i : r.instruments()) uses[i] |= Measure.usedBy(r);

        var states = new State[instruments];
        for (int i = 0; i < instruments; i++) states[i] = new State();
        var touched = new LinkedHashSet<Integer>();
        long nextId = 1;
        boolean ownQuotes = quotes == Orders.OWN;
        long middle = 100 * SEK;
        for (int day = 0; day < 3; day++) {
            var date = DAY.plusDays(day);
            in.time = Engine.nanos(date.atTime(8, 55).atZone(ZoneId.of("Europe/Stockholm")));
            in.day(date);
            engine.startDay(date);
            ref[0] = 0;
            touched.clear();
            for (var s : states) {
                s.clear(true);
                s.before = s.values(ownQuotes);
            }
            for (int n = 0; n < 12_000; n++) {
                in.time += random.nextInt(5) == 0 ? random.nextLong(10_000_000_000L) : random.nextInt(1_000);
                int i = random.nextInt(instruments);
                var s = states[i];
                long id = ids[i];
                boolean end = random.nextInt(4) > 0, used = uses[i] != 0;
                boolean usesBook = (uses[i] & Measure.bits(Measure.Input.ORDERS)) != 0;
                boolean hasAll = usesBook && !ownQuotes, hasOwn = used && (ownBooks || usesBook && ownQuotes);
                middle = Math.max(95 * SEK, Math.min(105 * SEK, middle + 10 * (random.nextInt(21) - 10)));
                long price = middle + 50 * (random.nextInt(41) - 20);
                long quantity = 1 + random.nextInt(100);
                int kind = random.nextInt(100);
                // An order of this instrument that is in the market, as far as the model knows.
                var known = hasAll ? s.all : s.own;
                Long some = known.isEmpty() ? null : new ArrayList<>(known.keySet()).get(random.nextInt(known.size()));
                boolean many = known.size() > 40;
                if (kind < 45 && !(many && some != null)) {
                    var side = random.nextBoolean() ? Side.BUY : Side.SELL;
                    long origin = new long[] {0, DESK, SYSTEM, OTHER}[random.nextInt(4)];
                    if (random.nextInt(2_000) == 0) quantity = 0;
                    long newId = some != null && random.nextInt(2_000) == 0 ? some : nextId++;
                    in.add(id, newId, side, price, quantity, origin, end);
                    boolean own = origin == DESK || origin == SYSTEM;
                    var o = new Order(i, side, price, quantity, own);
                    if (hasAll) {
                        if (quantity == 0 || s.all.containsKey(newId)) s.allWrong = true;
                        else s.all.put(newId, o);
                    }
                    if (hasOwn && own) {
                        if (quantity == 0 || s.own.containsKey(newId)) s.ownWrong = true;
                        else s.own.put(newId, o);
                    }
                } else if (kind < 75 && some != null) {
                    var o = known.get(some);
                    int what = many ? 1 : random.nextInt(3);
                    long oldId = random.nextInt(3_000) == 0 ? 1L << 40 : some;
                    if (what == 0) {
                        long q = random.nextInt(2_000) == 0 ? o.quantity + 1 : 1 + random.nextLong(o.quantity);
                        in.reduce(id, oldId, q, end);
                        for (var book : List.of(s.all, s.own)) {
                            if (book == s.all ? !hasAll : !hasOwn) continue;
                            var old = book.get(oldId);
                            if (old == null ? book == s.all : q > old.quantity) {
                                if (book == s.all) s.allWrong = true;
                                else s.ownWrong = true;
                            } else if (old != null) {
                                if (q == old.quantity) book.remove(oldId);
                                else book.put(oldId, new Order(i, old.side, old.price, old.quantity - q, old.own));
                            }
                        }
                    } else if (what == 1) {
                        in.remove(id, oldId, end);
                        if (hasAll && s.all.remove(oldId) == null) s.allWrong = true;
                        s.own.remove(oldId);
                    } else {
                        long newId = random.nextInt(3) == 0 ? oldId : nextId++;
                        in.replace(id, oldId, newId, price, quantity, end);
                        for (var book : List.of(s.all, s.own)) {
                            if (book == s.all ? !hasAll : !hasOwn) continue;
                            var old = book.remove(oldId);
                            if (old != null) book.put(newId, new Order(i, old.side, price, quantity, old.own));
                            else if (book == s.all) s.allWrong = true;
                        }
                    }
                } else if (kind < 96) {
                    long[] origins = {0, 0, 0, DESK, SYSTEM, OTHER};
                    long buyer = origins[random.nextInt(6)], seller = origins[random.nextInt(6)];
                    boolean last = random.nextInt(5) > 0, counts = random.nextInt(5) > 0, cancel = random.nextInt(12) == 0;
                    if (random.nextInt(2_000) == 0) quantity = -quantity;
                    if (cancel) in.cancel(id, price, quantity, buyer, seller, counts, end);
                    else in.trade(id, price, quantity, buyer, seller, last, counts, end);
                    if (quantity <= 0) {
                        s.totalsKnown = false;
                        s.position = MISSING;
                    } else {
                        int sign = cancel ? -1 : 1;
                        if (last && !cancel) s.last = price;
                        if (counts) {
                            s.volume += sign * quantity;
                            s.turnover += sign * quantity * price;
                            if (s.volume < 0) s.totalsKnown = false;
                        }
                        long change = (buyer == DESK || buyer == SYSTEM ? quantity : 0) - (seller == DESK || seller == SYSTEM ? quantity : 0);
                        if (s.position != MISSING) s.position += sign * change;
                    }
                } else if (kind < 98) {
                    s.position = random.nextInt(400) - 100;
                    in.position(id, s.position, end);
                } else if (random.nextInt(4) == 0) {
                    s.clear(false);
                    s.position = MISSING;
                    in.reset(id, end);
                } else if (random.nextInt(3) > 0) {
                    s.complete = true;
                    in.complete(id, end);
                } else {
                    s.last = random.nextInt(4) == 0 ? MISSING : price;
                    s.volume = random.nextInt(20_000);
                    s.turnover = s.volume * (price - 20) + random.nextInt(100);
                    s.totalsKnown = true;
                    in.totals(id, s.last, s.volume, s.turnover, end);
                }
                if (used) touched.add(i);
                if (!end) continue;
                for (int j : touched) {
                    var v = states[j].values(ownQuotes);
                    boolean changed = false;
                    var t = new Values();
                    t.instrument = j;
                    for (int f = 0; f < 7; f++) {
                        t.set(f, v[f]);
                        changed |= (uses[j] >> f & 1) != 0 && v[f] != states[j].before[f];
                    }
                    states[j].before = v;
                    if (changed) engine.onUpdate(in.time, t);
                }
                touched.clear();
                if (!got.equals(wanted)) {
                    int k = 0;
                    while (k < Math.min(got.size(), wanted.size()) && got.get(k).equals(wanted.get(k))) k++;
                    throw new AssertionError("seed " + seed + ", day " + day + ", message " + n + ": got " + got.subList(k, got.size()) + ", not " + wanted.subList(k, wanted.size()));
                }
                checks++;
                if (got.size() > 100) {
                    got.clear();
                    wanted.clear();
                }
            }
        }
        if (keep) golden(quotes + "-" + ownBooks, in, text.toString(), orders.toByteArray(), service);
        check(service.refused() > 0, "no errors were tried");
        return orders.size() / 60;
    }

    /** The name says how to set up the service: whose orders are quoted, and whether it keeps the own books. */
    private static void golden(String name, Messages in, String rules, byte[] orders, RuleService service) throws IOException {
        if (GOLDEN == null) return;
        var folder = Files.createDirectories(Path.of(GOLDEN, "service"));
        Files.write(folder.resolve(name + ".in"), in.all.toByteArray());
        Files.writeString(folder.resolve(name + ".rules"), rules);
        Files.write(folder.resolve(name + ".out"), orders);
        Files.writeString(folder.resolve(name + ".counts"), service.refused() + " " + service.unknownOrders() + "\n");
    }

    public static void main(String[] args) throws IOException {
        measures();
        books();
        unrounded();
        positions();
        restart();
        errors();
        failingOutput();
        for (int i = 0; i < fixtures.size(); i++) {
            var f = fixtures.get(i);
            if (f.stopped) continue;  // the messages do not show it
            var orders = new ByteArrayOutputStream();
            for (var o : f.raw) record(orders, new UnsafeBuffer(o), 0, o.length);
            golden(f.quotes + "-false-case" + i, f.in, f.rules, orders.toByteArray(), f.service);
        }
        long seed = args.length > 0 ? Long.parseLong(args[0]) : 1;
        for (int round = 0; round < 4; round++)
            for (var quotes : Orders.values())
                for (boolean own : new boolean[] {false, true}) {
                    // The first round is what the C++ version is compared with.
                    int orders = random(seed + round, quotes, own, round == 0);
                    if (round == 0) System.out.println("service with quotes from " + quotes + (own ? " and own books" : "") + ": about " + orders + " orders");
                    check(orders > 200, "too few orders to show anything: " + orders);
                }
        System.out.println(checks + " service checks passed");
    }
}
