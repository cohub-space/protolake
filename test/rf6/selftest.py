"""Offline checks of the rf6 harness's own logic (E11 case 5): no Docker, no Bazel, and no
network beyond one loopback socket.

  python3 -I -B test/rf6/selftest.py recorder
      the recorder counts every PUT as an attempt before it reads the body, and a successful
      upload (PUT-STORED) only once the whole body is stored and the reply sent
  python3 -I -B test/rf6/selftest.py checks
      check_pass over made-up captures of one pass: a Bazel that a process ProtoLake started
      found on its PATH is checked like ProtoLake's own invocations, ProtoLake's report is
      counted against its own invocations only, an uploading control needs a stored upload,
      and a request tagged for an invocation the shim did not record fails the pass; a
      project selection's pass needs exactly its two complete selection lines (a missing,
      partial, old-form or extra line fails it), and a token-forwarding pass's write selection
      must log the read configuration; then the run's last read of the recorder, which fails a
      tagged row no pass's read returned
  python3 -I -B test/rf6/selftest.py shim
      bazel-shim.sh itself, under the two names container.py installs it as, in front of a
      stub for the real bazel: what it records of an invocation ProtoLake starts and of one a
      process under it starts by name, and where it puts its own options

Prints `RF6-SELFTEST-OK <part>` and exits 0 when every check holds, or prints each failed
check and exits 1. Rf6HarnessTest runs the three parts in the unit suite.
"""

import json
import os
import pathlib
import shutil
import socket
import subprocess
import sys
import tempfile
import threading

HERE = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))  # -I leaves the script's own folder off the path

import container  # noqa: E402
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


def bep_events(upload, address):
    command_line = {"optionList": {"option": [
        {"optionName": "remote_cache", "optionValue": address},
        {"optionName": "remote_upload_local_results", "optionValue": "1" if upload else "0"}]}}
    return [
        {"id": {"structuredCommandLine": {"commandLineLabel": "canonical"}},
         "structuredCommandLine": {"sections": [command_line]}},
        {"id": {"buildMetrics": {}}, "buildMetrics": {"actionSummary": {"runnerCount": [
            {"name": "remote cache hit", "count": 2}, {"name": "linux-sandbox", "count": 1}]}}},
    ]


def row(invocation, method, status, count=1):
    return {"invocation": invocation, "scheme": "http", "prefix": "default", "kind": "ac", "method": method,
            "status": status, "count": count}


