#include "org/limitless/traderules/interpreter.h"

#include <algorithm>

namespace org::limitless::traderules {

Interpreted::Truth Interpreted::eval(const Condition& c, const Values& t) {
    switch (c.kind) {
        case Condition::OR: {
            Truth r = FALSE;
            for (auto& p : c.parts)
                if ((r = std::max(r, eval(p, t))) == TRUE) break;
            return r;
        }
        case Condition::AND: {
            Truth r = TRUE;
            for (auto& p : c.parts)
                if ((r = std::min(r, eval(p, t))) == FALSE) break;
            return r;
        }
        case Condition::NOT:
            return Truth(TRUE - eval(c.parts[0], t));
        case Condition::COMPARE:
            break;
    }
    int64_t l = value(c.left, t), r = value(c.right, t);
    if (l == MISSING || r == MISSING) return UNKNOWN;
    bool b = false;
    switch (c.op) {
        case Op::LT:
            b = l < r;
            break;
        case Op::LE:
            b = l <= r;
            break;
        case Op::GT:
            b = l > r;
            break;
        case Op::GE:
            b = l >= r;
            break;
        case Op::EQ:
            b = l == r;
            break;
    }
    return b ? TRUE : FALSE;
}

}  // namespace org::limitless::traderules
