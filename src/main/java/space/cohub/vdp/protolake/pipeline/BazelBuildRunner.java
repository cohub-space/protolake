package space.cohub.vdp.protolake.pipeline;

import space.cohub.vdp.protolake.util.bazel.BazelCommand;
import space.cohub.vdp.protolake.publish.NetrcFile;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import protolake.v1.*;
import com.google.protobuf.Timestamp;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Executes Bazel build commands.
 *
 * Handles incremental builds and caching through Bazel's build system.
 *
 * IMPORTANT: Architecture Notes
 * - Bazel is always run from the lake root directory (where MODULE.bazel exists)
 * - Each lake has its own Bazel workspace with isolated cache (in bazel-* directories)
 * - All target paths passed to this class should be relative to the lake root
 * - Example: "." means build everything in the lake
 * - Example: "company_a/platform" means build only that subdirectory
 *
 * Path Coordinate Systems:
 * - Service layer uses base-relative paths (e.g., "z/y/lake/bundle")
 * - Build layer uses lake-relative paths (e.g., "bundle" or "company/bundle")
 * - BuildOrchestrator handles the conversion between these coordinate systems
 * - This class expects all paths to already be lake-relative
 */
@ApplicationScoped
public class BazelBuildRunner {
    private static final Logger LOG = Logger.getLogger(BazelBuildRunner.class);

    @Inject
    BazelCommand bazelCommand;

    @ConfigProperty(name = "protolake.build.bazel-options", defaultValue = "--jobs=4")
    String defaultBazelOptions;

    // The environment PROTOLAKE_BAZEL_CONFIG, the registry tokens and MAVEN_REPO are read from:
    // the process's own, which every Bazel process it starts inherits.
    Map<String, String> environment = System.getenv();

    /**
     * Cleans bazel cache for a lake.
     */
    public void clean(Path lakeRoot) throws IOException {
        LOG.infof("Cleaning bazel cache at: %s", lakeRoot);

        try {
            bazelCommand.run(lakeRoot, "clean", "--expunge");
            LOG.infof("Bazel cache cleaned");
        } catch (Exception e) {
            throw new IOException("Failed to clean bazel cache: " + e.getMessage(), e);
        }
    }

    /**
     * Queries bazel for information about targets.
     */
    public List<String> query(Path lakeRoot, String query) throws IOException {
        LOG.debugf("Running bazel query: %s", query);

        try {
            String output = bazelCommand.runWithOutput(lakeRoot, "query", query);
            List<String> results = new ArrayList<>();

            for (String line : output.split("\n")) {
                if (!line.trim().isEmpty()) {
                    results.add(line.trim());
                }
            }

            return results;
        } catch (Exception e) {
            throw new IOException("Bazel query failed: " + e.getMessage(), e);
        }
    }

