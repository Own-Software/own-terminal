"""Answers 403 to everything on 127.0.0.1:8082, like Cloud Run after the budget kill switch removed public access."""
from http.server import BaseHTTPRequestHandler, HTTPServer
class H(BaseHTTPRequestHandler):
    def _deny(self):
        body = b"Forbidden"
        self.send_response(403); self.send_header("Content-Length", str(len(body))); self.end_headers(); self.wfile.write(body)
    do_GET = do_POST = _deny
HTTPServer(("127.0.0.1", 8082), H).serve_forever()
