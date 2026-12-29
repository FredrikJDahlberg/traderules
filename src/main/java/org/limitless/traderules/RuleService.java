package org.limitless.traderules;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.agrona.DirectBuffer;
import org.agrona.collections.Int2IntHashMap;
import org.agrona.concurrent.UnsafeBuffer;
import org.limitless.orderbook.Level;
import org.limitless.orderbook.OrderBook;
import org.limitless.orderbook.OrderStore;
import org.limitless.orderbook.Result;
import org.limitless.traderules.sbe.*;

/**
 * Runs rules on a stream of normalized messages (sbe-traderules.xml): keeps the instruments' order books and totals,
 * evaluates the rules when an event has changed a value that they use, and writes their orders as messages. The same as the
 * C++ version's RuleService: from the same messages both write the same bytes.
 *
 * First come the currencies and instruments, then load(), and then the rest. What no rule needs is not kept. For one
 * thread, except that any may press the stop button of Safety. Uses only the messages' time, never a clock.
 */
public final class RuleService {
    /** Whose orders make the bid and the ask that rules read. */
    public enum Orders { ALL, OWN }

    /** Takes a NewOrder with its header. The buffer is used again for the next one. */
    public interface Output {
        void onOrder(DirectBuffer buffer, int offset, int length);
    }

    /**
     * @param quotes whose orders make the bid and the ask
     * @param ownBooks whether to keep the books of the firm's own orders also if no rule needs them, for ownBook()
     * @param ownOrigins the desks or systems whose orders and trades are the firm's own here
     * @param maxOrders room for so many orders in the market at a time, and as many own ones
     */
    public record Settings(Orders quotes, boolean ownBooks, int[] ownOrigins, int maxOrders) { }

    private static final int TRADES = 1, ORDERS = 2, OWN_TRADES = 4;  // what an event has changed, or a rule needs
    private static final int BOOK_BITS = Measure.bits(Measure.Input.ORDERS), TOTAL_BITS = Measure.VWAP.bit() | Measure.VOLUME.bit();
    private static final int UNUSED = -1;

    /** Without tick sizes, limits are not rounded, as when the gateways do it. */
    private record Listing(long id, String name, String currency, TickSizes tickSizes) { }

    /** What is known of one instrument that rules use. */
    private static final class Market {
        int needs;          // by input
        int measures;       // that rules read, a bit for each
        OrderBook all, own; // or null
        boolean complete;   // false from a reset until all is known again
        boolean allBroken, ownBroken;  // a message did not fit the book, so it is wrong until the next reset
        boolean totalsKnown;
        long last = Values.MISSING, volume, turnover, position = Values.MISSING;
        int changed;        // by input, in this event
        final Values values = new Values();
    }

    private final Settings settings;
    private final Safety safety;
    private final Output output;
    private final Map<Integer, String> currencies = new HashMap<>();
    private final List<Listing> listings = new ArrayList<>();
    private final Int2IntHashMap numbers = new Int2IntHashMap(UNUSED);
    private Market[] markets;
    private int[] touched;  // the instruments that this event has changed
    private int touchedCount;
    private List<Rule> rules;
    private byte[][] names;
    private RuleRunner engine;
    private long time, orderRef;
    private long refused, unknownOrders;

    private final MessageHeaderDecoder header = new MessageHeaderDecoder();
    private final OrderAddedDecoder added = new OrderAddedDecoder();
    private final OrderReducedDecoder reduced = new OrderReducedDecoder();
    private final OrderRemovedDecoder removed = new OrderRemovedDecoder();
    private final OrderReplacedDecoder replaced = new OrderReplacedDecoder();
    private final TradeDecoder trade = new TradeDecoder();
    private final TradeCancelledDecoder cancelled = new TradeCancelledDecoder();
    private final PositionDecoder position = new PositionDecoder();
    private final MarketResetDecoder reset = new MarketResetDecoder();
    private final MarketCompleteDecoder complete = new MarketCompleteDecoder();
    private final DayTotalsDecoder totals = new DayTotalsDecoder();
    private final Level level = new Level();
    private final MessageHeaderEncoder orderHeader = new MessageHeaderEncoder();
    private final NewOrderEncoder order = new NewOrderEncoder();
    private UnsafeBuffer orderBuffer;