    /**
     * Builds a target within a lake's Bazel workspace.
     *
     * @param lakeRoot The lake root directory (where MODULE.bazel exists)
     * @param target The target path relative to lake root (e.g., "." for entire lake, "company_a/platform" for subdirectory)
     * @param metadata The operation metadata to update
     * @return Updated metadata with build results
     */
    public BuildOperationMetadata buildTarget(Path lakeRoot, String target, BuildOperationMetadata metadata) throws IOException {
        // Initialize build phase status
        PhaseStatus.Builder buildStatus = PhaseStatus.newBuilder()
            .setStatus(PhaseStatus.Status.RUNNING)
            .setStartTime(Timestamp.newBuilder()
                .setSeconds(Instant.now().getEpochSecond())
                .build());

        List<String> logs = new ArrayList<>();

        try {
            // Convert path to Bazel target
            String bazelTarget = toBazelTarget(target);

            // PROTOBUF_JAVA_VERSION / GRPC_VERSION action_envs for the POM
            // generator genrule. Bundle versions are read from each bundle's
            // bundle.yaml at build time (action input of the bundle rules) —
            // no VERSION env var threads through here.
            Map<String, String> actionEnvs = extractVersionActionEnvs(metadata);

            LOG.infof("Building target: %s (bazel: %s)", target, bazelTarget);
            buildStatus.setSubPhase(String.format("Building %s", bazelTarget));

            // Create target entry in metadata
            Map<String, TargetBuildInfo> targetBuilds = new HashMap<>(metadata.getTargetBuildsMap());
            TargetBuildInfo targetInfo = TargetBuildInfo.newBuilder()
                .setTarget(bazelTarget)
                .setStatus(TargetBuildInfo.Status.BUILDING)
                .setStartTime(Timestamp.newBuilder()
                    .setSeconds(Instant.now().getEpochSecond())
                    .build())
                .build();
            targetBuilds.put(bazelTarget, targetInfo);

            metadata = metadata.toBuilder()
                .putAllTargetBuilds(targetBuilds)
                .build();

            try {
                String targetLog = runBazelBuild(lakeRoot, bazelTarget, actionEnvs);

                targetInfo = targetInfo.toBuilder()
                    .setStatus(TargetBuildInfo.Status.BUILT)
                    .setEndTime(Timestamp.newBuilder()
                        .setSeconds(Instant.now().getEpochSecond())
                        .build())
                    .addBuildLogs(targetLog)
                    .build();
                targetBuilds.put(bazelTarget, targetInfo);

                logs.add(String.format("Successfully built: %s", bazelTarget));

            } catch (IOException e) {
                targetInfo = targetInfo.toBuilder()
                    .setStatus(TargetBuildInfo.Status.FAILED)
                    .setEndTime(Timestamp.newBuilder()
                        .setSeconds(Instant.now().getEpochSecond())
                        .build())
                    .setErrorMessage(e.getMessage())
                    .build();
                targetBuilds.put(bazelTarget, targetInfo);
                throw e;
            }

            // Mark build phase as successful
            buildStatus
                .setStatus(PhaseStatus.Status.SUCCEEDED)
                .setEndTime(Timestamp.newBuilder()
                    .setSeconds(Instant.now().getEpochSecond())
                    .build())
                .addAllLogLines(logs);

            return metadata.toBuilder()
                .putAllTargetBuilds(targetBuilds)
                .setPhaseStatuses(metadata.getPhaseStatuses().toBuilder()
                    .setBuild(buildStatus.build())
                    .build())
                .build();

        } catch (Exception e) {
            // Mark build as failed
            buildStatus
                .setStatus(PhaseStatus.Status.FAILED)
                .setEndTime(Timestamp.newBuilder()
                    .setSeconds(Instant.now().getEpochSecond())
                    .build())
                .setErrorMessage("Build failed: " + e.getMessage())
                .addAllLogLines(logs);

            metadata.toBuilder()
                .setPhaseStatuses(metadata.getPhaseStatuses().toBuilder()
                    .setBuild(buildStatus.build())
                    .build())
                .build();

            throw new IOException("Build failed", e);
        }
    }

