"""Offline checks of the rf6 harness's own logic (E11 case 5): no Docker, no Bazel, and no
network beyond one loopback socket.

  python3 -I -B test/rf6/selftest.py recorder
      the recorder counts every PUT as an attempt before it reads the body, and a successful
      upload (PUT-STORED) only once the whole body is stored and the reply sent
  python3 -I -B test/rf6/selftest.py checks
      check_pass over made-up captures of one pass: a Bazel that a process ProtoLake started
      found on its PATH is checked like ProtoLake's own invocations, ProtoLake's report is
      counted against its own invocations only, and an uploading control needs a stored upload

Prints `RF6-SELFTEST-OK <part>` and exits 0 when every check holds, or prints each failed
check and exits 1. Rf6HarnessTest runs both parts in the unit suite.
"""

import json
import pathlib
import socket
import sys
import tempfile
import threading

HERE = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))  # -I leaves the script's own folder off the path

import recorder  # noqa: E402
import run_case5  # noqa: E402

FAILED = []


def check(condition, message):
    if not condition:
        FAILED.append(message)


# --- the recorder ---------------------------------------------------------------------------

class Recorder:
    """recorder.py's plain-HTTP handler on a loopback port, storing into a scratch folder."""

    def __init__(self, store):
        recorder.STORE = str(store)
        for kind in ("ac", "cas"):
            (store / kind).mkdir(parents=True)
        recorder.COUNTS.clear()
        finished = threading.Semaphore(0)
        self.finished = finished

        class Handler(recorder.handler_for("http")):
            def finish(self):
                try:
                    super().finish()
                finally:
                    finished.release()

        class Server(recorder.Server):
            def handle_error(self, request, client_address):
                pass  # the failing store below raises in the handler on purpose

        self.server = Server(("127.0.0.1", 0), Handler)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def send(self, raw):
        """Sends one request's bytes, ends the sending side, and returns the reply once the
        recorder has finished with the connection."""
        with socket.create_connection(self.server.server_address, timeout=10) as conn:
            conn.sendall(raw)
            conn.shutdown(socket.SHUT_WR)
            reply = b""
            while True:
                data = conn.recv(65536)
                if not data:
                    break
                reply += data
        if not self.finished.acquire(timeout=10):
            raise SystemExit("RF6-SELFTEST-FAILED: the recorder did not finish a connection")
        return reply

    def close(self):
        self.server.shutdown()
        self.server.server_close()


def put(digest, invocation, body=b"", length=None, chunked=None):
    head = "PUT /default/ac/%s HTTP/1.1\r\nHost: rf6-recorder\r\nx-rf6-invocation: %s\r\n" % (digest, invocation)
    if chunked is not None:
        return (head + "Transfer-Encoding: chunked\r\n\r\n").encode() + chunked
    return (head + "Content-Length: %d\r\n\r\n" % (len(body) if length is None else length)).encode() + body


def recorded(invocation):
    return [row for row in json.loads(recorder.counts_json("").decode())["counts"] if row["invocation"] == invocation]


