#pragma once

#include <cstddef>
#include <cstdint>
#include <map>
#include <optional>
#include <set>
#include <stdexcept>
#include <string>
#include <vector>

#include <nlohmann/json.hpp>

namespace routebridge {

inline constexpr int64_t kHorizon = 90'000;
inline constexpr int64_t kCostScale = 3'000;
inline constexpr std::size_t kMaximumRequestBytes = 12'582'912;
inline constexpr auto kEngineVersion = "9.15.6755-native";

using Json = nlohmann::json;
using Matrix = std::vector<std::vector<int64_t>>;

struct InvalidInput : std::runtime_error {
  using std::runtime_error::runtime_error;
};

enum class Activity { kDelivery, kPickup, kDropoff };

struct Stop {
  std::string id;
  int64_t earliest;
  int64_t latest;
  int64_t service;
  int64_t grams;
  std::optional<int64_t> volume;
  std::set<std::string> allowed;
  Activity activity;
  std::optional<std::size_t> pair;
  bool required;
  int64_t skip_penalty;
};

struct Vehicle {
  std::string id;
  std::string profile;
  int64_t capacity_grams;
  std::optional<int64_t> capacity_volume;
  int64_t start;
  int64_t end;
  int64_t break_start;
  int64_t break_duration;
  int64_t loading_duration;
  int64_t distance_rate;
  int64_t time_rate;
  int64_t fixed_cost;
};

struct Roads {
  Matrix durations;
  Matrix distances;

  bool Connected(std::size_t from, std::size_t to) const {
    return durations[from][to] >= 0 && distances[from][to] >= 0;
  }
  std::vector<bool> Reachable() const;
};

struct Problem {
  std::vector<Stop> stops;
  std::vector<Vehicle> vehicles;
  std::map<std::string, Roads> roads;
  int budget_seconds;
};

Json ParseRequest(const std::string& body);
int SearchBudget(const Json& request);
Problem ReadProblem(const Json& request);
Json Solve(const Json& request);

}  // namespace routebridge