    /**
     * Publishes built artifacts by running per-bundle publish targets.
     *
     * Each bundle has publish targets emitted by gazelle: {@code maven_publish}
     * for Java and {@code py_binary} for npm/pypi/proto-loader. They are
     * executable rules invoked via {@code bazel run}, so exit codes propagate
     * cleanly and the {@code .bazelrc}'s {@code build --keep_going} doesn't
     * mask failures (we also pass {@code --nokeep_going} explicitly to be
     * defensive).
     *
     * <p>The publish scope mirrors the build scope. {@code lakeRelativeTarget}
     * is what came in from the caller (e.g., {@code cohub/secretsync} for a
     * single-bundle publish, {@code .} for the whole lake). Without this
     * scope, the publish phase used to query {@code //...} unconditionally
     * — so {@code --bundle cohub/secretsync} would build only secretsync but
     * then attempt to publish every bundle in the lake, immediately tripping
     * AR's {@code already_exists} on the first bundle whose version was
     * already in the registry.
     *
     * <p>Failure semantics: any non-zero exit from a publish target fails the
     * publish phase immediately. There is no continue-on-failure — that was
     * the source of <a href="../../../../tasks/G-7e3b-protolake-keep-going-masking.md">G-7e3b</a>.
     *
     * <p>Version note: {@code maven_publish.coordinates} are the one
     * intentional analysis-time version literal — gazelle bakes them from
     * bundle.yaml (release + {@code -local} twin). rules_jvm_external 6.10
     * expands coordinates only via {@code ctx.expand_make_variables} at
     * analysis time, so a make-variable placeholder would hard-fail plain
     * {@code bazel build //...} unless a default define were always wired in.
     * Everything else (JAR manifest, POM, wheel, npm tarball) reads the
     * version from bundle.yaml at build time.
     *
     * @param lakeRoot           The lake root directory (where MODULE.bazel exists)
     * @param lakeRelativeTarget The build target scope ({@code .} = lake-wide,
     *                           {@code cohub/secretsync} = single bundle)
     * @param metadata           The operation metadata to update
     * @param installLocalConfig Local-install config (e.g., js-target paths)
     * @return Updated metadata with publish results
     */
    public BuildOperationMetadata publishLocal(Path lakeRoot, String lakeRelativeTarget,
                                               BuildOperationMetadata metadata,
                                               InstallLocalConfig installLocalConfig) throws IOException {
        PhaseStatus.Builder publishStatus = PhaseStatus.newBuilder()
            .setStatus(PhaseStatus.Status.RUNNING)
            .setStartTime(Timestamp.newBuilder()
                .setSeconds(Instant.now().getEpochSecond())
                .build());

        List<String> logs = new ArrayList<>();

        try {
            String bazelScope = toBazelTarget(lakeRelativeTarget);
            List<String> publishTargets = queryPublishTargets(lakeRoot, bazelScope);
            LOG.infof("Found %d publish targets in scope %s", publishTargets.size(), bazelScope);

            // Build env passed to bazel (and through to the bazel run executable).
            Map<String, String> publishEnv = new HashMap<>();

            // protobuf/grpc versions for the POM generator.
            publishEnv.putAll(extractVersionActionEnvs(metadata));

            // maven_publish reads MAVEN_USER / MAVEN_PASSWORD. The registry-token
            // model used everywhere else maps to MAVEN_PASSWORD with a fixed
            // MAVEN_USER ("oauth2accesstoken" is the convention for GCP AR).
            String registryToken = environment.get("REGISTRY_TOKEN");
            if (registryToken != null && !registryToken.isEmpty()) {
                publishEnv.putIfAbsent("MAVEN_USER", "oauth2accesstoken");
                publishEnv.putIfAbsent("MAVEN_PASSWORD", registryToken);
                // The publisher's READ of maven-metadata.xml (publish_maven_metadata)
                // authenticates from ~/.netrc only and treats a 401/403 as "no
                // metadata" — on a private registry that would replace the version
                // list with the one version just published. Same token, netrc form,
                // before any target runs; failing to write it fails the phase (closed).
                java.util.Optional<String> host = NetrcFile.registryHost(environment.get("MAVEN_REPO"), registryToken);
                if (host.isPresent()) {
                    NetrcFile.ensureMachineEntry(Path.of(System.getProperty("user.home")),
                            host.get(), "oauth2accesstoken", registryToken);
                    logs.add("~/.netrc carries the registry credential for " + host.get()
                            + " (authenticated maven-metadata reads)");
                }
            }

            if (installLocalConfig.getJsTargetsCount() > 0) {
                publishEnv.put("NPM_PUBLISH_MODE", "workspace");
                publishEnv.put("JS_TARGETS", String.join(",", installLocalConfig.getJsTargetsList()));
            }

            if (publishTargets.isEmpty()) {
                publishStatus.setStatus(PhaseStatus.Status.SKIPPED)
                    .setEndTime(Timestamp.newBuilder()
                        .setSeconds(Instant.now().getEpochSecond())
                        .build())
                    .setSubPhase("No publish targets found");
                logs.add("No publish targets found, skipping");

                return metadata.toBuilder()
                    .setPhaseStatuses(metadata.getPhaseStatuses().toBuilder()
                        .setPublish(publishStatus.build())
                        .build())
                    .build();
            }

            for (int i = 0; i < publishTargets.size(); i++) {
                String target = publishTargets.get(i);
                publishStatus.setSubPhase(String.format("Publishing %s (%d/%d)", target, i + 1, publishTargets.size()));

                LOG.infof("Running publish target: %s", target);
                // bazel run, with --nokeep_going to override the lake's .bazelrc
                // (build --keep_going) for the implicit build phase of `run`. It
                // passes no PROTOLAKE_BAZEL_CONFIG selection, as before; BazelCommand
                // ends its options with the no-upload option while a registry token
                // reaches Bazel, publishEnv included.
                String output = publishEnv.isEmpty()
                    ? bazelCommand.runWithOutput(lakeRoot, "run", "--nokeep_going", target)
                    : bazelCommand.runWithOutput(lakeRoot, publishEnv, "run", "--nokeep_going", target);
                logs.add(String.format("Published: %s", target));
                LOG.infof("Successfully published: %s", target);
            }

            publishStatus
                .setStatus(PhaseStatus.Status.SUCCEEDED)
                .setEndTime(Timestamp.newBuilder()
                    .setSeconds(Instant.now().getEpochSecond())
                    .build())
                .addAllLogLines(logs);

            return metadata.toBuilder()
                .setPhaseStatuses(metadata.getPhaseStatuses().toBuilder()
                    .setPublish(publishStatus.build())
                    .build())
                .build();

        } catch (Exception e) {
            publishStatus
                .setStatus(PhaseStatus.Status.FAILED)
                .setEndTime(Timestamp.newBuilder()
                    .setSeconds(Instant.now().getEpochSecond())
                    .build())
                .setErrorMessage("Publishing failed: " + e.getMessage())
                .addAllLogLines(logs);

            BuildOperationMetadata failed = metadata.toBuilder()
                .setPhaseStatuses(metadata.getPhaseStatuses().toBuilder()
                    .setPublish(publishStatus.build())
                    .build())
                .build();

            // Re-raise so callers see the failure. Returning a metadata with
            // FAILED phase status was the previous behavior; combined with the
            // silent-continue catch above it produced "CI green, AR stale".
            throw new IOException("Publish phase failed: " + e.getMessage(), e);
        }
    }

