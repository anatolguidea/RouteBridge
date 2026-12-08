#include "problem.h"

#include <limits>
#include <utility>

namespace routebridge {
namespace {

constexpr int64_t kMaximumRoadValue = std::numeric_limits<int32_t>::max();
constexpr int64_t kMaximumCargo = 2'000'000'000;
constexpr int64_t kMaximumRate = 1'000'000;
// Leave room for all 200 omission penalties plus the largest supported fleet cost.
constexpr int64_t kMaximumOmissionPenalty = std::numeric_limits<int64_t>::max() / 1'000;

const Json& Array(const Json& value, std::size_t min, std::size_t max) {
  if (!value.is_array() || value.size() < min || value.size() > max) {
    throw InvalidInput("array size");
  }
  return value;
}

int64_t Integer(const Json& value, int64_t min, int64_t max) {
  if (!value.is_number_integer() ||
      (value.is_number_unsigned() && value.get<uint64_t>() > static_cast<uint64_t>(max))) {
    throw InvalidInput("integer type");
  }
  const auto number = value.get<int64_t>();
  if (number < min || number > max) {
    throw InvalidInput("integer range");
  }
  return number;
}

std::optional<int64_t> OptionalCargo(const Json& object, const char* key, int64_t minimum) {
  const auto field = object.find(key);
  if (field == object.end() || field->is_null()) return std::nullopt;
  return Integer(*field, minimum, kMaximumCargo);
}

std::string Identity(const Json& value) {
  const auto& id = value.get_ref<const std::string&>();
  if (id.empty() || id.size() > 512) throw InvalidInput("identifier size");
  return id;
}

Matrix ReadMatrix(const Json& matrix, std::size_t size) {
  Matrix result;
  result.reserve(size);
  for (const auto& row : Array(matrix, size, size)) {
    auto& values = result.emplace_back();
    values.reserve(size);
    for (const auto& cell : Array(row, size, size)) {
      values.push_back(cell.is_null() ? -1 : Integer(cell, 0, kMaximumRoadValue));
    }
  }
  return result;
}

Vehicle ReadVehicle(const Json& row) {
  Vehicle vehicle{
      Identity(row.at("id")),
      row.contains("routing_profile") ? Identity(row.at("routing_profile")) : "default",
      Integer(row.at("capacity_grams"), 1, kMaximumCargo),
      OptionalCargo(row, "capacity_cm3", 1),
      Integer(row.at("start"), 0, kHorizon),
      Integer(row.at("end"), 0, kHorizon),
      Integer(row.at("break_start"), 0, kHorizon),
      Integer(row.at("break_seconds"), 0, kHorizon),
      Integer(row.at("loading_seconds"), 0, kHorizon),
      Integer(row.at("cost_per_km_minor"), 0, kMaximumRate) * 3,
      Integer(row.at("cost_per_min_minor"), 0, kMaximumRate) * 50,
      Integer(row.at("fixed_cost_minor"), 0, kMaximumRate) * kCostScale,
  };
  if (vehicle.end < vehicle.start) throw InvalidInput("vehicle window");
  return vehicle;
}

Stop ReadStop(const Json& row, const std::map<std::string, std::size_t>& nodes, std::size_t index) {
  if (row.contains("node") && Integer(row.at("node"), 1, nodes.size()) != static_cast<int64_t>(index + 1)) {
    throw InvalidInput("matrix node does not match stop order");
  }
  Activity activity = Activity::kDelivery;
  std::optional<std::size_t> pair;
  const auto type = row.find("activity_type");
  const auto paired = row.find("paired_stop");
  if ((type != row.end() && !type->is_null()) || (paired != row.end() && !paired->is_null())) {
    if (type == row.end() || (*type != "pickup" && *type != "dropoff") || paired == row.end()) {
      throw InvalidInput("invalid pair");
    }
    activity = *type == "pickup" ? Activity::kPickup : Activity::kDropoff;
    const auto position = nodes.find(Identity(*paired));
    if (position == nodes.end()) throw InvalidInput("unknown paired stop");
    pair = position->second;
  }
  std::set<std::string> allowed;
  const auto& assignments = row.at("allowed");
  if (!assignments.is_array()) throw InvalidInput("allowed vehicles");
  for (const auto& vehicle : assignments) allowed.insert(Identity(vehicle));
  return {
      Identity(row.at("id")),
      Integer(row.at("earliest"), -kMaximumRoadValue, kMaximumRoadValue),
      Integer(row.at("latest"), -kMaximumRoadValue, kMaximumRoadValue),
      Integer(row.at("service_seconds"), 0, kMaximumRoadValue),
      Integer(row.at("grams"), 0, kMaximumCargo),
      OptionalCargo(row, "volume_cm3", 0),
      std::move(allowed),
      activity,
      pair,
      row.at("required").get<bool>(),
      Integer(row.at("skip_penalty_scaled"), 0, kMaximumOmissionPenalty),
  };
}

}  // namespace

Json ParseRequest(const std::string& body) {
  if (body.empty() || body.size() > kMaximumRequestBytes) throw InvalidInput("request size");
  return Json::parse(body, [](int depth, Json::parse_event_t, Json&) {
    if (depth > 32) throw InvalidInput("JSON depth");
    return true;
  });
}

int SearchBudget(const Json& request) {
  return static_cast<int>(Integer(request.at("search_budget_seconds"), 1, 60));
}

Problem ReadProblem(const Json& request) {
  Problem problem;
  problem.budget_seconds = SearchBudget(request);
  std::set<std::string> vehicle_ids;
  std::set<std::string> profiles;
  for (const auto& row : Array(request.at("vehicles"), 1, 10)) {
    auto vehicle = ReadVehicle(row);
    if (!vehicle_ids.insert(vehicle.id).second) throw InvalidInput("duplicate vehicle identifier");
    profiles.insert(vehicle.profile);
    problem.vehicles.push_back(std::move(vehicle));
  }
  const auto& stops = Array(request.at("stops"), 1, 200);
  std::map<std::string, std::size_t> nodes;
  for (std::size_t index = 0; index < stops.size(); ++index) {
    if (!nodes.emplace(Identity(stops[index].at("id")), index).second) {
      throw InvalidInput("duplicate stop identifier");
    }
  }
  for (std::size_t index = 0; index < stops.size(); ++index) {
    problem.stops.push_back(ReadStop(stops[index], nodes, index));
  }
  for (std::size_t index = 0; index < problem.stops.size(); ++index) {
    const auto& stop = problem.stops[index];
    if (!stop.pair) continue;
    const auto& partner = problem.stops[*stop.pair];
    if (partner.pair != index || partner.activity == stop.activity ||
        partner.grams != stop.grams || partner.volume != stop.volume) {
      throw InvalidInput("inconsistent paired stops");
    }
  }
  const auto grouped = request.find("profile_matrices");
  const auto size = stops.size() + 1;
  if (grouped == request.end() && profiles == std::set<std::string>{"default"}) {
    problem.roads.emplace("default",
        Roads{ReadMatrix(request.at("durations"), size), ReadMatrix(request.at("distances"), size)});
  } else {
    if (grouped == request.end() || !grouped->is_object() || grouped->size() != profiles.size()) {
      throw InvalidInput("road profiles");
    }
    for (const auto& profile : profiles) {
      const auto& matrix = grouped->at(profile);
      problem.roads.emplace(profile,
          Roads{ReadMatrix(matrix.at("durations"), size), ReadMatrix(matrix.at("distances"), size)});
    }
  }
  return problem;
}

std::vector<bool> Roads::Reachable() const {
  const auto visit_from_depot = [&](bool reversed) {
    std::vector<bool> seen(durations.size());
    seen[0] = true;
    std::vector<std::size_t> pending{0};
    while (!pending.empty()) {
      auto from = pending.back();
      pending.pop_back();
      for (std::size_t to = 1; to < seen.size(); ++to) {
        if (!seen[to] && (reversed ? Connected(to, from) : Connected(from, to))) {
          seen[to] = true;
          pending.push_back(to);
        }
      }
    }
    return seen;
  };
  auto reachable = visit_from_depot(false);
  const auto return_to_depot = visit_from_depot(true);
  for (std::size_t node = 1; node < reachable.size(); ++node) {
    reachable[node] = reachable[node] && return_to_depot[node];
  }
  return reachable;
}

}  // namespace routebridge
