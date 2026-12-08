#include "problem.h"

#include <algorithm>
#include <bitset>
#include <chrono>
#include <cmath>
#include <tuple>
#include <utility>

#include "ortools/constraint_solver/constraint_solver.h"
#include "ortools/constraint_solver/routing.h"
#include "ortools/constraint_solver/routing_parameters.h"

namespace routebridge {
namespace {

using operations_research::Assignment;
using operations_research::DefaultRoutingSearchParameters;
using operations_research::FirstSolutionStrategy;
using operations_research::IntVar;
using operations_research::LocalSearchMetaheuristic;
using operations_research::RoutingDimension;
using operations_research::RoutingIndexManager;
using operations_research::RoutingModel;
using operations_research::RoutingSearchStatus;

using Clock = std::chrono::steady_clock;
using Seconds = std::chrono::duration<double>;
using Milliseconds = std::chrono::milliseconds;
using Reachability = std::map<std::string, std::vector<bool>>;

Json Omission(const Stop& stop, const char* reason) {
  return {{"id", stop.id}, {"reason", reason}};
}

const char* Unresolved(RoutingSearchStatus::Value status) {
  switch (status) {
    case RoutingSearchStatus::ROUTING_INFEASIBLE: return "INFEASIBLE_PROVEN";
    case RoutingSearchStatus::ROUTING_INVALID: return "INVALID_INPUT";
    case RoutingSearchStatus::ROUTING_FAIL_TIMEOUT: return "TIME_LIMIT_NO_SOLUTION";
    default: return "NO_SOLUTION_FOUND";
  }
}

bool RequiresVisit(const Problem& problem, const Stop& stop) {
  return stop.required || (stop.pair && problem.stops[*stop.pair].required);
}

Json ProveInfeasibility(const Problem& problem, const Reachability& reachable) {
  auto omissions = Json::array();
  std::vector<std::bitset<10>> available(problem.stops.size());
  int64_t total_weight = 0;
  int64_t total_volume = 0;
  for (std::size_t index = 0; index < problem.stops.size(); ++index) {
    const auto& stop = problem.stops[index];
    if (!RequiresVisit(problem, stop)) continue;
    if (!stop.pair) {
      total_weight += stop.grams;
      total_volume += stop.volume.value_or(0);
    }
    bool compatible = false;
    bool fitting = false;
    bool drivable = false;
    for (std::size_t shift = 0; shift < problem.vehicles.size(); ++shift) {
      const auto& vehicle = problem.vehicles[shift];
      if (!stop.allowed.count(vehicle.id)) continue;
      compatible = true;
      if (stop.grams > vehicle.capacity_grams || (vehicle.capacity_volume &&
          stop.volume.value_or(0) > *vehicle.capacity_volume)) continue;
      fitting = true;
      if (!reachable.at(vehicle.profile)[index + 1]) continue;
      drivable = true;
      if (std::max(stop.earliest, vehicle.start + vehicle.loading_duration) <=
          std::min(stop.latest, vehicle.end - stop.service)) available[index].set(shift);
    }
    if (available[index].any()) continue;
    const char* reason = "SHIFT_WINDOW_INCOMPATIBLE";
    if (!compatible) reason = "NO_COMPATIBLE_VEHICLE";
    else if (!fitting) reason = "VEHICLE_CAPACITY_EXCEEDED";
    else if (!drivable) reason = "NO_ROAD_LINK";
    else if (stop.latest < stop.earliest) reason = "SERVICE_WINDOW_TOO_SHORT";
    omissions.push_back(Omission(stop, reason));
  }
  if (!omissions.empty()) return omissions;

  for (std::size_t index = 0; index < problem.stops.size(); ++index) {
    const auto& pickup = problem.stops[index];
    if (pickup.activity != Activity::kPickup || !RequiresVisit(problem, pickup)) continue;
    if ((available[index] & available[*pickup.pair]).none()) {
      omissions.push_back(Omission(pickup, "PICKUP_PAIR_NO_COMMON_VEHICLE"));
      omissions.push_back(Omission(problem.stops[*pickup.pair], "PICKUP_PAIR_NO_COMMON_VEHICLE"));
    }
  }
  if (!omissions.empty()) return omissions;

  int64_t weight_capacity = 0;
  int64_t volume_capacity = 0;
  bool all_have_volume_capacity = true;
  for (const auto& vehicle : problem.vehicles) {
    weight_capacity += vehicle.capacity_grams;
    volume_capacity += vehicle.capacity_volume.value_or(0);
    all_have_volume_capacity &= vehicle.capacity_volume.has_value();
  }
  if (total_weight > weight_capacity || (all_have_volume_capacity && total_volume > volume_capacity)) {
    for (const auto& stop : problem.stops) {
      if (RequiresVisit(problem, stop)) omissions.push_back(Omission(stop, "FLEET_CAPACITY_EXCEEDED"));
    }
  }
  return omissions;
}

struct Outcome {
  const char* status = "INVALID_INPUT";
  Json routes = Json::array();
  Json unassigned = Json::array();
  int64_t cost = 0;
  int64_t penalty = 0;
};

class PlanSearch {
 public:
  PlanSearch(const Problem& problem, const Reachability& reachable, Clock::time_point started)
      : problem_(problem), reachable_(reachable), started_(started),
        deadline_(started + std::chrono::seconds(problem.budget_seconds)),
        paired_(std::any_of(problem.stops.begin(), problem.stops.end(),
                            [](const Stop& stop) { return stop.activity == Activity::kPickup; })),
        index_(static_cast<int>(problem.stops.size() + 1), static_cast<int>(problem.vehicles.size()),
               RoutingIndexManager::NodeIndex(0)),
        routing_(index_) {}

