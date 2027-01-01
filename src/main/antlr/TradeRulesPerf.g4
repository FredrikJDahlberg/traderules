grammar TradeRulesPerf;

ruleFile    : tradeRule+ EOF ;

tradeRule   : 'rule' STRING '{'
                  'market' ':' name ';'
                  'instruments' ':' name (',' name)* ';'
                  'window' ':' TIME '..' TIME ';'
                  'when' ':' condition ';'
                  'then' ':' orderAction ';'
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
            | 'open' 'orders'
            | 'today' '.' ('vwap' | 'volume') ;

orderAction : ('buy' | 'sell') '{' 'quantity' ':' INT 'shares' ','
                                   'limit' ':' level '}' ;
number      : INT | DECIMAL ;

// An instrument can look like a currency or a number, such as SEB or 700.
name        : NAME | CURRENCY | INT ;

CURRENCY    : [A-Z] [A-Z] [A-Z] ;
TIME        : [0-9] [0-9] ':' [0-9] [0-9] ;
DECIMAL     : [0-9]+ '.' [0-9]+ ;
INT         : [0-9]+ ;
NAME        : [A-Z0-9]+ ;
STRING      : '"' ~["\r\n]* '"' ;
WS          : [ \t\r\n]+ -> skip ;