def recorder_part(scratch):
    store = scratch / "store"
    rec = Recorder(store)
    try:
        cases = [
            # (what, invocation, request, stored and answered)
            ("a whole body", "t.1", put("1" * 64, "t.1", b"an entry"), True),
            ("a body cut off before its Content-Length", "t.2", put("2" * 64, "t.2", b"0123456789", length=100),
             False),
            ("a whole chunked body", "t.3", put("3" * 64, "t.3", chunked=b"5\r\nhello\r\n0\r\n\r\n"), True),
            ("a chunked body cut off inside a chunk", "t.4", put("4" * 64, "t.4", chunked=b"a\r\nhel"), False),
            ("a chunked body cut off before its last chunk", "t.5", put("5" * 64, "t.5", chunked=b"5\r\nhello\r\n"),
             False),
        ]
        for what, invocation, request, success in cases:
            reply = rec.send(request)
            rows = recorded(invocation)
            digest = invocation[-1] * 64
            check(run_case5.total(rows, "PUT") == 1, "%s: %s, not one PUT attempt" % (what, rows))
            check(run_case5.total(rows, "PUT-STORED", "200", "ac") == (1 if success else 0),
                  "%s: %s, expected %s successful upload" % (what, rows, "one" if success else "no"))
            check((store / "ac" / digest).exists() == success,
                  "%s: stored %s, expected %s" % (what, (store / "ac" / digest).exists(), success))
            check(reply.startswith(b"HTTP/1.1 200") == success, "%s: replied %r" % (what, reply[:40]))
        check((store / "ac" / ("1" * 64)).read_bytes() == b"an entry", "a whole body: stored other bytes")

        # A store that fails after the whole body arrived: an attempt, never a successful upload.
        real = recorder.write_blob

        def failing(kind, digest, data):
            raise OSError("the store fails")

        recorder.write_blob = failing
        try:
            reply = rec.send(put("6" * 64, "t.6", b"an entry"))
        finally:
            recorder.write_blob = real
        rows = recorded("t.6")
        check(run_case5.total(rows, "PUT") == 1, "a failed store: %s, not one PUT attempt" % rows)
        check(run_case5.total(rows, "PUT-STORED") == 0, "a failed store: %s, counted as a successful upload" % rows)
        check(not reply.startswith(b"HTTP/1.1 200"), "a failed store: replied %r" % reply[:40])
    finally:
        rec.close()


# --- the driver's checks of one pass --------------------------------------------------------

NO_UPLOAD = run_case5.NO_UPLOAD

# What ProtoLake starts in a publish: the gazelle phase's two passes, the build, info, the
# aspect build and one publish run, each that can build ending with the no-upload option.
OWN = [
    ["run", "//:gazelle", NO_UPLOAD],
    ["run", "//:gazelle-protolake", NO_UPLOAD],
    ["build", "--jobs=4", NO_UPLOAD, "--", "//..."],
    ["info", "bazel-bin"],
    ["build", "--aspects=//tools:api_specs.bzl%api_specs", NO_UPLOAD, "--", "//svc:svc"],
    ["run", "--nokeep_going", "//svc:publish_svc_to_maven_local", NO_UPLOAD],
]
REPORT = ("WARN " + run_case5.REPORT + "run: REGISTRY_TOKEN is forwarded to Bazel's actions (a lake's .bazelrc"
          " passes it with --action_env), so ProtoLake passes " + NO_UPLOAD + " last.")


def bep_events(upload):
    command_line = {"optionList": {"option": [
        {"optionName": "remote_cache", "optionValue": run_case5.ADDRESS["default"]},
        {"optionName": "remote_upload_local_results", "optionValue": "1" if upload else "0"}]}}
    return [
        {"id": {"structuredCommandLine": {"commandLineLabel": "canonical"}},
         "structuredCommandLine": {"sections": [command_line]}},
        {"id": {"buildMetrics": {}}, "buildMetrics": {"actionSummary": {"runnerCount": [
            {"name": "remote cache hit", "count": 2}, {"name": "linux-sandbox", "count": 1}]}}},
    ]