  Outcome Run() {
    RemoveMissingArcs();
    AddCapacity("Weight", false);
    AddCapacity("Volume", true);
    AddTimeAndCost();
    Search();
    return Extract();
  }

 private:
  int Node(int64_t index) const { return index_.IndexToNode(index).value(); }
  int64_t StopIndex(std::size_t stop) const {
    return index_.NodeToIndex(RoutingIndexManager::NodeIndex(static_cast<int>(stop + 1)));
  }

  void RemoveMissingArcs() {
    for (int64_t from = 0; from < routing_.Size(); ++from) {
      for (int64_t to = 0; to < index_.num_indices(); ++to) {
        if (from == to || (Node(from) == 0 && Node(to) == 0)) continue;
        const bool connected = std::any_of(problem_.roads.begin(), problem_.roads.end(),
            [&](const auto& profile) { return profile.second.Connected(Node(from), Node(to)); });
        if (!connected) routing_.NextVar(from)->RemoveValue(to);
      }
    }
  }

  void AddCapacity(const char* name, bool volume) {
    std::vector<int64_t> transits{0};
    std::vector<std::size_t> depot_stops;
    std::vector<int64_t> depot_amounts;
    int64_t total = 0;
    for (std::size_t i = 0; i < problem_.stops.size(); ++i) {
      const auto& stop = problem_.stops[i];
      const auto amount = volume ? stop.volume.value_or(0) : stop.grams;
      total += amount;
      transits.push_back(!paired_ || stop.activity == Activity::kPickup ? amount : -amount);
      if (paired_ && !stop.pair) {
        depot_stops.push_back(i);
        depot_amounts.push_back(amount);
      }
    }
    std::vector<int64_t> capacities;
    for (const auto& vehicle : problem_.vehicles) {
      capacities.push_back(volume ? vehicle.capacity_volume.value_or(total) : vehicle.capacity_grams);
    }
    routing_.AddDimensionWithVehicleCapacity(routing_.RegisterUnaryTransitVector(std::move(transits)),
                                             0, std::move(capacities), !paired_, name);
    if (!paired_) return;
    const auto& dimension = routing_.GetDimensionOrDie(name);
    auto* solver = routing_.solver();
    for (int vehicle = 0; vehicle < routing_.vehicles(); ++vehicle) {
      std::vector<IntVar*> assigned;
      for (const auto stop : depot_stops) {
        assigned.push_back(solver->MakeIsEqualCstVar(routing_.VehicleVar(StopIndex(stop)), vehicle));
      }
      auto* initial = assigned.empty() ? solver->MakeIntConst(0) : solver->MakeScalProd(assigned, depot_amounts);
      solver->AddConstraint(solver->MakeEquality(dimension.CumulVar(routing_.Start(vehicle)), initial));
      dimension.CumulVar(routing_.End(vehicle))->SetValue(0);
    }
  }

