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
      tagged row no pass's read returned. The marker controls exercise the search and the
      checks on raw build events before deletion. Run them alone with the markers part.
      The container controls check the fixture's bundle coordinates and the wrapper's publish defaults.
  python3 -I -B test/rf6/selftest.py shim
      bazel-shim.sh itself, under the two names container.py installs it as, in front of a
      stub for the real bazel: what it records of an invocation ProtoLake starts and of one a
      process under it starts by name, and where it puts its own options

Prints `RF6-SELFTEST-OK <part>` and exits 0 when every check holds, or prints each failed
check and exits 1. Rf6HarnessTest runs recorder, checks (including markers) and shim.
"""

import base64
import copy
import errno
import io
import json
import os
import pathlib
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
from contextlib import ExitStack, redirect_stdout
from types import SimpleNamespace
from unittest.mock import patch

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
         "structuredCommandLine": {"commandLineLabel": "canonical", "sections": [command_line]}},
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


def container_controls(scratch):
    # Observe the fixture's CLI calls up to its first read of the generated lake.
    class LakeRead(Exception):
        pass

    with ExitStack() as stack:
        stack.enter_context(patch.object(container, "LAKE", scratch / "fixture"))
        stack.enter_context(patch.object(os, "chown"))
        run = stack.enter_context(patch.object(container, "run_as_protolake"))
        stack.enter_context(patch.object(pathlib.Path, "read_text", side_effect=LakeRead))
        try:
            container.fixture()
        except LakeRead:
            pass
    commands = [call.args[0] for call in run.call_args_list]
    bundles = [argv[4:] for argv in commands if argv[3:4] == ["create-bundle"]]
    for option, value in (("--java-artifact-id", "svc-proto"), ("--python-package-name", "svc_proto"),
                          ("--js-package-name", "@example/svc-proto")):
        check(len(bundles) == 1 and bundles[0].count(option) == 1 and
              (option, value) in zip(bundles[0], bundles[0][1:]), "fixture create-bundle " + option)

    supplied = {"NPM_PUBLISH_MODE": "fixture-mode", "MAVEN_REPO": "https://maven.invalid/fixture",
                "PYPI_REPO": "https://pypi.invalid/fixture"}
    for name, default in (("NPM_PUBLISH_MODE", "skip"), ("MAVEN_REPO", "file:///home/protolake/.m2/repository"),
                          ("PYPI_REPO", "/home/protolake/.cache/pip/simple")):
        wrong = []
        for state, value, expected in (("unset", None, default), ("empty", "", default),
                                       ("set", supplied[name], supplied[name])):
            inputs = supplied.copy()
            if value is None:
                del inputs[name]
            else:
                inputs[name] = value
            with patch.object(os, "environ", inputs):
                if container.protolake_env().get(name) != expected:
                    wrong.append(state)
        check(not wrong, "publish environment for %s: %s" % (name, ", ".join(wrong)))


def checks_part(scratch):
    container_controls(scratch)
    own = [(argv, "protolake", False, []) for argv in OWN]
    nested = (["run", "//:gazelle", NO_UPLOAD], "path", False, [])
    # A nested gazelle run with uploads enabled attempts a PUT without the no-upload option.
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

    marker_controls(scratch)


# --- the marker search across a pass and the kept run ----------------------------------------

def marker_controls(scratch):
    # The stand-in writes only these invented inputs. It never copies its process environment.
    name = "REGISTRY_TOKEN"
    marker = "fixture-registry-value"
    other = "fixture-npm-value"
    assignment = name + "=" + marker
    alias = "MAVEN_PASSWORD=" + marker
    word = "--client_env=" + assignment
    normal = {"optionName": "remote_cache", "optionValue": "fixture-address"}
    structured = "structuredCommandLine"
    progress = {"id": {"progress": {}}, "progress": {"stdout": "ordinary output"}}

    def b64(value):
        return base64.b64encode(value.encode()).decode()

    def exec_event(assignments):
        entries = [dict(name=b64(key), value=b64(value)) for key, value in assignments]
        return {"id": {"execRequest": {}}, "execRequest": {
            "argv": [b64("fixture-publish")], "environmentVariable": entries,
            "environmentVariableToClear": [b64("RF6_PASS")], "shouldExec": True,
            "workingDirectory": b64("/fixture")}}

    def has_marker(data):
        # Independent of the driver. Whole sextets inside the invented marker are
        # invariant at each byte offset, even when neighboring bytes share its ends.
        for value in (marker.encode(), other.encode()):
            if value in data:
                return True
            for offset in range(3):
                encoded = base64.b64encode(bytes(offset) + value)
                if encoded[(offset * 8 + 5) // 6:(offset + len(value)) * 8 // 6] in data:
                    return True
        return False

    def command_lines(argv, assignments):
        options = [{"optionName": "client_env", "optionValue": value, "combinedForm": "--client_env=" + value,
                    "effectTags": ["CHANGES_INPUTS"], "metadataTags": ["HIDDEN"]} for value in assignments]
        result = []
        for label in ("canonical", "original"):
            sections = [{"sectionLabel": "command options", "optionList": {"option": [normal] + options}},
                        {"sectionLabel": "command", "chunkList": {"chunk": argv[:1]}}]
            if argv[0] == "run":
                sections.append({"sectionLabel": "residual", "chunkList": {"chunk": [argv[2]]}})
            result.append({"id": {structured: {"commandLineLabel": label}},
                           structured: {"commandLineLabel": label, "sections": sections}})
        args = argv[:1] + ["--client_env=" + value for value in assignments] + argv[1:]
        if argv[0] == "run":
            args = ["REDACTED"]
            result.append(exec_event([value.split("=", 1) for value in assignments]))
        result.append({"id": {"unstructuredCommandLine": {}}, "unstructuredCommandLine": {"args": args}})
        return result + [progress]

    build = ["build", "//fixture"]
    publish = OWN[-1]
    events = command_lines(build, [assignment, "RF6_PASS=p02"])
    canonical, original, unstructured = events[:3]
    publish_events = command_lines(publish, [assignment, "RF6_PASS=p02", alias])

    def encode(rows):
        return b"".join(json.dumps(row).encode() + b"\r\n" for row in rows)

    good = encode(events)
    raw = "inv-1.bep.json"
    publish_file = "inv-2.bep.json"
    spec = {"id": "p02", "state": name, "selection": "none", "variant": "control",
            "mode": "normal", "network": "fixture", "role": "crossing"}

    def judge(label, captures, reasons, unreadable=None, unrequested=(), recorder_rows=(), unlistable=False,
              publish_invocation=False, stage_argv=None, cache_failure=None, delete_failure=None,
              extra_reasons=(), setup_error=None):
        root = scratch / label
        args = SimpleNamespace(out=str(root), docker="unused", image="unused", repo_cache_volume=None,
                               gazelle_source=None, pass_timeout=1)
        run = run_case5.Run(args)
        run.markers = {name: marker, "NPM_REGISTRY_TOKEN": other}

        residual_events = []
        set_aside = getattr(run_case5, "set_aside_echo", None)

        def observe_echo(event, *args):
            set_aside(event, *args)
            residual_events.append(copy.deepcopy(event))

        deleted = []
        intact = {}
        real_unlink = pathlib.Path.unlink

        def unlink(path, *args, **kwargs):
            if path.name.endswith(".bep.json") and path.parent.name == "captures":
                deleted.append(path.name)
                if label == "echo-only":
                    intact[path.name] = path.read_bytes() == captures[path.name]
                if path.name == delete_failure:
                    raise PermissionError("fixture delete denied")
            return real_unlink(path, *args, **kwargs)

        def capture(args, **kwargs):
            if label == "recorder-invalid-json" and args[0] == "exec":
                return SimpleNamespace(stdout=b"not JSON")
            mount = next(arg for arg in args if arg.endswith(":/rf6-out"))
            folder = pathlib.Path(mount[:-len(":/rf6-out")])
            for filename, data in captures.items():
                (folder / filename).write_bytes(data)
                if filename.startswith("inv-") and filename.endswith(".bep.json") and filename not in unrequested:
                    prefix = filename.split(".")[0]
                    argv = publish if publish_invocation and filename == publish_file else build
                    if stage_argv is not None:
                        argv = stage_argv[filename]
                    (folder / (prefix + ".argv")).write_text("\n".join(argv) + "\n")
                    (folder / (prefix + ".via")).write_text("protolake\n")
                    (folder / (prefix + ".ordinal")).write_text(prefix[4:] + "\n")
            return SimpleNamespace(returncode=0)

        real_open = pathlib.Path.open

        def open_capture(path, *args, **kwargs):
            mode = args[0] if args else kwargs.get("mode")
            if label == "counts-write" and path.name == "recorder-counts.json" and mode == "w":
                raise PermissionError("fixture write denied")
            if path.name == unreadable and args[:1] == ("rb",):
                raise PermissionError("fixture read denied")
            return real_open(path, *args, **kwargs)

        real_iterdir = pathlib.Path.iterdir

        def list_folder(path):
            if unlistable and path == root / "work":
                raise PermissionError(errno.EACCES, "fixture listing denied", str(path))
            if delete_failure and path.name == "captures":
                return iter(sorted(real_iterdir(path)))
            return real_iterdir(path)

        # Exercise staging, deletion and the final record. The cache controls also
        # use the real check_pass, with a complete recorder and invocation fixture.
        output = io.StringIO()
        with ExitStack() as stack:
            for method in ("inspect_image", "make_tls", "setup", "cleanup"):
                stack.enter_context(patch.object(run, method, return_value=None))
            stack.enter_context(patch.object(run, "call", capture))
            if label != "recorder-invalid-json":
                stack.enter_context(patch.object(run, "counts",
                                                side_effect=lambda pid: list(recorder_rows) if pid else []))
            stack.enter_context(patch.object(run_case5, "Run", return_value=run))
            stack.enter_context(patch.object(run_case5, "plan", return_value=[spec]))
            if label == "echo-only" and set_aside is not None:
                stack.enter_context(patch.object(run_case5, "set_aside_echo", observe_echo))
            if label in ("pass-body-error", "pass-body-error-delete"):
                stack.enter_context(patch.object(run_case5, "check_pass", side_effect=ValueError("fixture pass error")))
            elif stage_argv is None:
                stack.enter_context(patch.object(run_case5, "check_pass", return_value=({"id": "p02"}, [])))
            stack.enter_context(patch.object(sys, "argv", ["rf6", "--out", str(root), "--image", "unused"]))
            stack.enter_context(patch.object(pathlib.Path, "open", open_capture))
            stack.enter_context(patch.object(pathlib.Path, "iterdir", list_folder))
            stack.enter_context(patch.object(pathlib.Path, "unlink", unlink))
            stack.enter_context(redirect_stdout(output))
            try:
                code = run_case5.main()
            except OSError:  # The earlier byte search propagates a read error.
                code = 1
        record_file = root / "record.json"
        text = record_file.read_text() if record_file.is_file() else "{}"
        record = json.loads(text)
        failures = record.get("marker_search", {}).get("matches", [])
        print("RF6-MARKER %s %s" % (label, "reject" if code else "accept"))
        if setup_error is None:
            check(code == (1 if reasons or cache_failure else 0), label + ": incorrect driver exit code")
        else:
            check(code == 2, label + ": incorrect setup exit code")
            check(record.get("setup_error") == setup_error and "rf6: setup error: " + setup_error in output.getvalue(),
                  label + ": incorrect setup reason")
        expected_reasons = list(reasons.items()) + list(extra_reasons)
        check(len(failures) == len(expected_reasons) and all(
            any(filename in f and reason in f for f in failures) for filename, reason in expected_reasons),
            label + ": unexpected marker-search verdict or failure reason")
        check(not has_marker((text + output.getvalue()).encode()), label + ": diagnostic disclosed a value")
        check(not list(root.rglob("*.bep.json")), label + ": a build event file was kept")
        if label == "escaped-capture":
            child = root / "passes" / "p02" / "child.log"
            check(child.is_file() and child.read_bytes() == b"<redacted>", label + ": escaped value was kept")
        if label == "echo-only":
            check(intact == {raw: True, publish_file: True}, label + ": raw events changed before deletion")
            # Every field beside the checked assignments remains in the search input.
            expected = copy.deepcopy(events + publish_events)
            for event in expected:
                if structured in event:
                    event[structured]["sections"][0]["optionList"]["option"] = [normal]
                elif "execRequest" in event:
                    event["execRequest"]["environmentVariable"] = []
                elif event.get("unstructuredCommandLine", {}).get("args", [])[:1] == ["build"]:
                    event["unstructuredCommandLine"]["args"] = build
            check(sorted(map(json.dumps, residual_events)) == sorted(map(json.dumps, expected)),
                  label + ": a checked assignment remained or another event field left the search")
            search = record.get("marker_search", {})
            kept_files = sum(p.is_file() and p != record_file for p in root.rglob("*"))
            check(search.get("files") == kept_files + 2, label + ": missing raw files in the search count")
            counts = search.get("echo_counts", {}).get("p02", {})
            check(counts == {raw: dict(option=4, args=2, execRequest=0, environmentVariable=0),
                             publish_file: dict(option=6, args=0, execRequest=1, environmentVariable=3)},
                  "incorrect per-pass carrier counts")
        if delete_failure:
            check(sorted(deleted) == sorted(f for f in captures if f.endswith(".bep.json")),
                  label + ": a failed delete skipped another file")
            if setup_error is not None:
                line = "rf6: FAIL marker: passes/p02/%s: could not delete build event file" % delete_failure
                check(line in output.getvalue().splitlines(), label + ": delete failure was not printed")
        if stage_argv is not None:
            passes = record.get("passes", [])
            entry = passes[0] if passes else {}
            wanted = [cache_failure] if cache_failure else []
            check(entry.get("failures") == wanted, label + ": incorrect cache verdict")
            invocations = entry.get("invocations", [])
            check(len(invocations) == len(stage_argv) and all(
                i["remote_cache_hits"] == 2 and i["local_runs"] == 1 and i["upload"] is False for i in invocations),
                label + ": missing metrics or upload evidence")
        for path in root.rglob("*"):
            if path.is_file():
                check(not has_marker(path.read_bytes()), label + ": retained marker in " + path.name)
        check(all(path.name == "recorder-counts-final.json" for path in (root / "work").iterdir()),
              label + ": raw shim captures were kept")
        return record

    judge("echo-only", {raw: good, publish_file: encode(publish_events)}, {}, publish_invocation=True)

    def judge_exec(label, event, reason):
        judge(label, {publish_file: encode([event])}, {publish_file: reason}, publish_invocation=True)

    for label, key, value, reason in [
        ("exec-longer-value", name, marker + "-suffix", name),
        ("exec-unknown-name", "UNKNOWN", marker, name),
        ("exec-unforwarded", "NPM_REGISTRY_TOKEN", other, "NPM_REGISTRY_TOKEN"),
        ("exec-encoded-value", name, b64(marker), name),
        ("exec-marker-name", marker, "ordinary", name),
    ]:
        judge_exec(label, exec_event([(key, value)]), "unexpected " + reason)
    one = exec_event([("RF6_PASS", "p02")])
    empty = exec_event([("RF6_EMPTY", "")])
    del empty["execRequest"]["environmentVariable"][0]["value"]
    with patch.object(run_case5, "marker_names", wraps=run_case5.marker_names) as search:
        result = judge("exec-name-only", {publish_file: encode([empty])}, {}, publish_invocation=True)
    check(any(call.args[0] == b"RF6_EMPTY=" for call in search.call_args_list),
          "exec-name-only: the marker search did not receive the empty assignment")
    counts = result.get("marker_search", {}).get("echo_counts", {}).get("p02", {}).get(publish_file)
    check(counts == dict(option=0, args=0, execRequest=1, environmentVariable=1),
          "exec-name-only: incorrect event or entry count")

    event = copy.deepcopy(empty)
    event["execRequest"]["environmentVariable"][0]["extra"] = "unused"
    judge_exec("exec-name-extra", event, "unclassified execRequest environment entry")
    event = copy.deepcopy(one)
    del event["execRequest"]["environmentVariable"][0]["name"]
    judge_exec("exec-value-only", event, "unclassified execRequest environment entry")

    for key in ("argv", "workingDirectory", "environmentVariableToClear"):
        event = copy.deepcopy(one)
        value = b64("a/" + marker + "/z")
        event["execRequest"][key] = value if key == "workingDirectory" else [value]
        judge_exec("exec-" + key, event, "line 1 (execRequest) holds " + name)
    for key in ("name", "value"):
        event = copy.deepcopy(one)
        event["execRequest"]["environmentVariable"][0][key] = "???"
        judge_exec("exec-invalid-" + key, event, "invalid execRequest base64 " + key)
    event = copy.deepcopy(one)
    event["execRequest"]["environmentVariable"][0]["value"] = "YR=="  # nonzero padding bits
    judge_exec("exec-padding", event, "noncanonical")
    event = copy.deepcopy(one)
    event["execRequest"]["environmentVariable"][0]["extra"] = "unused"
    judge_exec("exec-entry-extra", event, "unclassified execRequest environment entry")
    event = copy.deepcopy(one)
    event["execRequest"]["extra"] = True
    judge_exec("exec-unknown-key", event, "unclassified execRequest keys")
    for key in one["execRequest"]:
        event = copy.deepcopy(one)
        del event["execRequest"][key]
        judge_exec("exec-missing-" + key, event, "unclassified execRequest keys")
    judge_exec("exec-duplicate-name", exec_event([("RF6_PASS", "p02")] * 2), "repeated execRequest environment name")
    event = copy.deepcopy(one)
    event["id"] = {"progress": {}}
    judge_exec("exec-wrong-id", event, "unclassified execRequest")
    judge("exec-unrequested", {publish_file: encode([one])}, {publish_file: "unclassified execRequest"},
          unrequested=[publish_file])
    judge("exec-in-build", {raw: encode([one])}, {raw: "unclassified execRequest"})
    judge("args-in-run", {publish_file: encode([unstructured])}, {publish_file: "unclassified"},
          publish_invocation=True)
    for offset in range(3):
        value = b64("x" * offset + marker + "-suffix")
        event = {"id": {"progress": {}}, "progress": {"stdout": value}}
        judge("encoded-offset-%d" % offset, {raw: good + encode([event]), "child.log": value.encode()},
              {raw: "line 5 (progress) holds " + name, "child.log": name})
    encoded_option = command_lines(build, [name + "=" + b64(marker)])
    judge("encoded-option", {raw: encode(encoded_option)}, {raw: "unexpected " + name})
    encoded_tag = copy.deepcopy(original)
    encoded_tag[structured]["sections"][0]["optionList"]["option"][1]["effectTags"] = [b64(marker)]
    judge("encoded-tag", {raw: encode([encoded_tag])}, {raw: "metadata holds " + name})
    escaped_word = "".join("\\u%04x" % ord(c) for c in b64(marker)).encode()
    judge("escaped-capture", {"child.log": escaped_word}, {"child.log": name})
    late = encode([{"id": {"progress": {}}, "progress": {"stdout": b64(marker)}}])
    judge("unrequested-encoded", {publish_file: late}, {publish_file: "line 1 (progress) holds " + name},
          unrequested=[publish_file])
    judge("after-bad-line", {raw: b"{\n" + late}, {raw: "line 2 (progress) holds " + name})

    # Each setup failure goes through main. The body failures still inspect the requested file.
    for label, reason in (("recorder-invalid-json", "recorder counts for p02 are not valid JSON"),
                          ("counts-write", "could not write recorder-counts.json for p02"),
                          ("pass-body-error", "could not check pass p02")):
        result = judge(label, {raw: good}, {}, setup_error=reason)
        counts = result.get("marker_search", {}).get("echo_counts", {}).get("p02", {}).get(raw)
        check(counts == dict(option=4, args=2, execRequest=0, environmentVariable=0),
              label + ": staged event escaped inspection")

    captures = {raw: good, "inv-2.bep.json": good}
    result = judge("pass-body-error-delete", captures, {raw: "could not delete build event file"},
                   setup_error="could not check pass p02", delete_failure=raw)
    counts = result.get("marker_search", {}).get("echo_counts", {}).get("p02", {})
    expected = dict(option=4, args=2, execRequest=0, environmentVariable=0)
    check(counts == {filename: expected for filename in captures},
          "pass-body-error-delete: staged events escaped inspection")

    with patch.object(run_case5.Run, "invoke_pass", side_effect=OSError("fixture container unavailable")):
        judge("container-error", {}, {}, setup_error="could not run the container for p02")
    judge("invalid-argv-name", {"inv-0.argv": b"build\n"}, {}, setup_error="could not read the shim captures for p02")

    # A complete, otherwise passing pass through main. The second version changes
    # one cache address. Both must still record the metrics read from the raw files.
    stage_argv = {}
    stage = {"protolake.log": ((REPORT + "\n") * 5).encode()}
    replies = []
    for seq, argv in enumerate((argv for argv in OWN if argv[0] != "info"), 1):
        filename = "inv-%d.bep.json" % seq
        stage_argv[filename] = argv
        stage[filename] = encode(bep_events(False, run_case5.ADDRESS["default"]))
        replies += [row("p02.%d" % seq, "GET", status) for status in ("200", "404")]
    judge("stage-good", stage, {}, recorder_rows=replies, stage_argv=stage_argv)
    stage[raw] = encode(bep_events(False, "http://fixture/wrong"))
    cache_failure = ("p02 (none, REGISTRY_TOKEN, control): invocation 1 (gazelle) uses cache http:wrong,"
                     " expected http:default")
    judge("stage-bad-cache", stage, {}, recorder_rows=replies, stage_argv=stage_argv, cache_failure=cache_failure)
    judge("stage-bad-cache-delete", stage, {raw: "could not delete build event file"}, recorder_rows=replies,
          stage_argv=stage_argv, cache_failure=cache_failure, delete_failure=raw)
    for bad in (False, True):
        data = good + late if bad else good
        judge("delete-during-failure" if bad else "delete-after-success", {raw: data, publish_file: good},
              {raw: "could not delete build event file"}, delete_failure=raw,
              extra_reasons=[(raw, "(progress) holds " + name)] if bad else [])

    for label, value, token in [
        ("longer-value", assignment + "-suffix", name),
        ("unforwarded-token", "NPM_REGISTRY_TOKEN=" + other, "NPM_REGISTRY_TOKEN"),
        ("unknown-name", "UNKNOWN=" + marker, name),
    ]:
        judge(label, {raw: encode(command_lines(build, [value]))}, {raw: "unexpected " + token + " in client_env"})

    residual = {"sectionLabel": "residual", "chunkList": {"chunk": [publish[2], "--client_env=" + alias]}}
    chunk_event = copy.deepcopy(publish_events[1])
    chunk_event[structured]["sections"][0] = residual
    judge("chunk-form", {publish_file: encode([chunk_event])}, {publish_file: "unclassified"}, publish_invocation=True)
    startup = copy.deepcopy(publish_events[0])
    startup[structured]["sections"][0]["sectionLabel"] = "startup options"
    judge("other-section", {publish_file: encode([startup])}, {publish_file: "unclassified"}, publish_invocation=True)

    judge("other-event", {raw: good + encode([{"id": {"progress": {}}, "progress": {"stdout": marker}}])},
          {raw: name})
    judge("sibling-field", {raw: encode([dict(original, extra=other)])}, {raw: "NPM_REGISTRY_TOKEN"})
    extra = copy.deepcopy(canonical)
    extra["structuredCommandLine"]["sections"][0]["optionList"]["option"][1]["metadataTags"].append(marker)
    judge("option-metadata", {raw: encode([extra])}, {raw: name})
    tool = copy.deepcopy(original)
    tool["id"]["structuredCommandLine"]["commandLineLabel"] = "tool"
    tool["structuredCommandLine"]["commandLineLabel"] = "tool"
    judge("other-label", {raw: encode([tool])}, {raw: "unclassified"})
    judge("unrequested", {raw: good, "inv-98.bep.json": good}, {"inv-98.bep.json": "unclassified"},
          unrequested=["inv-98.bep.json"])
    judge("ordinary-captures", {raw: good, "child.log": word.encode(), "inv-7.argv": marker.encode()},
          {"child.log": name, "inv-7.argv": name, "recorder-counts.json": "NPM_REGISTRY_TOKEN"},
          recorder_rows=[dict(row("p02.1", "GET", "200"), extra=other)])

    child_log = scratch / "ordinary-captures" / "passes" / "p02" / "child.log"
    check(child_log.is_file() and child_log.read_bytes() == ("--client_env=" + name + "=<redacted>").encode(),
          "ordinary-captures: child.log must keep the assignment with only the marker redacted")

    # Valid records on both sides of an invalid line cannot make the file complete.
    escaped = b'{"id":{"progress":{}},"progress":{"stdout":"\\' + marker.encode() + b'"}}' + b"\n"
    judge("raw-escape", {raw: good + escaped}, {raw: "overlaps a JSON escape"})
    judge("unparsable", {raw: good + b"{\n" + good}, {raw: "unreadable build event"})
    judge("unreadable", {raw: good}, {raw: "could not read"}, unreadable=raw)
    judge("unlistable", {raw: good}, {"work": "could not enumerate"}, unlistable=True)
    judge("empty", {raw: good, "inv-2.bep.json": b""}, {"inv-2.bep.json": "empty"})
    judge("missing", {raw: good, "inv-2.argv": b"build\n", "inv-2.via": b"path\n", "inv-2.ordinal": b"2\n"},
          {"inv-2.bep.json": "missing"})
    judge("duplicate-key", {raw: good + b'{"id":{},"note":"first","note":"last"}\n'}, {raw: "repeated JSON key"})

    # Exercise every key used to recognize an echo with non-producer types. Each
    # file gets its own diagnosis; the valid prefix holds an echo for the base control.
    words = "unstructuredCommandLine"
    options = (structured, "sections", 0, "optionList")
    chunks = (structured, "sections", 1, "chunkList")
    keys = [
        (canonical, ()), (canonical, ("id",)), (canonical, ("id", structured)),
        (canonical, ("id", structured, "commandLineLabel")), (canonical, (structured,)),
        (canonical, (structured, "commandLineLabel")), (canonical, (structured, "sections")),
        (canonical, (structured, "sections", 0)), (canonical, (structured, "sections", 0, "sectionLabel")),
        (canonical, options), (canonical, options + ("option",)),
        (canonical, options + ("option", 1)), (original, chunks), (original, chunks + ("chunk",)),
        (original, chunks + ("chunk", 0)), (unstructured, ("id", words)), (unstructured, (words,)),
        (unstructured, (words, "args")), (unstructured, (words, "args", 1)),
    ]
    for key in ("optionName", "optionValue", "combinedForm", "effectTags", "metadataTags"):
        keys.append((canonical, options + ("option", 1, key)))
    captures = {}
    for source, keys_to_field in keys:
        for wrong in (None, 0, [], {}, True):
            event = copy.deepcopy(source)
            parent = [event]
            key = 0
            for part in keys_to_field:
                parent, key = parent[key], part
            if type(parent[key]) is type(wrong):
                continue
            parent[key] = wrong
            captures["inv-%d.bep.json" % (len(captures) + 100)] = good + encode([event if keys_to_field else wrong])
    judge("wrong-types", captures, {filename: "line" for filename in captures})

    request = one["execRequest"]
    paths = [("execRequest",), ("id", "execRequest")]
    paths += [("execRequest", key) for key in request]
    paths += [("execRequest", key, 0) for key in ("argv", "environmentVariable", "environmentVariableToClear")]
    paths += [("execRequest", "environmentVariable", 0, key) for key in ("name", "value")]
    for path in paths:
        for index, wrong in enumerate((None, 0, [], {}, True)):
            event = copy.deepcopy(one)
            parent = event
            for key in path[:-1]:
                parent = parent[key]
            if type(parent[path[-1]]) is type(wrong):
                continue
            parent[path[-1]] = wrong
            label = "exec-type-%s-%d" % ("-".join(map(str, path)), index)
            judge_exec(label, event, "line 1")

    invalid = ["\u00a0{}", "\u2028{}", "\f{}", "\ufeff{}", '{"id":{},"n":\u22121}',
               '{"id":{},"n":.5}', '{"id":{},"s":"\\ud800"}']
    captures = {"inv-%d.bep.json" % i: good + text.encode() + b"\n" for i, text in enumerate(invalid, 1)}
    captures["inv-8.bep.json"] = good + b'{"id":{},"s":"\xff"}\n'
    judge("invalid-json", captures, {filename: "unreadable" for filename in captures})
    # A different case is ordinary data. Tabs and CRLF are JSON whitespace.
    case = copy.deepcopy(canonical)
    case["structuredCommandLine"]["sections"][0]["optionList"]["option"][1] = {
        "optionName": "Client_env", "optionValue": name + "=" + marker}
    judge("different-case", {raw: good + b"\t" + encode([case])}, {raw: name})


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
    parts = {"recorder": recorder_part, "checks": checks_part, "shim": shim_part, "markers": marker_controls}
    part = sys.argv[1] if len(sys.argv) == 2 else ""
    if part not in parts:
        print("usage: selftest.py recorder|checks|shim|markers", file=sys.stderr)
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
