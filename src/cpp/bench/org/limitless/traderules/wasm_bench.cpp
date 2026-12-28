#include "org/limitless/traderules/bench.h"

#include "org/limitless/traderules/versions.h"

/// The same benchmark for the versions in WebAssembly.
int main(int argc, char** argv) {
    return org::limitless::traderules::benchmark::bench(argc, argv, org::limitless::traderules::wasm_versions::with);
}
