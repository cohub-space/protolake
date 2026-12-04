# protolake board e2e

Hand-placed per the
[CoHub board e2e standard](https://github.com/cohub-space/cohub-knowledge/blob/main/docs/designs/cross-cutting/e2e-tests.md).
protolake is **not yet a VDP-emitted board** — the structure mirrors what
the engine would emit if it were authored as a Board proto.

## Run

```bash
./test/run.py smoke    # Karate @smoke — service starts + gRPC reflection works (<1 min)
./test/run.py e2e      # the legacy pipeline suites, on this host (~20 min cold build each)
./test/run.py all      # both
```

The legacy suites drive the stack themselves with `docker compose`, `jq`,
`grpcurl`, `curl`, `python3` and `unzip`, so they run on the host, not in the Karate
runner image; `run.py` checks those tools first (macOS:
`brew install jq grpcurl`). They also need a protolake-gazelle checkout:
the sibling `../protolake-gazelle`, or `PROTOLAKE_GAZELLE_SOURCE_PATH`. A
suite passes only when its script exits 0.

First run builds `cohub-karate-runner:2.1.3` locally; subsequent runs
use the cached image. The protolake stack is brought up + torn down by `run.py`.

(On Windows or when `chmod +x` doesn't apply, invoke as
`python test/run.py smoke`.)

## Layout

```
test/
├── README.md              this file
├── run.py                 entry point (Python, cross-platform)
├── docker-compose.yml     protolake stack (proto-lake-service)
├── karate-config.js       per-env URLs + ports
├── smoke.feature          @smoke probes (HTTP /q/health + gRPC reflection)
├── e2e/                   native Karate @e2e features (none yet)
├── legacy/                full-pipeline bash suites, run on the host by `run.py e2e`
│   ├── test_protolake.sh         gRPC API path through full build pipeline
│   ├── test_cli.sh               CLI path through protolakew wrapper, API specs included
│   ├── test_remote_publish.sh    remote publish flow with mock server
│   └── test_foreign_owner.sh     protolake's git in a lake another user owns
├── fixtures/
│   └── test-protos/       proto fixtures (company_a + company_b, api_demo for the API specs)
├── rf6/                   E11 case 5: what a token-forwarding build sends to a cache recorder
│   ├── run_case5.py              host driver: the crossing, the checks, record.json
│   ├── container.py              fixture lake and one publish, inside the image under test
│   ├── recorder.py               the cache recorder (counts only), inside the same image
│   ├── bazel-shim.sh             records each Bazel invocation, ProtoLake's and nested ones, salts and tags it
│   ├── selftest.py               the recorder's counts, the driver's checks and the shim's records, offline (Rf6HarnessTest)
│   └── lake/rf6/                 the salted aspect copied into the fixture lake
└── runner/
    └── Dockerfile         karate-runner image build context
```

## Cache recorder case (RF6)

`test/rf6/run_case5.py --image <repo>@sha256:<digest> --out <empty dir>` runs the
image under test, by digest (a local build's `sha256:<image id>` works too), against a
local cache recorder: each `PROTOLAKE_BAZEL_CONFIG` selection under each registry-token
state, one `protolake publish` of a fixture lake per pair. It checks that a build which
forwards a token ends every Bazel invocation that can build with
`--remote_upload_local_results=false` and attempts no upload, and that the uploading
controls do upload. Its shim is also first on ProtoLake's PATH as `bazel`, so a Bazel
that something ProtoLake runs starts by name is checked too. The output includes `record.json` with per-invocation cache evidence and per-file echo counts.
The driver's `--help` describes the captures and the limits of its marker search. It needs Docker
with network access (Bazel modules, toolchains, npm; protolake-gazelle from GitHub unless
`--gazelle-source <checkout>`), `openssl` and Python 3.8+. A full run is about 36 passes.
`--selections` and `--states` run part of it, and such a run exits 3.

## Legacy suites

The bash suites under `legacy/` are the only end-to-end coverage of the
build pipeline (gazelle → buf → bazel → bundle → publish). Each runs from
`test/`, where the stack's `docker-compose.yml` lives, and exits non-zero
on any failed check. They publish into scratch stores (`test-lake-stores/`,
or protolakew's `--local-root` under the suite's output directory), so the
publish checks see only that run's artifacts and your own `~/.m2`, pip
cache and protolake db stay untouched. A failed run keeps its output
directory (`test-*-output/`, gitignored) for the logs; the next run clears
it. They leave the `protolake-proto-lake:latest` image and each lake's
`protolake-disk-cache-<lake>` volume behind as the next run's build cache;
`PROTOLAKE_E2E_IMAGE` gives every suite, and the smoke stack, a branch-scoped
tag to build and run instead.
They also drop every publishing setting a developer's shell may carry
(`MAVEN_REPO`, `PYPI_REPO`, tokens, npm modes), so no run reaches a real
registry. Native Karate equivalents, for clearer per-area assertions, would
go under `e2e/`.

`test_foreign_owner.sh` is the short one: it runs init, create-bundle and
validate inside one container, as uid 1001 on a lake uid 4242 owns, which is
how a bind-mounted lake looks to git. It builds that ownership mismatch on the
container's own filesystem, so it fails the same way on every host when
protolake stops trusting the lake. `PROTOLAKE_TEST_IMAGE=<image>` runs it
against an existing image instead of building this tree's.

## Add a scenario

Smoke: append a `Scenario:` to `smoke.feature` (must run in <5 min total).

E2E: drop a new `*.feature` under `test/e2e/` and tag its scenarios `@smoke`
to run in the smoke tier; `run.py` passes `e2e/` to Karate once it holds a
feature.
Service URLs are accessible via `services.proto_lake.httpUrl` /
`services.proto_lake.grpcTarget` from `karate-config.js`.

For gRPC, `karate-config.js` exposes a `grpc` helper that wraps grpcurl
and parses JSON responses:

```gherkin
  Scenario: list services on protolake
    * def list = grpc.list(services.proto_lake.grpcTarget)
    * match list contains 'protolake.v1.LakeService'

  Scenario: create a lake via gRPC and assert on response
    * def resp = grpc.call(services.proto_lake.grpcTarget, 'protolake.v1.LakeService/CreateLake', { lake: { name: 'test-lake', display_name: 'Test' } })
    * match resp.name == 'lakes/test-lake'
```

`grpc.call` accepts `opts.headers` for custom metadata. Unary RPCs only.
