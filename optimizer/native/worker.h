#pragma once

#include <string>
#include <string_view>

namespace routebridge {

struct WorkerResponse {
  int status;
  std::string body;
};

WorkerResponse RunWorker(const std::string& executable, std::string_view request, int budget_seconds);

}  // namespace routebridge