  Matrix TimeMatrix(const Vehicle& vehicle, const Roads& road) const {
    auto transits = road.durations;
    for (std::size_t from = 0; from < transits.size(); ++from) {
      int64_t service = from ? problem_.stops[from - 1].service : vehicle.loading_duration;
      for (std::size_t to = 0; to < transits.size(); ++to) {
        transits[from][to] = service + (road.Connected(from, to) ? road.durations[from][to] : kHorizon + 1);
      }
    }
    transits[0][0] = 0;
    return transits;
  }

  int CostCallback(const Vehicle& vehicle, const Roads& road, const Matrix& times) {
    auto costs = road.distances;
    for (std::size_t from = 0; from < costs.size(); ++from) {
      for (std::size_t to = 0; to < costs.size(); ++to) {
        int64_t meters = costs[from][to] < 0 ? 10'000'000 : costs[from][to];
        costs[from][to] = meters * vehicle.distance_rate + times[from][to] * vehicle.time_rate;
      }
    }
    costs[0][0] = 0;
    return routing_.RegisterTransitMatrix(std::move(costs));
  }

  void AddTimeAndCost() {
    std::map<std::pair<std::string, int64_t>, std::pair<int, Matrix>> time_by_profile;
    std::vector<int> times;
    std::vector<const Matrix*> time_matrices;
    for (const auto& vehicle : problem_.vehicles) {
      auto key = std::make_pair(vehicle.profile, vehicle.loading_duration);
      auto [entry, inserted] = time_by_profile.try_emplace(key);
      if (inserted) {
        auto matrix = TimeMatrix(vehicle, problem_.roads.at(vehicle.profile));
        entry->second = {routing_.RegisterTransitMatrix(matrix), std::move(matrix)};
      }
      times.push_back(entry->second.first);
      time_matrices.push_back(&entry->second.second);
    }
    routing_.AddDimensionWithVehicleTransits(times, kHorizon, kHorizon, false, "Time");
    time_ = routing_.GetMutableDimension("Time");
    ConfigureStops();

    std::map<std::tuple<int, int64_t, int64_t>, int> costs_by_profile;
    for (int shift = 0; shift < routing_.vehicles(); ++shift) {
      const auto& vehicle = problem_.vehicles[shift];
      auto key = std::make_tuple(times[shift], vehicle.distance_rate, vehicle.time_rate);
      auto [entry, inserted] = costs_by_profile.try_emplace(key);
      if (inserted) {
        entry->second = CostCallback(vehicle, problem_.roads.at(vehicle.profile), *time_matrices[shift]);
      }
      routing_.SetArcCostEvaluatorOfVehicle(entry->second, shift);
      routing_.SetFixedCostOfVehicle(vehicle.fixed_cost, shift);
      time_->SetSlackCostCoefficientForVehicle(vehicle.time_rate, shift);
      const auto start = routing_.Start(shift);
      const auto end = routing_.End(shift);
      time_->CumulVar(start)->SetRange(vehicle.start, vehicle.end);
      time_->CumulVar(end)->SetRange(vehicle.start, vehicle.end);
      routing_.AddVariableMaximizedByFinalizer(time_->CumulVar(start));
      routing_.AddVariableMinimizedByFinalizer(time_->CumulVar(end));
      if (!vehicle.break_duration) continue;
      auto* rest = routing_.solver()->MakeFixedDurationIntervalVar(vehicle.break_start, vehicle.break_start,
          vehicle.break_duration, false, "rest-" + std::to_string(shift));
      std::vector<int64_t> service;
      for (int64_t index = 0; index < routing_.Size(); ++index) {
        const int node = Node(index);
        service.push_back(node ? problem_.stops[node - 1].service : vehicle.loading_duration);
      }
      time_->SetBreakIntervalsOfVehicle({rest}, shift, std::move(service));
    }
  }