    public RuleService(Settings settings, Safety safety, Output output) {
        this.settings = settings;
        this.safety = java.util.Objects.requireNonNull(safety);
        this.output = output;
    }

    /** Reads the rules and compiles them, which is slow. Call it once, after the instruments' messages. */
    public void load(String text) {
        if (engine != null) throw new IllegalStateException("the rules are already loaded");
        var byName = new HashMap<String, Integer>();
        for (int i = 0; i < listings.size(); i++)
            if (byName.put(listings.get(i).name, i) != null) throw new IllegalArgumentException("two instruments are " + listings.get(i).name);
        rules = new RuleReader(byName, i -> listings.get(i).currency).read(text);
        names = rules.stream().map(r -> r.name().getBytes(StandardCharsets.UTF_8)).toArray(byte[][]::new);
        if (rules.stream().map(Rule::name).distinct().count() != names.length) throw new IllegalArgumentException("two rules have the same name");
        int longest = Arrays.stream(names).mapToInt(n -> n.length).max().orElse(0);
        if (longest > 1_000) throw new IllegalArgumentException("a rule's name is too long");
        orderBuffer = new UnsafeBuffer(new byte[MessageHeaderEncoder.ENCODED_LENGTH + NewOrderEncoder.BLOCK_LENGTH + NewOrderEncoder.ruleHeaderLength() + longest]);

        int count = listings.size();
        markets = new Market[count];
        touched = new int[count];
        for (Rule r : rules)
            for (int i : r.instruments()) {
                if (markets[i] == null) markets[i] = new Market();
                markets[i].measures |= Measure.usedBy(r);
            }
        OrderStore all = null, own = null;
        for (int i = 0; i < count; i++) {
            Market m = markets[i];
            if (m == null) continue;
            numbers.put((int) listings.get(i).id, i);
            m.values.instrument = i;
            boolean quotes = (m.measures & BOOK_BITS) != 0, ownOrders = settings.ownBooks || quotes && settings.quotes == Orders.OWN;
            m.needs = TRADES | (quotes || ownOrders ? ORDERS : 0) | ((m.measures & Measure.POSITION.bit()) != 0 ? OWN_TRADES : 0);
            if (quotes && settings.quotes == Orders.ALL) m.all = new OrderBook(all = all != null ? all : new OrderStore(settings.maxOrders));
            if (ownOrders) m.own = new OrderBook(own = own != null ? own : new OrderStore(settings.maxOrders));
            validate(m);
        }
        engine = new BatchEngine(rules, count, 1, this::send, new Values[0], safety, listings.stream().map(Listing::tickSizes).toArray(TickSizes[]::new));
    }

    /** The messages that could not be used, because they are damaged, unknown or impossible. */
    public long refused() { return refused; }

    /** The earlier orders whose rule or instrument is no longer there, so that they are counted for none. */
    public long unknownOrders() { return unknownOrders; }

    /** The book of the firm's own orders in an instrument, or null if there is none. Not valid after an error. */
    public OrderBook ownBook(int instrumentId) {
        Market m = find(instrumentId);
        return m == null ? null : m.own;
    }

