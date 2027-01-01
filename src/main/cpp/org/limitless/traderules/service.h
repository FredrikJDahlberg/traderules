#pragma once

#include <chrono>
#include <memory>
#include <optional>
#include <span>

#include "org/limitless/orderbook/OrderBook.hpp"
#include "org/limitless/traderules/engine.h"
#include "org/limitless/traderules/generated.h"
#include "org/limitless/traderules/measure.h"
#include "org/limitless/traderules/shared_limits.h"
#include "org_limitless_traderules_sbe/Currency.h"
#include "org_limitless_traderules_sbe/DayTotals.h"
#include "org_limitless_traderules_sbe/Instrument.h"
#include "org_limitless_traderules_sbe/MarketComplete.h"
#include "org_limitless_traderules_sbe/MarketReset.h"
#include "org_limitless_traderules_sbe/MessageHeader.h"
#include "org_limitless_traderules_sbe/NewOrder.h"
#include "org_limitless_traderules_sbe/OrderAdded.h"
#include "org_limitless_traderules_sbe/OrderReduced.h"
#include "org_limitless_traderules_sbe/OrderRemoved.h"
#include "org_limitless_traderules_sbe/OrderReplaced.h"
#include "org_limitless_traderules_sbe/OrderUpdate.h"
#include "org_limitless_traderules_sbe/Position.h"
#include "org_limitless_traderules_sbe/StartOfDay.h"
#include "org_limitless_traderules_sbe/Trade.h"
#include "org_limitless_traderules_sbe/TradeCancelled.h"
#include "org_limitless_traderules_sbe/TradingPhase.h"

namespace org::limitless::traderules {

/// Whose orders make the bid and the ask that rules read.
enum class Orders { ALL, OWN };

struct ServiceSettings {
    Orders quotes = Orders::ALL;
    /// Whether to keep the books of the firm's own orders also if no rule needs them, for ownBook().
    bool ownBooks = false;
    /// The desks or systems whose orders and trades are the firm's own here.
    std::vector<uint32_t> ownOrigins;
    /// Room for so many orders in the market at a time, and as many own ones.
    uint32_t maxOrders = 1'000'000;
    /// How many orders all rules together may send in any one second.
    int maxPerSecond = 100;
    /// The largest value of all rules' orders in a day, in whole units of each currency.
    int64_t maxDailyValue = 100'000'000;
    /// For how many seconds after its trade the last price is used, at most a day.
    int maxLastAge = 900;
    /// For how many seconds after an instrument's latest order message its bid and ask are used, at most a day.
    int maxQuoteAge = 900;
};

/// Runs rules on a stream of normalized messages (sbe-traderules.xml): keeps the instruments' order books and totals,
/// evaluates the rules when an event has changed a value that they use, and writes their orders as messages. The same as
/// Java's RuleService: from the same messages both write the same bytes.
///
/// First come the currencies and instruments, then load(), and then the rest. What no rule needs is not kept. For one
/// thread, except that any may press the stop button of Safety. Uses only the messages' time, never a clock.
///
/// Output has onOrder(std::span<const char>), which takes a NewOrder with its header. The memory is used again for the next.
template <class Output>
class RuleService {
    using OrderBook = orderbook::OrderBook<>;
    using Result = orderbook::Result;
    static constexpr int BOOK_BITS = measuresFrom(ORDERS), TOTAL_BITS = VWAP | VOLUME;
    static constexpr int PHASE = 16;  // an input as in measure.h, but one that every instrument needs
    static constexpr size_t HEADER = sbe::MessageHeader::encodedLength();

    /// Without tick sizes, limits are not rounded, as when the gateways do it.
    struct Listing {
        uint32_t id;
        std::string name, currency;
        std::optional<TickSizes> tickSizes;
    };

