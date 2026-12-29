cmake_minimum_required(VERSION 3.24)
project(traderules CXX)
set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
if(NOT CMAKE_BUILD_TYPE)
  set(CMAKE_BUILD_TYPE Release)
endif()

# brew install antlr antlr4-cpp-runtime, and wasmtime for the versions in WebAssembly
find_package(antlr4-runtime REQUIRED)
if(NOT ANTLR_JAR)  # or -DANTLR_JAR=..., of the same version as the runtime
  file(GLOB ANTLR_JAR /opt/homebrew/opt/antlr/antlr-*-complete.jar /usr/local/opt/antlr/antlr-*-complete.jar)
endif()

# The folders follow the namespace, and headers are included by their full path.
set(NAMESPACE org/limitless/traderules)

set(GRAMMAR ${CMAKE_SOURCE_DIR}/src/main/antlr/TradeRulesPerf.g4)
set(GEN ${CMAKE_BINARY_DIR}/generated)
file(MAKE_DIRECTORY ${GEN})
add_custom_command(
  OUTPUT ${GEN}/TradeRulesPerfLexer.cpp ${GEN}/TradeRulesPerfParser.cpp
  COMMAND ${CMAKE_COMMAND} -E copy ${GRAMMAR} ${GEN}
  COMMAND java -jar ${ANTLR_JAR} -Werror -Dlanguage=Cpp -no-listener -package org::limitless::traderules::grammar TradeRulesPerf.g4
  WORKING_DIRECTORY ${GEN}
  DEPENDS ${GRAMMAR})

# The engine, the native rules and the interpreter, which need nothing from the other folders.
add_library(rules STATIC src/main/cpp/${NAMESPACE}/reader.cpp src/main/cpp/${NAMESPACE}/generated.cpp
            src/main/cpp/${NAMESPACE}/native_batch.cpp src/main/cpp/${NAMESPACE}/interpreter.cpp src/main/cpp/${NAMESPACE}/zone.cpp
            ${GEN}/TradeRulesPerfLexer.cpp ${GEN}/TradeRulesPerfParser.cpp)
target_include_directories(rules PUBLIC src/main/cpp)
target_include_directories(rules SYSTEM PRIVATE ${GEN} ${ANTLR4_INCLUDE_DIR})
target_link_libraries(rules PRIVATE antlr4_shared)
target_compile_options(rules PUBLIC -Wall -Wextra)
target_compile_definitions(rules PUBLIC TRADERULES_CXX="${CMAKE_CXX_COMPILER}")

# For the replay: finds memory faults and overflow, also in the generated code. Much slower.
option(CHECKED "Stop at memory faults and undefined behaviour" OFF)
if(CHECKED)
  target_compile_definitions(rules PUBLIC TRADERULES_CHECKED _LIBCPP_HARDENING_MODE=_LIBCPP_HARDENING_MODE_EXTENSIVE)
  target_compile_options(rules PUBLIC -g -O1 -fno-omit-frame-pointer -fsanitize=address,undefined -fno-sanitize-recover=all)
  target_link_options(rules PUBLIC -fsanitize=address,undefined)
endif()

# The rule service, which keeps the values up to date from messages. Header-only, like the order book it uses.
set(ORDERBOOK_DIR ${CMAKE_SOURCE_DIR}/../orderbook CACHE PATH "The folder of the order book's repository")
if(NOT EXISTS ${ORDERBOOK_DIR}/CMakeLists.txt)
  message(FATAL_ERROR "The rule service needs the orderbook repository. It is not in ${ORDERBOOK_DIR}; set ORDERBOOK_DIR")
endif()
add_subdirectory(${ORDERBOOK_DIR} orderbook EXCLUDE_FROM_ALL)

# The messages' codecs. Java's are made from the same schema with the same tool, so the versions must be equal.
set(SBE_VERSION 1.42.1)
set(SBE_JAR ${CMAKE_BINARY_DIR}/sbe-all-${SBE_VERSION}.jar CACHE FILEPATH "The SBE tool, which is fetched if it is not there")
if(NOT EXISTS ${SBE_JAR})
  file(DOWNLOAD https://repo1.maven.org/maven2/uk/co/real-logic/sbe-all/${SBE_VERSION}/sbe-all-${SBE_VERSION}.jar ${SBE_JAR}
       EXPECTED_HASH SHA256=97de6dd7999f20e9ca2383efd3189a0aa117b0a4d3432f13a393ecff67b2479e TLS_VERIFY ON)
