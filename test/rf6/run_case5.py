#!/usr/bin/env python3
"""E11 case 5 (RF6): what a ProtoLake build that forwards a registry token sends to a cache.

Runs the image under test, taken by digest, against a local cache recorder and writes its
record to the folder it is given:

  test/rf6/run_case5.py --image <repo>@sha256:<digest> --out <dir>
  test/rf6/run_case5.py --image sha256:<image id> --out <dir> --gazelle-source ../protolake-gazelle

The crossing: each selection (none, ci, remote, local, cohub-cache, cohub-cache@rf6-project,
cohub-cache-write, cohub-cache-write@rf6-project) under each forwarding state (neither
variable, REGISTRY_TOKEN alone, NPM_REGISTRY_TOKEN alone, both), one `protolake publish` of
a fixture lake per pair, every profile's cache routed to the recorder with uploads on in the
lake's rc (the uploading controls), then the read profile once more as the engine renders
it. Every invocation that can build gets a cached hit and a fresh cacheable local miss from
the harness's aspect: publish's `bazel run`s, and any Bazel that a process ProtoLake started
found on its PATH (the shim is first there too), included. The checks per invocation: the
effective selection and cache address; with a token forwarded, the no-upload option last,
reads, and no upload attempt at all; with neither, a read and an upload the recorder stored
and answered in the control, and no attempt from the read profile as rendered. Per pass:
ProtoLake's report, once for each invocation it started itself that can build, naming only
the forwarded variables; the selection line. A request the recorder counted outside those
checks fails the run: one tagged for an invocation the shim did not record, a tagged one no
pass's read returned, one with no tag in a pass's read. Every captured file (arguments,
build events, logs, the recorder's counts) is searched for the token values, which are
random per run and never written down.

Needs on the machine: Docker (with network access for the image's Bazel module, toolchain,
npm and git fetches; the warm-up pass fills a repository cache the later passes reuse),
openssl and Python 3.8+. --selections and --states run part of the crossing; such a run
exits 3 when it fails nothing, since it is not the case.

Exit: 0 the whole case passed; 1 a check failed; 2 a setup step failed; 3 partial, no failure.
"""

import argparse
import json
import os
import pathlib
import re
import secrets
import subprocess
import sys
import time
import urllib.parse

HERE = pathlib.Path(__file__).resolve().parent
NAMES = ("REGISTRY_TOKEN", "NPM_REGISTRY_TOKEN")
STATES = {"neither": (), "REGISTRY_TOKEN": ("REGISTRY_TOKEN",),
          "NPM_REGISTRY_TOKEN": ("NPM_REGISTRY_TOKEN",), "both": NAMES}
BUCKET = "rf6-project"
SELECTIONS = ["none", "ci", "remote", "local", "cohub-cache", "cohub-cache@" + BUCKET,
              "cohub-cache-write", "cohub-cache-write@" + BUCKET]
READ_VARIANT_SELECTIONS = ["cohub-cache", "cohub-cache@" + BUCKET]
NO_UPLOAD = "--remote_upload_local_results=false"
PIN = "--remote_cache=https://storage.googleapis.com/" + BUCKET
REPORT = "Remote cache upload of locally run results is off for this bazel "
LINE = "project cache config="
DOWNGRADE = "passing cohub-cache, which only reads"
OMISSION = "cohub-cache-write is passed only in a selection that names a bucket"
ADDRESS = {
    "default": "http://rf6-recorder:8080/default",
    "ci": "http://rf6-recorder:8080/ci",
    "remote": "http://rf6-recorder:8080/remote",
    "local": "http://rf6-recorder:8080/local",
    "project": "https://storage.googleapis.com/" + BUCKET,
}
BUILD_COMMANDS = ("build", "run", "test", "coverage")
IMAGE_REF = re.compile(r"^(?:[^@\s]+@)?sha256:[0-9a-f]{64}$")
LOCAL_RUNNERS = ("linux-sandbox", "processwrapper-sandbox", "local", "sandbox", "worker", "darwin-sandbox")


class SetupError(Exception):
    pass


# --- what a build of the fixture lake passes, per selection and forwarding state ---------