  void ConfigureStops() {
    auto* solver = routing_.solver();
    for (std::size_t i = 0; i < problem_.stops.size(); ++i) {
      const auto& stop = problem_.stops[i];
      const auto index = StopIndex(i);
      if (!stop.required) routing_.AddDisjunction({index}, stop.skip_penalty);
      for (int shift = 0; shift < routing_.vehicles(); ++shift) {
        const auto& vehicle = problem_.vehicles[shift];
        if (!stop.allowed.count(vehicle.id) || !reachable_.at(vehicle.profile)[i + 1] ||
            (vehicle.capacity_volume && !stop.volume)) routing_.VehicleVar(index)->RemoveValue(shift);
      }
      const int64_t earliest = std::max<int64_t>(0, stop.earliest);
      const int64_t latest = std::min(kHorizon, stop.latest);
      if (earliest <= latest) time_->CumulVar(index)->SetRange(earliest, latest);
      else routing_.ActiveVar(index)->SetValue(0);
      routing_.AddVariableMinimizedByFinalizer(time_->CumulVar(index));
    }
    for (std::size_t i = 0; i < problem_.stops.size(); ++i) {
      const auto& stop = problem_.stops[i];
      const auto index = StopIndex(i);
      if (stop.activity != Activity::kPickup) continue;
      const auto dropoff = StopIndex(*stop.pair);
      routing_.AddPickupAndDelivery(index, dropoff);
      solver->AddConstraint(solver->MakeEquality(routing_.VehicleVar(index), routing_.VehicleVar(dropoff)));
      solver->AddConstraint(solver->MakeEquality(routing_.ActiveVar(index), routing_.ActiveVar(dropoff)));
      solver->AddConstraint(solver->MakeLessOrEqual(time_->CumulVar(index), time_->CumulVar(dropoff)));
    }
  }

  void Attempt(FirstSolutionStrategy::Value strategy, Seconds slice, bool first_only,
               const Assignment* initial = nullptr) {
    const auto remaining = std::chrono::duration_cast<Milliseconds>(std::min(slice, Seconds(deadline_ - Clock::now())));
    if (remaining.count() < 1) {
      status_ = RoutingSearchStatus::ROUTING_FAIL_TIMEOUT;
      return;
    }
    auto params = DefaultRoutingSearchParameters();
    params.set_first_solution_strategy(strategy);
    params.set_local_search_metaheuristic(first_only ? LocalSearchMetaheuristic::AUTOMATIC :
                                                       LocalSearchMetaheuristic::GUIDED_LOCAL_SEARCH);
    params.set_guided_local_search_penalize_with_vehicle_classes(true);
    if (first_only) params.set_solution_limit(1);
    params.mutable_time_limit()->set_seconds(remaining.count() / 1000);
    params.mutable_time_limit()->set_nanos(static_cast<int>((remaining.count() % 1000) * 1'000'000));
    const auto* found = initial ? routing_.SolveFromAssignmentWithParameters(initial, params)
                                : routing_.SolveWithParameters(params);
    status_ = routing_.status();
    if (found && (!best_ || found->ObjectiveValue() < best_->ObjectiveValue())) {
      best_ = routing_.solver()->MakeAssignment(found);
    }
  }

  void Search() {
    const int budget = problem_.budget_seconds;
    if (budget >= 3) {
      Attempt(FirstSolutionStrategy::LOCAL_CHEAPEST_INSERTION, Seconds(std::min(1.0, budget / 8.0)), true);
      const auto remaining = Seconds(deadline_ - Clock::now());
      Attempt(FirstSolutionStrategy::PARALLEL_CHEAPEST_INSERTION, std::min(remaining / 3, Seconds(2)), true);
      if (problem_.stops.size() >= 100 && problem_.roads.size() == 1 && !paired_) {
        Attempt(FirstSolutionStrategy::PARALLEL_SAVINGS, Seconds(std::min(0.25, budget / 20.0)), true);
      }
    }
    Attempt(FirstSolutionStrategy::PARALLEL_CHEAPEST_INSERTION, Seconds(budget), false, best_);
  }

