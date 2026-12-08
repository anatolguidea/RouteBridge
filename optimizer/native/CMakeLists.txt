cmake_minimum_required(VERSION 3.25)
project(routebridge_optimizer LANGUAGES CXX)

find_package(ortools 9.15 CONFIG REQUIRED)
find_package(Threads REQUIRED)
include(FetchContent)
set(JSON_BuildTests OFF)
FetchContent_Declare(json
  URL https://github.com/nlohmann/json/releases/download/v3.12.0/json.tar.xz
  URL_HASH SHA256=42f6e95cad6ec532fd372391373363b62a14af6d771056dbfc86160e6dfff7aa
)
FetchContent_MakeAvailable(json)

set(ROUTEBRIDGE_HTTPLIB_HEADER "${CMAKE_CURRENT_BINARY_DIR}/dependencies/httplib.h"
  CACHE FILEPATH "Path to the pinned cpp-httplib header")
set(httplib_hash 3ec770608b295d12bf7bb6cca47f4b8249f6e15261e2587ba0b288f4bfc397ce)
get_filename_component(httplib_directory "${ROUTEBRIDGE_HTTPLIB_HEADER}" DIRECTORY)
if(NOT EXISTS "${ROUTEBRIDGE_HTTPLIB_HEADER}")
  file(MAKE_DIRECTORY "${httplib_directory}")
  file(DOWNLOAD
    https://raw.githubusercontent.com/yhirose/cpp-httplib/7800c3dc5b33285cbb18baa5998de4ff7ef63515/httplib.h
    "${ROUTEBRIDGE_HTTPLIB_HEADER}"
    EXPECTED_HASH SHA256=${httplib_hash}
    TLS_VERIFY ON
  )
endif()
file(SHA256 "${ROUTEBRIDGE_HTTPLIB_HEADER}" installed_httplib_hash)
if(NOT installed_httplib_hash STREQUAL httplib_hash)
  message(FATAL_ERROR "The cpp-httplib header digest does not match the pinned source")
endif()

add_library(routebridge-input STATIC problem.cc)
target_compile_features(routebridge-input PUBLIC cxx_std_17)
target_link_libraries(routebridge-input PUBLIC nlohmann_json::nlohmann_json)

add_executable(routebridge-optimize main.cc routing.cc)
target_link_libraries(routebridge-optimize PRIVATE ortools::ortools routebridge-input)

add_executable(routebridge-optimizer server.cc worker.cc)
target_include_directories(routebridge-optimizer SYSTEM PRIVATE "${httplib_directory}")
target_link_libraries(routebridge-optimizer PRIVATE routebridge-input Threads::Threads)

set_target_properties(routebridge-optimize PROPERTIES INSTALL_RPATH "$ORIGIN/lib")
install(TARGETS routebridge-optimize routebridge-optimizer RUNTIME DESTINATION .)