def expected_selection(selection, forwarded):
    """The --config and --remote_cache options the build and the aspect build pass, and the cache address."""
    if selection in ("none", "cohub-cache-write"):
        return [], ADDRESS["default"]  # no selection; the bare write name is RF8's omission
    if selection in ("ci", "remote", "local"):
        return ["--config=" + selection], ADDRESS[selection]
    if selection == "cohub-cache":
        return ["--config=cohub-cache"], ADDRESS["project"]
    if selection == "cohub-cache@" + BUCKET:
        return ["--config=cohub-cache", PIN], ADDRESS["project"]
    # cohub-cache-write@<bucket>: the read configuration while a token is forwarded
    return ["--config=" + ("cohub-cache" if forwarded else "cohub-cache-write"), PIN], ADDRESS["project"]


def expected_line(selection, forwarded):
    """The complete INFO line from a build that passes a project-cache configuration."""
    name = selection.split("@", 1)[0]
    if selection == "cohub-cache":
        status = "PROTOLAKE_BAZEL_CONFIG names no bucket, so the build uses .bazelrc.cohub-cache unchecked."
    elif selection in ("cohub-cache@" + BUCKET, "cohub-cache-write@" + BUCKET):
        status = "The buckets in PROTOLAKE_BAZEL_CONFIG and .bazelrc.cohub-cache match."
    else:
        return None
    config = "cohub-cache" if forwarded else name
    return "INFO PROTOLAKE_BAZEL_CONFIG requested %s: %s%s. %s" % (name, LINE, config, status)


def forwarded_phrase(forwarded):
    return "%s %s forwarded" % (" and ".join(forwarded), "is" if len(forwarded) == 1 else "are")


def profile(address):
    """An address as the record names it: scheme and path, never the host or a raw URL."""
    if not address:
        return "none"
    split = urllib.parse.urlsplit(address)
    return "%s:%s" % (split.scheme, split.path.strip("/"))


# --- reading one pass's captures --------------------------------------------------------

def command_at(argv):
    for i, arg in enumerate(argv):
        if not arg.startswith("-"):
            return arg, i
    return "", -1


def options_end(argv, at):
    for i in range(at + 1, len(argv)):
        if argv[i] == "--":
            return i
    return len(argv)


def kind_of(argv):
    command, at = command_at(argv)
    rest = argv[at + 1:]
    if command == "run":
        targets = [a for a in rest[:options_end(argv, at) - at - 1] if not a.startswith("-")]
        target = targets[0] if targets else ""
        if "gazelle" in target:
            return "gazelle"
        return "publish" if ":publish_" in target else "run"
    if command == "build":
        return "aspect" if any(a.startswith("--aspects=") for a in rest) else "build"
    return command


def read_invocations(pass_dir):
    found = []
    for argv_file in pass_dir.glob("inv-*.argv"):
        seq = int(argv_file.name.split("-")[1].split(".")[0])
        argv = argv_file.read_text(errors="replace").splitlines()
        command, at = command_at(argv)
        ordinal_file = pass_dir / ("inv-%d.ordinal" % seq)
        via_file = pass_dir / ("inv-%d.via" % seq)
        found.append({
            "seq": seq,
            "argv": argv,
            "command": command,
            "at": at,
            "kind": kind_of(argv),
            # protolake: ProtoLake started it; path: a process ProtoLake started found the shim
            # on its PATH; unknown (the shim wrote neither) fails the pass
            "via": via_file.read_text().strip() if via_file.exists() else "unknown",
            "ordinal": int(ordinal_file.read_text().strip()) if ordinal_file.exists() else None,
            "bep": pass_dir / ("inv-%d.bep.json" % seq),
        })
    return sorted(found, key=lambda i: i["seq"])


def option_value(value, combined, name):
    if value is not None:
        return str(value)
    if combined and "=" in combined:
        return combined.split("=", 1)[1]
    if combined == "--no" + name:
        return "false"
    return "true" if combined == "--" + name else None


