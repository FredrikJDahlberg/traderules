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
    private static final int PER_SECOND = 5;              // low, so that the random messages reach them;
    private static final long DAILY_VALUE = 1_000_000;    // the C++ version's test has the same
    private static final long RANDOM_VALUE = 300_000;     // the daily value for the random messages
    private static final int LAST_AGE = 120, QUOTE_AGE = 15;  // in seconds, for the random messages
    private static int checks;
    private static long overRate, overValue;  // of all random messages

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
        void phase(long instrument, Phase phase, boolean end) { phase(instrument, phase.value(), end); }
        void phase(long instrument, int phase, boolean end) {
            var e = new TradingPhaseEncoder().wrapAndApplyHeader(buffer, 0, header).time(time).instrumentId(instrument);
            e.flags().clear().endOfEvent(end);
            buffer.putByte(MessageHeaderEncoder.ENCODED_LENGTH + TradingPhaseEncoder.phaseEncodingOffset(), (byte) phase);
            sent(TradingPhaseEncoder.BLOCK_LENGTH);
        }
        void update(long instrument, long ref, long open, boolean end) {
            var e = new OrderUpdateEncoder().wrapAndApplyHeader(buffer, 0, header).time(time).orderRef(ref).openQuantity(open).instrumentId(instrument);
            e.flags().clear().endOfEvent(end);
            sent(OrderUpdateEncoder.BLOCK_LENGTH);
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
        void totals(long instrument, long last, long volume, long turnover, boolean end) { totals(instrument, last, time, volume, turnover, end); }
        void totals(long instrument, long last, long lastTime, long volume, long turnover, boolean end) {
            var e = new DayTotalsEncoder().wrapAndApplyHeader(buffer, 0, header).time(time).last(last).volume(volume).turnover(turnover)
                    .instrumentId(instrument).lastTime(lastTime);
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
            service = new RuleService(new Settings(quotes, false, new int[] {DESK, SYSTEM}, 400, PER_SECOND, DAILY_VALUE, 1_800, 600), safety, (b, offset, length) -> {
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
            day(DAY);
            fixtures.add(this);
        }
        /** Starts a day with all instruments in continuous trading. */
        void day(LocalDate day) {
            in.day(day);
            for (int i = 1; i <= 4; i++) in.phase(i, Phase.CONTINUOUS, true);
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
        f.expect("a phase that is unknown since the reset");
        f.in.phase(1, Phase.CONTINUOUS, true);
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
        f.day(DAY);
        f.in.trade(1, 90 * SEK, 1, DESK, 0, true, true, true);
        f.expect("the position stays over a new day", "1 1 BUY 5 900000 p");
    }

    private static void phases() {
        var f = new Fixture(rule("s", "XSTO", "ERICB", "spread <= 0.10 SEK", "buy { quantity: 5 shares, limit: ask }", MINUTE)
                + rule("l", "XSTO", "VOLVB", "last price < 90 SEK", "buy { quantity: 5 shares, limit: last price }", MINUTE));
        f.in.trade(1, 100 * SEK, 1, 0, 0, true, true, true);
        f.in.phase(1, Phase.AUCTION, true);
        f.in.add(1, 1, Side.SELL, 100 * SEK, 10, 0, true);
        f.in.add(1, 2, Side.BUY, 101 * SEK, 10, 0, true);
        f.expect("a crossed book in an auction");
        f.in.reduce(1, 1, 10, false);
        f.in.reduce(1, 2, 10, false);
        f.in.add(1, 3, Side.SELL, 100 * SEK + 500, 10, 0, false);
        f.in.add(1, 4, Side.BUY, 100 * SEK, 10, 0, false);
        f.in.phase(1, Phase.CONTINUOUS, true);
        f.expect("the end of the auction", "1 1 BUY 5 1000500 s");
        f.in.time += 60_000_000_000L;
        f.in.phase(1, Phase.CONTINUOUS, true);
        f.expect("the same phase again");

        for (var phase : new Phase[] {Phase.CLOSED, Phase.HALTED}) {
            f.in.phase(2, phase, true);
            f.in.trade(2, 89 * SEK, 1, 0, 0, true, true, true);
            f.expect("a price while " + phase);
            f.in.phase(1, Phase.AUCTION, true);
            f.in.phase(2, Phase.CONTINUOUS, true);
            f.expect("the price is acted on when trading starts", (phase == Phase.CLOSED ? 2 : 3) + " 2 BUY 5 890000 l");
            f.in.time += 60_000_000_000L;
        }
        f.in.phase(2, 9, true);
        equal(f.service.refused(), 1L, "a phase that does not exist");
        f.in.trade(2, 88 * SEK, 1, 0, 0, true, true, true);
        f.expect("an unknown phase is not trading");
        f.in.day(DAY);
        f.in.trade(2, 88 * SEK, 1, 0, 0, true, true, true);
        f.expect("the phase is unknown on a new day");
    }

    private static void windows() {
        String then = "buy { quantity: 5 shares, limit: last price }", when = "last price < 90 SEK";
        var f = new Fixture(rule("a", "XSTO", "VOLVB, ERICB", when, then, "1") + rule("b", "XSTO", "ERICB", when, then, "1").replace("09:00", "11:30")
                + rule("c", "XSTO", "NOTICK", when, then, "1") + rule("d", "XSTO", "ERICB", "last price > 90 SEK", then, "1").replace("09:00", "11:30"));
        f.in.time = Messages.at(8, 59);
        f.day(DAY);
        f.in.trade(1, 89 * SEK, 1, 0, 0, true, true, true);
        f.in.trade(2, 89 * SEK, 1, 0, 0, true, true, true);
        f.in.trade(4, 89 * SEK, 1, 0, 0, true, true, true);
        f.in.phase(4, Phase.HALTED, true);
        f.in.time = Messages.at(9, 0) - 1;
        f.in.trade(77, 1, 1, 0, 0, true, true, true);
        f.expect("just before the windows open");
        f.in.time++;
        f.in.trade(77, 1, 1, 0, 0, true, true, false);
        f.expect("an event that has not ended");
        f.in.trade(2, 89 * SEK, 1, 0, 0, true, true, true);
        f.expect("true when the window opens; first the instrument that the event is about", "1 2 BUY 5 890000 a", "2 1 BUY 5 890000 a");
        f.in.phase(4, Phase.CONTINUOUS, true);
        f.expect("a halt that lasts past the opening", "3 4 BUY 5 890000 c");
        f.in.trade(77, 1, 1, 0, 0, true, true, true);
        f.expect("only once");
        // At 11:30 the last price is too old, and it is not used just because a window opens.
        f.in.time = Messages.at(11, 30);
        f.in.trade(77, 1, 1, 0, 0, true, true, true);
        f.expect("an old price when a window opens");
        f.in.trade(1, 89 * SEK, 1, 0, 0, true, true, true);
        f.expect("a new one", "4 1 BUY 5 890000 b");

        // A start during the day: the windows are open already, and the orders are not sent again.
        var g = new Fixture(f.rules);
        g.in.time = Messages.at(8, 59);
        g.in.day(DAY);
        for (var o : f.raw) feed(g, o);
        g.in.time = Messages.at(11, 31);
        g.in.phase(1, Phase.CONTINUOUS, true);
        g.in.trade(1, 89 * SEK, 1, 0, 0, true, true, true);
        g.expect("what was sent before the restart");
        g.in.trade(1, 91 * SEK, 1, 0, 0, true, true, true);
        g.expect("what was not", "5 1 BUY 5 910000 d");
    }

    private static void oldValues() {
        final long second = 1_000_000_000L;
        String then = "buy { quantity: 5 shares, limit: last price }";
        var f = new Fixture(rule("q", "XSTO", "ERICB", "bid > 1 SEK", then, MINUTE));
        long start = f.in.time;
        f.in.trade(1, 90 * SEK, 1, 0, 0, true, true, true);
        f.in.add(1, 1, Side.BUY, 80 * SEK, 10, 0, true);
        f.expect("new values", "1 1 BUY 5 900000 q");
        f.in.time = start + 1_800 * second;
        f.in.add(1, 2, Side.BUY, 81 * SEK, 10, 0, true);
        f.expect("a last price of just the largest age", "2 1 BUY 5 900000 q");
        f.in.time += 60 * second;
        f.in.add(1, 3, Side.BUY, 82 * SEK, 10, 0, true);
        f.in.trade(1, 90 * SEK, 1, 0, 0, false, true, true);
        f.in.cancel(1, 90 * SEK, 1, 0, 0, true, true);
        f.expect("a last price that is too old, and trades that do not set it");
        f.in.trade(1, 90 * SEK, 1, 0, 0, true, true, true);
        f.expect("the same price again", "3 1 BUY 5 900000 q");

        f.in.time += 600 * second;
        f.in.trade(1, 91 * SEK, 1, 0, 0, true, true, true);
        f.expect("a bid of just the largest age", "4 1 BUY 5 910000 q");
        f.in.time += 60 * second;
        f.in.trade(1, 92 * SEK, 1, 0, 0, true, true, true);
        f.expect("a bid that is too old");
        f.in.add(1, 4, Side.BUY, 70 * SEK, 10, 0, true);
        f.expect("an order behind the best shows that the bid is still right", "5 1 BUY 5 920000 q");

        long[][] times = {{f.in.time, 0}, {f.in.time + 60 * second - 1_801 * second, 1}, {MISSING, 1}};
        for (long[] t : times) {
            f.in.time = f.in.time + 60 * second;
            f.in.totals(1, 90 * SEK, t[0], 1, 1, true);
            f.in.add(1, f.in.time, Side.BUY, 83 * SEK + f.in.time % 7, 10, 0, true);
            check(f.orders.size() == 1 - t[1], "the age of the last price in the day's totals: " + f.orders);
            f.orders.clear();
        }
        // The totals of version 0 have no time for the last price, but the volume is used.
        var g = new Fixture(rule("v", "XSTO", "ERICB", "today.volume > 7 shares", then, "1"));
        int length = DayTotalsEncoder.lastTimeEncodingOffset();
        new DayTotalsEncoder().wrapAndApplyHeader(g.in.buffer, 0, g.in.header).time(g.in.time).last(90 * SEK).volume(8).turnover(8).instrumentId(1).flags().clear().endOfEvent(true);
        g.in.header.wrap(g.in.buffer, 0).version(0).blockLength(length);
        g.in.sent(length);
        g.expect("a last price without a time");
        g.in.header.wrap(g.in.buffer, 0).version(1);
        g.in.sent(length);
        equal(g.service.refused(), 1L, "version 1 is longer");
        g.in.trade(1, 90 * SEK, 1, 0, 0, true, false, true);
        g.expect("the volume of version 0", "1 1 BUY 5 900000 v");

        f = new Fixture(rule("q", "XSTO", "ERICB", "bid > 1 SEK", then, MINUTE));
        f.in.add(1, 1, Side.BUY, 80 * SEK, 10, 0, true);
        f.in.time += 24 * 3_600 * second;
        f.day(DAY.plusDays(1));
        f.in.trade(1, 90 * SEK, 1, 0, 0, true, true, true);
        f.expect("yesterday's bid");

        for (int[] bad : new int[][] {{0, 1}, {1, 0}, {86_401, 1}, {1, 86_401}}) {
            try {
                new RuleService(new Settings(Orders.ALL, false, new int[0], 10, 1, 1, bad[0], bad[1]), new Safety(), (b, o, l) -> { });
            } catch (IllegalArgumentException e) {
                checks++;
                continue;
            }
            throw new AssertionError("ages " + Arrays.toString(bad));
        }
    }

    private static void sharedLimits() {
        // 5 orders in any one second, of whatever rule and instrument.
        String then = "buy { quantity: 1 shares, limit: last price }", some = "";
        for (int r = 0; r < 4; r++) some += rule("r" + r, "XSTO", "ERICB, VOLVB", "last price > 1 SEK", then, "1");
        var f = new Fixture(some);
        f.in.trade(1, 90 * SEK, 1, 0, 0, true, true, true);
        f.expect("4 orders", "1 1 BUY 1 900000 r0", "2 1 BUY 1 900000 r1", "3 1 BUY 1 900000 r2", "4 1 BUY 1 900000 r3");
        f.in.time += 400_000_000;
        f.in.trade(2, 90 * SEK, 1, 0, 0, true, true, true);
        f.expect("the fifth in a second", "5 2 BUY 1 900000 r0");
        equal(f.service.overRate(), 3L, "too many orders");
        f.in.time += 599_999_999;
        f.in.trade(2, 91 * SEK, 1, 0, 0, true, true, true);
        f.expect("just less than a second");
        f.in.time += 1;
        f.in.trade(2, 92 * SEK, 1, 0, 0, true, true, true);
        f.expect("a second, and the refused orders did not count", "6 2 BUY 1 920000 r1", "7 2 BUY 1 920000 r2", "8 2 BUY 1 920000 r3");

        // A value of 1,000,000 a day in each currency.
        String buy = "buy { quantity: 4000 shares, limit: last price }", sell = "sell { quantity: 6000 shares, limit: last price }";
        String rules = rule("b", "XSTO", "ERICB", "last price > 1 SEK", buy, "2, 1 minutes apart") + rule("s", "XSTO", "VOLVB", "last price > 1 SEK", sell, "1")
                + rule("e", "XSTO", "NOKIA", "last price > 1 EUR", sell, "1") + rule("one", "XSTO", "VOLVB", "today.volume > 1 shares",
                "buy { quantity: 1 shares, limit: last price }", "1");
        f = new Fixture(rules);
        f.in.trade(1, 100 * SEK, 1, 0, 0, true, true, true);
        f.expect("400,000", "1 1 BUY 4000 1000000 b");
        f.in.trade(2, 100 * SEK + 100, 1, 0, 0, true, true, true);
        f.expect("600,060 more is too much");
        equal(f.service.overValue(), 1L, "too much value");
        f.in.trade(2, 100 * SEK, 1, 0, 0, true, false, true);
        f.expect("exactly the limit", "2 2 SELL 6000 1000000 s");
        f.in.trade(2, 1 * SEK, 5, 0, 0, true, true, true);
        f.expect("nothing is left, not even for 1 share of another rule");
        f.in.trade(3, 100 * SEK, 1, 0, 0, true, true, true);
        f.expect("another currency has its own limit", "3 3 SELL 6000 1000000 e");

        // The orders before a restart count, also of a rule and an instrument that are no longer used.
        var g = new Fixture(rule("new", "XSTO", "ERICB", "last price > 1 SEK", "buy { quantity: 1 shares, limit: last price }", "1"));
        for (var o : f.raw) feed(g, o);
        g.in.time += 60_000_000_000L;
        g.in.trade(1, 100 * SEK, 1, 0, 0, true, true, true);
        g.expect("the day's value is used up since before the restart");
        g.in.time += 24 * 3_600_000_000_000L;
        g.day(DAY.plusDays(1));
        g.in.trade(1, 100 * SEK, 1, 0, 0, true, true, true);
        g.expect("a new day", "1 1 BUY 1 1000000 new");

        for (long[] bad : new long[][] {{0, 1}, {1, 0}, {1_000_001, 1}, {1, Long.MAX_VALUE / 10_000 + 1}}) {
            try {
                new SharedLimits((int) bad[0], bad[1], 1);
            } catch (IllegalArgumentException e) {
                checks++;
                continue;
            }
            throw new AssertionError("limits " + Arrays.toString(bad));
        }
        var limits = new SharedLimits(1, 1, 1);
        limits.sent(0, Safety.MAX_VALUE, Safety.MAX_VALUE, 0);
        check(!limits.allowsValue(0, 1, 1), "an earlier order of enormous value leaves nothing");
    }

    private static void openOrders() {
        String rules = rule("o", "XSTO", "ERICB", "position < 100 shares and open orders = 0 shares", "buy { quantity: 100 shares, limit: last price }", MINUTE);
        var f = new Fixture(rules);
        f.in.position(1, 0, true);
        f.in.trade(1, 90 * SEK, 1, 0, 0, true, true, true);
        f.expect("nothing is open", "1 1 BUY 100 900000 o");
        for (int i = 1; i < 5; i++) {
            f.in.time += 60_000_000_000L;
            f.in.position(1, i, true);
        }
        f.expect("the order is open, and nothing is filled");
        f.in.update(1, 1, 60, true);
        f.expect("60 shares are left");
        f.in.update(1, 1, 80, true);
        f.in.update(1, 1, 0, true);
        f.expect("the rest is cancelled", "2 1 BUY 100 900000 o");
        f.in.time += 60_000_000_000L;
        f.in.update(1, 1, 0, true);
        f.in.update(2, 2, 0, true);
        equal(f.service.refused(), 0L, "an update that comes back, or of an instrument that no rule uses");
        f.in.update(1, 3, 0, true);
        f.in.update(1, 2, -1, true);
        equal(f.service.refused(), 2L, "an order that was never sent, and a negative quantity");
        f.in.reset(1, true);
        f.in.position(1, 0, false);
        f.in.totals(1, 90 * SEK, 1, 1, false);
        f.in.phase(1, Phase.CONTINUOUS, false);
        f.in.complete(1, true);
        f.expect("the order is still open after a reset");
        f.in.trade(1, 90 * SEK, 100, DESK, 0, true, true, false);
        f.in.update(1, 2, 0, true);
        f.expect("filled: the position and the open order change in one event");

        // After a restart the orders and their updates are read again. The first is done and the second open.
        var g = new Fixture(rules);
        for (var o : f.raw) feed(g, o);
        g.in.update(1, 1, 0, true);
        g.in.time = f.in.time;
        g.in.position(1, 0, true);
        g.in.trade(1, 90 * SEK, 1, 0, 0, true, true, true);
        g.expect("an order from before the restart is open");
        g.in.update(1, 2, 0, true);
        g.expect("and then it is not", "3 1 BUY 100 900000 o");
        g.in.time += 24 * 3_600_000_000_000L;
        g.day(DAY.plusDays(1));
        g.in.trade(1, 90 * SEK, 1, 0, 0, true, true, true);
        g.expect("nothing is open on a new day", "1 1 BUY 100 900000 o");

        // Two rules in one event see the same values, and what they sent counts from the next event.
        f = new Fixture(rule("a", "XSTO", "ERICB", "open orders < 5 shares", "buy { quantity: 5 shares, limit: last price }", MINUTE)
                + rule("b", "XSTO", "ERICB", "open orders < 5 shares", "buy { quantity: 6 shares, limit: last price }", MINUTE)
                + rule("c", "XSTO", "ERICB", "open orders = 11 shares", "sell { quantity: 7 shares, limit: last price }", MINUTE));
        f.in.trade(1, 90 * SEK, 1, 0, 0, true, true, true);
        f.expect("two rules in one event", "1 1 BUY 5 900000 a", "2 1 BUY 6 900000 b");
        f.in.trade(1, 90 * SEK, 1, 0, 0, true, true, true);
        f.expect("what they sent, at the same price", "3 1 SELL 7 900000 c");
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
        f.day(DAY);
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
        var s = new RuleService(new Settings(Orders.ALL, false, new int[0], 10, PER_SECOND, DAILY_VALUE, 60, 60), new Safety(), (b, o, l) -> {
            if (fail[0]) throw new IllegalStateException("output");
            sent.add(d.wrapAndApplyHeader(b, o, new MessageHeaderDecoder()).instrumentId());
        });
        in.service = s;
        in.currency(1, "SEK");
        in.instrument(1, 1, "XSTO", "ERICB", 0, 100);
        in.instrument(2, 1, "XSTO", "VOLVB", 0, 100);
        s.load(rule("a", "XSTO", "ERICB, VOLVB", "last price > 1 SEK", "buy { quantity: 5 shares, limit: last price }", "1"));
        in.day(DAY);
        in.phase(1, Phase.CONTINUOUS, true);
        in.phase(2, Phase.CONTINUOUS, true);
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
        final Map<Long, Long> open = new TreeMap<>();  // of the orders sent, which a reset does not change
        boolean complete, allWrong, ownWrong, totalsKnown, trading, due;
        long last = MISSING, position = MISSING;
        long lastTime, quoteTime;
        long volume, turnover;
        long[] before;

        void clear(boolean complete) {
            all.clear();
            own.clear();
            this.complete = totalsKnown = complete;
            allWrong = ownWrong = trading = due = false;
            last = lastTime = quoteTime = MISSING;
            volume = turnover = 0;
        }

        long[] values(boolean ownQuotes, long now) {
            long[] v = new long[Values.FIELDS.length];
            Arrays.fill(v, MISSING);
            v[7] = open.values().stream().mapToLong(q -> q).sum();
            if (!complete) return v;
            if (lastTime >= now - LAST_AGE * 1_000_000_000L) v[0] = last;
            if (quoteTime >= now - QUOTE_AGE * 1_000_000_000L && (ownQuotes ? !ownWrong : !allWrong)) {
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
        String[] operands = {"last price", "bid", "ask", "today.vwap", "spread", "position", "today.volume", "open orders"};
        var text = new StringBuilder();
        for (int r = 0; r < 24; r++) {
            var when = new StringBuilder();
            for (int k = random.nextInt(3); k >= 0; k--) {
                String op = random.nextBoolean() ? " < " : " >= ";
                int a = random.nextInt(8);
                if (a < 4) when.append("0.").append(random.nextInt(90) + 10).append(random.nextBoolean() ? " % above " : " % below ").append(operands[a]).append(op).append(operands[random.nextInt(4)]);
                else if (a == 4) when.append("spread").append(op).append("0.").append(random.nextInt(9) + 1).append(" SEK");
                else when.append(operands[a]).append(op).append(random.nextInt(a == 5 ? 300 : a == 6 ? 20_000 : 60)).append(" shares");
                if (k > 0) when.append(random.nextInt(3) == 0 ? " or " : " and ");
            }
            var names = new StringJoiner(", ");
            int first = random.nextInt(4);
            names.add("S" + first);
            if (random.nextBoolean()) names.add("S" + (first + 1) % 4);
            text.append(rule("r" + r, "XSTO", names.toString(), when.toString(), (random.nextBoolean() ? "buy" : "sell") + " { quantity: " + (r + 1)
                    + " shares, limit: 0." + (random.nextInt(90) + 10) + " % " + (random.nextBoolean() ? "above " : "below ") + operands[random.nextInt(4)] + " }",
                    "400, 1 minutes apart")
                    .replace("09:00", random.nextInt(3) == 0 ? "09:00" : String.format("%02d:%02d", 9 + random.nextInt(3), random.nextInt(60))));
        }
        var orders = new ByteArrayOutputStream();
        var got = new ArrayList<String>();
        var decoder = new NewOrderDecoder();
        var h = new MessageHeaderDecoder();
        var service = new RuleService(new Settings(quotes, ownBooks, new int[] {DESK, SYSTEM}, 400, PER_SECOND, RANDOM_VALUE, LAST_AGE, QUOTE_AGE), new Safety(), (b, o, l) -> {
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
        var states = new State[instruments];
        for (int i = 0; i < instruments; i++) states[i] = new State();
        var times = new ArrayList<Long>();  // of the day's orders
        long[] value = {0};                 // and their sum, all in one currency
        var engine = new Engine(rules, limited, instruments, 1, new Engine.OrderSink() {
            @Override public boolean allows(int i, long q, long limit, long time) {
                return value[0] + q * limit <= RANDOM_VALUE * SEK && times.stream().filter(t -> t > time - 1_000_000_000).count() < PER_SECOND;
            }
            @Override public void order(int r, int i, boolean buy, long q, long limit) {
                times.add(in.time);
                value[0] += q * limit;
                states[i].open.put(++ref[0], q);
                wanted.add(ref[0] + " " + in.time + " " + ids[i] + " " + (buy ? Side.BUY : Side.SELL) + " " + q + " " + limit + " " + rules.get(r).name());
            }
        }, new Safety());
        int[] uses = new int[instruments];
        for (var r : rules) for (int i : r.instruments()) uses[i] |= Measure.usedBy(r);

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
            value[0] = 0;
            times.clear();
            var closed = new ArrayList<long[]>();  // the times and instruments of windows that have not opened yet
            for (var r : rules) for (int i : r.instruments()) closed.add(new long[] {Engine.nanos(date.atTime(r.from()).atZone(r.zone())), i});
            closed.sort(Arrays::compare);
            touched.clear();
            for (var s : states) {
                s.clear(true);
                s.open.clear();
                s.before = s.values(ownQuotes, in.time);
                s.trading = true;
            }
            for (long id : ids) in.phase(id, Phase.CONTINUOUS, true);
            for (int n = 0; n < 12_000; n++) {
                in.time += random.nextInt(5) == 0 ? random.nextLong(10_000_000_000L) : random.nextInt(1_000);
                int i = random.nextInt(instruments);
                var s = states[i];
                long id = ids[i];
                boolean end = random.nextInt(4) > 0, used = uses[i] != 0, seen = used;  // whether a rule needs the message
                boolean usesBook = (uses[i] & Measure.bits(Measure.Input.ORDERS)) != 0;
                boolean hasAll = usesBook && !ownQuotes, hasOwn = used && (ownBooks || usesBook && ownQuotes);
                middle = Math.max(95 * SEK, Math.min(105 * SEK, middle + 10 * (random.nextInt(21) - 10)));
                long price = middle + 50 * (random.nextInt(41) - 20);
                long quantity = 1 + random.nextInt(100);
                int kind = random.nextInt(100);
                boolean tracked = (uses[i] & Measure.OPEN_ORDERS.bit()) != 0;
                // An order of this instrument that is in the market, as far as the model knows.
                var known = hasAll ? s.all : s.own;
                Long some = known.isEmpty() ? null : new ArrayList<>(known.keySet()).get(random.nextInt(known.size()));
                boolean many = known.size() > 40;
                if (kind < 45 && !(many && some != null)) {
                    seen = hasAll || hasOwn;
                    s.quoteTime = in.time;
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
                    seen = hasAll || hasOwn;
                    s.quoteTime = in.time;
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
                } else if (kind >= 75 && kind < 82 && !s.open.isEmpty()) {
                    seen = tracked;
                    long number = new ArrayList<>(s.open.keySet()).get(random.nextInt(s.open.size()));
                    long left = s.open.get(number), open = random.nextBoolean() ? 0 : random.nextLong(left + 1);
                    int what = random.nextInt(60);
                    if (what == 0) open = -1;
                    if (what == 1) open = left + 1;       // an earlier update
                    if (what == 2) number = ref[0] + 1;   // never sent
                    if (what == 3) number = 1;            // often closed long ago
                    in.update(id, number, open, end);
                    Long old = s.open.get(number);
                    if (old != null && open >= 0 && open < old) {
                        if (open == 0) s.open.remove(number);
                        else s.open.put(number, open);
                    }
                } else if (kind == 82 || kind == 83) {
                    int phase = random.nextInt(3) > 0 ? Phase.CONTINUOUS.value() : random.nextInt(5);  // 4 does not exist
                    in.phase(id, phase, end);
                    boolean trading = phase == Phase.CONTINUOUS.value();
                    s.due |= trading && !s.trading;
                    s.trading = trading;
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
                        if (last && !cancel) {
                            s.last = price;
                            s.lastTime = in.time;
                        }
                        if (counts) {
                            s.volume += sign * quantity;
                            s.turnover += sign * quantity * price;
                            if (s.volume < 0) s.totalsKnown = false;
                        }
                        long change = (buyer == DESK || buyer == SYSTEM ? quantity : 0) - (seller == DESK || seller == SYSTEM ? quantity : 0);
                        if (s.position != MISSING) s.position += sign * change;
                    }
                } else if (kind < 98) {
                    seen = (uses[i] & Measure.POSITION.bit()) != 0;
                    s.position = random.nextInt(400) - 100;
                    in.position(id, s.position, end);
                } else if (random.nextInt(4) == 0) {
                    s.clear(false);
                    s.position = MISSING;
                    in.reset(id, end);
                } else if (random.nextInt(3) > 0) {
                    s.complete = true;
                    s.quoteTime = in.time;
                    in.complete(id, end);
                } else {
                    s.last = random.nextInt(4) == 0 ? MISSING : price;
                    s.volume = random.nextInt(20_000);
                    s.turnover = s.volume * (price - 20) + random.nextInt(100);
                    s.totalsKnown = true;
                    s.lastTime = new long[] {in.time, in.time - random.nextInt(2 * LAST_AGE) * 1_000_000_000L, MISSING}[random.nextInt(3)];
                    in.totals(id, s.last, s.lastTime, s.volume, s.turnover, end);
                }
                if (seen) touched.add(i);
                if (!end) continue;
                for (; !closed.isEmpty() && closed.getFirst()[0] <= in.time; closed.removeFirst()) {
                    int j = (int) closed.getFirst()[1];
                    touched.add(j);
                    states[j].due = true;
                }
                for (int j : touched) {
                    var v = states[j].values(ownQuotes, in.time);
                    boolean changed = false;
                    var t = new Values();
                    t.instrument = j;
                    for (int f = 0; f < v.length; f++) {
                        t.set(f, v[f]);
                        changed |= (uses[j] >> f & 1) != 0 && v[f] != states[j].before[f];
                    }
                    states[j].before = v;
                    states[j].due |= changed;
                    if (states[j].due && states[j].trading) {
                        states[j].due = false;
                        engine.onUpdate(in.time, t);
                    }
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
        overRate += service.overRate();
        overValue += service.overValue();
        return orders.size() / 60;
    }

    /** The name says how to set up the service: whose orders are quoted, and whether it keeps the own books. */
    private static void golden(String name, Messages in, String rules, byte[] orders, RuleService service) throws IOException {
        if (GOLDEN == null) return;
        var folder = Files.createDirectories(Path.of(GOLDEN, "service"));
        Files.write(folder.resolve(name + ".in"), in.all.toByteArray());
        Files.writeString(folder.resolve(name + ".rules"), rules);
        Files.write(folder.resolve(name + ".out"), orders);
        Files.writeString(folder.resolve(name + ".counts"), service.refused() + " " + service.unknownOrders() + " " + service.overRate() + " " + service.overValue() + "\n");
    }

    public static void main(String[] args) throws IOException {
        measures();
        books();
        unrounded();
        positions();
        phases();
        openOrders();
        sharedLimits();
        oldValues();
        windows();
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
        check(overRate > 0 && overValue > 0, "the shared limits were not reached: " + overRate + ", " + overValue);
        System.out.println(checks + " service checks passed");
    }
}
