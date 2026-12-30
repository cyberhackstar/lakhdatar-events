"""Run with k6 on PATH. Only the loopback mock receives requests."""
import json
import os
import subprocess
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        request = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        with self.server.lock:
            prior = self.server.requests
            mode = self.server.mode
            if self.path == "/api/v1/checkin/scan":
                used = any(r["qrToken"] == request["qrToken"] for r in prior)
                body = {"result": mode or ("ALREADY_USED" if used else "ACCEPTED")}
            else:
                body = {"orderPublicId": "order", "providerOrderId": "provider"}
                if prior and mode:
                    body[mode] = "different"
            prior.append(request)
        self.send_response(429 if mode == "THROTTLED" else 200)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(json.dumps(body).encode())


def exercise(server, scenario, mode=""):
    server.mode = mode
    server.requests = []
    env = dict(os.environ, BASE_URL=f"http://127.0.0.1:{server.server_port}",
               EVENT_ID="fixture", TICKET_TYPE_ID="section", STAFF_BEARER="dummy",
               CHECKIN_QR_TOKENS="first,second", CHECKIN_RATE="4", CHECKIN_DURATION="1s",
               TEST_IDEMPOTENCY_KEY="", K6_NO_USAGE_REPORT="true")
    run = subprocess.run(["k6", "run", "--quiet", scenario + ".js"],
                         cwd=Path(__file__).parent, env=env, capture_output=True,
                         text=True, timeout=20)
    if run.returncode != (99 if mode else 0):
        raise AssertionError((scenario, mode, run.returncode, run.stderr[-600:]))
    if scenario == "checkout-idempotency":
        assert len(server.requests) == 5 and all(r == server.requests[0] for r in server.requests)
    else:
        assert len(server.requests) >= 3, len(server.requests)
    print("PASS", scenario, mode or "valid")


if __name__ == "__main__":
    with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
        server.lock = threading.Lock()
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            for outcome in ("", "INVALID", "ACCEPTED", "ALREADY_USED", "THROTTLED"):
                exercise(server, "checkin", outcome)
            for outcome in ("", "orderPublicId", "providerOrderId"):
                exercise(server, "checkout-idempotency", outcome)
        finally:
            server.shutdown()
