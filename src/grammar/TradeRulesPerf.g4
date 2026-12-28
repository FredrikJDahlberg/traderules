grammar TradeRulesPerf;

ruleFile    : tradeRule+ EOF ;

tradeRule   : 'rule' STRING '{'
                  'instruments' ':' INSTRUMENT (',' INSTRUMENT)* ';'
                  'window' ':' TIME '..' TIME ',' ZONE ';'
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
