#include "org/limitless/traderules/service.h"

#include <cstring>
#include <iostream>

using namespace org::limitless::traderules;

#ifdef TRADERULES_CHECKED
/// ANTLR's library is installed without these checks, so vectors that pass between it and this program look damaged. Only
/// that kind of check is off; reading outside a vector is still found by the standard library's own checks.
extern "C" const char* __asan_default_options() { return "detect_container_overflow=0"; }
#endif

/// Runs the rule service on the messages that Java's test made, with errors among them. It must write the same bytes.
namespace {

std::string contents(const std::string& path) {
    std::ifstream in(path, std::ios::binary);
    if (!in) throw std::runtime_error("cannot read " + path + ", which gradle serviceTest writes");
    return {std::istreambuf_iterator<char>(in), {}};
}

struct Recorder {
    std::string all;
    void onOrder(std::span<const char> order) {
        uint32_t length = uint32_t(order.size());
        for (int i = 0; i < 4; i++) all += char(length >> 8 * i);
        all.append(order.data(), order.size());
    }
};

/// The file's name says how to set up the service: whose orders are quoted, and whether it keeps the own books.
void compare(const std::filesystem::path& file) {
    std::string name = file.stem(), base = file.parent_path() / name;
    Orders quotes = name.starts_with("OWN") ? Orders::OWN : Orders::ALL;
    bool ownBooks = name.find("-true") != std::string::npos;
    std::string in = contents(base + ".in"), out = contents(base + ".out");
    Recorder recorder;
    Safety safety;
    // In the random messages the limits are lower and the values are soon too old, as in Java's test.
    bool fixed = name.find("-case") != std::string::npos;
    RuleService service({quotes, ownBooks, {7, 9}, 400, 5, fixed ? 1'000'000 : 300'000, fixed ? 1'800 : 120, fixed ? 600 : 15}, safety, recorder);
    size_t messages = 0;
    bool loaded = false;
    for (size_t at = 0; at < in.size(); messages++) {
        uint32_t length;
        std::memcpy(&length, &in[at], 4);
        // A copy of its own size, so that the checked build finds a read past the end.
        std::vector<char> message(in.begin() + long(at) + 4, in.begin() + long(at) + 4 + length);
        if (!loaded && sbe::MessageHeader(message.data(), length).templateId() == sbe::StartOfDay::sbeTemplateId()) {
            service.load(contents(base + ".rules"));
            loaded = true;
        }
        service.onMessage(message);
        at += 4 + length;
        if (out.compare(0, recorder.all.size(), recorder.all) != 0)
            throw std::runtime_error(name + ": the orders differ from Java's after message " + std::to_string(messages));
    }
    if (recorder.all.size() != out.size()) throw std::runtime_error(name + ": fewer orders than Java's");
    std::string counts = std::to_string(service.refused()) + " " + std::to_string(service.unknownOrders()) + " " +
                         std::to_string(service.overRate()) + " " + std::to_string(service.overValue()) + "\n";
    if (counts != contents(base + ".counts")) throw std::runtime_error(name + ": other messages were refused than in Java");
    std::cout << name << ": " << messages << " messages, " << out.size() << " bytes of orders, the same as Java's\n";
}

}  // namespace

int main(int, char** args) {
    try {
        int files = 0;
        for (auto& file : std::filesystem::directory_iterator(std::filesystem::path(args[1]) / "service"))
            if (file.path().extension() == ".in") compare(file.path()), files++;
        if (files < 10) throw std::runtime_error("too few files, which gradle serviceTest writes");
    } catch (const std::exception& e) {
        std::cerr << "FAILED: " << e.what() << "\n";
        return 1;
    }
}