def read_bep(path):
    """The canonical command line's last remote_cache and remote_upload_local_results, and the runner counts."""
    result = {"present": path.exists(), "remote_cache": None, "upload": None, "hits": None, "local": None}
    if not path.exists():
        return result
    canonical = False
    metrics = False
    for line in path.read_text(errors="replace").splitlines():
        try:
            event = json.loads(line)
        except ValueError:
            continue
        event_id = event.get("id", {})
        command_line = event_id.get("structuredCommandLine")
        if command_line is not None and command_line.get("commandLineLabel") == "canonical":
            canonical = True
            for section in event.get("structuredCommandLine", {}).get("sections", []):
                for option in section.get("optionList", {}).get("option", []):
                    name = option.get("optionName")
                    value = option_value(option.get("optionValue"), option.get("combinedForm"), name or "")
                    if name == "remote_cache":
                        result["remote_cache"] = value
                    elif name == "remote_upload_local_results":
                        result["upload"] = value in ("1", "true", "yes")
        if "buildMetrics" in event:
            metrics = True
            hits = 0
            local = 0
            for runner in event["buildMetrics"].get("actionSummary", {}).get("runnerCount", []):
                name = runner.get("name", "")
                count = int(runner.get("count", 0))
                if name == "remote cache hit":
                    hits += count
                elif name in LOCAL_RUNNERS or runner.get("execKind") == "Local":
                    local += count
            result["hits"] = hits
            result["local"] = local
    if canonical and result["upload"] is None:
        result["upload"] = True  # Bazel's default, which the canonical line may leave out
    result["canonical"] = canonical
    result["metrics"] = metrics
    return result


def requests_for(counts, invocation):
    return [row for row in counts if row["invocation"] == invocation]


def total(rows, method=None, status=None, kind=None):
    return sum(r["count"] for r in rows if (method is None or r["method"] == method)
               and (status is None or r["status"] == status) and (kind is None or r["kind"] == kind))


def unjudged(counts, judged):
    """The tagged rows whose tag is not in `judged`: requests of an invocation no check read."""
    return [row for row in counts if row["invocation"] != "-" and row["invocation"] not in judged]


def unread(final, read):
    """The tagged rows the recorder holds at the end that no pass's read returned as they are:
    a tag no pass asked for, or a count that grew after its pass was read."""
    return [row for row in final if row["invocation"] != "-" and row not in read]


# --- the checks of one pass ---------------------------------------------------------------