    /// What is known of one instrument that rules use.
    struct Market {
        int number = 0;
        int needs = 0;                              // by input
        int measures = 0;                           // that rules read, a bit for each
        int changed = 0;                            // by input, in this event
        bool complete = false;                      // false from a reset until all is known again
        bool allBroken = false, ownBroken = false;  // a message did not fit the book, so it is wrong until the next reset
        bool totalsKnown = false;
        int64_t lastTime = MISSING, quoteTime = MISSING;  // when the last price was set, and of the latest order message
        bool quotesOld = false;                           // the bid and the ask were too old at the last event
        bool trading = false;  // in continuous trading; false if the phase is unknown
        bool due = false;      // the rules are to be evaluated, now or when trading starts
        int64_t last = MISSING, volume = 0, turnover = 0, position = MISSING;
        std::vector<std::pair<uint64_t, int64_t>> open;  // what is left of the orders sent, by number, if a rule needs it
        int64_t openOrders = 0;                          // the sum of it
        Values values;
        std::optional<OrderBook> all, own;
    };

    /// The numbers of the instruments that rules use, by identity. At most half of the slots are used.
    class Numbers {
        struct Slot {
            uint32_t id = 0;
            int number = -1;
        };
        std::vector<Slot> slots = std::vector<Slot>(2);
        const Slot& slot(uint32_t id) const {
            size_t i = (id * 0x9E3779B97F4A7C15ull >> 32) & (slots.size() - 1);
            while (slots[i].number >= 0 && slots[i].id != id) i = (i + 1) & (slots.size() - 1);
            return slots[i];
        }

    public:
        explicit Numbers(size_t count = 0) : slots(std::bit_ceil(2 * count + 2)) {}
        void put(uint32_t id, int number) { const_cast<Slot&>(slot(id)) = {id, number}; }
        int find(uint32_t id) const { return slot(id).number; }
    };

    /// What the engine sends to.
    struct Sender {
        RuleService* service;
        void order(int rule, int instrument, bool buy, int64_t quantity, int64_t limit) {
            service->send(rule, instrument, buy, quantity, limit);
        }
        bool allows(int instrument, int64_t quantity, int64_t limit, int64_t time) { return service->allows(instrument, quantity, limit, time); }
    };

