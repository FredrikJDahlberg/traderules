#include "org/limitless/traderules/bench.h"

/// The interpreter, the handwritten rules and the generated C++.
int main(int argc, char** argv) {
    return org::limitless::traderules::benchmark::bench(argc, argv, org::limitless::traderules::workload::with);
}