def check_pass(spec, pass_dir, exit_code, counts, log_lines):
    """The pass's record entry and the failures it found."""
    pid, selection, state, variant = spec["id"], spec["selection"], spec["state"], spec["variant"]
    forwarded = list(STATES[state])
    seed = spec["role"] == "seed"
    failures = []

    def fail(message):
        failures.append("%s (%s, %s, %s): %s" % (pid, selection, state, variant, message))

    if exit_code != 0:
        fail("protolake publish exited %d (log: passes/%s/protolake.log)" % (exit_code, pid))

    invocations = read_invocations(pass_dir)
    for inv in invocations:
        if inv["via"] not in ("protolake", "path"):
            fail("coverage: invocation %s has no record of how Bazel was reached" % inv["seq"])
    # Every invocation that can build is checked below, a Bazel that a process ProtoLake
    # started found on its PATH (nested) as much as ProtoLake's own.
    builds = [i for i in invocations if i["command"] in BUILD_COMMANDS]
    own = [i for i in builds if i["via"] == "protolake"]
    kinds = [i["kind"] for i in builds]
    for needed in ("gazelle", "build", "aspect", "publish"):
        if needed not in kinds:
            fail("coverage: no %s invocation was recorded" % needed)
    own_kinds = [i["kind"] for i in own]
    for name in ("build", "aspect"):
        if own_kinds.count(name) > 1:
            fail("coverage: %d %s invocations, one expected" % (own_kinds.count(name), name))

    want_options, want_address = expected_selection(selection, bool(forwarded))
    entries = []
    for inv in builds:
        label = "invocation %s (%s%s)" % (inv["seq"], inv["kind"], ", nested" if inv["via"] == "path" else "")
        argv = inv["argv"]
        end = options_end(argv, inv["at"])
        selected = [a for a in argv[inv["at"] + 1:end] if a.startswith("--config=") or a.startswith("--remote_cache=")]
        # Only ProtoLake's own build and aspect build pass the selection; a nested Bazel uses
        # the lake's default profile.
        project_selected = inv["via"] == "protolake" and inv["kind"] in ("build", "aspect")
        options = want_options if project_selected else []
        address = want_address if project_selected else ADDRESS["default"]
        if selected != options:
            fail("%s passes %s, expected %s" % (label, selected, options))
        last = argv.index(NO_UPLOAD) if NO_UPLOAD in argv else -1
        if forwarded:
            if argv.count(NO_UPLOAD) != 1 or last != end - 1:
                fail("%s does not end its options with %s" % (label, NO_UPLOAD))
        elif last >= 0:
            fail("%s passes %s with no token forwarded" % (label, NO_UPLOAD))

        bep = read_bep(inv["bep"])
        if not bep["present"] or not bep.get("canonical") or not bep.get("metrics"):
            fail("coverage: %s has no build events with a canonical command line and metrics" % label)
        if bep["remote_cache"] != address:
            fail("%s uses cache %s, expected %s" % (label, profile(bep["remote_cache"]), profile(address)))
        read_profile_off = variant == "ordinary" and project_selected and not forwarded
        want_upload = not forwarded and not read_profile_off
        if bep["upload"] is not want_upload:
            fail("%s has remote_upload_local_results=%s, expected %s" % (label, bep["upload"], want_upload))

        rows = requests_for(counts, "%s.%s" % (pid, inv["ordinal"]))
        want = urllib.parse.urlsplit(address)
        elsewhere = [r for r in rows if (r["scheme"], r["prefix"]) != (want.scheme, want.path.strip("/"))]
        if elsewhere:
            fail("%s sent %d request(s) to another cache than %s" % (label, total(elsewhere), profile(address)))
        reads = total(rows, "GET")
        puts = total(rows, "PUT")  # every attempt, counted before its body is read
        if reads == 0:
            fail("coverage: %s made no read at the recorder" % label)
        if forwarded and puts:
            fail("%s attempted %d upload(s) with %s forwarded" % (label, puts, " and ".join(forwarded)))
        if not forwarded and not read_profile_off and total(rows, "PUT-STORED", "200", "ac") == 0:
            fail("%s made no successful upload in its uploading control" % label)
        if read_profile_off and puts:
            fail("%s attempted %d upload(s) from the read profile as rendered" % (label, puts))
        if not seed:
            if total(rows, "GET", "200", "ac") == 0 or not bep["hits"]:
                fail("coverage: %s had no cached hit" % label)
            if not bep["local"] or total(rows, "GET", "404", "ac") == 0:
                fail("coverage: %s had no fresh local miss" % label)

        entries.append({
            "seq": inv["seq"], "ordinal": inv["ordinal"], "kind": inv["kind"], "command": inv["command"],
            "via": inv["via"],
            "selection_options": [profile(a.split("=", 1)[1]) if a.startswith("--remote_cache=") else a
                                  for a in selected],
            "no_upload_last": forwarded and last == end - 1,
            "cache": profile(bep["remote_cache"]), "upload": bep["upload"],
            "remote_cache_hits": bep["hits"], "local_runs": bep["local"],
            "requests": [{k: r[k] for k in ("scheme", "prefix", "kind", "method", "status", "count")}
                         for r in rows],
        })

    # A tagged request belongs to an invocation checked above. One whose tag no recorded
    # invocation carries (the shim's record of it is missing) cannot be checked, so it fails
    # the pass whatever it asked for.
    judged = {"%s.%s" % (pid, inv["ordinal"]) for inv in builds if inv["ordinal"] is not None}
    for tag in sorted({r["invocation"] for r in unjudged(counts, judged)}):
        orphan = requests_for(counts, tag)
        fail("coverage: %d cache request(s), %d of them upload attempt(s), tagged %s, an invocation the shim"
             " did not record" % (total(orphan), total(orphan, "PUT"), tag))

    reports = [l for l in log_lines if REPORT in l]
    if forwarded:
        # BazelCommand reports each invocation that can build that ProtoLake starts, the gazelle
        # phase's two passes included; a nested Bazel is not ProtoLake's and logs no report.
        if len(reports) != len(own):
            fail("%d no-upload report(s) for %d invocations ProtoLake started that can build"
                 % (len(reports), len(own)))
        for line in reports:
            named = line.split(REPORT, 1)[1].split(": ", 1)[-1].split(" to Bazel's actions", 1)[0]
            if named != forwarded_phrase(forwarded):
                fail("a no-upload report names '%s', expected '%s'" % (named, forwarded_phrase(forwarded)))
    elif reports:
        fail("%d no-upload report(s) with no token forwarded" % len(reports))

    lines = [l for l in log_lines if LINE in l or l.startswith("INFO PROTOLAKE_BAZEL_CONFIG")]
    line = expected_line(selection, bool(forwarded))
    if line is None and lines:
        fail("%d selection line(s) for a selection that passes no project cache" % len(lines))
    if line is not None and lines != [line, line]:
        fail("selection lines %d, expected two copies of '%s'" % (len(lines), line))
    if selection == "cohub-cache-write@" + BUCKET and forwarded and not any(DOWNGRADE in l for l in log_lines):
        fail("no warning that the write selection passed the read configuration")
    if selection == "cohub-cache-write" and not any(OMISSION in l for l in log_lines):
        fail("no RF8 warning for the write name with no bucket")

    return {
        "id": pid, "role": spec["role"], "requested_selection": None if selection == "none" else selection,
        "forwarded": forwarded, "rc_variant": variant, "exit_code": exit_code,
        "selection_lines": len(lines), "no_upload_reports": len(reports),
        "nested_invocations": sum(1 for i in builds if i["via"] == "path"), "invocations": entries,
        "failures": failures,
    }, failures


