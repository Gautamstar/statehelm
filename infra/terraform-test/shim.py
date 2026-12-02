#!/usr/bin/env python3
"""Test-only shim in front of Statehelm for the Terraform AWS provider.

The provider calls RPCs outside Statehelm's 14 v1 actions (ValidateStateMachineDefinition,
ListStateMachineVersions, ListTagsForResource, TagResource, UntagResource). The shim answers those
with canned empty/OK responses and forwards every other call unchanged. It exists only until the API
implements them; run.sh --no-shim shows the raw failure.
Usage: shim.py LISTEN_PORT UPSTREAM_URL
"""
import json
import sys
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

CANNED = {
    "ValidateStateMachineDefinition": {"result": "OK", "diagnostics": []},
    "ListStateMachineVersions": {"stateMachineVersions": []},
    "ListTagsForResource": {"tags": []},
    "TagResource": {},
    "UntagResource": {},
}
UPSTREAM = sys.argv[2].rstrip("/")


class H(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def do_POST(self):  # noqa: N802
        body = self.rfile.read(int(self.headers.get("Content-Length", 0) or 0))
        op = self.headers.get("X-Amz-Target", "").split(".")[-1]
        if op in CANNED:
            self._reply(200, json.dumps(CANNED[op]).encode(), "application/x-amz-json-1.0")
            return
        req = urllib.request.Request(UPSTREAM + "/", data=body, method="POST",
                                     headers={k: v for k, v in self.headers.items() if k.lower() != "host"})
        try:
            with urllib.request.urlopen(req) as r:
                self._reply(r.status, r.read(), r.headers.get("Content-Type", "application/x-amz-json-1.0"))
        except urllib.error.HTTPError as e:
            self._reply(e.code, e.read(), e.headers.get("Content-Type", "application/x-amz-json-1.0"))

    def _reply(self, status, payload, ctype):
        self.send_response(status)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def log_message(self, *a):
        pass


ThreadingHTTPServer(("127.0.0.1", int(sys.argv[1])), H).serve_forever()