def run_pass(scratch, pid, state, invocations, log_lines):
    """check_pass's failures over a pass whose shim captured `invocations`: (argv, via or None,
    the upload setting its build events show, the recorder's extra (method, status) rows)."""
    pass_dir = scratch / pid
    pass_dir.mkdir()
    counts = []
    ordinal = 0
    for seq, (argv, via, upload, extra) in enumerate(invocations, 1):
        (pass_dir / ("inv-%d.argv" % seq)).write_text("\n".join(argv) + "\n")
        if via is not None:
            (pass_dir / ("inv-%d.via" % seq)).write_text(via + "\n")
        if argv[0] not in run_case5.BUILD_COMMANDS:
            continue
        ordinal += 1
        (pass_dir / ("inv-%d.ordinal" % seq)).write_text("%d\n" % ordinal)
        (pass_dir / ("inv-%d.bep.json" % seq)).write_text("".join(json.dumps(e) + "\n" for e in bep_events(upload)))
        for method, status in [("GET", "200"), ("GET", "404")] + extra:
            counts.append({"invocation": "%s.%d" % (pid, ordinal), "scheme": "http", "prefix": "default",
                           "kind": "ac", "method": method, "status": status, "count": 1})
    spec = {"id": pid, "role": "crossing", "selection": "none", "state": state, "variant": "control"}
    return run_case5.check_pass(spec, pass_dir, 0, counts, log_lines)[1]


def checks_part(scratch):
    own = [(argv, "protolake", False, []) for argv in OWN]
    nested = (["run", "//:gazelle", NO_UPLOAD], "path", False, [])
    # The gazelle wrapper's own runs before p4f2-01: no option, uploads on, an upload attempted.
    nested_bare = (["run", "//:gazelle"], "path", True, [("PUT", "attempt")])
    label = "invocation 7 (gazelle, nested)"

    failures = run_pass(scratch, "p02", "REGISTRY_TOKEN", own + [nested], [REPORT] * 5)
    check(failures == [], "a nested Bazel that keeps the rule, five reports: %s" % failures)

    failures = run_pass(scratch, "p03", "REGISTRY_TOKEN", own + [nested_bare], [REPORT] * 5)
    check(any(label + " does not end its options with " + NO_UPLOAD in f for f in failures),
          "a nested Bazel without the option is not caught: %s" % failures)
    check(any(label + " attempted 1 upload(s)" in f for f in failures),
          "a nested Bazel's upload attempt is not caught: %s" % failures)
    check(failures and all(label in f for f in failures), "failures beyond the nested Bazel's: %s" % failures)

    failures = run_pass(scratch, "p04", "REGISTRY_TOKEN", own + [nested], [REPORT] * 6)
    check(len(failures) == 1 and "6 no-upload report(s) for 5 invocations ProtoLake started" in failures[0],
          "a report beyond ProtoLake's own invocations is not caught: %s" % failures)

    failures = run_pass(scratch, "p05", "REGISTRY_TOKEN", own + [(nested[0], None, False, [])], [REPORT] * 5)
    check(len(failures) == 1 and "coverage: invocation 7 has no record of how Bazel was reached" in failures[0],
          "an invocation with no record of how it was reached is not caught: %s" % failures)

    free = [[a for a in argv if a != NO_UPLOAD] for argv in OWN]
    stored = [(argv, "protolake", True, [("PUT", "attempt"), ("PUT-STORED", "200")]) for argv in free]
    failures = run_pass(scratch, "p06", "neither", stored, [])
    check(failures == [], "an uploading control with stored uploads: %s" % failures)

    attempted = [(argv, "protolake", True, [("PUT", "attempt")]) for argv in free]
    failures = run_pass(scratch, "p07", "neither", attempted, [])
    check(len(failures) == 5 and all("made no successful upload in its uploading control" in f for f in failures),
          "an uploading control whose uploads were only attempted is not caught: %s" % failures)


def main():
    parts = {"recorder": recorder_part, "checks": checks_part}
    part = sys.argv[1] if len(sys.argv) == 2 else ""
    if part not in parts:
        print("usage: selftest.py recorder|checks", file=sys.stderr)
        return 2
    with tempfile.TemporaryDirectory(prefix="rf6-selftest-") as scratch:
        parts[part](pathlib.Path(scratch))
    for message in FAILED:
        print("RF6-SELFTEST-FAILED %s: %s" % (part, message))
    if FAILED:
        return 1
    print("RF6-SELFTEST-OK " + part)
    return 0


if __name__ == "__main__":
    sys.exit(main())