# --- Docker -------------------------------------------------------------------------------

class Run:
    def __init__(self, args):
        self.args = args
        self.docker = args.docker
        self.image = args.image
        self.out = pathlib.Path(args.out).resolve()
        self.run_id = secrets.token_hex(4)
        # The token values: random per run, handed to Docker by name only, never written down.
        self.markers = {name: "rf6-marker-%s-%s" % (name.lower(), secrets.token_hex(16)) for name in NAMES}
        self.network = "rf6-net-" + self.run_id
        self.lake_volume = "rf6-lake-" + self.run_id
        self.repo_volume = args.repo_cache_volume or "rf6-repo-" + self.run_id
        self.recorder = "rf6-%s-recorder" % self.run_id
        self.tls = self.out / "work" / "tls"
        self.created = []  # (kind, exact name), removed at the end

    def docker_env(self, forwarded=()):
        env = {k: v for k, v in os.environ.items() if k not in NAMES and k != "PROTOLAKE_BAZEL_CONFIG"}
        for name in forwarded:
            env[name] = self.markers[name]
        return env

    def call(self, args, check=True, capture=True, **kwargs):
        done = subprocess.run([self.docker] + args, env=kwargs.pop("env", self.docker_env()),
                              stdout=subprocess.PIPE if capture else kwargs.pop("stdout", None),
                              stderr=subprocess.STDOUT if capture else kwargs.pop("stderr", None),
                              stdin=subprocess.DEVNULL, **kwargs)
        if check and done.returncode != 0:
            raise SetupError("docker %s failed: %s" % (args[0], (done.stdout or b"").decode(errors="replace")[-400:]))
        return done

    def inspect_image(self):
        if not IMAGE_REF.match(self.image):
            raise SetupError("--image must be <repository>@sha256:<digest> or sha256:<image id>")
        found = self.call(["image", "inspect", self.image], check=False)
        if found.returncode != 0:
            self.call(["pull", self.image])
            found = self.call(["image", "inspect", self.image])
        data = json.loads(found.stdout.decode())[0]
        if "@" in self.image:
            digest = self.image.split("@", 1)[1]
            if not any(d.endswith("@" + digest) for d in data.get("RepoDigests") or []):
                raise SetupError("the local image does not carry the digest %s" % digest)
        elif data.get("Id") != self.image:
            raise SetupError("the image id is %s, not %s" % (data.get("Id"), self.image))
        platform = "/".join(p for p in (data.get("Os"), data.get("Architecture"), data.get("Variant")) if p)
        return {"reference": self.image, "id": data.get("Id"), "repo_digests": data.get("RepoDigests") or [],
                "platform": platform}

    def make_tls(self):
        self.tls.mkdir(parents=True, exist_ok=True)
        config = self.tls / "openssl.cnf"
        config.write_text("[req]\ndistinguished_name = dn\nprompt = no\nx509_extensions = v3\n"
                          "[dn]\nCN = storage.googleapis.com\n"
                          "[v3]\nsubjectAltName = DNS:storage.googleapis.com\n"
                          "basicConstraints = critical,CA:TRUE\n"
                          "keyUsage = critical,digitalSignature,keyEncipherment,keyCertSign\n"
                          "extendedKeyUsage = serverAuth\n")
        done = subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-sha256", "-days", "2",
                               "-config", str(config), "-keyout", str(self.tls / "key.pem"),
                               "-out", str(self.tls / "cert.pem")],
                              stdout=subprocess.PIPE, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL)
        if done.returncode != 0:
            raise SetupError("openssl could not make the recorder's certificate: "
                             + done.stdout.decode(errors="replace")[-400:])
        for name in ("cert.pem", "key.pem"):
            os.chmod(self.tls / name, 0o644)

    def mounts(self, pass_dir=None):
        mounts = ["-v", "%s:/proto-lake" % self.lake_volume, "-v", "%s:/rf6:ro" % HERE,
                  "-v", "%s:/rf6-tls:ro" % self.tls]
        if pass_dir is not None:
            mounts += ["-v", "%s:/rf6-out" % pass_dir,
                       "-v", "%s:/home/protolake/rf6-repo-cache" % self.repo_volume]
        if self.args.gazelle_source:
            source = pathlib.Path(self.args.gazelle_source).resolve()
            mounts += ["-v", "%s:/rf6-gazelle:ro" % source, "-e", "PROTOLAKE_GAZELLE_SOURCE_PATH=/rf6-gazelle"]
        return mounts

    def setup(self):
        self.call(["network", "create", self.network])
        self.created.append(("network", self.network))
        self.call(["volume", "create", self.lake_volume])
        self.created.append(("volume", self.lake_volume))
        if not self.args.repo_cache_volume:
            self.call(["volume", "create", self.repo_volume])
            self.created.append(("volume", self.repo_volume))
        log = self.out / "work" / "fixture.log"
        with open(log, "wb") as f:
            done = self.call(["run", "--rm", "--name", "rf6-%s-fixture" % self.run_id, "-u", "0",
                              "--entrypoint", "python3"] + self.mounts() + [self.image, "-I", "/rf6/container.py",
                                                                            "fixture"],
                             check=False, capture=False, stdout=f, stderr=subprocess.STDOUT)
        if done.returncode != 0 or b"RF6-FIXTURE-OK" not in log.read_bytes():
            raise SetupError("the fixture lake could not be built (work/fixture.log)")

    def start_recorder(self):
        self.call(["run", "-d", "--name", self.recorder, "--network", self.network,
                   "--network-alias", "storage.googleapis.com", "--network-alias", "rf6-recorder",
                   "-u", "0", "--entrypoint", "python3", "-v", "%s:/rf6:ro" % HERE, "-v", "%s:/rf6-tls:ro" % self.tls,
                   self.image, "-I", "/rf6/recorder.py", "/rf6-tls"])
        self.created.append(("container", self.recorder))
        for _ in range(60):
            if self.call(["exec", self.recorder, "curl", "-fsS", "http://127.0.0.1:8080/__rf6/counts"],
                         check=False).returncode == 0:
                return
            time.sleep(1)
        raise SetupError("the recorder did not answer within a minute")

    def counts(self, pass_id):
        done = self.call(["exec", self.recorder, "curl", "-fsS",
                          "http://127.0.0.1:8080/__rf6/counts?pass=" + pass_id])
        return json.loads(done.stdout.decode())["counts"]

    def run_pass(self, spec):
        pass_dir = self.out / "passes" / spec["id"]
        pass_dir.mkdir(parents=True)
        os.chmod(pass_dir, 0o777)
        name = "rf6-%s-%s" % (self.run_id, spec["id"])
        forwarded = STATES[spec["state"]]
        args = ["run", "--rm", "--name", name, "--network", spec["network"], "-u", "0", "--entrypoint", "python3"]
        args += self.mounts(pass_dir)
        args += ["-e", "RF6_RUN=" + self.run_id, "-e", "RF6_PASS=" + spec["id"], "-e", "RF6_MODE=" + spec["mode"],
                 "-e", "RF6_VARIANT=" + spec["variant"]]
        # Keep the level and message boundaries explicit so a partial selection line cannot pass.
        args += ["-e", "QUARKUS_LOG_CONSOLE_FORMAT=%p %s%e%n"]
        if spec["selection"] != "none":
            args += ["-e", "PROTOLAKE_BAZEL_CONFIG=" + spec["selection"]]
        for variable in forwarded:
            args += ["-e", variable]  # the value comes from Docker's environment, off its command line
        args += [self.image, "-I", "/rf6/container.py", "pass"]
        log = pass_dir / "protolake.log"
        with open(log, "wb") as f:
            try:
                done = self.call(args, check=False, capture=False, stdout=f, stderr=subprocess.STDOUT,
                                 env=self.docker_env(forwarded), timeout=self.args.pass_timeout)
                exit_code = done.returncode
            except subprocess.TimeoutExpired:
                self.call(["rm", "-f", name], check=False)
                exit_code = 124
        return pass_dir, exit_code, log.read_text(errors="replace").splitlines()

    def cleanup(self):
        for kind, name in reversed(self.created):
            if kind == "container":
                log = self.call(["logs", self.recorder], check=False)
                (self.out / "work" / "recorder.log").write_bytes(log.stdout or b"")
                self.call(["rm", "-f", name], check=False)
            elif kind == "network":
                self.call(["network", "rm", name], check=False)
            elif kind == "volume":
                self.call(["volume", "rm", name], check=False)
        key = self.tls / "key.pem"
        if key.exists():
            key.unlink()

    def search_markers(self):
        values = [v.encode() for v in self.markers.values()]
        matches = []
        searched = 0
        for path in sorted(self.out.rglob("*")):
            if not path.is_file():
                continue
            searched += 1
            data = path.read_bytes()
            for name, value in zip(self.markers, values):
                if value in data:
                    matches.append("%s holds %s's value" % (path.relative_to(self.out), name))
        return searched, matches


