#pragma once

#include <map>
#include <string>

namespace org::limitless::traderules {

/// The markets a rule can name, and their time zones. The same as in Java's Markets.
inline const std::map<std::string, std::string> MARKET_ZONES = {
    {"XSTO", "Europe/Stockholm"},
    {"XHEL", "Europe/Helsinki"},
    {"XCSE", "Europe/Copenhagen"},
    {"XOSL", "Europe/Oslo"},
    {"XICE", "Atlantic/Reykjavik"},
    {"XLON", "Europe/London"},
    {"XDUB", "Europe/Dublin"},
    {"XPAR", "Europe/Paris"},
    {"XAMS", "Europe/Amsterdam"},
    {"XBRU", "Europe/Brussels"},
    {"XLIS", "Europe/Lisbon"},
    {"XMIL", "Europe/Rome"},
    {"XMAD", "Europe/Madrid"},
    {"XETR", "Europe/Berlin"},
    {"XFRA", "Europe/Berlin"},
    {"XSWX", "Europe/Zurich"},
    {"XWBO", "Europe/Vienna"},
    {"XWAR", "Europe/Warsaw"},
    {"XNYS", "America/New_York"},
    {"XNAS", "America/New_York"},
    {"XTSE", "America/Toronto"},
    {"XTKS", "Asia/Tokyo"},
    {"XHKG", "Asia/Hong_Kong"},
    {"XSES", "Asia/Singapore"},
    {"XASX", "Australia/Sydney"},
};

}  // namespace org::limitless::traderules