def run_pass(scratch, pid, state, invocations, log_lines, stray=(), selection="none"):
    """check_pass's failures over a pass whose shim captured `invocations`: (argv, via or None,
    the upload setting its build events show, the recorder's extra (method, status) rows).
    `stray` are recorder rows beside the ones of those invocations."""
    pass_dir = scratch / pid
    pass_dir.mkdir()
    counts = list(stray)
    ordinal = 0
    for seq, (argv, via, upload, extra) in enumerate(invocations, 1):
        (pass_dir / ("inv-%d.argv" % seq)).write_text("\n".join(argv) + "\n")
        if via is not None:
            (pass_dir / ("inv-%d.via" % seq)).write_text(via + "\n")
        if argv[0] not in run_case5.BUILD_COMMANDS:
            continue
        ordinal += 1
        (pass_dir / ("inv-%d.ordinal" % seq)).write_text("%d\n" % ordinal)
        project = any(a.startswith("--config=cohub-cache") for a in argv)
        address = run_case5.ADDRESS["project" if project else "default"]
        events = bep_events(upload, address)
        (pass_dir / ("inv-%d.bep.json" % seq)).write_text("".join(json.dumps(e) + "\n" for e in events))
        for method, status in [("GET", "200"), ("GET", "404")] + extra:
            request = row("%s.%d" % (pid, ordinal), method, status)
            if project:
                request.update(scheme="https", prefix=run_case5.BUCKET)
            counts.append(request)
    spec = {"id": pid, "role": "crossing", "selection": selection, "state": state, "variant": "control"}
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

    # Requests tagged for an ordinal no captured invocation carries: a Bazel whose record the
    # shim did not leave. The pass is otherwise p02 (with a token) and p06 (the control).
    failures = run_pass(scratch, "p08", "REGISTRY_TOKEN", own + [nested], [REPORT] * 5,
                        stray=[row("p08.9", "PUT", "attempt", 3)])
    check(len(failures) == 1 and "coverage: 3 cache request(s), 3 of them upload attempt(s), tagged p08.9, an"
          " invocation the shim did not record" in failures[0],
          "upload attempts tagged for an invocation the shim did not record are not caught: %s" % failures)

    failures = run_pass(scratch, "p09", "neither", stored, [], stray=[row("p09.9", "GET", "200", 2)])
    check(len(failures) == 1 and "coverage: 2 cache request(s), 0 of them upload attempt(s), tagged p09.9, an"
          " invocation the shim did not record" in failures[0],
          "reads tagged for an invocation the shim did not record are not caught: %s" % failures)

    # A request with no tag is main's to fail, once for the run, never this check's.
    failures = run_pass(scratch, "p10", "REGISTRY_TOKEN", own + [nested], [REPORT] * 5,
                        stray=[row("-", "PUT", "attempt")])
    check(failures == [], "an untagged request, which the run fails once at its end: %s" % failures)

    # Hold both messages to their complete wording on otherwise passing captures.
    prefix = "INFO PROTOLAKE_BAZEL_CONFIG requested "
    matched = ". The buckets in PROTOLAKE_BAZEL_CONFIG and .bazelrc.cohub-cache match."
    unchecked = ". PROTOLAKE_BAZEL_CONFIG names no bucket, so the build uses .bazelrc.cohub-cache unchecked."
    read = "cohub-cache"
    write = "cohub-cache-write"
    selected = read + "@rf6-project"
    good = prefix + read + ": project cache config=" + read + matched
    old = ("INFO PROTOLAKE_BAZEL_CONFIG=cohub-cache@rf6-project: project cache config=cohub-cache bucket=rf6-project"
           " (the bucket handed over, matched to the address in .bazelrc.cohub-cache)")
    cases = [
        (selected, [good, good], True),
        (selected, [], False),
        (selected, [good], False),
        (selected, [good] * 3, False),
        (selected, [old, old], False),
        (selected, [good, good + " rf6-project"], False),
        (selected, [old, good], False),
        (selected, [good, good, prefix + read + ": changed message"], False),
        (read, [prefix + read + ": project cache config=" + read + unchecked] * 2, True),
        (write + "@rf6-project", [prefix + write + ": project cache config=" + write + matched] * 2, True),
        ("none", [good], False),
    ]
    for index, (selection, logs, valid) in enumerate(cases):
        name = selection.split("@")[0]
        options = ["--config=" + name] if name != "none" else []
        if "@" in selection:
            options.append(run_case5.PIN)
        captures = [(argv[:1] + options + argv[1:] if argv[0] == "build" else argv, via, upload, extra)
                    for argv, via, upload, extra in stored]
        failures = run_pass(scratch, "line%d" % index, "neither", captures, logs, selection=selection)
        if valid:
            check(failures == [], "selection line control %d: %s" % (index, failures))
        else:
            check(len(failures) == 1 and "selection line" in failures[0],
                  "selection line control %d should fail only its line: %s" % (index, failures))

    downgraded = prefix + write + ": project cache config=" + read + matched
    protected = [(argv[:1] + ["--config=cohub-cache", run_case5.PIN] + argv[1:] if argv[0] == "build" else argv,
                  via, upload, extra) for argv, via, upload, extra in own]
    reports = [REPORT] * 5 + ["WARN passing cohub-cache, which only reads, if the cache checks pass."]
    for index, actual in enumerate((downgraded, prefix + write + ": project cache config=" + write + matched)):
        failures = run_pass(scratch, "downgrade%d" % index, "REGISTRY_TOKEN", protected, reports + [actual] * 2,
                            selection=write + "@rf6-project")
        check((failures == []) if index == 0 else (len(failures) == 1 and "selection lines" in failures[0]),
              "write-to-read selection line control %d: %s" % (index, failures))

    # The run's last read of the recorder: every tagged row is one a pass's read returned.
    read = [row("p02.1", "GET", "200"), row("p02.1", "GET", "404"), row("-", "GET", "200")]
    check(run_case5.unread(list(read), read) == [], "rows every pass's read returned: %s"
          % run_case5.unread(list(read), read))
    late = [row("p99.1", "PUT", "attempt"), row("p02.1", "GET", "200", 2), row("-", "GET", "200", 5)]
    check(run_case5.unread(read + late, read) == late[:2],
          "a tag no pass read, or a count that grew after its pass was read, is not caught: %s"
          % run_case5.unread(read + late, read))


# --- the shim -------------------------------------------------------------------------------

