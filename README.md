# Proto Lake

Proto Lake is a centralized protocol buffer management system. It takes
a git repository of `.proto` files organized into **bundles** and produces
language-specific packages (JAR, Python wheel, npm tarball) that
services consume via standard package managers — solving the
share-protos-across-services problem without each service running its
own codegen.

For deeper architecture and design rationale see the
[cohub-knowledge protolake docs](https://github.com/cohub-space/cohub-knowledge/blob/main/docs/knowledge/protolake/protolake.md).

## Quick start

Start with Docker and Git installed. The image needs write access to
the mounted lake folder and access to the dependency registries.

```bash
# 1. Initialize the lake using Docker.
mkdir my-lake && cd my-lake
docker run --rm -v "$(pwd):/proto-lake/my-lake" \
  -e PROTO_LAKE_BASE_PATH=/proto-lake \
  ghcr.io/cohub-space/protolake:latest \
  init --name my-lake \
       --java-group-id com.example.proto \
       --python-package-prefix example_proto \
       --js-package-scope @example

# 2. Create a bundle with the wrapper that init wrote here.
./protolakew create-bundle --name my_service \
  --java-artifact-id my-service-proto \
  --python-package-name example_my_service_proto \
  --js-package-name @example/my-service-proto

# 3. Add your protos alongside my_service/example.proto, then build.
./protolakew build

# 4. Make the host Maven store available to the wrapper, then publish locally.
mkdir -p "$HOME/.m2"
NPM_PUBLISH_MODE=file ./protolakew publish
```

Step 4 publishes the artifacts to these local stores.

- Java: `~/.m2/repository/com/example/proto/my-service-proto/<version>/`
- Python: `~/.cache/pip/simple/example-my-service-proto/`
- JavaScript/TypeScript: `~/.proto-lake/npm-packages/`

## Daily commands

The `protolakew` wrapper script (generated into your lake by
`init`) is the main entry point — it runs the protolake docker image
with the right mounts and env. Common commands:

| Command | What it does |
|---|---|
| `protolakew build` | Run gazelle → buf validation → bazel build → API specs. No publish. |
| `protolakew build --install-local` | Build + publish to local registries. |
| `protolakew publish [--bundle PATH]` | Build + publish for one bundle (path-form, e.g. `cohub/vdp`) or the whole lake. Used by tag-driven CI. |
| `protolakew validate` | Run buf lint / breaking checks without a build. CI gate. |
| `protolakew pin` | Pin the lake's buf deps in `buf.lock`, resolved from their registry (buf.build for the defaults), and its Maven artifacts in `maven_install.json`, resolved from Maven Central. Commit the changes listed by `pin`. |
| `protolakew create-bundle --name X` | Scaffold a new bundle under the lake. |
| `protolakew dep show <bundle>` | Print the dependency snippet (Maven/Gradle/npm) for consumers. |

Add `--pull always` for CI to ensure the latest image; `--js-target
<path>` (repeatable) to npm-workspace-install into a frontend project.

Run `init` with an empty lake folder, or bring your proto sources and
`buf.yaml`. Init keeps that configuration and writes the first lock. Before
writing, it refuses the folder if an entry it would write already exists,
including `.git` and `protolake_init_input.proto` in each module root where
init places a temporary proto. It lists these conflicts even if the file is yours.
Move the named entries aside and create again, or copy your sources and
`buf.yaml`, if present, into an empty lake folder and create there.
Init stages the entire lake folder for its first commit. Move anything you
want to keep out of that commit outside the folder before running init.

Run one creation at a time per lake folder. If `lake.yaml` appears after init
checks the folder, another creation may be running. Wait for it to finish.
If it succeeded, use that lake. If it failed, follow its account for any
remaining entries, then retry creation.

An interrupted init can leave the temporary proto and other listed entries.
After a failed init, correct the reported cause. If the account names entries
to move aside, move those before retrying in place. An API `DeleteLake` that
kept the files can also leave conflicts. After deletion, move the named entries
aside on disk before calling `CreateLake` again. To remove the whole folder
through the API, set `delete_filesystem=true` while the lake is still registered.

**The locks.** Before pinning, make sure each buf module includes a `.proto` file.
In a new lake, quick start step 2 creates one.
Run `./protolakew pin` from the lake root to refresh
`buf.lock` and `maven_install.json`. Commit the changes it lists. `buf.lock` pins the commit
each `buf.yaml` dep resolves to. `init` writes the first lock. Validation
(on `build`, `publish` and `validate`) uses it as written. If the root
`buf.yaml` declares dependencies and the lake has no `buf.lock`, validation
asks you to run `./protolakew pin` and commit the lock changes. With a regular
lock file, buf checks that it pins every declared dependency, even an unused
one. This check requires buf 1.70 or later. See `BUF_VERSION` in the
[Dockerfile](Dockerfile) for the image's version.
Running protolake outside the image with an older buf lacks this check.
Buf decides how to handle a non-regular `buf.lock`.
Validation stops on a failed buf command and reports its diagnostic. If a
working-tree `Failure:` line names `buf.lock`, the wrapper's pin command
follows the diagnostic.

A lock failure during the breaking check can come from the baseline commit.
The error identifies that commit. Its lock must pin every dependency declared
there. When the baseline is `HEAD~1`, make a new commit after committing
the corrected lock so the corrected commit becomes the baseline. When the
baseline is the merge base with `origin/main`, the change that corrects the
lock still fails this check against the old merge base until it lands on
`main` at `origin`. Run `git fetch origin`, then `git rebase origin/main`.

If `maven_install.json` resolves to a regular file without leaving the lake or
following an absolute link, `MODULE.bazel` names it as rules_jvm_external's lock,
and builds check each download from the lake's `@maven` repository against
its recorded SHA-256.
Without that lock, those artifacts resolve without hashes and each build
logs a warning. An empty lock, which an interrupted `pin` can leave, pins
nothing yet, and each build logs a warning that names `./protolakew pin`.
When the lake's Maven inputs change (a `lake.yaml` version, or a protolake
image that moves them), the build fails and names `./protolakew pin`. Run
it again and commit the changes it lists.

