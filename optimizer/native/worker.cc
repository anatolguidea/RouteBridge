#include "worker.h"

#include <cerrno>
#include <chrono>
#include <csignal>
#include <cstddef>
#include <fcntl.h>
#include <spawn.h>
#include <stdexcept>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <thread>
#include <unistd.h>
#include <utility>

namespace routebridge {
namespace {

using Clock = std::chrono::steady_clock;
constexpr auto kWorkerGrace = std::chrono::seconds(8);
constexpr auto kPollInterval = std::chrono::milliseconds(10);
constexpr std::size_t kMaximumResponseBytes = 1'048'576;

class MemoryFile {
 public:
  explicit MemoryFile(const char* name) : fd_(memfd_create(name, MFD_CLOEXEC)) {
    if (fd_ < 0) throw std::runtime_error("could not allocate request channel");
  }
  ~MemoryFile() { close(fd_); }
  MemoryFile(const MemoryFile&) = delete;
  MemoryFile& operator=(const MemoryFile&) = delete;

  int fd() const { return fd_; }

  bool Write(std::string_view value) const {
    while (!value.empty()) {
      auto size = write(fd_, value.data(), value.size());
      if (size < 0 && errno == EINTR) continue;
      if (size <= 0) return false;
      value.remove_prefix(static_cast<std::size_t>(size));
    }
    return lseek(fd_, 0, SEEK_SET) == 0;
  }

  std::string Read() const {
    struct stat info {};
    if (fstat(fd_, &info) != 0 || info.st_size <= 0 ||
        info.st_size > static_cast<off_t>(kMaximumResponseBytes) || lseek(fd_, 0, SEEK_SET) != 0) return {};
    std::string value(static_cast<std::size_t>(info.st_size), '\0');
    std::size_t offset = 0;
    while (offset < value.size()) {
      auto size = read(fd_, value.data() + offset, value.size() - offset);
      if (size < 0 && errno == EINTR) continue;
      if (size <= 0) return {};
      offset += static_cast<std::size_t>(size);
    }
    return value;
  }

 private:
  int fd_;
};

class SpawnActions {
 public:
  SpawnActions() {
    if (posix_spawn_file_actions_init(&actions_) != 0) throw std::runtime_error("could not prepare solver spawn");
  }
  ~SpawnActions() { posix_spawn_file_actions_destroy(&actions_); }
  SpawnActions(const SpawnActions&) = delete;
  SpawnActions& operator=(const SpawnActions&) = delete;

  pid_t Spawn(const std::string& executable, const MemoryFile& input, const MemoryFile& output) {
    if (posix_spawn_file_actions_adddup2(&actions_, input.fd(), STDIN_FILENO) != 0 ||
        posix_spawn_file_actions_adddup2(&actions_, output.fd(), STDOUT_FILENO) != 0 ||
        posix_spawn_file_actions_addopen(&actions_, STDERR_FILENO, "/dev/null", O_WRONLY, 0) != 0) {
      throw std::runtime_error("could not configure solver channels");
    }
    char* const argv[] = {const_cast<char*>(executable.c_str()), nullptr};
    char* const environment[] = {nullptr};
    pid_t pid = -1;
    if (posix_spawn(&pid, executable.c_str(), &actions_, nullptr, argv, environment) != 0) return -1;
    return pid;
  }

 private:
  posix_spawn_file_actions_t actions_;
};

class Child {
 public:
  explicit Child(pid_t pid) : pid_(pid) {}
  ~Child() {
    if (pid_ <= 0) return;
    kill(pid_, SIGKILL);
    while (waitpid(pid_, nullptr, 0) == -1 && errno == EINTR) {}
  }
  Child(const Child&) = delete;
  Child& operator=(const Child&) = delete;

  int WaitUntil(Clock::time_point deadline) {
    if (pid_ <= 0) return -1;
    while (Clock::now() < deadline) {
      int status = 0;
      auto result = waitpid(pid_, &status, WNOHANG);
      if (result == pid_) {
        pid_ = -1;
        return WIFEXITED(status) ? WEXITSTATUS(status) : -1;
      }
      if (result < 0 && errno != EINTR) {
        if (errno == ECHILD) pid_ = -1;
        return -1;
      }
      if (result == 0) std::this_thread::sleep_for(kPollInterval);
    }
    return -1;
  }

 private:
  pid_t pid_;
};

}  // namespace

WorkerResponse RunWorker(const std::string& executable, std::string_view request, int budget_seconds) {
  constexpr auto unavailable = R"({"code":"OPTIMIZER_UNAVAILABLE"})";
  const auto deadline = Clock::now() + std::chrono::seconds(budget_seconds) + kWorkerGrace;
  try {
    MemoryFile input("routebridge-solver-input");
    MemoryFile output("routebridge-solver-output");
    if (!input.Write(request)) return {503, unavailable};
    SpawnActions setup;
    Child child(setup.Spawn(executable, input, output));
    const auto result = child.WaitUntil(deadline);
    if (result != 0 && result != 2) return {503, unavailable};
    auto body = output.Read();
    if (body.empty()) return {503, unavailable};
    return {result == 0 ? 200 : 400, std::move(body)};
  } catch (const std::exception&) {
    return {503, unavailable};
  }
}

}  // namespace routebridge