endif()
set(SBE_SCHEMA ${CMAKE_SOURCE_DIR}/src/main/sbe/sbe-traderules.xml)
set(SBE_GEN ${CMAKE_BINARY_DIR}/generated-sbe)
add_custom_command(
  OUTPUT ${SBE_GEN}/org_limitless_traderules_sbe/NewOrder.h
  COMMAND java --add-opens=java.base/jdk.internal.misc=ALL-UNNAMED -Dsbe.output.dir=${SBE_GEN} -Dsbe.target.language=Cpp
          -Dsbe.validation.stop.on.error=true -Dsbe.validation.warnings.fatal=true -jar ${SBE_JAR} ${SBE_SCHEMA}
  DEPENDS ${SBE_SCHEMA})
add_custom_target(sbe_codecs DEPENDS ${SBE_GEN}/org_limitless_traderules_sbe/NewOrder.h)
add_library(rule_service INTERFACE)
add_dependencies(rule_service sbe_codecs)
target_include_directories(rule_service SYSTEM INTERFACE ${SBE_GEN})
target_link_libraries(rule_service INTERFACE rules orderbook::orderbook)

# The tests also check the benchmark's rules, updates and handwritten versions.
add_executable(rules_test src/test/cpp/${NAMESPACE}/test.cpp)
target_include_directories(rules_test PRIVATE src/test/cpp src/bench/cpp)
target_link_libraries(rules_test rules)
add_executable(replay src/test/cpp/${NAMESPACE}/replay.cpp)
target_include_directories(replay PRIVATE src/test/cpp)
target_link_libraries(replay rules)
add_executable(rules_bench src/bench/cpp/${NAMESPACE}/bench.cpp)
target_include_directories(rules_bench PRIVATE src/bench/cpp)
target_link_libraries(rules_bench rules)

add_executable(service_test src/test/cpp/${NAMESPACE}/service_test.cpp)
target_link_libraries(service_test rule_service)
add_executable(service_bench src/bench/cpp/${NAMESPACE}/service_bench.cpp)
target_include_directories(service_bench PRIVATE src/bench/cpp)
target_link_libraries(service_bench rule_service)

enable_testing()
foreach(group 1 2 3 4)
  add_test(NAME rules${group} COMMAND rules_test ${CMAKE_SOURCE_DIR}/build/golden ${group})
endforeach()

add_test(NAME service COMMAND service_test ${CMAKE_SOURCE_DIR}/build/golden)

# Simulated days with the benchmark's rules and with random ones, in small and large batches.
set(RULES ${CMAKE_SOURCE_DIR}/build/golden)
add_test(NAME replay-mixed-100 COMMAND replay ${RULES}/MIXED-10000x100.rules)
add_test(NAME replay-mixed-1 COMMAND replay ${RULES}/MIXED-10000x1.rules --instruments 1 --per-day 500)
add_test(NAME replay-random-small COMMAND replay ${RULES}/batch-24.txt --instruments 150 --price 10000)
add_test(NAME replay-random-large COMMAND replay ${RULES}/batch-150.txt --instruments 24 --price 10000 --per-day 5000)

# The versions in WebAssembly, only for comparison.
find_library(WASMTIME wasmtime)
find_path(WASMTIME_INCLUDE wasmtime.h)
if(WASMTIME AND WASMTIME_INCLUDE)
  set(WASM_FOUND ON)
else()
  set(WASM_FOUND OFF)
endif()
option(WASM "Build the versions in WebAssembly, which need wasmtime" ${WASM_FOUND})
if(WASM)
  if(NOT WASM_FOUND)
    message(FATAL_ERROR "WASM needs wasmtime")
  endif()
  add_library(wasm_rules STATIC src/wasm/cpp/${NAMESPACE}/wasm.cpp src/wasm/cpp/${NAMESPACE}/batch.cpp)
  target_include_directories(wasm_rules PUBLIC src/wasm/cpp)
  target_include_directories(wasm_rules SYSTEM PUBLIC ${WASMTIME_INCLUDE})
  target_link_libraries(wasm_rules PUBLIC rules ${WASMTIME})
  add_executable(wasm_test src/wasm/cpp/${NAMESPACE}/test.cpp)
  target_include_directories(wasm_test PRIVATE src/bench/cpp src/test/cpp)
  target_link_libraries(wasm_test wasm_rules)
  add_executable(wasm_bench src/bench/cpp/${NAMESPACE}/wasm_bench.cpp)
  target_include_directories(wasm_bench PRIVATE src/bench/cpp)
  target_link_libraries(wasm_bench wasm_rules)
  foreach(group 1 2 3)
    add_test(NAME wasm${group} COMMAND wasm_test ${RULES} ${group})
  endforeach()
endif()
