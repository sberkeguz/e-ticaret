"""Sağlık uçları (8083): /health/live süreç ayakta; /health/ready model yüklü ve RabbitMQ bağlı."""
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


def serve(is_ready, port=8083):
    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):  # noqa: N802
            if self.path == "/health/live":
                code = 200
            elif self.path == "/health/ready":
                code = 200 if is_ready() else 503
            else:
                code = 404
            self.send_response(code)
            self.send_header("Content-Type", "text/plain")
            self.end_headers()
            self.wfile.write(b"ok" if code == 200 else b"no")

        def log_message(self, *_):
            pass

    server = ThreadingHTTPServer(("0.0.0.0", port), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server