    /**
     * Lists per-bundle publish targets that protolake should run within the
     * given scope.
     *
     * Matches both the Java path ({@code maven_publish}) and the Python/JS path
     * ({@code py_binary} named {@code publish_*}). Falls back to a name-only
     * match so any new publish-rule kind we add later automatically participates.
     *
     * @param lakeRoot The lake root directory
     * @param scope    Bazel target pattern to scope the query (e.g., {@code //...}
     *                 for lake-wide, {@code //cohub/secretsync/...} for a bundle)
     */
    private List<String> queryPublishTargets(Path lakeRoot, String scope) throws IOException {
        try {
            // Use union of two simple kind() queries — bazel's regex-form
            // (`kind("^(...)$", ...)`) silently returns empty when alternation is
            // present at the top level. Filter to per-bundle publish rules in
            // Java; the //tools:* utility py_binaries (gazelle_wrapper,
            // jar_bundler, publish_to_pypi, etc.) are excluded by prefix.
            String query = String.format(
                "kind(maven_publish, %s) union kind(py_binary, %s)", scope, scope);
            String output = bazelCommand.runWithOutput(lakeRoot, "query", query,
                "--output=label");
            List<String> targets = new ArrayList<>();
            for (String line : output.split("\n")) {
                String trimmed = line.trim();
                if (!trimmed.startsWith("//")) {
                    continue; // bazel progress / status lines
                }
                if (trimmed.startsWith("//tools:")) {
                    continue; // utility py_binaries shipped in BUILD.tools
                }
                if (trimmed.contains(":publish_")) {
                    targets.add(trimmed);
                }
            }
            return selectMavenTargetsForMode(targets);
        } catch (Exception e) {
            throw new IOException("Failed to query publish targets: " + e.getMessage(), e);
        }
    }

    /**
     * Picks one Maven publish target per bundle by publish mode. Gazelle emits a
     * pair per bundle: {@code publish_X_to_maven} at the release version and
     * {@code publish_X_to_maven_local} at {@code <version>-local}. A local
     * install must never land on the release coordinates — Maven caches a
     * release version forever, so locally-published bytes silently shadow the
     * eventual CI release on that machine.
     *
     * <p>Mode comes from {@code MAVEN_REPO}: an http(s) URL means a real
     * registry (release coordinates); anything else (default local path,
     * {@code file://}) means local install ({@code -local} coordinates).
     * Lakes generated before the {@code _local} twin existed fall back to the
     * plain target with a warning rather than publishing nothing.
     */
    private List<String> selectMavenTargetsForMode(List<String> targets) {
        return selectMavenTargetsForMode(targets, environment.get("MAVEN_REPO"));
    }