  Outcome Extract() const {
    Outcome result;
    if (!best_) {
      result.status = Unresolved(status_);
      for (const auto& stop : problem_.stops) result.unassigned.push_back(Omission(stop, result.status));
      return result;
    }
    std::vector<bool> visited(problem_.stops.size());
    for (int shift = 0; shift < routing_.vehicles(); ++shift) {
      if (!routing_.IsVehicleUsed(*best_, shift)) continue;
      const auto& vehicle = problem_.vehicles[shift];
      const auto& road = problem_.roads.at(vehicle.profile);
      auto index = routing_.Start(shift);
      const auto start = best_->Value(time_->CumulVar(index));
      int64_t meters = 0;
      auto visits = Json::array();
      while (!routing_.IsEnd(index)) {
        const auto following = best_->Value(routing_.NextVar(index));
        const int from = Node(index);
        const int to = Node(following);
        if (!road.Connected(from, to)) throw std::logic_error("missing selected arc");
        meters += road.distances[from][to];
        if (to) {
          const auto& stop = problem_.stops[to - 1];
          const auto eta = best_->Value(time_->CumulVar(following));
          visits.push_back({{"id", stop.id}, {"eta", eta}, {"service_end", eta + stop.service}});
          visited[to - 1] = true;
        }
        index = following;
      }
      const auto end = best_->Value(time_->CumulVar(index));
      const auto cost = vehicle.fixed_cost + meters * vehicle.distance_rate + (end - start) * vehicle.time_rate;
      result.routes.push_back({{"vehicle", vehicle.id}, {"stops", std::move(visits)}, {"start", start}, {"end", end},
                               {"distance_meters", meters}, {"duration_seconds", end - start}, {"cost_scaled", cost}});
      result.cost += cost;
    }
    for (std::size_t i = 0; i < visited.size(); ++i) {
      if (visited[i]) continue;
      const auto& stop = problem_.stops[i];
      result.unassigned.push_back(Omission(stop, "OPTIONAL_UNASSIGNED"));
      result.penalty += stop.skip_penalty;
    }
    const bool timed = status_ == RoutingSearchStatus::ROUTING_PARTIAL_SUCCESS_LOCAL_OPTIMUM_NOT_REACHED ||
                       status_ == RoutingSearchStatus::ROUTING_FAIL_TIMEOUT ||
                       Clock::now() - started_ >= Seconds(problem_.budget_seconds * 0.98);
    result.status = timed ? "FEASIBLE_TIME_LIMIT" : "FEASIBLE";
    return result;
  }

  const Problem& problem_;
  const Reachability& reachable_;
  Clock::time_point started_;
  Clock::time_point deadline_;
  bool paired_;
  RoutingIndexManager index_;
  RoutingModel routing_;
  RoutingDimension* time_ = nullptr;
  const Assignment* best_ = nullptr;
  RoutingSearchStatus::Value status_ = RoutingSearchStatus::ROUTING_NOT_SOLVED;
};

}  // namespace

Json Solve(const Json& request) {
  const auto started = Clock::now();
  const auto& snapshot = request.at("snapshot_id").get_ref<const std::string&>();
  const auto& hash = request.at("input_hash").get_ref<const std::string&>();
  const auto& matrix_version = request.at("matrix_version").get_ref<const std::string&>();
  if (snapshot.size() > 4096 || hash.size() > 4096 || matrix_version.size() > 4096) {
    throw InvalidInput("request metadata size");
  }
  Outcome result;
  try {
    const auto problem = ReadProblem(request);
    Reachability reachable;
    for (const auto& [name, road] : problem.roads) reachable.emplace(name, road.Reachable());
    result.unassigned = ProveInfeasibility(problem, reachable);
    if (result.unassigned.empty()) result = PlanSearch(problem, reachable, started).Run();
    else result.status = "INFEASIBLE_PROVEN";
  } catch (const InvalidInput&) {
    result = {};
  } catch (const Json::exception&) {
    result = {};
  }
  return {{"status", result.status}, {"snapshot_id", snapshot}, {"input_hash", hash},
          {"matrix_version", matrix_version}, {"solver_version", kEngineVersion},
          {"solver_ms", std::llround(std::chrono::duration<double, std::milli>(Clock::now() - started).count())},
          {"routes", std::move(result.routes)}, {"unassigned", std::move(result.unassigned)},
          {"objective_scaled", result.cost + result.penalty}, {"operating_cost_scaled", result.cost},
          {"omission_penalty_scaled", result.penalty}};
}

}  // namespace routebridge