    ServiceSettings settings;
    Safety& safety;
    Output& output;
    std::map<uint16_t, std::string> currencies;
    std::vector<Listing> listings;
    Numbers numbers;
    std::optional<orderbook::OrderStore> allOrders, ownOrders;
    std::vector<std::unique_ptr<Market>> markets;  // null for an instrument that no rule uses
    std::vector<Market*> touched;                  // those that this event has changed
    std::vector<Rule> rules;
    std::unique_ptr<NativeBatched> code;
    Sender sender{this};
    std::unique_ptr<Engine<NativeBatched, Sender>> engine;
    std::vector<std::pair<int64_t, int>> openings;  // of the day's windows, by instrument, in the order of time
    size_t opened = 0;                              // how many of them have been
    std::optional<SharedLimits> limits;
    std::vector<size_t> currencyOf;  // a number for the currency of each instrument
    std::vector<char> orderBuffer;
    int64_t time = 0;
    uint64_t orderRef = 0;
    int64_t refusedCount = 0, unknownCount = 0, overRateCount = 0, overValueCount = 0;

public:
    /// The safety limits and the output must outlive the service.
    RuleService(ServiceSettings settings, Safety& safety, Output& output) : settings(std::move(settings)), safety(safety), output(output) {
        for (int seconds : {this->settings.maxLastAge, this->settings.maxQuoteAge})
            if (seconds < 1 || seconds > 86'400) throw std::invalid_argument("the age of a value");
    }
    RuleService(const RuleService&) = delete;
    RuleService& operator=(const RuleService&) = delete;

    /// Reads the rules and compiles them, which is slow. Call it once, after the instruments' messages.
    void load(const std::string& text) {
        if (engine) throw std::logic_error("the rules are already loaded");
        std::map<std::string, int> byName;
        std::vector<std::string> codes;
        std::map<std::string, size_t> currencyNumbers;
        currencyOf.clear();
        std::vector<const TickSizes*> tickSizes;
        for (auto& l : listings) {
            if (!byName.try_emplace(l.name, int(byName.size())).second) throw std::invalid_argument("two instruments are " + l.name);
            codes.push_back(l.currency);
            currencyOf.push_back(currencyNumbers.try_emplace(l.currency, currencyNumbers.size()).first->second);
            tickSizes.push_back(l.tickSizes ? &*l.tickSizes : nullptr);
        }
        rules = readRules(text, byName, codes);
        std::map<std::string, int> names;
        size_t longest = 0;
        for (auto& r : rules) {
            if (names[r.name]++) throw std::invalid_argument("two rules have the same name");
            longest = std::max(longest, r.name.size());
        }
        if (longest > 1'000) throw std::invalid_argument("a rule's name is too long");
        orderBuffer.resize(HEADER + sbe::NewOrder::sbeBlockLength() + sbe::NewOrder::ruleHeaderLength() + longest);

        markets.clear();
        markets.resize(listings.size());
        numbers = Numbers(listings.size());
        for (auto& r : rules)
            for (int i : r.instruments) {
                auto& m = markets[size_t(i)];
                if (!m) m = std::make_unique<Market>();
                m->measures |= usedBy(r);
            }
        for (size_t i = 0; i < markets.size(); i++) {
            if (!markets[i]) continue;
            Market& m = *markets[i];
            numbers.put(listings[i].id, int(i));
            m.number = int(i);
            bool quotes = m.measures & BOOK_BITS, keepsOwn = settings.ownBooks || (quotes && settings.quotes == Orders::OWN);
            m.needs = TRADES | PHASE | (quotes || keepsOwn ? ORDERS : 0) | (m.measures & POSITION ? OWN_TRADES : 0) |
                      (m.measures & OPEN_ORDERS ? OWN_ORDERS : 0);
            if (quotes && settings.quotes == Orders::ALL) m.all.emplace(store(allOrders));
            if (keepsOwn) m.own.emplace(store(ownOrders));
            validate(m);
        }
        touched.clear();
        touched.reserve(markets.size());
        RuleLists lists = listsOf(rules, int(listings.size()));
        limits.emplace(settings.maxPerSecond, settings.maxDailyValue, currencyNumbers.size());
        code = std::make_unique<NativeBatched>(rules, lists, 1);
        engine = std::make_unique<Engine<NativeBatched, Sender>>(rules, lists, *code, sender, &safety, tickSizes);
    }

    /// The messages that could not be used, because they are damaged, unknown or impossible.
    int64_t refused() const { return refusedCount; }

    /// The earlier orders whose rule or instrument is no longer there, so that they are counted for none.
    int64_t unknownOrders() const { return unknownCount; }

    /// How many times an order was refused because all rules together had sent too many in a second.
    int64_t overRate() const { return overRateCount; }

    /// How many times an order was refused because the day's orders in its currency would have been worth too much.
    int64_t overValue() const { return overValueCount; }

    /// The book of the firm's own orders in an instrument, or null if there is none. Not valid after an error.
    const OrderBook* ownBook(uint32_t instrumentId) const {
        const Market* m = find(instrumentId);
        return m && m->own ? &*m->own : nullptr;
    }

    /// Takes one message with its header. One that cannot be used is counted and otherwise ignored, but the values that it
    /// should have changed are then missing until the next MarketReset, or DayTotals or Position.
    /// After an order update that cannot be used, the order stays as open as it was.
    void onMessage(std::span<const char> message) {
        if (message.size() < HEADER) return void(refusedCount++);
        sbe::MessageHeader header(const_cast<char*>(message.data()), message.size());
        // An event may end with a message about an instrument that no rule uses.
        auto known = [&]<class Message>(Message m) {
            size_t block = header.blockLength(), least = Message::sbeBlockLength();
            if constexpr (std::is_same_v<Message, sbe::DayTotals>)
                if (header.version() < 1) least = Message::lastTimeEncodingOffset();
            if (header.schemaId() != Message::sbeSchemaId() || block < least || message.size() < HEADER + block)
                return void(refusedCount++);
            m.wrapForDecode(const_cast<char*>(message.data()), HEADER, block, header.version(), message.size());
            if constexpr (std::is_same_v<Message, sbe::Currency> || std::is_same_v<Message, sbe::Instrument>) {
                if (engine) return void(refusedCount++);
                define(m, message.size());
            } else {
                if (!engine) return void(refusedCount++);
                if constexpr (std::is_same_v<Message, sbe::StartOfDay>) {
                    startDay(m);
                } else if constexpr (std::is_same_v<Message, sbe::NewOrder>) {
                    recover(m, message.size());
                } else {
                    time = m.time();
                    if (Market* market = begin(m.instrumentId(), inputsOf<Message>())) apply(*market, m);
                    if (m.flags().endOfEvent()) endOfEvent();
                }
            }
        };
        switch (header.templateId()) {
            case sbe::OrderAdded::sbeTemplateId():
                return known(sbe::OrderAdded());
            case sbe::OrderReduced::sbeTemplateId():
                return known(sbe::OrderReduced());
            case sbe::OrderRemoved::sbeTemplateId():
                return known(sbe::OrderRemoved());
            case sbe::OrderReplaced::sbeTemplateId():
                return known(sbe::OrderReplaced());
            case sbe::Trade::sbeTemplateId():
                return known(sbe::Trade());
            case sbe::TradeCancelled::sbeTemplateId():
                return known(sbe::TradeCancelled());
            case sbe::Position::sbeTemplateId():
                return known(sbe::Position());
            case sbe::MarketReset::sbeTemplateId():
                return known(sbe::MarketReset());
            case sbe::MarketComplete::sbeTemplateId():
                return known(sbe::MarketComplete());
            case sbe::DayTotals::sbeTemplateId():
                return known(sbe::DayTotals());
            case sbe::StartOfDay::sbeTemplateId():
                return known(sbe::StartOfDay());
            case sbe::NewOrder::sbeTemplateId():
                return known(sbe::NewOrder());
            case sbe::TradingPhase::sbeTemplateId():
                return known(sbe::TradingPhase());
            case sbe::OrderUpdate::sbeTemplateId():
                return known(sbe::OrderUpdate());
            case sbe::Currency::sbeTemplateId():
                return known(sbe::Currency());
            case sbe::Instrument::sbeTemplateId():
                return known(sbe::Instrument());
            default:
                refusedCount++;
        }
    }

private:
    // Before the rules are loaded.

    void define(sbe::Currency& c, size_t) { currencies[c.currencyId()] = c.getCodeAsString(); }

    /// An instrument that cannot be used is refused, so that a rule that names it cannot be loaded.
    void define(sbe::Instrument& in, size_t end) {
        auto currency = currencies.find(in.currencyId());
        uint32_t id = in.instrumentId();
        bool again = std::any_of(listings.begin(), listings.end(), [&](auto& l) { return l.id == id; });
        if (currency == currencies.end() || again || in.sbePosition() + sbe::GroupSizeEncoding::encodedLength() > end)
            return void(refusedCount++);
        std::string name = stripped(in.getSymbolAsString()) + "@" + stripped(in.getMarketAsString());
        sbe::GroupSizeEncoding size(in.buffer(), in.sbePosition(), end, in.actingVersion());
        size_t count = size.numInGroup(), block = size.blockLength();
        if (in.sbePosition() + sbe::GroupSizeEncoding::encodedLength() + count * block > end ||
            (count > 0 && block < sbe::Instrument::TickSizes::sbeBlockLength()))
            return void(refusedCount++);
        std::vector<TickSizes::Step> steps;
        auto& group = in.tickSizes();
        while (group.hasNext()) {
            group.next();
            steps.push_back({group.fromPrice(), group.tickSize()});
        }
        try {
            std::optional<TickSizes> sizes;
            if (count > 0) sizes.emplace(steps);
            listings.push_back({id, name, currency->second, sizes});
        } catch (const std::invalid_argument&) {
            refusedCount++;
        }
    }

    static std::string stripped(const std::string& s) {
        size_t first = s.find_first_not_of(' ');
        return first == std::string::npos ? "" : s.substr(first, s.find_last_not_of(' ') - first + 1);
    }

    orderbook::OrderStore& store(std::optional<orderbook::OrderStore>& s) { return s ? *s : s.emplace(settings.maxOrders); }

    // The state of the market.

    template <class Message>
    static constexpr int inputsOf() {
        if (std::is_same_v<Message, sbe::Trade> || std::is_same_v<Message, sbe::TradeCancelled>) return TRADES | OWN_TRADES;
        if (std::is_same_v<Message, sbe::DayTotals>) return TRADES;
        if (std::is_same_v<Message, sbe::Position>) return OWN_TRADES;
        if (std::is_same_v<Message, sbe::OrderUpdate>) return OWN_ORDERS;
        if (std::is_same_v<Message, sbe::TradingPhase>) return PHASE;
        if (std::is_same_v<Message, sbe::MarketReset> || std::is_same_v<Message, sbe::MarketComplete>) return TRADES | ORDERS | OWN_TRADES;
        return ORDERS;
    }

    Market* find(uint32_t instrumentId) const {
        int number = numbers.find(instrumentId);
        return number < 0 ? nullptr : markets[size_t(number)].get();
    }

    /// Returns the instrument's market if a rule needs any of the inputs, which are then marked as changed, or null.
    Market* begin(uint32_t instrumentId, int inputs) {
        Market* m = find(instrumentId);
        if (!m || !(m->needs & inputs)) return nullptr;
        if (!m->changed) touched.push_back(m);
        m->changed |= m->needs & inputs;
        if (inputs & ORDERS) m->quoteTime = time;
        return m;
    }

    static bool real(int64_t v) { return v >= -Safety::MAX_VALUE && v <= Safety::MAX_VALUE; }
    int64_t refuse() { return refusedCount++, MISSING; }

    /// A message that does not fit the book means that the book is wrong, so its prices are missing until the next reset.
    void check(Market& m, Result result) {
        if (result == Result::OK) return;
        refusedCount++;
        m.allBroken = true;
        validate(m);
    }

    /// The messages do not say whose an earlier order is, so one that the own book does not have is another's.
    void checkOwn(Market& m, Result result) {
        if (result == Result::OK || result == Result::UNKNOWN) return;
        refusedCount++;
        m.ownBroken = true;
        validate(m);
    }

    static void validate(Market& m) {
        if (m.all) m.all->setValid(m.complete && !m.allBroken);
        if (m.own) m.own->setValid(m.complete && !m.ownBroken);
    }

    bool isOwn(uint32_t origin) const {
        return std::find(settings.ownOrigins.begin(), settings.ownOrigins.end(), origin) != settings.ownOrigins.end();
    }

    /// A quantity as the books take it, which refuse 0.
    static uint64_t shares(int64_t quantity) { return quantity > 0 && real(quantity) ? uint64_t(quantity) : 0; }

    void apply(Market& m, sbe::OrderAdded& a) {
        uint8_t side = a.sideRaw();
        int64_t price = a.price();
        bool good = side <= 1 && real(price);
        uint64_t id = a.orderId(), quantity = shares(a.quantity());
        auto bookSide = side == 0 ? orderbook::Side::BID : orderbook::Side::ASK;
        if (m.all) check(m, good ? m.all->add(id, bookSide, price, quantity) : Result::QUANTITY);
        if (m.own && isOwn(a.origin())) checkOwn(m, good ? m.own->add(id, bookSide, price, quantity) : Result::QUANTITY);
    }
    void apply(Market& m, sbe::OrderReduced& r) {
        uint64_t id = r.orderId(), quantity = shares(r.quantity());
        if (m.all) check(m, m.all->reduce(id, quantity));
        if (m.own) checkOwn(m, m.own->reduce(id, quantity));
    }
    void apply(Market& m, sbe::OrderRemoved& r) {
        uint64_t id = r.orderId();
        if (m.all) check(m, m.all->remove(id));
        if (m.own) checkOwn(m, m.own->remove(id));
    }
    void apply(Market& m, sbe::OrderReplaced& r) {
        uint64_t id = r.orderId(), newId = r.newOrderId();
        int64_t price = r.price();
        uint64_t quantity = real(price) ? shares(r.quantity()) : 0;
        if (m.all) check(m, m.all->replace(id, newId, price, quantity));
        if (m.own) checkOwn(m, m.own->replace(id, newId, price, quantity));
    }
    void apply(Market& m, sbe::Trade& t) {
        trade(m, t.price(), t.quantity(), t.buyOrigin(), t.sellOrigin(), t.use().last(), t.use().totals(), 1);
    }
    void apply(Market& m, sbe::TradeCancelled& t) {
        trade(m, t.price(), t.quantity(), t.buyOrigin(), t.sellOrigin(), false, t.use().totals(), -1);
    }
    void trade(Market& m, int64_t price, int64_t quantity, uint32_t buyer, uint32_t seller, bool last, bool counts, int sign) {
        if (!real(price) || !real(quantity) || quantity <= 0) {
            refusedCount++;
            m.totalsKnown = false;  // the trade is missing in them
            m.position = MISSING;
            return;
        }
        if (last) {
            m.last = price;
            m.lastTime = time;
        }
        if (counts && m.totalsKnown && (m.measures & TOTAL_BITS)) {
            int64_t amount;
            bool overflow = __builtin_mul_overflow(price, quantity, &amount) || amount == MISSING;
            m.totalsKnown = !overflow && !__builtin_add_overflow(m.turnover, sign * amount, &m.turnover);
            m.volume += sign * quantity;
            if (!real(m.volume) || m.volume < 0) m.totalsKnown = false;
            if (!m.totalsKnown) refusedCount++;
        }
        if (m.position != MISSING) {
            if (isOwn(buyer)) m.position += sign * quantity;
            if (isOwn(seller)) m.position -= sign * quantity;
            if (!real(m.position)) m.position = refuse();
        }
    }
    void apply(Market& m, sbe::Position& p) { m.position = real(p.quantity()) ? p.quantity() : refuse(); }
    void apply(Market& m, sbe::DayTotals& t) {
        static_assert(sbe::DayTotals::lastNullValue() == MISSING);
        m.last = t.last() == MISSING || real(t.last()) ? t.last() : refuse();
        static_assert(sbe::DayTotals::lastTimeNullValue() == MISSING);  // the earliest time there is
        m.lastTime = t.lastTime();
        m.volume = t.volume();
        m.turnover = t.turnover();
        m.totalsKnown = real(m.volume) && m.volume >= 0 && m.turnover != MISSING;
        if (!m.totalsKnown) refusedCount++;
    }
    void apply(Market& m, sbe::MarketReset&) {
        clear(m, false);
        m.position = MISSING;
    }
    void apply(Market& m, sbe::MarketComplete&) {
        m.complete = true;
        validate(m);
    }

    /// When trading starts the rules are evaluated, whether or not a value has changed.
    void apply(Market& m, sbe::TradingPhase& p) {
        uint8_t phase = p.phaseRaw();
        if (phase > sbe::Phase::HALTED) refusedCount++;
        bool trading = phase == sbe::Phase::CONTINUOUS;
        if (trading && !m.trading) m.due = true;
        m.trading = trading;
    }

    /// An order that is no longer open, or had less left already, is one whose earlier update has come back.
    void apply(Market& m, sbe::OrderUpdate& u) {
        uint64_t ref = u.orderRef();
        int64_t quantity = u.openQuantity();
        if (quantity < 0 || ref > orderRef) return void(refusedCount++);
        auto order = std::lower_bound(m.open.begin(), m.open.end(), ref, [](auto& o, uint64_t r) { return o.first < r; });
        if (order == m.open.end() || order->first != ref || quantity >= order->second) return;
        m.openOrders -= order->second - quantity;
        order->second = quantity;
        if (quantity == 0) m.open.erase(order);
    }

    /// Counts an order that was sent, if a rule needs to know what is open. The numbers only go up, so they stay sorted.
    static void addOpen(Market& m, uint64_t ref, int64_t quantity) {
        if (!(m.needs & OWN_ORDERS)) return;
        m.open.emplace_back(ref, quantity);
        m.openOrders += quantity;
    }

    /// Forgets the market. The service's own orders are still open.
    static void clear(Market& m, bool complete) {
        m.complete = m.totalsKnown = complete;
        m.trading = m.due = false;
        m.last = m.lastTime = m.quoteTime = MISSING;
        m.volume = m.turnover = 0;
        m.allBroken = m.ownBroken = false;
        for (auto* book : {&m.all, &m.own})
            if (*book && (*book)->depth(orderbook::Side::BID) + (*book)->depth(orderbook::Side::ASK) > 0) (*book)->clear();
        validate(m);
    }

    void startDay(sbe::StartOfDay& s) {
        std::chrono::year_month_day day{std::chrono::year(s.year()), std::chrono::month(s.month()), std::chrono::day(s.day())};
        if (!day.ok()) return void(refusedCount++);
        engine->startDay(s.year(), s.month(), s.day());
        limits->startDay();
        openings = engine->openings();
        opened = 0;
        orderRef = 0;
        touched.clear();
        for (auto& m : markets) {
            if (!m) continue;
            m->changed = 0;
            clear(*m, true);
            m->open.clear();
            m->openOrders = 0;
            calculate(*m, TRADES | ORDERS | OWN_TRADES);
        }
    }

    // The rules.

    /// Whether something from a time is too old to be used in this event. The times are as they came, so they may be anything.
    bool old(int64_t since, int maxSeconds) const { return since < __int128(time) - maxSeconds * int64_t(1'000'000'000); }

    /// Updates the values of what has changed, and returns whether any that a rule uses did.
    bool calculate(Market& m, int inputs) const {
        int changed = 0;
        auto set = [&](int64_t& value, int64_t now, int bit) {
            if (value != now) changed |= bit;
            value = now;
        };
        // The safety limits need the last price whatever the rules use. It may have become too old with any event.
        set(m.values.last, m.complete && !old(m.lastTime, settings.maxLastAge) ? m.last : MISSING, LAST);
        if (inputs & TRADES) {
            if (m.measures & TOTAL_BITS) {
                bool known = m.complete && m.totalsKnown;
                set(m.values.volume, known ? m.volume : MISSING, VOLUME);
                if (m.measures & VWAP) set(m.values.vwap, known && m.volume > 0 ? floorDivide(m.turnover, m.volume) : MISSING, VWAP);
            }
        }
        if (inputs & OWN_TRADES) set(m.values.position, m.complete ? m.position : MISSING, POSITION);
        // Not only after an update, as the rules may have sent an order in the instrument's last event.
        if (m.needs & OWN_ORDERS) set(m.values.openOrders, m.openOrders, OPEN_ORDERS);
        return changed & m.measures;
    }
    static int64_t floorDivide(int64_t a, int64_t b) { return a / b - (a % b < 0); }

    /// As calculate(), for the book. Most changes are behind the best prices, and then there is nothing to do.
    bool quote(Market& m, int inputs) const {
        if (!(m.measures & BOOK_BITS)) return false;
        OrderBook& book = m.all ? *m.all : *m.own;
        bool bestChanged = (inputs & ORDERS) && book.endOfEvent() == 0, tooOld = old(m.quoteTime, settings.maxQuoteAge);
        if (!bestChanged && tooOld == m.quotesOld) return false;
        m.quotesOld = tooOld;
        auto* bestBid = tooOld ? nullptr : book.best(orderbook::Side::BID);
        auto* bestAsk = tooOld ? nullptr : book.best(orderbook::Side::ASK);
        int64_t bid = bestBid ? bestBid->price : MISSING, ask = bestAsk ? bestAsk->price : MISSING;
        int64_t spread = bestBid && bestAsk ? ask - bid : MISSING;
        Values& v = m.values;
        int changed = (v.bid != bid ? BID : 0) | (v.ask != ask ? ASK : 0) | (v.spread != spread ? SPREAD : 0);
        v.bid = bid;
        v.ask = ask;
        v.spread = spread;
        return changed & m.measures;
    }

    /// The rules of an instrument are evaluated when a window opens, as they may be true already. There is no clock, so that
    /// is at the first event from then on, of any instrument.
    void openWindows() {
        for (; opened < openings.size() && openings[opened].first <= time; opened++) {
            Market& m = *markets[size_t(openings[opened].second)];
            if (!m.changed) touched.push_back(&m);
            m.changed |= PHASE;
            m.due = true;
        }
    }

    void endOfEvent() {
        openWindows();
        size_t done = 0;
        try {
            while (done < touched.size()) {
                Market& m = *touched[done++];
                int inputs = m.changed;
                m.changed = 0;
                bool changed = calculate(m, inputs);
                changed |= quote(m, inputs);
                m.due |= changed;
                if (!m.due || !m.trading) continue;
                m.due = false;
                engine->onUpdate(time, m.number, m.values);
            }
            touched.clear();
        } catch (...) {
            // An order could not be written. The instruments that are left wait for the end of the next event.
            touched.erase(touched.begin(), touched.begin() + long(done));
            throw;
        }
    }

    bool allows(int instrument, int64_t quantity, int64_t limit, int64_t time) {
        if (!limits->allowsValue(currencyOf[size_t(instrument)], quantity, limit)) return overValueCount++, false;
        if (!limits->allowsTime(time)) return overRateCount++, false;
        return true;
    }

    /// The order is open and counted from here on, also if it cannot be written, as it may have got through.
    void send(int rule, int instrument, bool buy, int64_t quantity, int64_t limit) {
        addOpen(*markets[size_t(instrument)], ++orderRef, quantity);
        limits->sent(currencyOf[size_t(instrument)], quantity, limit, time);
        sbe::NewOrder order;
        order.wrapAndApplyHeader(orderBuffer.data(), 0, orderBuffer.size())
            .time(time)
            .orderRef(orderRef)
            .limitPrice(limit)
            .quantity(quantity)
            .instrumentId(listings[size_t(instrument)].id)
            .side(buy ? sbe::Side::BUY : sbe::Side::SELL)
            .putRule(rules[size_t(rule)].name);
        output.onOrder(std::span<const char>(orderBuffer.data(), HEADER + order.encodedLength()));
    }

    /// Counts an order sent before a restart. After StartOfDay, the day's orders are read again before anything else. An
    /// order that comes back while the service runs is already counted, which its number shows.
    void recover(sbe::NewOrder& o, size_t end) {
        if (o.orderRef() <= orderRef) return;
        size_t at = o.sbePosition() + sbe::NewOrder::ruleHeaderLength();
        if (at > end || at + o.ruleLength() > end) return void(refusedCount++);
        orderRef = o.orderRef();
        // It may be an instrument that no rule uses any more.
        uint32_t id = o.instrumentId();
        auto listing = std::find_if(listings.begin(), listings.end(), [&](auto& l) { return l.id == id; });
        if (listing == listings.end()) return void(unknownCount++);
        int instrument = int(listing - listings.begin());
        // It is open, and counts in the shared limits, whether or not its rule is still there.
        int64_t quantity = o.quantity(), limit = o.limitPrice();
        if (quantity > 0 && real(quantity) && limit > 0 && real(limit)) {
            if (auto& m = markets[size_t(instrument)]) addOpen(*m, orderRef, quantity);
            limits->sent(currencyOf[size_t(instrument)], quantity, limit, o.time());
        } else {
            refusedCount++;
        }
        std::string name = o.getRuleAsString();
        for (size_t r = 0; r < rules.size(); r++) {
            auto& own = rules[r].instruments;
            if (rules[r].name != name || std::find(own.begin(), own.end(), instrument) == own.end()) continue;
            return engine->sent(int(r), instrument, o.time());
        }
        unknownCount++;
    }
};

}  // namespace org::limitless::traderules