    static List<String> selectMavenTargetsForMode(List<String> targets, String mavenRepo) {
        boolean remoteRegistry = mavenRepo != null
            && (mavenRepo.startsWith("https://") || mavenRepo.startsWith("http://"));

        List<String> selected = new ArrayList<>();
        for (String target : targets) {
            boolean isMavenLocal = target.endsWith("_to_maven_local");
            boolean isMavenRelease = target.endsWith("_to_maven");
            if (!isMavenLocal && !isMavenRelease) {
                selected.add(target); // pypi / npm / proto-loader — untouched
                continue;
            }
            if (remoteRegistry) {
                if (isMavenRelease) {
                    selected.add(target);
                }
            } else {
                if (isMavenLocal) {
                    selected.add(target);
                } else if (!targets.contains(target + "_local")) {
                    LOG.warnf("Lake predates the -local publish twin for %s — local install "
                        + "will land on the RELEASE coordinates. Regenerate with a newer "
                        + "protolake-gazelle to get squat-proof local publishes.", target);
                    selected.add(target);
                }
            }
        }
        return selected;
    }

    /**
     * Builds an aspect's output group over explicit targets. Every target must
     * build ({@code --nokeep_going}), and the lake's shared options keep Bazel's
     * analysis cache from the main build.
     *
     * @return Bazel's combined output and exit code; never throws on a failed build
     */
    public BazelCommand.CommandResult buildAspect(Path lakeRoot, String aspect, String outputGroup,
                                                  List<String> labels, BuildOperationMetadata metadata)
            throws IOException {
        List<String> args = new ArrayList<>();
        args.add("build");
        args.addAll(sharedOptions(lakeRoot, extractVersionActionEnvs(metadata), true));
        args.add("--nokeep_going");
        args.add("--aspects=" + aspect);
        args.add("--output_groups=" + outputGroup);
        args.add("--");
        args.addAll(labels);
        return bazelCommand.runWithResult(lakeRoot, args.toArray(new String[0]));
    }

    /**
     * The lake's {@code bazel-bin} for the options builds run with, the root
     * of the paths an aspect's outputs land at.
     */
    public Path bazelBin(Path lakeRoot, BuildOperationMetadata metadata) throws IOException {
        List<String> args = new ArrayList<>();
        args.add("info");
        args.addAll(sharedOptions(lakeRoot, extractVersionActionEnvs(metadata), false));
        args.add("bazel-bin");
        String output = bazelCommand.runWithOutput(lakeRoot, args.toArray(new String[0]));
        return bazelBinFrom(output)
            .orElseThrow(() -> new IOException("bazel info bazel-bin printed no path:\n" + output));
    }

