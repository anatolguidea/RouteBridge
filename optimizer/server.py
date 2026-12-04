import hmac
import json
import os
from http.server import BaseHTTPRequestHandler, HTTPServer

from solver import solve

TOKEN = os.environ.get("RB_OPTIMIZER_TOKEN", "")


class Handler(BaseHTTPRequestHandler):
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
        if not TOKEN or not hmac.compare_digest(self.headers.get("Authorization", ""), "Bearer " + TOKEN):
            return self.reply(403, {"code": "FORBIDDEN"})
        self.connection.settimeout(12)
        try:
            length = int(self.headers.get("Content-Length", "0"))
            if not 0 < length <= 4_194_304:
                return self.reply(413, {"code": "INVALID_SIZE"})
            request = json.loads(self.rfile.read(length))
            budget = request.get("search_budget_seconds", 0)
            if not isinstance(budget, int) or not 1 <= budget <= 60:
                return self.reply(400, {"code": "INVALID_SEARCH_BUDGET"})
            result = solve(request)
        except (ValueError, KeyError, TypeError, IndexError, TimeoutError):
            return self.reply(400, {"code": "INVALID_INPUT"})
        self.reply(200, result)


if __name__ == "__main__":
    if not TOKEN:
        raise SystemExit("RB_OPTIMIZER_TOKEN required")
    HTTPServer((os.environ.get("RB_OPTIMIZER_HOST", "127.0.0.1"), 8090), Handler).serve_forever()
