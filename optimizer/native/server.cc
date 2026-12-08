#include "problem.h"
#include "worker.h"

#include <charconv>
#include <chrono>
#include <cstdlib>
#include <filesystem>
#include <iostream>
#include <mutex>
#include <string>
#include <string_view>

#include <httplib.h>

namespace routebridge {
namespace {

using Clock = std::chrono::steady_clock;
constexpr auto kBodyTimeout = std::chrono::seconds(12);
constexpr int kPort = 8090;

void Error(httplib::Response& response, int status, const char* code) {
  response.status = status;
  response.set_content(Json{{"code", code}}.dump(), "application/json");
}

bool MatchesToken(std::string_view offered, std::string_view expected) {
  if (offered.size() != expected.size()) return false;
  unsigned char mismatch = 0;
  for (std::size_t index = 0; index < expected.size(); ++index) mismatch |= offered[index] ^ expected[index];
  return mismatch == 0;
}

std::optional<std::size_t> PayloadSize(const httplib::Request& request) {
  if (request.has_header("Transfer-Encoding") || request.get_header_value_count("Content-Length") > 1) {
    return std::nullopt;
  }
  const auto length = request.get_header_value("Content-Length", "0");
  std::size_t size = 0;
  const auto parsed = std::from_chars(length.data(), length.data() + length.size(), size);
  if (parsed.ec != std::errc{} || parsed.ptr != length.data() + length.size()) return std::nullopt;
  return size;
}

bool ReadRequest(const httplib::ContentReader& reader, std::size_t expected, std::string* body) {
  const auto deadline = Clock::now() + kBodyTimeout;
  std::size_t received = 0;
  return reader([&](const char* data, std::size_t size) {
    if (Clock::now() >= deadline || size > expected - received) return false;
    received += size;
    if (body) body->append(data, size);
    return true;
  }) && received == expected && Clock::now() < deadline;
}

class SolverService {
 public:
  SolverService(std::string token, std::string worker)
      : authorization_("Bearer " + std::move(token)), worker_(std::move(worker)) {}

  void Solve(const httplib::Request& request, httplib::Response& response, const httplib::ContentReader& reader) {
    if (request.target != "/solve") return Error(response, 404, "NOT_FOUND");
    if (request.get_header_value_count("Authorization") != 1 ||
        !MatchesToken(request.get_header_value("Authorization"), authorization_)) {
      return Error(response, 403, "FORBIDDEN");
    }
    const auto size = PayloadSize(request);
    if (!size) return Error(response, 400, "INVALID_INPUT");
    if (*size == 0 || *size > kMaximumRequestBytes) return Error(response, 413, "INVALID_SIZE");

    std::unique_lock slot(slot_, std::try_to_lock);
    if (!slot.owns_lock()) {
      if (!ReadRequest(reader, *size, nullptr)) return Error(response, 400, "INVALID_INPUT");
      return Error(response, 503, "OPTIMIZER_BUSY");
    }
    std::string body;
    if (!ReadRequest(reader, *size, &body)) return Error(response, 400, "INVALID_INPUT");

    Json parsed;
    try {
      parsed = ParseRequest(body);
    } catch (const InvalidInput&) {
      return Error(response, 400, "INVALID_INPUT");
    } catch (const Json::exception&) {
      return Error(response, 400, "INVALID_INPUT");
    }
    if (!parsed.is_object()) return Error(response, 400, "INVALID_INPUT");
    int budget = 0;
    try {
      budget = SearchBudget(parsed);
    } catch (const InvalidInput&) {
      return Error(response, 400, "INVALID_SEARCH_BUDGET");
    } catch (const Json::exception&) {
      return Error(response, 400, "INVALID_SEARCH_BUDGET");
    }
    parsed = nullptr;
    const auto result = RunWorker(worker_, body, budget);
    response.status = result.status;
    response.set_content(result.body, "application/json");
  }

 private:
  std::string authorization_;
  std::string worker_;
  std::mutex slot_;
};

int Healthcheck() {
  httplib::Client client("127.0.0.1", kPort);
  client.set_connection_timeout(1);
  client.set_read_timeout(1);
  auto response = client.Get("/health");
  return response && response->status == 200 && response->body == R"({"status":"UP"})" ? 0 : 1;
}

int Serve() {
  const auto* token = std::getenv("RB_OPTIMIZER_TOKEN");
  if (!token || !*token) {
    std::cerr << "RB_OPTIMIZER_TOKEN required\n";
    return 1;
  }
  const auto* host = std::getenv("RB_OPTIMIZER_HOST");
  const auto worker = std::filesystem::read_symlink("/proc/self/exe").parent_path() / "routebridge-optimize";
  SolverService service(token, worker.string());
  httplib::Server server;
  server.new_task_queue = []() { return new httplib::ThreadPool(8, 8, 8); };
  server.set_keep_alive_max_count(1);
  // A blocked socket read can outlive the body deadline by at most one idle interval.
  server.set_read_timeout(1);
  server.set_write_timeout(3);
  server.set_payload_max_length(kMaximumRequestBytes);
  server.set_error_handler([](const auto&, auto& response) {
    if (!response.body.empty()) return;
    if (response.status == 413) Error(response, 413, "INVALID_SIZE");
    else if (response.status == 400) Error(response, 400, "INVALID_INPUT");
  });
  server.Get("/health", [](const auto& request, auto& response) {
    if (request.target == "/health") response.set_content(R"({"status":"UP"})", "application/json");
    else Error(response, 404, "NOT_FOUND");
  });
  server.Post("/solve", [&](const auto& request, auto& response, const httplib::ContentReader& reader) {
    service.Solve(request, response, reader);
  });
  return server.listen(host ? host : "127.0.0.1", kPort) ? 0 : 1;
}

}  // namespace
}  // namespace routebridge

int main(int argc, char** argv) {
  try {
    if (argc == 2 && std::string_view(argv[1]) == "--healthcheck") return routebridge::Healthcheck();
    if (argc == 1) return routebridge::Serve();
  } catch (const std::exception&) {
    std::cerr << "Could not start optimizer\n";
  }
  return 1;
}
