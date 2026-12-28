package org.limitless.traderules;

import java.util.Map;
import java.util.TreeMap;

/** The markets a rule can name, and their time zones. The same as in the C++ version's markets.h. */
final class Markets {
    private Markets() { }

    static final Map<String, String> ZONES = new TreeMap<>(Map.ofEntries(
            Map.entry("XSTO", "Europe/Stockholm"),
            Map.entry("XHEL", "Europe/Helsinki"),
            Map.entry("XCSE", "Europe/Copenhagen"),
            Map.entry("XOSL", "Europe/Oslo"),
            Map.entry("XICE", "Atlantic/Reykjavik"),
            Map.entry("XLON", "Europe/London"),
            Map.entry("XDUB", "Europe/Dublin"),
            Map.entry("XPAR", "Europe/Paris"),
            Map.entry("XAMS", "Europe/Amsterdam"),
            Map.entry("XBRU", "Europe/Brussels"),
            Map.entry("XLIS", "Europe/Lisbon"),
            Map.entry("XMIL", "Europe/Rome"),
            Map.entry("XMAD", "Europe/Madrid"),
            Map.entry("XETR", "Europe/Berlin"),
            Map.entry("XFRA", "Europe/Berlin"),
            Map.entry("XSWX", "Europe/Zurich"),
            Map.entry("XWBO", "Europe/Vienna"),
            Map.entry("XWAR", "Europe/Warsaw"),
            Map.entry("XNYS", "America/New_York"),
            Map.entry("XNAS", "America/New_York"),
            Map.entry("XTSE", "America/Toronto"),
            Map.entry("XTKS", "Asia/Tokyo"),
            Map.entry("XHKG", "Asia/Hong_Kong"),
            Map.entry("XSES", "Asia/Singapore"),
            Map.entry("XASX", "Australia/Sydney")));
}
