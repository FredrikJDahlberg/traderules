#include "org/limitless/traderules/zone.h"

#include <algorithm>
#include <chrono>
#include <fstream>
#include <iterator>
#include <stdexcept>
#include <vector>

namespace org::limitless::traderules {
namespace {

constexpr int64_t DAY = 86'400;

/// Days since 1970.
int64_t daysTo(int year, int month, int day) {
    using namespace std::chrono;
    return sys_days(std::chrono::year(year) / month / 1).time_since_epoch().count() + day - 1;
}

/// The rule for the years after a file's last change, such as CET-1CEST,M3.5.0,M10.5.0/3.
class Rest {
    struct Change {
        int64_t month, week, weekday, time;
    };
    std::string text;
    size_t at = 0;
    int64_t winter = 0, summer = 0;  // seconds east of UTC
    Change start{}, end{};
    bool changes = false;

    [[noreturn]] void fail() const { throw std::runtime_error("cannot read the time zone rule " + text); }
    char next() const { return at < text.size() ? text[at] : '\0'; }
    bool skip(char c) { return next() == c && ++at; }
    int64_t number() {
        size_t from = at;
        int64_t v = 0;
        while (next() >= '0' && next() <= '9' && at - from < 4) v = v * 10 + (text[at++] - '0');
        if (at == from) fail();
        return v;
    }
    void name() {
        size_t from = at;
        if (skip('<')) {
            while (next() && next() != '>') at++;
            if (!skip('>')) fail();
        } else {
            while ((next() >= 'A' && next() <= 'Z') || (next() >= 'a' && next() <= 'z')) at++;
        }
        if (at == from) fail();
    }
    int64_t seconds() {
        bool negative = skip('-');
        if (!negative) skip('+');
        int64_t v = number() * 3'600;
        if (skip(':')) v += number() * 60;
        if (skip(':')) v += number();
        return negative ? -v : v;
    }
    Change change() {
        Change c{};
        if (!skip(',') || !skip('M')) fail();  // no zone uses the two other forms
        c.month = number();
        if (!skip('.')) fail();
        c.week = number();
        if (!skip('.')) fail();
        c.weekday = number();
        c.time = skip('/') ? seconds() : 2 * 3'600;
        if (c.month < 1 || c.month > 12 || c.week < 1 || c.week > 5 || c.weekday > 6) fail();
        return c;
    }
    /// In local seconds since 1970. Week 5 is the last one.
    static int64_t in(int year, const Change& c) {
        int64_t first = daysTo(year, int(c.month), 1), next = c.month == 12 ? daysTo(year + 1, 1, 1) : daysTo(year, int(c.month) + 1, 1);
        int64_t weekday = ((first + 4) % 7 + 7) % 7;  // 1970 began on a Thursday
        int64_t day = first + (c.weekday - weekday + 7) % 7 + (c.week - 1) * 7;
        return (day < next ? day : day - 7) * DAY + c.time;
    }

public:
    Rest() = default;
    explicit Rest(const std::string& rule) : text(rule) {
        name();
        winter = -seconds();
        if (next()) {
            changes = true;
            name();
            summer = next() == ',' ? winter + 3'600 : -seconds();
            start = change();
            end = change();
        }
        if (next()) fail();
    }
    bool known() const { return !text.empty(); }
    int64_t offset(int64_t time) const {
        if (!changes) return winter;
        using namespace std::chrono;
        int year = int(year_month_day(floor<days>(sys_seconds(std::chrono::seconds(time + winter)))).year());
        int64_t from = in(year, start) - winter, to = in(year, end) - summer;
        bool isSummer = from < to ? time >= from && time < to : time >= from || time < to;
        return isSummer ? summer : winter;
    }
};

/// A zone from the system's files, whose format is RFC 9636.
class Zone {
    std::vector<int64_t> times, offsets;  // when the offset changes, and to what
    int64_t first = 0;
    Rest rest;

public:
    explicit Zone(const std::string& name) {
        std::ifstream in("/usr/share/zoneinfo/" + name, std::ios::binary);
        std::string file(std::istreambuf_iterator<char>(in), {});
        size_t at = 0;
        auto need = [&](size_t n) {
            if (file.size() - at < n) throw std::runtime_error("cannot read the time zone " + name);
        };
        auto number = [&](size_t bytes) {
            need(bytes);
            uint64_t v = file[at] & 0x80 ? ~uint64_t(0) : 0;
            for (; bytes; bytes--) v = v << 8 | uint8_t(file[at++]);
            return int64_t(v);
        };
        // The first block has short times. The second, from version 2 on, has everything again with long ones.
        for (size_t width : {4, 8}) {
            need(44);
            if (file.compare(at, 4, "TZif") != 0 || file[at + 4] < '2') throw std::runtime_error("cannot read the time zone " + name);
            at += 20;
            size_t counts[6];  // UTC flags, standard time flags, leap seconds, changes, offsets, characters
            for (size_t& c : counts) c = size_t(number(4));
            auto [utc, standard, leaps, changes, types, characters] = counts;
            size_t after = characters + leaps * (width + 4) + standard + utc;
            if (width == 4) {
                size_t skipped = changes * 5 + types * 6 + after;
                need(skipped);
                at += skipped;
                continue;
            }
            need(changes * 9 + types * 6 + after);
            for (size_t i = 0; i < changes; i++) times.push_back(number(8));
            std::string which = file.substr(at, changes);
            at += changes;
            std::vector<int64_t> all;
            for (size_t i = 0; i < types; i++, at += 2) all.push_back(number(4));
            first = all.at(0);
            for (char c : which) offsets.push_back(all.at(uint8_t(c)));
            at += after;
        }
        size_t end = file.find('\n', at + 1);
        if (at >= file.size() || file[at] != '\n' || end == std::string::npos)
            throw std::runtime_error("cannot read the time zone " + name);
        if (end > at + 1) rest = Rest(file.substr(at + 1, end - at - 1));
    }

    /// Seconds east of UTC.
    int64_t offset(int64_t time) const {
        if ((times.empty() || time >= times.back()) && rest.known()) return rest.offset(time);
        auto after = std::upper_bound(times.begin(), times.end(), time);
        return after == times.begin() ? first : offsets[size_t(after - times.begin()) - 1];
    }
};

}  // namespace

int64_t localNanos(int year, int month, int day, int minute, const std::string& name) {
    Zone zone(name);
    int64_t local = daysTo(year, month, day) * DAY + minute * 60;
    int64_t before = zone.offset(local - DAY), after = zone.offset(local + DAY);
    bool changed = zone.offset(local - before) != before && zone.offset(local - after) == after;
    return (local - (changed ? after : before)) * 1'000'000'000;
}

}  // namespace org::limitless::traderules