    /**
     * Takes one message with its header. One that cannot be used is counted and otherwise ignored, but the values that it
     * should have changed are then missing until the next MarketReset, or DayTotals or Position.
     */
    public void onMessage(DirectBuffer buffer, int offset, int length) {
        if (length < MessageHeaderDecoder.ENCODED_LENGTH) {
            refused++;
            return;
        }
        header.wrap(buffer, offset);
        int block = header.blockLength(), version = header.version(), at = offset + MessageHeaderDecoder.ENCODED_LENGTH;
        int template = header.templateId();
        if (header.schemaId() != MessageHeaderDecoder.SCHEMA_ID || block < blockLength(template) || length < MessageHeaderDecoder.ENCODED_LENGTH + block) {
            refused++;
            return;
        }
        if (engine == null) {
            define(buffer, offset, length, template);
            return;
        }
        // An event may end with a message about an instrument that no rule uses.
        boolean end;
        switch (template) {
            case OrderAddedDecoder.TEMPLATE_ID -> {
                added.wrap(buffer, at, block, version);
                Market m = begin(added.time(), added.instrumentId(), ORDERS);
                if (m != null) add(m);
                end = added.flags().endOfEvent();
            }
            case OrderReducedDecoder.TEMPLATE_ID -> {
                reduced.wrap(buffer, at, block, version);
                Market m = begin(reduced.time(), reduced.instrumentId(), ORDERS);
                if (m != null) {
                    long id = reduced.orderId(), quantity = reduced.quantity();
                    if (m.all != null) check(m, m.all.reduce(id, quantity));
                    if (m.own != null) checkOwn(m, m.own.reduce(id, quantity));
                }
                end = reduced.flags().endOfEvent();
            }
            case OrderRemovedDecoder.TEMPLATE_ID -> {
                removed.wrap(buffer, at, block, version);
                Market m = begin(removed.time(), removed.instrumentId(), ORDERS);
                if (m != null) {
                    long id = removed.orderId();
                    if (m.all != null) check(m, m.all.remove(id));
                    if (m.own != null) checkOwn(m, m.own.remove(id));
                }
                end = removed.flags().endOfEvent();
            }
            case OrderReplacedDecoder.TEMPLATE_ID -> {
                replaced.wrap(buffer, at, block, version);
                Market m = begin(replaced.time(), replaced.instrumentId(), ORDERS);
                if (m != null) replace(m);
                end = replaced.flags().endOfEvent();
            }
            case TradeDecoder.TEMPLATE_ID -> {
                trade.wrap(buffer, at, block, version);
                Market m = begin(trade.time(), trade.instrumentId(), TRADES | OWN_TRADES);
                if (m != null) trade(m, trade.price(), trade.quantity(), trade.buyOrigin(), trade.sellOrigin(), trade.use().last(), trade.use().totals(), 1);
                end = trade.flags().endOfEvent();
            }
            case TradeCancelledDecoder.TEMPLATE_ID -> {
                cancelled.wrap(buffer, at, block, version);
                Market m = begin(cancelled.time(), cancelled.instrumentId(), TRADES | OWN_TRADES);
                if (m != null) trade(m, cancelled.price(), cancelled.quantity(), cancelled.buyOrigin(), cancelled.sellOrigin(), false, cancelled.use().totals(), -1);
                end = cancelled.flags().endOfEvent();
            }
            case PositionDecoder.TEMPLATE_ID -> {
                position.wrap(buffer, at, block, version);
                Market m = begin(position.time(), position.instrumentId(), OWN_TRADES);
                if (m != null) m.position = real(position.quantity()) ? position.quantity() : refuse();
                end = position.flags().endOfEvent();
            }
            case MarketResetDecoder.TEMPLATE_ID -> {
                reset.wrap(buffer, at, block, version);
                Market m = begin(reset.time(), reset.instrumentId(), TRADES | ORDERS | OWN_TRADES);
                if (m != null) {
                    clear(m, false);
                    m.position = Values.MISSING;
                }
                end = reset.flags().endOfEvent();
            }
            case MarketCompleteDecoder.TEMPLATE_ID -> {
                complete.wrap(buffer, at, block, version);
                Market m = begin(complete.time(), complete.instrumentId(), TRADES | ORDERS | OWN_TRADES);
                if (m != null) {
                    m.complete = true;
                    validate(m);
                }
                end = complete.flags().endOfEvent();
            }
            case DayTotalsDecoder.TEMPLATE_ID -> {
                totals.wrap(buffer, at, block, version);
                Market m = begin(totals.time(), totals.instrumentId(), TRADES);
                if (m != null) total(m);
                end = totals.flags().endOfEvent();
            }
            case StartOfDayDecoder.TEMPLATE_ID -> {
                startDay(buffer, offset);
                return;
            }
            case NewOrderDecoder.TEMPLATE_ID -> {
                recover(buffer, offset, length);
                return;
            }
            default -> {
                refused++;
                return;
            }
        }
        if (end) endOfEvent();
    }