# Stands in for the real bazel: records the arguments the shim hands on, in order. For `run`
# it then starts a Bazel by name, as a binary under `bazel run` does with the PATH the client
# was given.
STUB_REAL = """#!/bin/bash
n=$(( $(cat "$RF6_STUB/.n" 2>/dev/null || echo 0) + 1 ))
echo "$n" > "$RF6_STUB/.n"
printf '%s\\n' "$@" > "$RF6_STUB/real-$n.argv"
if [ "$1" = run ]; then
    bazel build //nested:target --keep_going || exit 1
fi
"""


def lines(path):
    return path.read_text().split("\n")[:-1] if path.exists() else None


def shim_part(scratch):
    out, stub, lake = scratch / "out", scratch / "stub", scratch / "lake"
    # The two names container.py installs the shim under: ProtoLake's command, and `bazel` on its PATH.
    installed = scratch / "install" / container.SHIM.name
    on_path = scratch / "bin" / container.PATH_SHIM.name
    for folder in (out, stub, lake / "rf6", installed.parent, on_path.parent):
        folder.mkdir(parents=True)
    for shim in (installed, on_path):
        shutil.copyfile(HERE / "bazel-shim.sh", shim)
        os.chmod(shim, 0o755)
    real = stub / "real-bazel"
    real.write_text(STUB_REAL)
    os.chmod(real, 0o755)

    env = dict(os.environ, RF6_OUT=str(out), RF6_REAL=str(real), RF6_STUB=str(stub), RF6_RUN="r", RF6_PASS="p07",
               PATH=str(on_path.parent) + os.pathsep + os.environ.get("PATH", os.defpath))
    env.pop("RF6_MODE", None)

    def run(argv, **more):
        done = subprocess.run(argv, cwd=str(lake), env=dict(env, **more), stdin=subprocess.DEVNULL,
                              stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=60)
        check(done.returncode == 0, "%s exited %d: %s" % (argv[:2], done.returncode, done.stdout.decode()[-400:]))

    def header(ordinal):
        return "--remote_header=x-rf6-invocation=p07.%d" % ordinal

    def events(seq):
        return "--build_event_json_file=%s/inv-%d.bep.json" % (out, seq)

    def kept(seq, argv, via, ordinal):
        got = (lines(out / ("inv-%d.argv" % seq)), lines(out / ("inv-%d.via" % seq)),
               lines(out / ("inv-%d.ordinal" % seq)))
        want = (argv, [via], None if ordinal is None else [str(ordinal)])
        check(got == want, "invocation %d: recorded %s, expected %s" % (seq, got, want))

    def handed_on(n, argv):
        got = lines(stub / ("real-%d.argv" % n))
        check(got == argv, "the real bazel's call %d: got %s, expected %s" % (n, got, argv))

    # ProtoLake's own run, by the install name. The stub then runs `bazel build` by name, which
    # the PATH resolves to the second install: the nested invocation.
    own = ["run", "--nokeep_going", "//svc:publish", NO_UPLOAD]
    run([str(installed)] + own)
    kept(1, own, "protolake", 1)
    kept(2, ["build", "//nested:target", "--keep_going"], "path", 2)
    # The shim's options come right after the command word: the caller's keep their order and the last word.
    handed_on(1, ["run", header(1), events(1), "--nokeep_going", "//svc:publish", NO_UPLOAD])
    handed_on(2, ["build", header(2), events(2), "//nested:target", "--keep_going"])
    check(lines(lake / "rf6" / "miss.txt") == ["r miss p07 2"], "the nested build's salt: %s"
          % lines(lake / "rf6" / "miss.txt"))

    # A command that cannot build is recorded and handed on as it was.
    run([on_path.name, "info", "bazel-bin"])
    kept(3, ["info", "bazel-bin"], "path", None)
    handed_on(3, ["info", "bazel-bin"])

    # Warm-up mode: no remote cache, placed last among the options, before "--".
    warm = ["build", "--jobs=4", NO_UPLOAD, "--", "//..."]
    run([str(installed)] + warm, RF6_MODE="warmup")
    kept(4, warm, "protolake", 3)
    handed_on(4, ["build", header(3), events(4), "--jobs=4", NO_UPLOAD, "--remote_cache=", "--", "//..."])


def main():
    parts = {"recorder": recorder_part, "checks": checks_part, "shim": shim_part}
    part = sys.argv[1] if len(sys.argv) == 2 else ""
    if part not in parts:
        print("usage: selftest.py recorder|checks|shim", file=sys.stderr)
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
