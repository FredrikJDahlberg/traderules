#pragma once

#include <dlfcn.h>
#include <unistd.h>

#include <cstdlib>
#include <filesystem>
#include <fstream>
#include <stdexcept>
#include <string>

/// Compiling generated C++ and loading it into this process.
namespace org::limitless::traderules {

inline const char* const FIELDS[] = {"last", "bid", "ask", "spread", "position", "vwap", "volume", "openOrders"};

/// What generated code starts with. MISSING, SCALE and the rounding are those of the engine.
/// The types are the engine's own, by name and namespace, as the checked build compares the functions' types.
inline const char* const PRELUDE = R"(using i64 = __INT64_TYPE__;
using u64 = __UINT64_TYPE__;
namespace org::limitless::traderules {
struct Values { i64 last, bid, ask, spread, position, vwap, volume, openOrders; };
struct Match { i64 index, limit; };
}
using org::limitless::traderules::Values;
using org::limitless::traderules::Match;
static constexpr i64 MISSING = -9223372036854775807LL - 1, SCALE = 1000000;
static inline i64 down(i64 v, i64 tickSize) { i64 unit = SCALE * tickSize; return (v / unit - (v % unit < 0)) * tickSize; }
static inline i64 up(i64 v, i64 tickSize) { i64 unit = SCALE * tickSize; return (v / unit + (v % unit > 0)) * tickSize; }
)";

struct Library {
    void* handle;

    explicit Library(const std::string& code) {
        std::string folder = std::filesystem::temp_directory_path() / "traderules-XXXXXX";
        if (!mkdtemp(folder.data())) throw std::runtime_error("cannot make a temporary folder");
        std::string source = folder + "/rules.cpp", library = folder + "/rules.dylib";
        std::ofstream(source) << code;
#ifdef TRADERULES_CHECKED
        // With the same checks as this process. An overflow stops the program.
        std::string flags = " -g -O1 -fsanitize=address,undefined -fno-sanitize-recover=all";
        if (const char* copy = std::getenv("TRADERULES_KEEP_CODE")) std::ofstream(copy) << code;
#else
        // Overflow wraps around, as in Java and WebAssembly, rather than being undefined.
        std::string flags = " -O3 -fwrapv";
#endif
        std::string command = "\"" TRADERULES_CXX "\" -std=c++20" + flags + " -shared -fPIC -o '" + library + "' '" + source + "'";
        bool compiled = std::system(command.c_str()) == 0;
        handle = compiled ? dlopen(library.c_str(), RTLD_NOW | RTLD_LOCAL) : nullptr;
        std::filesystem::remove_all(folder);  // a loaded library stays usable
        if (!handle) throw std::runtime_error("the generated C++ does not compile or load");
    }
    template <class Function>
    Function get(const std::string& name) const {
        auto f = reinterpret_cast<Function>(dlsym(handle, name.c_str()));
        if (!f) throw std::runtime_error("a generated function is missing");
        return f;
    }
    ~Library() { dlclose(handle); }
    Library(const Library&) = delete;
    Library& operator=(const Library&) = delete;
};

}  // namespace org::limitless::traderules
