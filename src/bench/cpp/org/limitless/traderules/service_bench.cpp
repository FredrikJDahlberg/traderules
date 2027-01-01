#include <cmath>
#include <cstring>

#include "org/limitless/traderules/bench.h"
#include "org/limitless/traderules/service.h"

/// The latency of the rule service per message, from the messages that Java's ServiceBench wrote.
using namespace org::limitless::traderules;

namespace {

std::string contents(const std::string& path) {
    std::ifstream in(path, std::ios::binary);
    if (!in) throw std::runtime_error("cannot read " + path + ", which gradle serviceBench writes");
    return {std::istreambuf_iterator<char>(in), {}};
}

struct Counter {
    int64_t orders = 0;
    void onOrder(std::span<const char>) { orders++; }
};

void print(const char* what, const std::vector<int64_t>& counts, int64_t total) {
    printf("%-22s", what);
    for (double p : {0.5, 0.99, 0.999}) {
        int64_t rest = int64_t(std::ceil(double(total) * p));
        size_t ns = 0;
        while ((rest -= counts[ns]) > 0) ns++;
        printf("%8zu", ns);
    }
    printf("   n=%lld\n", static_cast<long long>(total));
}

}  // namespace

int main(int, char** args) {
    constexpr int WARM_UP = 1, PASSES = 8;
    const std::string folder = args[1], in = contents(folder + "/service-bench.in");
    Counter counter;
    Safety safety;
    RuleService service({Orders::ALL, false, {7}, 100'000, 1'000, 1'000'000'000'000, 900, 900}, safety, counter);
    auto lengthAt = [&](size_t at) {
        uint32_t length;
        std::memcpy(&length, &in[at], 4);
        return length;
    };
    auto templateAt = [&](size_t at) {
        uint16_t id;
        std::memcpy(&id, &in[at + 4 + 2], 2);
        return id;
    };
    size_t start = 0;
    for (; templateAt(start) != sbe::StartOfDay::sbeTemplateId(); start += 4 + lengthAt(start))
        service.onMessage({&in[start + 4], lengthAt(start)});
    service.load(contents(folder + "/MIXED-10000x100.rules"));
    std::vector<int64_t> counts[2] = {std::vector<int64_t>(1'000'001), std::vector<int64_t>(1'000'001)};
    int64_t totals[2] = {0, 0};
    for (int pass = 0; pass < WARM_UP + PASSES; pass++)
        for (size_t at = start; at < in.size();) {
            uint32_t length = lengthAt(at);
            bool trade = templateAt(at) == sbe::Trade::sbeTemplateId();
            int64_t before = benchmark::now();
            service.onMessage({&in[at + 4], length});
            int64_t ns = benchmark::now() - before;
            at += 4 + length;
            if (pass < WARM_UP) continue;
            counts[trade][size_t(std::min<int64_t>(ns, 1'000'000))]++;
            totals[trade]++;
        }
    printf("C++, ns per message         p50     p99   p99.9   %lld orders a pass, %lld refused\n",
           static_cast<long long>(counter.orders / (WARM_UP + PASSES)), static_cast<long long>(service.refused()));
    print("orders in the market", counts[0], totals[0]);
    print("trades", counts[1], totals[1]);
}