def plan(selections, states):
    specs = [{"id": "p00", "role": "warmup", "selection": "none", "state": "neither", "variant": "ordinary",
              "mode": "warmup", "network": "bridge"},
             {"id": "p01", "role": "seed", "selection": "none", "state": "neither", "variant": "control",
              "mode": "normal", "network": None}]
    for selection in selections:
        for state in states:
            specs.append({"id": "p%02d" % len(specs), "role": "crossing", "selection": selection, "state": state,
                          "variant": "control", "mode": "normal", "network": None})
    if "neither" in states:
        for selection in READ_VARIANT_SELECTIONS:
            if selection in selections:
                specs.append({"id": "p%02d" % len(specs), "role": "read-profile", "selection": selection,
                              "state": "neither", "variant": "ordinary", "mode": "normal", "network": None})
    return specs


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--image", required=True, help="<repository>@sha256:<digest>, or sha256:<image id>")
    parser.add_argument("--out", required=True, help="an empty or new folder for the record and the captures")
    parser.add_argument("--gazelle-source", help="a protolake-gazelle checkout, instead of its GitHub tag")
    parser.add_argument("--selections", help="comma-separated subset of: " + ",".join(SELECTIONS))
    parser.add_argument("--states", help="comma-separated subset of: " + ",".join(STATES))
    parser.add_argument("--repo-cache-volume", help="an existing Docker volume to keep Bazel's repository cache in")
    parser.add_argument("--pass-timeout", type=int, default=3600, help="seconds per pass (default 3600)")
    parser.add_argument("--docker", default="docker")
    args = parser.parse_args()

    selections = args.selections.split(",") if args.selections else list(SELECTIONS)
    states = args.states.split(",") if args.states else list(STATES)
    unknown = [s for s in selections if s not in SELECTIONS] + [s for s in states if s not in STATES]
    if unknown:
        print("rf6: unknown selection or state: %s" % ", ".join(unknown), file=sys.stderr)
        return 2
    complete = set(selections) == set(SELECTIONS) and set(states) == set(STATES)

    out = pathlib.Path(args.out).resolve()
    if out.exists() and any(out.iterdir()):
        print("rf6: --out must be empty or new: %s" % out, file=sys.stderr)
        return 2
    (out / "work").mkdir(parents=True, exist_ok=True)
    (out / "passes").mkdir(exist_ok=True)

    run = Run(args)
    record = {"case": "E11 case 5 (RF6)", "run": run.run_id, "complete": complete,
              "selections": selections, "states": states, "passes": [], "failures": []}
    exit_code = 0
    read = []  # every row a pass's read of the recorder returned
    try:
        record["image"] = run.inspect_image()
        run.make_tls()
        run.setup()
        for spec in plan(selections, states):
            if spec["role"] == "seed":
                run.start_recorder()
            if spec["network"] is None:
                spec["network"] = run.network
            print("rf6: %s %s %s %s" % (spec["id"], spec["role"], spec["selection"], spec["state"]), flush=True)
            pass_dir, code, log_lines = run.run_pass(spec)
            if spec["role"] == "warmup":
                if code != 0:
                    raise SetupError("the warm-up pass failed (passes/p00/protolake.log)")
                record["passes"].append({"id": spec["id"], "role": "warmup", "exit_code": code})
                continue
            counts = run.counts(spec["id"])
            read.extend(counts)
            (pass_dir / "recorder-counts.json").write_text(json.dumps(counts, indent=1, sort_keys=True))
            unattributed = [r for r in counts if r["invocation"] == "-"]
            entry, failures = check_pass(spec, pass_dir, code, counts, log_lines)
            entry["unattributed_requests_so_far"] = total(unattributed)
            record["passes"].append(entry)
            record["failures"].extend(failures)
            if spec["role"] == "seed" and failures:
                raise SetupError("the seed pass failed, so no later pass can show a cached hit")
            print("rf6:   %s" % ("ok" if not failures else "%d failure(s)" % len(failures)), flush=True)
        unattributed_total = max([p.get("unattributed_requests_so_far", 0) for p in record["passes"]] or [0])
        if unattributed_total:
            record["failures"].append("coverage: %d cache request(s) carried no invocation header (or failed TLS)"
                                      % unattributed_total)
        # Each pass was checked on the rows the recorder returned for its id. A tagged row the
        # recorder holds at the end that no pass's read returned was seen by no check above.
        final = run.counts("")
        (out / "work" / "recorder-counts-final.json").write_text(json.dumps(final, indent=1, sort_keys=True))
        stray = unread(final, read)
        if stray:
            record["failures"].append("coverage: the recorder ends with %d row(s) of requests that no pass's read"
                                      " returned, tagged %s (work/recorder-counts-final.json)"
                                      % (len(stray), ", ".join(sorted({r["invocation"] for r in stray}))))
    except SetupError as error:
        record["setup_error"] = str(error)
        exit_code = 2
    finally:
        run.cleanup()
        searched, matches = run.search_markers()
        record["marker_search"] = {"files": searched, "matches": matches}
        record["failures"].extend("marker: " + m for m in matches)
        text = json.dumps(record, indent=1, sort_keys=True)
        if any(v in text for v in run.markers.values()):
            text = json.dumps({"case": record["case"], "run": run.run_id, "failures": ["the record held a marker"]})
            exit_code = exit_code or 1
        (out / "record.json").write_text(text + "\n")

    for failure in record["failures"]:
        print("rf6: FAIL " + failure, flush=True)
    if exit_code:
        print("rf6: setup error: " + record.get("setup_error", ""), flush=True)
        return exit_code
    if record["failures"]:
        return 1
    return 0 if complete else 3


if __name__ == "__main__":
    sys.exit(main())
