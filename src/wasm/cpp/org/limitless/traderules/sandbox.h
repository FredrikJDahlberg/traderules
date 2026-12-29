#pragma once

#include <wasmtime.h>

#include <stdexcept>
#include <string>

/// What the WebAssembly versions share: running a module, and rounding inside it.
namespace org::limitless::traderules {

inline const std::string ROUNDING = R"(
  (func $down (param $v i64) (param $unit i64) (result i64)
    (i64.sub (i64.div_s (local.get $v) (local.get $unit))
             (i64.extend_i32_u (i64.lt_s (i64.rem_s (local.get $v) (local.get $unit)) (i64.const 0)))))
  (func $up (param $v i64) (param $unit i64) (result i64)
    (i64.add (i64.div_s (local.get $v) (local.get $unit))
             (i64.extend_i32_u (i64.gt_s (i64.rem_s (local.get $v) (local.get $unit)) (i64.const 0)))))
)";

inline std::string take(wasmtime_error_t* error, wasm_trap_t* trap) {
    if (!error && !trap) return "";
    wasm_byte_vec_t m;
    if (error) {
        wasmtime_error_message(error, &m);
        wasmtime_error_delete(error);
    } else {
        wasm_trap_message(trap, &m);
        wasm_trap_delete(trap);
    }
    std::string s(m.data, m.size);
    wasm_byte_vec_delete(&m);
    return s;
}

inline void check(wasmtime_error_t* error, wasm_trap_t* trap = nullptr) {
    if (std::string m = take(error, trap); !m.empty()) throw std::runtime_error("WebAssembly: " + m);
}

/// One instantiated module.
struct Sandbox {
    wasm_engine_t* engine = wasm_engine_new();
    wasmtime_store_t* store = wasmtime_store_new(engine, nullptr, nullptr);
    wasmtime_context_t* context = wasmtime_store_context(store);
    wasmtime_module_t* module = nullptr;
    wasmtime_instance_t instance{};

    explicit Sandbox(const std::string& wat) {
        wasm_byte_vec_t bytes;
        check(wasmtime_wat2wasm(wat.data(), wat.size(), &bytes));
        auto* error = wasmtime_module_new(engine, reinterpret_cast<const uint8_t*>(bytes.data), bytes.size, &module);
        wasm_byte_vec_delete(&bytes);
        check(error);
        wasm_trap_t* trap = nullptr;
        error = wasmtime_instance_new(context, module, nullptr, 0, &instance, &trap);
        check(error, trap);
    }
    ~Sandbox() {
        if (module) wasmtime_module_delete(module);
        wasmtime_store_delete(store);
        wasm_engine_delete(engine);
    }
    Sandbox(const Sandbox&) = delete;
    Sandbox& operator=(const Sandbox&) = delete;

    wasmtime_extern_t get(const std::string& name) {
        wasmtime_extern_t item;
        if (!wasmtime_instance_export_get(context, &instance, name.data(), name.size(), &item))
            throw std::runtime_error("no export " + name);
        return item;
    }
};

}  // namespace org::limitless::traderules
