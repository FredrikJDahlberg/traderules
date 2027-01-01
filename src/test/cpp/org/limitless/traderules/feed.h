#pragma once

#include <ctime>
#include <iomanip>
#include <iostream>
#include <map>
#include <sstream>

#include "org/limitless/traderules/rule.h"

/// Updates as text: a header, then a line per update, in the order of time. An empty value is missing.
///
///     time,instrument,last,bid,ask,spread,position,vwap,volume,openOrders
///     2026-03-27T08:00:00.000000000Z,S0@XSTO,100.05,100.00,100.10,0.10,500,99.98,120000,0
///
/// Times are UTC. Prices have up to four decimals; more are rounded. The columns may come in any order, and other columns
/// are skipped. Without a spread column, the spread is computed from bid and ask.
namespace org::limitless::traderules::feed {

struct Event {
    int64_t time;
    int instrument;
    Values values;
};

inline std::string number(int64_t v, bool price) {
    if (v == MISSING) return "";
    uint64_t u = v < 0 ? 0 - uint64_t(v) : uint64_t(v);
    std::string s = v < 0 ? "-" : "";
    if (!price) return s + std::to_string(u);
    std::string decimals = std::to_string(u % 10'000);
    return s + std::to_string(u / 10'000) + "." + std::string(4 - decimals.size(), '0') + decimals;
}

inline int64_t number(const std::string& s, bool price) {
    if (s.empty()) return MISSING;
    size_t i = s[0] == '-' ? 1 : 0, digits = 0;
    int decimals = -1;  // after the point, if there is one
    __int128 v = 0;
    bool up = false;
    for (; i < s.size(); i++) {
        if (s[i] == '.' && decimals < 0) {
            decimals = 0;
            continue;
        }
        if (s[i] < '0' || s[i] > '9') throw std::runtime_error("not a number: " + s);
        digits++;
        if (decimals >= 0 && ++decimals > (price ? 4 : 0)) {
            if (decimals == (price ? 5 : 1)) up = s[i] >= '5';
            continue;
        }
        v = v * 10 + (s[i] - '0');
        if (v > std::numeric_limits<int64_t>::max()) throw std::runtime_error("too large: " + s);
    }
    if (!digits) throw std::runtime_error("not a number: " + s);
    if (price)
        for (int d = std::max(decimals, 0); d < 4; d++) v *= 10;
    v += up;
    if (v > std::numeric_limits<int64_t>::max()) throw std::runtime_error("too large: " + s);
    return int64_t(s[0] == '-' ? -v : v);
}

inline bool isPrice(int field) { return field != 4 && field < 6; }

inline std::string timeText(int64_t nanos) {
    time_t seconds = nanos / 1'000'000'000;
    std::tm t{};
    gmtime_r(&seconds, &t);
    std::ostringstream s;
    s << std::put_time(&t, "%Y-%m-%dT%H:%M:%S") << "." << std::setw(9) << std::setfill('0') << nanos % 1'000'000'000 << "Z";
    return s.str();
}

inline int64_t timeFrom(const std::string& s) {
    std::tm t{};
    std::istringstream in(s);
    in >> std::get_time(&t, "%Y-%m-%dT%H:%M:%S");
    if (in.fail()) throw std::runtime_error("not a time: " + s);
    int64_t nanos = 0;
    if (in.peek() == '.') {
        in.get();
        for (int64_t unit = 100'000'000; std::isdigit(in.peek()); unit /= 10) nanos += (in.get() - '0') * unit;
    }
    if (in.get() != 'Z' || in.peek() != EOF) throw std::runtime_error("not a UTC time, which ends with Z: " + s);
    return int64_t(timegm(&t)) * 1'000'000'000 + nanos;
}

inline const char* const COLUMNS[] = {"last", "bid", "ask", "spread", "position", "vwap", "volume", "openOrders"};

inline void header(std::ostream& out) { out << "time,instrument,last,bid,ask,spread,position,vwap,volume,openOrders\n"; }
inline void write(std::ostream& out, const Event& e, const std::string& instrument) {
    out << timeText(e.time) << "," << instrument;
    for (int f = 0; f < FIELD_COUNT; f++) out << "," << number(e.values.field(f), isPrice(f));
    out << "\n";
}

/// Reads all updates and numbers the instruments in the order that they appear.
inline std::vector<Event> read(std::istream& in, std::map<std::string, int>& instruments) {
    auto cells = [](std::string line) {
        if (!line.empty() && line.back() == '\r') line.pop_back();
        std::vector<std::string> v(1);
        for (char c : line)
            if (c == ',')
                v.emplace_back();
            else
                v.back() += c;
        return v;
    };
    std::string line;
    std::getline(in, line);
    std::map<std::string, size_t> columns;
    auto names = cells(line);
    for (size_t i = 0; i < names.size(); i++) columns[names[i]] = i;
    for (std::string needed : {"time", "instrument", "last"})
        if (!columns.count(needed)) throw std::runtime_error("the updates have no column " + needed);
    std::vector<Event> events;
    for (size_t n = 2; std::getline(in, line); n++) {
        try {
            auto v = cells(line);
            if (v.size() != names.size()) throw std::runtime_error("expected " + std::to_string(names.size()) + " values");
            Event e{timeFrom(v[columns["time"]]), 0, {}};
            if (!events.empty() && e.time < events.back().time) throw std::runtime_error("earlier than the line before");
            e.instrument = instruments.try_emplace(v[columns["instrument"]], int(instruments.size())).first->second;
            for (int f = 0; f < FIELD_COUNT; f++)
                if (auto c = columns.find(COLUMNS[f]); c != columns.end()) e.values.field(f) = number(v[c->second], isPrice(f));
            if (!columns.count("spread") && e.values.bid != MISSING && e.values.ask != MISSING &&
                __builtin_sub_overflow(e.values.ask, e.values.bid, &e.values.spread))
                e.values.spread = MISSING;
            events.push_back(e);
        } catch (const std::runtime_error& x) {
            throw std::runtime_error("updates, line " + std::to_string(n) + ": " + x.what());
        }
    }
    return events;
}

}  // namespace org::limitless::traderules::feed