    /**
     * The bazel-bin path in {@code bazel info bazel-bin}'s output. stderr is
     * merged in and its warnings can quote paths, so it is the last line that
     * is a path ending in {@code /bin}.
     */
    static Optional<Path> bazelBinFrom(String output) {
        Path bazelBin = null;
        for (String line : output.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("/") && trimmed.endsWith("/bin")) {
                bazelBin = Path.of(trimmed);
            }
        }
        return Optional.ofNullable(bazelBin);
    }

    /**
     * Converts a lake-relative path to a Bazel target.
     */
    private String toBazelTarget(String targetPath) {
        if (".".equals(targetPath)) {
            return "//...";
        }
        return "//" + targetPath + "/...";
    }

    /**
     * Runs bazel build for a specific target and returns output logs.
     * Tolerates partial build success when --keep_going is used.
     */
    private String runBazelBuild(Path lakeRoot, String bazelTarget, Map<String, String> actionEnvs) throws IOException {
        List<String> args = buildBazelArgs("build", bazelTarget, lakeRoot, actionEnvs);

        BazelCommand.CommandResult result = bazelCommand.runWithResult(lakeRoot, args.toArray(new String[0]));

        if (result.isSuccess()) {
            LOG.infof("Successfully built target: %s", bazelTarget);
            return result.output;
        }

        // With --keep_going, Bazel returns non-zero even when most targets succeed.
        // Check if this is a partial success (some targets built).
        // Bazel uses different messages depending on the failure mode:
        // - "Build succeeded for" when some targets fail but others succeed
        // - "command succeeded, but there were errors parsing the target pattern" when
        //   all targets build but some packages couldn't be loaded (e.g. //... expansion)
        if (result.output.contains("Build succeeded for") ||
            result.output.contains("command succeeded")) {
            LOG.warnf("Partial build success for target %s (exit code %d). Some targets failed but build continued with --keep_going.",
                bazelTarget, result.exitCode);
            return result.output;
        }

        throw new IOException("Bazel build failed for target " + bazelTarget +
            " with exit code " + result.exitCode + "\n" + result.output);
    }

    /**
     * Extracts protobuf/gRPC versions from lake config and returns them as action_env entries.
     * These are forwarded to Bazel actions so publish genrules can embed correct POM versions.
     */
    private Map<String, String> extractVersionActionEnvs(BuildOperationMetadata metadata) {
        Map<String, String> envs = new HashMap<>();
        if (metadata.hasLake() && metadata.getLake().hasConfig()
                && metadata.getLake().getConfig().hasLanguageDefaults()
                && metadata.getLake().getConfig().getLanguageDefaults().hasJava()) {
            var javaDefaults = metadata.getLake().getConfig().getLanguageDefaults().getJava();
            String protobufJavaVersion = javaDefaults.getProtobufJavaVersion();
            String grpcVersion = javaDefaults.getGrpcJavaVersion();
            if (protobufJavaVersion != null && !protobufJavaVersion.isEmpty()) {
                envs.put("PROTOBUF_JAVA_VERSION", protobufJavaVersion);
            }
            if (grpcVersion != null && !grpcVersion.isEmpty()) {
                envs.put("GRPC_VERSION", grpcVersion);
            }
        }
        return envs;
    }

    /**
     * The options every build of a lake passes, before its target patterns: the
     * default options, what PROTOLAKE_BAZEL_CONFIG selects (the lake defines it, see
     * {@link BazelConfigSelection}) and the version action_envs. Builds that agree on
     * them share Bazel's analysis cache; {@code --action_env} is part of the
     * configuration, so a build without the main build's values would discard it.
     * An invocation that {@code builds} logs the selection line when it passes a
     * project-cache configuration, so the job log shows the effective configuration and whether the
     * selected bucket matched the rendered file or, for a selection naming no bucket, that the file
     * is used unchecked.
     */
    private List<String> sharedOptions(Path lakeRoot, Map<String, String> actionEnvs, boolean builds) {
        List<String> args = new ArrayList<>();
        if (defaultBazelOptions != null && !defaultBazelOptions.isEmpty()) {
            for (String option : defaultBazelOptions.split(" ")) {
                if (!option.trim().isEmpty()) {
                    args.add(option.trim());
                }
            }
        }

        BazelConfigSelection.Result selection = BazelConfigSelection.select(
                environment.get(BazelConfigSelection.VARIABLE), lakeRoot, environment);
        for (String warning : selection.warnings()) {
            LOG.warn(warning);
        }
        if (builds && selection.line() != null) {
            LOG.info(selection.line());
        }
        args.addAll(selection.options());

        if (actionEnvs != null) {
            for (var entry : actionEnvs.entrySet()) {
                args.add("--action_env=" + entry.getKey() + "=" + entry.getValue());
            }
        }
        return args;
    }

    /**
     * Builds bazel command arguments.
     *
     * @param command  The bazel command (e.g., "build")
     * @param target   The target pattern (e.g., "//...")
     * @param lakeRoot The lake root directory
     * @param actionEnvs Optional action_env overrides (key=value pairs forwarded to Bazel actions)
     */
    private List<String> buildBazelArgs(String command, String target, Path lakeRoot,
                                        Map<String, String> actionEnvs) {
        List<String> args = new ArrayList<>();
        args.add(command);
        args.addAll(sharedOptions(lakeRoot, actionEnvs, true));
        args.add("--keep_going");
        args.add("--show_progress");
        args.add("--progress_report_interval=10");

        // End of options marker — target patterns (including negative) must come after
        args.add("--");
        args.add(target);

        // If building all targets, exclude .aspect_rules_js when it exists
        // (the exclusion pattern causes Bazel to error if the directory is absent)
        if ("//...".equals(target) && Files.isDirectory(lakeRoot.resolve(".aspect_rules_js"))) {
            args.add("-//.aspect_rules_js/...");
        }

        return args;
    }
}