    /** The least that a message must have, or more than any has if it is unknown. */
    private static int blockLength(int template) {
        return switch (template) {
            case CurrencyDecoder.TEMPLATE_ID -> CurrencyDecoder.BLOCK_LENGTH;
            case InstrumentDecoder.TEMPLATE_ID -> InstrumentDecoder.BLOCK_LENGTH;
            case StartOfDayDecoder.TEMPLATE_ID -> StartOfDayDecoder.BLOCK_LENGTH;
            case OrderAddedDecoder.TEMPLATE_ID -> OrderAddedDecoder.BLOCK_LENGTH;
            case OrderReducedDecoder.TEMPLATE_ID -> OrderReducedDecoder.BLOCK_LENGTH;
            case OrderRemovedDecoder.TEMPLATE_ID -> OrderRemovedDecoder.BLOCK_LENGTH;
            case OrderReplacedDecoder.TEMPLATE_ID -> OrderReplacedDecoder.BLOCK_LENGTH;
            case TradeDecoder.TEMPLATE_ID -> TradeDecoder.BLOCK_LENGTH;
            case TradeCancelledDecoder.TEMPLATE_ID -> TradeCancelledDecoder.BLOCK_LENGTH;
            case PositionDecoder.TEMPLATE_ID -> PositionDecoder.BLOCK_LENGTH;
            case MarketResetDecoder.TEMPLATE_ID -> MarketResetDecoder.BLOCK_LENGTH;
            case MarketCompleteDecoder.TEMPLATE_ID -> MarketCompleteDecoder.BLOCK_LENGTH;
            case DayTotalsDecoder.TEMPLATE_ID -> DayTotalsDecoder.BLOCK_LENGTH;
            case NewOrderDecoder.TEMPLATE_ID -> NewOrderDecoder.BLOCK_LENGTH;
            default -> Integer.MAX_VALUE;
        };
    }

    // Before the rules are loaded.

    private void define(DirectBuffer buffer, int offset, int length, int template) {
        if (template == CurrencyDecoder.TEMPLATE_ID) {
            var c = new CurrencyDecoder().wrapAndApplyHeader(buffer, offset, header);
            currencies.put(c.currencyId(), c.code());
        } else if (template == InstrumentDecoder.TEMPLATE_ID) {
            define(new InstrumentDecoder().wrapAndApplyHeader(buffer, offset, header), offset + length);
        } else {
            refused++;
        }
    }

    /** An instrument that cannot be used is refused, so that a rule that names it cannot be loaded. */
    private void define(InstrumentDecoder in, int end) {
        String currency = currencies.get(in.currencyId());
        long id = in.instrumentId();
        if (currency == null || listings.stream().anyMatch(l -> l.id == id) || in.limit() + GroupSizeEncodingDecoder.ENCODED_LENGTH > end) {
            refused++;
            return;
        }
        String name = in.symbol().strip() + "@" + in.market().strip();
        var sizes = in.tickSizes();
        int count = sizes.count();
        if (in.limit() + (long) count * sizes.actingBlockLength() > end || count > 0 && sizes.actingBlockLength() < InstrumentDecoder.TickSizesDecoder.sbeBlockLength()) {
            refused++;
            return;
        }
        long[] from = new long[count], size = new long[count];
        for (int i = 0; i < count; i++) {
            sizes.next();
            from[i] = sizes.fromPrice();
            size[i] = sizes.tickSize();
        }
        try {
            listings.add(new Listing(id, name, currency, count == 0 ? null : new TickSizes(from, size)));
        } catch (IllegalArgumentException e) {
            refused++;
        }
    }

    // The state of the market.

    private Market find(long instrumentId) {
        int number = numbers.get((int) instrumentId);
        return number == UNUSED ? null : markets[number];
    }

    /** Returns the instrument's market if a rule needs any of the inputs, which are then marked as changed, or null. */
    private Market begin(long time, long instrumentId, int inputs) {
        this.time = time;
        Market m = find(instrumentId);
        if (m == null || (m.needs & inputs) == 0) return null;
        if (m.changed == 0) touched[touchedCount++] = m.values.instrument;
        m.changed |= m.needs & inputs;
        return m;
    }

    private static boolean real(long v) { return v >= -Safety.MAX_VALUE && v <= Safety.MAX_VALUE; }

    private long refuse() {
        refused++;
        return Values.MISSING;
    }

    /** A message that does not fit the book means that the book is wrong, so its prices are missing until the next reset. */
    private void check(Market m, Result result) {
        if (result == Result.OK) return;
        refused++;
        m.allBroken = true;
        validate(m);
    }

    /** The messages do not say whose an earlier order is, so one that the own book does not have is another's. */
    private void checkOwn(Market m, Result result) {
        if (result == Result.OK || result == Result.UNKNOWN) return;
        refused++;
        m.ownBroken = true;
        validate(m);
    }

