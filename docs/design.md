# traderules: a rule language for traders

Dec 28, 2026 · Fredrik Dahlberg

The main design problem is that a trader or other business user can write a rule, check it and know what it will do. traderules uses a fixed structure with named settings for this: it is easy to read and easy to check.

## Where such languages are used

traderules targets four areas where rules change often and business users ask for the changes: trading strategies, order routing, order checks and surveillance.

| Area | In use today | In traderules |
| --- | --- | --- |
| Strategies and conditional orders | [EasyLanguage](https://developer.tradestation.com/easylanguage/), TradeStation’s language for traders, can execute orders on set conditions | Yes, trader rules |
| Order routing | [Chronicle FIX Router](https://chronicle.software/tech-hub/technical-information/chronicle-fix/fix-ui-routing-rules) has conditions on FIX fields; the first matching rule wins | Yes, order rules |
| Order checks | A [broker-dealer rules engine](https://patents.google.com/patent/US8494948B2/en) can stop an order, send it for approval, warn or accept; rules are set on screens, not written | Yes, order rules |
| Surveillance | Nasdaq’s [Alice language](https://patents.google.com/patent/US20150356675A1/en) specifies rules for monitoring and alerts | Yes, surveillance rules |
| Order tickets for algorithms | [FIXatdl](https://en.wikipedia.org/wiki/FIXatdl) describes parameters, layout and validation | No, use the standard |
| Derivative payoffs | Barclays Capital’s [Functional Payout Framework](https://www.spinellis.gr/pubs/jrnl/2008-JFP-ExoticTrades/html/FSNB08.html) and [LexiFi](https://www.lexifi.com/technology/algebra/) | No, a separate language for quants |
| Post-trade processes | [Rune](https://github.com/finos/rune-dsl), hosted by FINOS, generates code from a shared model | No, use the shared model |

Exchange matching is left out because its rules seldom change. No public example was found for block aggregation or allocation, so confirm that need with a desk.

## The rule form

```text
rule "buy the dip" {
    market:      XSTO;
    instruments: ERICB, VOLVB;
    window:      09:00 .. 17:25;
    when:        last price < 0.5 % below today.vwap;
    then:        buy { quantity: 500 shares, limit: last price };
    daily:       1;
}
```

A setting is written `name: value;`, braces group what belongs together, commas separate list items and `..` gives a range. The name lets logs and approvals refer to the rule.

- **Fixed section names:** a missing setting is an error, not a hidden default.
- **One way to say each thing:** there are no synonyms. Comparisons use `<`, `<=`, `>`, `>=` and `=`, never words such as “is below”.
- **Trading words are built in:** VWAP, spread, position and “today” need no definition.
- **Numbers have units:** %, bps, SEK and shares cannot be mixed by mistake.
- **Safe defaults:** missing data never sends an order or lets one through a check.
- **Little nesting:** deeper logic becomes a named definition written by a quant or developer.

A rule is for one market, named by its [market identifier code](https://www.iso20022.org/market-identifier-codes), such as `XSTO` for Stockholm. The window is in that market's local time. To trade on two markets, write a rule for each.

A comparison uses current values only. If the price is already below the level when the window opens, the rule acts at once. A rule where the crossing itself is the signal needs a definition written by a quant.

`daily` counts the orders sent, separately for each instrument, and the count survives a restart. Every trader rule needs it, because its condition can stay true for many ticks. A count above 1 also needs a spacing, for example `daily: 3, 10 minutes apart;`. Order and surveillance rules do not have this setting: they run once per event.

## Keywords

This is a proposed starting set, kept small so that a trader can learn all of it.

| Group | Keywords | Used for |
| --- | --- | --- |
| Rule kind | `rule` | What the block defines |
| Trader settings | `market`, `instruments`, `window`, `when`, `then`, `daily` | The sections of a trader rule |
| Comparisons | `<`, `<=`, `>`, `>=`, `=`, `in` | True as long as the condition holds; `in 99 .. 101` tests a range |
| Offsets | `above`, `below` | A level relative to another value, such as `0.5 % below today.vwap` |
| Logic | `and`, `or`, `not` | Combining conditions |
| Time | `for`, `after`, `unless`, `today` | Duration, delay, exception, the current day |
| Actions | `buy`, `sell`, `cancel`, `alert`, `reject` | What the rule asks the engine to do |
| Order | `quantity`, `limit`, `market` | Size and price of an order |
| Daily count | `daily`, `apart` | How many orders a trader rule may send per instrument, and how far apart |
| Market data | `last price`, `bid`, `ask`, `spread`, `volume`, `vwap` | Values from the market |
| Own book | `position`, `open orders`, `filled` | Values from the firm’s own orders |
| Units | `shares`, `%`, `bps` | The unit of a number |

## Names and reference data

Instruments, assets, currencies, venues and accounts are not keywords. The rule editor checks every name against the system’s basic data at compile time, so a rule with a name that does not resolve cannot be saved for use. The names are checked again when the rule is loaded, because the data may have changed since.

- **Resolved to identifiers:** the plugin component translates each name into the integer ID that is used to look up the tradable item. It does this once, when the rule is loaded, so no names are handled per tick. The rule keeps the names the trader wrote, and the log records which ID each became.
- **No guessing:** an unknown or ambiguous name is an error. An instrument's name is looked up on the rule's market, so a share listed on several venues is not ambiguous.
- **Help while writing:** the editor suggests names and shows the full description, venue and currency of each.
- **Units are checked:** a price has the instrument’s currency, and comparing amounts in different currencies needs an explicit conversion.
- **Changes over time:** a rename, corporate action or delisting flags the rules that use the name. Replay looks names up as they were on that day.
- **Groups:** a name such as a portfolio or index stands for a set whose members can change, so the rule must say whether to follow the changes.

### Server check

The front office tool sends the rule text to the server it will run on, test or production. The server parses it, type checks it and resolves the names, then returns either errors with line numbers or the resolved identities. The check activates nothing.

The tool accepts only names that resolve, and adds the identities next to them in a generated block:

```text
resolved "production" {
    ERICB@XSTO: 48213;
    VOLVB@XSTO: 48590;
}
```

- **Names stay the source,** so a reviewer reads names, not numbers. The identities above are examples.
- **Deployment repeats the check.** If a name no longer resolves to the recorded identity, the server refuses the rule.
- **The environment is recorded.** A rule promoted from test is checked again against production.
- **Lookup is read-only** and shows only the instruments and accounts the user may see.

## Tools and testing

Text that reads like English can still be hard to write, because people guess phrases the grammar does not accept. Traders should start with templates where they fill in values, then get a sentence builder with menus, and free text last. All three should produce the same syntax tree.

- Errors use trading terms, not parser messages.
- The system reads the rule back in plain words, with its daily total: up to 2 orders and 1,000 shares for the first example.
- A replay shows when the rule would have fired yesterday, and why.
- Going live needs a confirmation, plus a second person’s approval for rules that send orders.

To test usability, ask a few traders to predict what a rule does, then change one, then write one. A rule that is misread but seems understood is worse than a syntax error.

## Plugin or engine

Most decisions can be written in the plugin, but little of the machinery. If a badly written rule could break something, it belongs in the engine.

| Area | In the plugin | In the engine |
| --- | --- | --- |
| Pre-trade risk and compliance | Aggregates, denominators, limits, action on a breach | Reserving shared limits, consistency across partitions |
| Execution | When to trade, how much, at what price | Order states, fills crossing cancels, never exceeding the quantity |
| Smart order routing | Venue scores, preferences, exclusions | Combined book, latency estimates, sending orders |
| Fill allocation | Method and rounding policy | Event log, corrections, allocations adding up to the fills |
| Surveillance | Patterns, thresholds, time windows | Rebuilding the book, replay, linking accounts |

The language stays easy for traders if the work is split into three layers:

1. **Templates and rules** for traders: conditions, limits and actions.
2. **Definitions** for quants: new terms such as a signal or venue score, in a richer but still bounded form.
3. **Engine code** for developers: state, protocols and numerical methods.

Rules that need their own memory are the hardest, such as becoming more aggressive if half an order is unfilled after ten minutes. A few built-in forms (`after`, `unless`, `then`) should come before free variables and states.

To measure how much fits, collect 30–50 real rules or change requests from a desk and sort them into the three layers. Those that fit none show what is missing.

## Order management examples

These examples are illustrative. They add rule kinds (`order`, `aggregate`, `allocation`) and words such as `hold`, `route` and `group by` to the keywords above.

Stop a price typing mistake:

```text
order "price check" {
    when: new limit order, amended limit order;
    if:   order.limit differs from last price by more than 5 %;
    then: reject { reason: "limit too far from market" };
}
```

Require approval for large orders:

```text
order "large order" {
    when: new order, amended order;
    if:   order.value > 5 000 000 SEK;
    then: hold { approver: desk head };
}
```

An approval covers only the version of the order that was approved, so an amendment is checked again. While an amendment is held, the order already in the market stays as it was. `order.value` uses the limit price, or the last price for a market order.

Flag orders that are not trading:

```text
order "not filling" {
    when:   order open for 30 minutes;
    if:     order.filled = 0 shares;
    then:   alert { to: order.trader };
}
```

Route large orders to an algorithm:

```text
order "large to algo" {
    when: new order;
    if:   order.quantity > 10 % of average daily volume;
    then: route { to: VWAP algo, until: 17:25 Europe/Stockholm };
}
```

Combine client orders into a block:

```text
aggregate "same day, same share" {
    orders:   new, not yet sent;
    group by: instrument, side, order type;
    window:   09:00 .. 10:00, Europe/Stockholm;
    then:     block { limit: most restrictive };
}
```

Divide the fills of a block:

```text
allocation "pro rata" {
    method:   pro_rata by order quantity;
    rounding: once when the block closes, largest remainder first;
    price:    average of block fills;
}
```

A block closes when it is filled, cancelled or expired. Rounding again after each fill could take shares back: for orders of 6, 6 and 2 shares, 10 filled gives 4, 4 and 2, but 11 filled gives 5, 5 and 1.

The engine still owns the order states, the link between client orders and blocks, and the check that allocations add up to the fills.

## Missing data

A condition that needs a missing value is unknown, neither true nor false. What happens then depends on the rule:

| Rule | When its condition is unknown |
| --- | --- |
| Trader rule | Does nothing, and logs why |
| Order check | Holds the order for a person to decide |
| Routing | Holds the order for a person to decide |
| Aggregation | Leaves the order out of the block |
| Surveillance | Alerts that the rule could not be evaluated |

- **Logic:** `not` unknown is still unknown. `and` is false if any part is false, `or` is true if any part is true, and otherwise an unknown part makes the result unknown.
- **Old data:** a value older than the limit set for its source counts as missing.
- **Values that do not apply:** a market order has no limit price, which is not missing data. The compiler refuses a rule that uses `order.limit` unless it covers only limit orders.

## When several rules match

Every new or amended order goes through the same steps, including orders sent by trader rules:

1. **Check:** all checks run. Any `reject` wins, then any `hold`.
2. **Approve:** a held order waits for every approver named. The checks then run again on current data, without repeating a hold already approved for that version.
3. **Aggregate:** the first matching rule applies, so an order joins at most one block. The block is a new order and goes through the checks itself.
4. **Route:** the first matching rule applies. If none matches, the order takes the default route, which must be defined.

The order of aggregation and routing rules is shown in the editor, and changing it needs the same approval as changing a rule. An `alert` never stops or changes an order, so every matching alert is sent.

## Surveillance example

A surveillance rule only raises alerts; it never changes an order. This illustrative example adds the rule kind `surveillance` and the words `cancelled` and `within`:

```plain
surveillance "large order pulled" {
    when:   order cancelled within 5 seconds of entry;
    if:     order.quantity > 10 % of average daily volume;
    then:   alert { to: surveillance desk };
}
```

The engine rebuilds the book and links related accounts. The rule sets the pattern, threshold and time window.

## Implementation language: Java or C++

The compiled rules should be in the same language as the engine that runs them, so that no call or data crosses a language boundary. Where the engine can be either, Java is the safer choice.

|  | Java | C++ |
| --- | --- | --- |
| Faulty generated code | Throws an exception the engine can catch | Can corrupt memory or stop the process |
| Loading a new version | Class loader, in the running process | Shared library and `dlopen`, harder to unload safely |
| Speed | Fast once warm; a new rule starts slow, and garbage collection can add pauses | Fastest and most predictable |

The grammar, checks and editor can be the same for both: ANTLR4 generates parsers for Java and C++. An interpreter comes first, as the reference that compiled rules must match on recorded market data.

## Grammar for a performance test

This ANTLR4 grammar covers only trader rules, the part evaluated on every price tick. Its generated Java parser gave the right result on 17 test rules, 7 valid and 10 invalid, with no ambiguities.

```text
grammar TradeRulesPerf;

ruleFile    : tradeRule+ EOF ;

tradeRule   : 'rule' STRING '{'
                  'instruments' ':' INSTRUMENT (',' INSTRUMENT)* ';'
                  'window' ':' TIME '..' TIME (',' ZONE)? ';'
                  'when' ':' condition ';'
                  'then' ':' action ';'
                  'daily' ':' INT (',' INT 'minutes' 'apart')? ';'
              '}' ;

condition   : conjunction ('or' conjunction)* ;
conjunction : term ('and' term)* ;
term        : 'not' term
            | '(' condition ')'
            | comparison ;
comparison  : operand ('<' | '<=' | '>' | '>=' | '=') operand ;

operand     : level
            | number CURRENCY
            | number 'shares' ;
level       : (number ('%' | 'bps') ('above' | 'below'))? field ;
field       : 'last' 'price' | 'bid' | 'ask' | 'spread' | 'position'
            | 'today' '.' ('vwap' | 'volume') ;

action      : ('buy' | 'sell') '{' 'quantity' ':' INT 'shares' ','
                                   'limit' ':' level '}' ;
number      : INT | DECIMAL ;

INSTRUMENT  : [A-Z0-9]+ '@' [A-Z0-9]+ ;
ZONE        : [A-Z] [A-Za-z_]+ '/' [A-Z] [A-Za-z_]+ ;
CURRENCY    : [A-Z] [A-Z] [A-Z] ;
TIME        : [0-9] [0-9] ':' [0-9] [0-9] ;
DECIMAL     : [0-9]+ '.' [0-9]+ ;
INT         : [0-9]+ ;
STRING      : '"' ~["\r\n]* '"' ;
WS          : [ \t\r\n]+ -> skip ;
```

The type checker, not the grammar, checks units, times, currencies and the spacing that a count above 1 needs. The reader also refuses a spacing of more than a day, and more than 10 brackets and `not`s inside each other. Parsing and type checking do not run per tick, so they are timed separately.

| Rule size | Comparisons | Condition |
| --- | --- | --- |
| Small | 1 | `last price < 0.5 % below today.vwap` |
| Medium | 4 | The small one, `and spread <= 0.10 SEK and position < 5000 shares and today.volume > 100000 shares` |
| Large | 16 | Four medium conditions joined with `or`, each with a different percentage |

- **Latency:** p50, p99 and p99.9 per tick, from the tick arriving to the decision.
- **Versions:** the interpreter, the compiled rules, and the same rule written by hand as the best case.
- **Data:** one set where the first comparison fails, one where every comparison is evaluated and one where the rule fires, because `and` and `or` can stop early.
- **Scale:** 1, 100 and 10,000 rules, on one instrument and spread over many.
