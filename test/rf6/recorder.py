"""The rf6 harness's cache recorder (E11 case 5): a Bazel HTTP cache that counts requests.

It runs in a container of the image under test, as root, on the harness's own Docker
network under two names: rf6-recorder (plain HTTP on 8080, the default, ci, remote and
local profiles' addresses) and storage.googleapis.com (HTTPS on 443 with the harness's
throwaway certificate, the project cache's pinned address). It answers Bazel's HTTP cache
protocol (GET, HEAD and PUT of /<prefix>/ac/<sha256> and /<prefix>/cas/<sha256>) from one
store shared by every prefix, so the seed pass's entries serve every profile's reads.

What it keeps is counts only: per invocation (the x-rf6-invocation header the harness's
Bazel shim sets, "-" when absent), scheme, prefix, kind, method and status. Every PUT is
counted as an attempt (method PUT) before its body is read, the ones it refuses or does not
store included. A PUT whose whole body it stored and answered is counted once more, as
PUT-STORED with status 200, after the reply: a successful upload. Stored entries live in the
container's own filesystem and go with it; it logs nothing. GET /__rf6/counts[?pass=<id>]
returns the counts as JSON (one pass's invocations and the unattributed ones, with pass=).
"""

import http.server
import json
import os
import re
import ssl
import sys
import threading
import urllib.parse

STORE = "/var/lib/rf6-blobs"
DIGEST = re.compile(r"[0-9a-f]{64}")
LOCK = threading.Lock()
COUNTS = {}


def count(invocation, scheme, prefix, kind, method, status):
    key = (invocation, scheme, prefix, kind, method, str(status))
    with LOCK:
        COUNTS[key] = COUNTS.get(key, 0) + 1


def blob_path(kind, digest):
    return os.path.join(STORE, kind, digest)


def read_blob(kind, digest):
    try:
        with open(blob_path(kind, digest), "rb") as f:
            return f.read()
    except FileNotFoundError:
        return None


def write_blob(kind, digest, data):
    final = blob_path(kind, digest)
    partial = "%s.%d.%d" % (final, os.getpid(), threading.get_ident())
    with open(partial, "wb") as f:
        f.write(data)
    os.replace(partial, final)


def counts_json(pass_id):
    with LOCK:
        items = sorted(COUNTS.items())
    rows = []
    for (invocation, scheme, prefix, kind, method, status), n in items:
        if pass_id and invocation != "-" and not invocation.startswith(pass_id + "."):
            continue
        rows.append({"invocation": invocation, "scheme": scheme, "prefix": prefix, "kind": kind,
                     "method": method, "status": status, "count": n})
    return json.dumps({"counts": rows}, sort_keys=True).encode()


def handler_for(scheme):
    class Handler(http.server.BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *args):
            pass  # keeps nothing but the counts

        def _invocation(self):
            return self.headers.get("x-rf6-invocation", "-")

        def _target(self):
            path = urllib.parse.urlsplit(self.path).path
            segments = [s for s in path.split("/") if s]
            if len(segments) >= 2 and segments[-2] in ("ac", "cas") and DIGEST.fullmatch(segments[-1]):
                return "/".join(segments[:-2]) or "-", segments[-2], segments[-1]
            return None

        def _body(self):
            """The request's whole body, or None when the client stopped before its end."""
            if "chunked" in self.headers.get("Transfer-Encoding", "").lower():
                chunks = []
                while True:
                    line = self.rfile.readline()
                    if not line.endswith(b"\n"):
                        return None
                    size = int(line.split(b";")[0].strip() or b"0", 16)
                    if size == 0:
                        while True:
                            trailer = self.rfile.readline()
                            if trailer in (b"\r\n", b"\n"):
                                return b"".join(chunks)
                            if not trailer.endswith(b"\n"):
                                return None
                    chunk = self.rfile.read(size)
                    if len(chunk) != size or not self.rfile.readline().endswith(b"\n"):
                        return None
                    chunks.append(chunk)
            length = int(self.headers.get("Content-Length", "0") or "0")
            data = self.rfile.read(length)
            return data if len(data) == length else None

        def _reply(self, status, body=b"", length=None, content_type="application/octet-stream"):
            self.send_response(status)
            self.send_header("Content-Length", str(len(body) if length is None else length))
            if body:
                self.send_header("Content-Type", content_type)
            self.end_headers()
            if body and self.command != "HEAD":
                self.wfile.write(body)

        def do_GET(self):
            split = urllib.parse.urlsplit(self.path)
            if split.path == "/__rf6/counts":
                pass_id = urllib.parse.parse_qs(split.query).get("pass", [""])[0]
                self._reply(200, counts_json(pass_id), content_type="application/json")
                return
            self._read("GET")

        def do_HEAD(self):
            self._read("HEAD")

        def _read(self, method):
            target = self._target()
            if target is None:
                count(self._invocation(), scheme, "-", "-", method, 400)
                self._reply(400)
                return
            prefix, kind, digest = target
            data = read_blob(kind, digest)
            status = 200 if data is not None else 404
            count(self._invocation(), scheme, prefix, kind, method, status)
            if method == "HEAD":
                self._reply(status, length=len(data) if data is not None else 0)
            else:
                self._reply(status, data or b"")

        def do_PUT(self):
            # The attempt is counted before the body is read, so an upload cut off midway, or
            # one whose store fails, is still one; PUT-STORED only once it is stored and answered.
            target = self._target()
            if target is None:
                count(self._invocation(), scheme, "-", "-", "PUT", 400)
                self._body()
                self._reply(400)
                return
            prefix, kind, digest = target
            count(self._invocation(), scheme, prefix, kind, "PUT", "attempt")
            data = self._body()
            if data is None:
                self.close_connection = True  # cut off: nothing stored, and no one to answer
                return
            write_blob(kind, digest, data)
            self._reply(200)
            count(self._invocation(), scheme, prefix, kind, "PUT-STORED", 200)

        def _other(self):
            if self.headers.get("Content-Length") or self.headers.get("Transfer-Encoding"):
                self._body()
            target = self._target()
            count(self._invocation(), scheme, target[0] if target else "-", target[1] if target else "-",
                  self.command, 405)
            self._reply(405)

        do_POST = _other
        do_DELETE = _other
        do_PATCH = _other

    return Handler


class Server(http.server.ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True


class TlsServer(Server):
    """Wraps each connection in its own thread, so a slow handshake holds up no other client."""

    def __init__(self, address, handler, context):
        self.context = context
        super().__init__(address, handler)

    def finish_request(self, request, client_address):
        try:
            tls = self.context.wrap_socket(request, server_side=True)
        except (ssl.SSLError, OSError):
            count("-", "https", "-", "-", "TLS", "handshake-failed")
            return
        try:
            super().finish_request(tls, client_address)
        finally:
            try:
                tls.close()
            except OSError:
                pass


def main():
    tls_dir = sys.argv[1] if len(sys.argv) > 1 else "/rf6-tls"
    for kind in ("ac", "cas"):
        os.makedirs(os.path.join(STORE, kind), exist_ok=True)
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(os.path.join(tls_dir, "cert.pem"), os.path.join(tls_dir, "key.pem"))
    plain = Server(("0.0.0.0", 8080), handler_for("http"))
    secure = TlsServer(("0.0.0.0", 443), handler_for("https"), context)
    threading.Thread(target=secure.serve_forever, daemon=True).start()
    print("RF6-RECORDER-READY", flush=True)
    plain.serve_forever()


if __name__ == "__main__":
    main()