    private static void validate(Market m) {
        if (m.all != null) m.all.setValid(m.complete && !m.allBroken);
        if (m.own != null) m.own.setValid(m.complete && !m.ownBroken);
    }

    private boolean isOwn(long origin) {
        for (int own : settings.ownOrigins) if (own == (int) origin) return true;
        return false;
    }

    private void add(Market m) {
        long id = added.orderId(), price = added.price(), quantity = added.quantity();
        Side side = added.sideRaw() == 0 ? Side.BUY : added.sideRaw() == 1 ? Side.SELL : null;
        boolean good = side != null && real(price) && real(quantity);
        var bookSide = side == Side.BUY ? org.limitless.orderbook.Side.BID : org.limitless.orderbook.Side.ASK;
        if (m.all != null) check(m, good ? m.all.add(id, bookSide, price, quantity) : Result.QUANTITY);
        if (m.own != null && isOwn(added.origin())) checkOwn(m, good ? m.own.add(id, bookSide, price, quantity) : Result.QUANTITY);
    }

    private void replace(Market m) {
        long id = replaced.orderId(), newId = replaced.newOrderId(), price = replaced.price(), quantity = replaced.quantity();
        boolean good = real(price) && real(quantity);
        if (!good) quantity = 0;  // which the books refuse
        if (m.all != null) check(m, m.all.replace(id, newId, price, quantity));
        if (m.own != null) checkOwn(m, m.own.replace(id, newId, price, quantity));
    }

    private void trade(Market m, long price, long quantity, long buyer, long seller, boolean last, boolean counts, int sign) {
        if (!real(price) || !real(quantity) || quantity <= 0) {
            refused++;
            m.totalsKnown = false;  // the trade is missing in them
            m.position = Values.MISSING;
            return;
        }
        if (last) m.last = price;
        if (counts && m.totalsKnown && (m.measures & TOTAL_BITS) != 0) {
            try {
                m.turnover = Math.addExact(m.turnover, sign * Math.multiplyExact(price, quantity));
                m.volume += sign * quantity;
                if (!real(m.volume) || m.volume < 0) m.totalsKnown = false;
            } catch (ArithmeticException e) {
                m.totalsKnown = false;
            }
            if (!m.totalsKnown) refused++;
        }
        if (m.position != Values.MISSING) {
            if (isOwn(buyer)) m.position += sign * quantity;
            if (isOwn(seller)) m.position -= sign * quantity;
            if (!real(m.position)) m.position = refuse();
        }
    }

    private void total(Market m) {
        long last = totals.last(), volume = totals.volume(), turnover = totals.turnover();
        m.last = last == DayTotalsDecoder.lastNullValue() || real(last) ? last : refuse();
        m.totalsKnown = real(volume) && volume >= 0 && turnover != Long.MIN_VALUE;
        if (!m.totalsKnown) refused++;
        m.volume = volume;
        m.turnover = turnover;
    }

    private static void clear(Market m, boolean complete) {
        m.complete = m.totalsKnown = complete;
        m.last = Values.MISSING;
        m.volume = m.turnover = 0;
        m.allBroken = m.ownBroken = false;
        for (var book : new OrderBook[] {m.all, m.own})
            if (book != null && book.depth(org.limitless.orderbook.Side.BID) + book.depth(org.limitless.orderbook.Side.ASK) > 0) book.clear();
        validate(m);
    }

    private void startDay(DirectBuffer buffer, int offset) {
        var s = new StartOfDayDecoder().wrapAndApplyHeader(buffer, offset, header);
        LocalDate day;
        try {
            day = LocalDate.of(s.year(), s.month(), s.day());
        } catch (java.time.DateTimeException e) {
            refused++;
            return;
        }
        engine.startDay(day);
        orderRef = 0;
        touchedCount = 0;
        for (Market m : markets) {
            if (m == null) continue;
            m.changed = 0;
            clear(m, true);
            calculate(m, TRADES | ORDERS | OWN_TRADES);
        }
    }

    // The rules.

