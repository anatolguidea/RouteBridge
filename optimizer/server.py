import hmac
import json
import os
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from multiprocessing import get_context
from threading import BoundedSemaphore, Lock
from time import monotonic

from solver import solve

TOKEN = os.environ.get("RB_OPTIMIZER_TOKEN", "")
AUTHORIZATION = ("Bearer " + TOKEN).encode()
PROCESS_CONTEXT = get_context("spawn")
PROCESS_GRACE_SECONDS = 8


def evaluate_plan(request, reply):
    with reply:
        try:
            result = (200, solve(request))
        except (ValueError, KeyError, TypeError, IndexError, RecursionError, OverflowError):
            result = (400, {"code": "INVALID_INPUT"})
        except Exception:
            result = (503, {"code": "OPTIMIZER_UNAVAILABLE"})
        reply.send(result)


class SolverServer(ThreadingHTTPServer):
    request_queue_size = 8

    def __init__(self, address):
        self.connections = BoundedSemaphore(self.request_queue_size)
        self.solve_slot = Lock()
        super().__init__(address, Handler)

    def process_request(self, request, client_address):
        if not self.connections.acquire(blocking=False):
            self.shutdown_request(request)
            return
        try:
            super().process_request(request, client_address)
        except Exception:
            self.connections.release()
            raise

    def process_request_thread(self, request, client_address):
        try:
            super().process_request_thread(request, client_address)
        finally:
            self.connections.release()

    def solve(self, request):
        receiver, sender = PROCESS_CONTEXT.Pipe(duplex=False)
        worker = PROCESS_CONTEXT.Process(target=evaluate_plan, args=(request, sender), daemon=True)
        with receiver, sender:
            try:
                worker.start()
                sender.close()
                if receiver.poll(request["search_budget_seconds"] + PROCESS_GRACE_SECONDS):
                    return receiver.recv()
            except (EOFError, OSError):
                pass
            finally:
                if worker.pid is not None:
                    worker.join(.2)
                    if worker.is_alive():
                        worker.kill()
                        worker.join()
                worker.close()
        return 503, {"code": "OPTIMIZER_UNAVAILABLE"}


class Handler(BaseHTTPRequestHandler):
    timeout = 12
    server_version = "RouteBridge"
    sys_version = ""

    def log_message(self, *_):
        # Matrix contents are never written to the service log.
        pass

    def reply(self, status, payload):
        output = json.dumps(payload, separators=(",", ":")).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(output)))
        self.end_headers()
        self.wfile.write(output)

    def do_GET(self):
        self.reply(200, {"status": "UP"}) if self.path == "/health" else self.reply(404, {})

    def do_POST(self):
        if self.path != "/solve":
            return self.reply(404, {})
        supplied_token = self.headers.get("Authorization", "").encode()
        if not TOKEN or not hmac.compare_digest(supplied_token, AUTHORIZATION):
            return self.reply(403, {"code": "FORBIDDEN"})
        try:
            length = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            return self.reply(400, {"code": "INVALID_INPUT"})
        if not 0 < length <= 12_582_912:
            return self.reply(413, {"code": "INVALID_SIZE"})
        if not self.server.solve_slot.acquire(blocking=False):
            return self.reject_busy(length)
        try:
            self.solve_request(length)
        finally:
            self.server.solve_slot.release()

    def reject_busy(self, length):
        # Read the bounded upload before replying so the client receives the HTTP status.
        try:
            self.read_body(length, keep=False)
        except (EOFError, TimeoutError):
            return self.reply(400, {"code": "INVALID_INPUT"})
        return self.reply(503, {"code": "OPTIMIZER_BUSY"})

    def read_body(self, length, *, keep):
        deadline = monotonic() + self.timeout
        body = bytearray()
        try:
            while length:
                remaining = deadline - monotonic()
                if remaining <= 0:
                    raise TimeoutError
                self.connection.settimeout(remaining)
                block = self.rfile.read1(min(length, 65_536))
                if not block:
                    raise EOFError
                length -= len(block)
                if keep:
                    body.extend(block)
        finally:
            self.connection.settimeout(self.timeout)
        return body

    def solve_request(self, length):
        try:
            request = json.loads(self.read_body(length, keep=True))
            if not isinstance(request, dict):
                return self.reply(400, {"code": "INVALID_INPUT"})
            budget = request.get("search_budget_seconds", 0)
            if type(budget) is not int or not 1 <= budget <= 60:
                return self.reply(400, {"code": "INVALID_SEARCH_BUDGET"})
        except (EOFError, ValueError, KeyError, TypeError, IndexError, TimeoutError, RecursionError):
            return self.reply(400, {"code": "INVALID_INPUT"})
        status, result = self.server.solve(request)
        self.reply(status, result)


if __name__ == "__main__":
    if not TOKEN:
        raise SystemExit("RB_OPTIMIZER_TOKEN required")
    SolverServer((os.environ.get("RB_OPTIMIZER_HOST", "127.0.0.1"), 8090)).serve_forever()
