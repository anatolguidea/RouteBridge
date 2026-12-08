#include "problem.h"

#include <array>
#include <iostream>
#include <string>

namespace {

std::string ReadJsonFromStdin() {
  std::array<char, 65'536> chunk{};
  std::string body;
  while (std::cin) {
    std::cin.read(chunk.data(), chunk.size());
    const auto size = static_cast<std::size_t>(std::cin.gcount());
    if (size > routebridge::kMaximumRequestBytes - body.size()) {
      throw routebridge::InvalidInput("request size");
    }
    body.append(chunk.data(), size);
  }
  if (std::cin.bad()) throw routebridge::InvalidInput("request read");
  return body;
}

}  // namespace

int main() {
  try {
    const auto request = routebridge::ParseRequest(ReadJsonFromStdin());
    std::cout << routebridge::Solve(request).dump() << '\n';
    return 0;
  } catch (const routebridge::InvalidInput&) {
    std::cout << "{\"code\":\"INVALID_INPUT\"}\n";
    return 2;
  } catch (const routebridge::Json::exception&) {
    std::cout << "{\"code\":\"INVALID_INPUT\"}\n";
    return 2;
  } catch (const std::exception&) {
    std::cout << "{\"code\":\"OPTIMIZER_UNAVAILABLE\"}\n";
    return 1;
  }
}