    /** Updates the values of what has changed, and returns whether any that a rule uses did. */
    private static boolean calculate(Market m, int inputs) {
        Values v = m.values;
        boolean changed = false;
        if ((inputs & TRADES) != 0) {
            // The safety limits need the last price whatever the rules use.
            long last = m.complete ? m.last : Values.MISSING;
            changed = v.last != last && (m.measures & Measure.LAST.bit()) != 0;
            v.last = last;
            if ((m.measures & TOTAL_BITS) != 0) {
                boolean known = m.complete && m.totalsKnown;
                long volume = known ? m.volume : Values.MISSING;
                changed |= v.volume != volume && (m.measures & Measure.VOLUME.bit()) != 0;
                v.volume = volume;
                if ((m.measures & Measure.VWAP.bit()) != 0) {
                    long vwap = known && volume > 0 ? Math.floorDiv(m.turnover, volume) : Values.MISSING;
                    changed |= v.vwap != vwap;
                    v.vwap = vwap;
                }
            }
        }
        if ((inputs & OWN_TRADES) != 0) {
            long position = m.complete ? m.position : Values.MISSING;
            changed |= v.position != position && (m.measures & Measure.POSITION.bit()) != 0;
            v.position = position;
        }
        return changed;
    }

    /** As calculate(), for the book. Most changes are behind the best prices, and then there is nothing to do. */
    private boolean quote(Market m) {
        OrderBook book = m.all != null ? m.all : m.own;
        if ((m.measures & BOOK_BITS) == 0 || book.endOfEvent() > 0) return false;
        Values v = m.values;
        long bid = book.best(org.limitless.orderbook.Side.BID, level) ? level.price() : Values.MISSING;
        long ask = book.best(org.limitless.orderbook.Side.ASK, level) ? level.price() : Values.MISSING;
        boolean bidChanged = v.bid != bid, askChanged = v.ask != ask;
        if (!bidChanged && !askChanged) return false;
        v.bid = bid;
        v.ask = ask;
        long spread = bid != Values.MISSING && ask != Values.MISSING ? ask - bid : Values.MISSING;
        boolean spreadChanged = v.spread != spread;
        v.spread = spread;
        return bidChanged && (m.measures & Measure.BID.bit()) != 0 || askChanged && (m.measures & Measure.ASK.bit()) != 0
                || spreadChanged && (m.measures & Measure.SPREAD.bit()) != 0;
    }

    private void endOfEvent() {
        int count = touchedCount, done = 0;
        try {
            while (done < count) {
                Market m = markets[touched[done++]];
                int inputs = m.changed;
                m.changed = 0;
                boolean changed = calculate(m, inputs);
                if ((inputs & ORDERS) != 0) changed |= quote(m);
                if (changed) engine.onUpdate(time, m.values);
            }
        } finally {
            // If an order could not be written, the instruments that are left wait for the end of the next event.
            if (done < count) System.arraycopy(touched, done, touched, 0, touchedCount = count - done);
            else touchedCount = 0;
        }
    }

    private void send(int rule, int instrument, boolean buy, long quantity, long limit) {
        order.wrapAndApplyHeader(orderBuffer, 0, orderHeader).time(time).orderRef(++orderRef).limitPrice(limit).quantity(quantity)
                .instrumentId(listings.get(instrument).id).side(buy ? Side.BUY : Side.SELL).putRule(names[rule], 0, names[rule].length);
        output.onOrder(orderBuffer, 0, MessageHeaderEncoder.ENCODED_LENGTH + order.encodedLength());
    }

    /**
     * Counts an order sent before a restart. After StartOfDay, the day's orders are read again before anything else. An
     * order that comes back while the service runs is already counted, which its number shows.
     */
    private void recover(DirectBuffer buffer, int offset, int length) {
        var o = new NewOrderDecoder().wrapAndApplyHeader(buffer, offset, header);
        if (Long.compareUnsigned(o.orderRef(), orderRef) <= 0) return;
        if (o.limit() + NewOrderDecoder.ruleHeaderLength() > offset + length || o.limit() + NewOrderDecoder.ruleHeaderLength() + o.ruleLength() > offset + length) {
            refused++;
            return;
        }
        orderRef = o.orderRef();
        long time = o.time();
        int instrument = numbers.get((int) o.instrumentId());
        byte[] name = new byte[o.ruleLength()];
        o.getRule(name, 0, name.length);
        for (int r = 0; r < names.length; r++) {
            if (!Arrays.equals(names[r], name) || instrument == UNUSED || Arrays.stream(rules.get(r).instruments()).noneMatch(i -> i == instrument)) continue;
            engine.sent(r, instrument, time);
            return;
        }
        unknownOrders++;
    }
}
