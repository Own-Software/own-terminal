"""Relay on 127.0.0.1:8083 to the deployed TEST backend (ownterminal-backend-test), for `backend_mode cloud`.

The debug build always talks to http://127.0.0.1:8080 on the phone (adb reverse); this passes each request on to the
test service over HTTPS unchanged (method, path, body, and the Authorization / X-Serverless-Authorization headers with
the phone's Google ID token), and the answer back. So the phone signs in to the real Cloud Run service, IAM included,
without a rebuild. Logs method, path, status and time only, never a header or body.

The target is `auth.audience` in android/local.properties (the test service URL the debug build's ID tokens are for).
Refuses anything that isn't https or looks like a live service. Start it with the Bash tool's run_in_background:
  python3 .claude/skills/device-test/scripts/cloud_relay.py
"""
import http.client
import http.server
import pathlib
import sys
import time
import urllib.parse

PORT = 8083
PROPS = pathlib.Path(__file__).resolve().parents[4] / "android" / "local.properties"
PASS_HEADERS = ("authorization", "x-serverless-authorization", "content-type", "content-length", "accept")


def target() -> urllib.parse.SplitResult:
    for line in PROPS.read_text().splitlines():
        if line.startswith("auth.audience="):
            url = urllib.parse.urlsplit(line.split("=", 1)[1].strip())
            if url.scheme != "https" or "live" in url.netloc or not url.netloc.endswith(".run.app"):
                sys.exit("auth.audience must be the TEST service's https Cloud Run URL")
            return url
    sys.exit(f"no auth.audience in {PROPS}")


TARGET = target()


class Relay(http.server.BaseHTTPRequestHandler):
    def relay(self):
        started = time.monotonic()
        body = self.rfile.read(int(self.headers.get("Content-Length") or 0))
        headers = {k: v for k, v in self.headers.items() if k.lower() in PASS_HEADERS}
        try:
            conn = http.client.HTTPSConnection(TARGET.netloc, timeout=40)
            conn.request(self.command, self.path, body=body if body or self.command == "POST" else None, headers=headers)
            r = conn.getresponse()
            data = r.read()
            status = r.status
            ctype = r.getheader("Content-Type", "text/plain")
        except OSError as e:
            data, status, ctype = f"relay: {type(e).__name__}".encode(), 502, "text/plain"
        self.send_response(status)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)
        print(f"{time.strftime('%H:%M:%S')} {self.command} {self.path} -> {status} "
              f"({int((time.monotonic() - started) * 1000)} ms)", flush=True)

    do_GET = do_POST = relay

    def log_message(self, *args):
        pass


print(f"relay :{PORT} -> {TARGET.scheme}://{TARGET.netloc}", flush=True)
http.server.ThreadingHTTPServer(("127.0.0.1", PORT), Relay).serve_forever()
