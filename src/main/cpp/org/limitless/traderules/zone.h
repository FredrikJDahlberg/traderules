#pragma once

#include <cstdint>
#include <string>

namespace org::limitless::traderules {

/// The time of a local minute of a day, in nanoseconds since 1970. A day past the month's end is in the next months. As in
/// Java, a time that the clocks skip is moved forward by as much as they are, and of one that comes twice the first is meant.
/// Reads the system's file for the zone, and changes nothing in the process, such as TZ, so any thread may call it.
int64_t localNanos(int year, int month, int day, int minute, const std::string& zone);

}  // namespace org::limitless::traderules