## Publishing to a remote registry

ProtoLake supports two publishing modes — pick one:

**Tag-driven via release-please (recommended).** Lake-init seeds a
`release-please-config.json`, `.release-please-manifest.json`, and two
`.github/workflows/` files. Configure repository variables
(`GCP_PROJECT_ID`, `GCP_REGION`, `WIF_PROVIDER`,
`CI_SERVICE_ACCOUNT`) and push to `main`. release-please opens a
release PR; merging it tags `<package-name>-v<version>` per bundle,
which fires `publish.yml` and runs `protolakew publish --bundle <path>`.
Bundle versions are bumped automatically based on
`feat:` / `fix:` commit messages. See the cross-cutting design doc:
[`internal-lib-versioning/index.md`](https://github.com/cohub-space/cohub-knowledge/blob/main/docs/designs/cross-cutting/internal-lib-versioning/index.md).

**Manual flag-based.** For ad-hoc publishes:

```bash
./protolakew publish \
  --maven-repo https://us-central1-maven.pkg.dev/PROJECT/maven-internal \
  --pypi-repo  https://us-central1-python.pkg.dev/PROJECT/python-internal/ \
  --npm-registry-url https://us-central1-npm.pkg.dev/PROJECT/npm-internal/ \
  --registry-token "$(gcloud auth print-access-token)"
```

The bearer token maps internally to `MAVEN_USER=oauth2accesstoken` +
`MAVEN_PASSWORD=<token>` for `maven_publish` (Google AR convention).

## Configuration

Two files live in every lake. See the [knowledge doc's "Configuration
overview"](https://github.com/cohub-space/cohub-knowledge/blob/main/docs/knowledge/protolake/protolake.md#configuration-overview)
for the full schema and worked examples.

- **`lake.yaml`** at the lake root — language defaults (Java group_id,
  Python package_prefix, JS scope), Bazel module versions, remote-cache
  config.
- **`bundle.yaml`** in each bundle directory — bundle name, version, and
  per-language overrides. The `version` field is the source of truth;
  `protolake-gazelle` reads it at BUILD-generation time and bakes it
  into publish coordinates.

## Local dev (working on protolake itself)

```bash
# Build a local image; tag matches what e2e expects.
./mvnw package -DskipTests
docker build -t protolake-proto-lake:latest .

# Use that image when running protolakew.
PROTOLAKE_IMAGE=protolake-proto-lake:latest ./protolakew build
```

To work on `protolake-gazelle` simultaneously, point at a local
checkout:

```bash
PROTOLAKE_GAZELLE_SOURCE_PATH=/path/to/protolake-gazelle ./protolakew build
```

The image's default gazelle ref is `v0.4.0`; override via
`PROTOLAKE_GAZELLE_GIT_TAG` or `PROTOLAKE_GAZELLE_GIT_COMMIT`.

For the full dev iteration loops (templates, gazelle, both), tests, and
release process, see
[`dev-workflow.md`](https://github.com/cohub-space/cohub-knowledge/blob/main/docs/knowledge/protolake/dev-workflow.md).

## Tests

```bash
./mvnw test                       # Java unit + IT
./mvnw verify                     # + integration tests
cd e2e && bash test_protolake.sh  # full end-to-end (~20 min cold)
```

The e2e harness expects `../../protolake-gazelle/` as a sibling
checkout, or override with `PROTOLAKE_GAZELLE_SOURCE_PATH`.

## Architecture (briefly)

Proto Lake consists of several services packaged in a single Docker image:

- **Lake / Bundle services** — gRPC + CLI surface for managing lakes
  and bundles
- **Build Orchestrator** — runs the pipeline (gazelle → buf →
  bazel build → API specs → publish); the API spec step checks each
  bundle's exposure annotations and writes its OpenAPI and AsyncAPI
  documents, which ship inside the bundle's jar (`META-INF/api-specs/`),
  wheel (`.dist-info/api-specs/`) and npm package (`api-specs/`)
- **Workspace Initializer** — generates `MODULE.bazel`, `BUILD.bazel`,
  `tools/`, `protolakew`, and the release-please scaffolding. `MODULE.bazel`
  declares the image's `cohub_api` module, so a lake's protos import
  `cohub/api/v1/exposure.proto` the way they import googleapis; validation
  hands buf the same file, and leaves the lake's `buf.yaml` alone. Until
  cohub_api's companion packages are published, the build refuses a bundle
  whose imports reach that file and that builds language packages; it counts
  each reached directory as one Bazel target, as `gazelle:proto default`
  builds it, so a subtree under `# gazelle:proto file` may be refused more
  broadly than it compiles
- **Storage** — SQLite at `~/.proto-lake/protolake.db` for lake/bundle
  metadata and build history

Full architecture in the cohub-knowledge
[protolake.md](https://github.com/cohub-space/cohub-knowledge/blob/main/docs/knowledge/protolake/protolake.md)
and [build-pipeline.md](https://github.com/cohub-space/cohub-knowledge/blob/main/docs/designs/protolake/build-pipeline.md).

## API surface

The same binary runs as either a CLI (this README) or a gRPC server
(`docker run … serve`, port 9090) for programmatic integration. The
gRPC API is documented in
[`api-design.md`](https://github.com/cohub-space/cohub-knowledge/blob/main/docs/designs/protolake/api-design.md).
Prefer the CLI for daily use.

## Related projects

- [protolake-gazelle](https://github.com/cohub-space/protolake-gazelle) — Gazelle extension that emits BUILD files for proto bundles
- [protolake-ui](../protolake-ui/) — Optional desktop app for managing lakes via the gRPC API
