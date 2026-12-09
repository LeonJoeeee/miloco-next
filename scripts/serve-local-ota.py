#!/usr/bin/env python3
"""Lightweight read-only local OTA update feed server for Miloco Android APK self-updates."""
import http.server
import os
import socketserver
import sys
from pathlib import Path

PORT = int(os.environ.get("MILOCO_OTA_PORT", "18390"))
FEED_DIR = Path(sys.argv[1]).resolve() if len(sys.argv) > 1 else (Path(__file__).resolve().parent.parent / "build" / "ota-feed")
FEED_DIR.mkdir(parents=True, exist_ok=True)


class OtaHandler(http.server.SimpleHTTPRequestHandler):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, directory=str(FEED_DIR), **kwargs)

    def end_headers(self):
        if self.path.split("?", 1)[0].endswith(".json"):
            self.send_header("Cache-Control", "no-store, no-cache, must-revalidate")
        super().end_headers()

    def list_directory(self, path):
        self.send_error(403, "Directory listing disabled")
        return None


class ReusableTCPServer(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True


if __name__ == "__main__":
    with ReusableTCPServer(("0.0.0.0", PORT), OtaHandler) as httpd:
        print(f"[MilocoOTA] Serving {FEED_DIR} on http://0.0.0.0:{PORT}", flush=True)
        httpd.serve_forever()
