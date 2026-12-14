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
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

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

    // Optional: an explicitly empty PROTO_LAKE_BAZEL_OPTIONS resolves to no value, which a required
    // String refuses (SRCFG00040). Empty means no shared options, as a whitespace-only value does.
    @ConfigProperty(name = "protolake.build.bazel-options")
    Optional<String> defaultBazelOptions = Optional.empty();

    // Allowed values for PROTOLAKE_BAZEL_CONFIG env var.
    // Each value maps to a --config=<name> flag in Bazel, which selects
    // a named config profile from .bazelrc / .bazelrc.remote-cache.
    private static final Set<String> ALLOWED_BAZEL_CONFIGS = Set.of("ci", "remote", "local");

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
        return buildTarget(lakeRoot, target, metadata, false);
    }

    BuildOperationMetadata buildTarget(Path lakeRoot, String target, BuildOperationMetadata metadata,
                                       boolean allowPartialBuild) throws IOException {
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
                String targetLog = runBazelBuild(lakeRoot, bazelTarget, actionEnvs, allowPartialBuild);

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
                metadata = metadata.toBuilder().putTargetBuilds(bazelTarget, targetInfo).build();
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
                .setErrorMessage(e.getMessage() == null ? "Build failed" : e.getMessage())
                .addAllLogLines(logs);

            BuildOperationMetadata failed = metadata.toBuilder()
                .setPhaseStatuses(metadata.getPhaseStatuses().toBuilder()
                    .setBuild(buildStatus.build())
                    .build())
                .build();

            throw new TargetBuildException(failed, e);
        }
    }

    static class TargetBuildException extends IOException {
        final BuildOperationMetadata metadata;

        TargetBuildException(BuildOperationMetadata metadata, Exception cause) {
            super(metadata.getPhaseStatuses().getBuild().getErrorMessage(), cause);
            this.metadata = metadata;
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
            String registryToken = System.getenv("REGISTRY_TOKEN");
            if (registryToken != null && !registryToken.isEmpty()) {
                publishEnv.putIfAbsent("MAVEN_USER", "oauth2accesstoken");
                publishEnv.putIfAbsent("MAVEN_PASSWORD", registryToken);
                // The publisher's READ of maven-metadata.xml (publish_maven_metadata)
                // authenticates from ~/.netrc only and treats a 401/403 as "no
                // metadata" — on a private registry that would replace the version
                // list with the one version just published. Same token, netrc form,
                // before any target runs; failing to write it fails the phase (closed).
                java.util.Optional<String> host = NetrcFile.registryHost(System.getenv("MAVEN_REPO"), registryToken);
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
                // (build --keep_going) for the implicit build phase of `run`.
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
        return selectMavenTargetsForMode(targets, System.getenv("MAVEN_REPO"));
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
        args.addAll(sharedOptions(extractVersionActionEnvs(metadata)));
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
        args.addAll(sharedOptions(extractVersionActionEnvs(metadata)));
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

    private String runBazelBuild(Path lakeRoot, String bazelTarget, Map<String, String> actionEnvs,
                                 boolean allowPartialBuild) throws IOException {
        List<String> args = buildBazelArgs("build", bazelTarget, lakeRoot, actionEnvs);
        BazelCommand.CommandResult result = bazelCommand.runWithResult(lakeRoot, args.toArray(new String[0]));
        List<String> warnings = checkBuildResult(bazelTarget, result.exitCode, result.output, allowPartialBuild);
        if (warnings.isEmpty()) {
            LOG.infof("Successfully built target: %s", bazelTarget);
        } else {
            warnings.forEach(LOG::warn);
        }
        return result.output;
    }

    private static final int MAX_ERROR_LINES = 5;
    private static final Pattern ERROR_PREFIX = Pattern.compile("(?:\\(\\d{2}:\\d{2}:\\d{2}\\) )?ERROR: ");
    private static final Pattern COLOR = Pattern.compile("\u001b\\[[0-9;]*m");

    // Bazel 8.5.1's four ProcessPackageDirectory.reportErrorAndReturn call sites supply these
    // prefixes, including FileSymlinkInfiniteExpansionException's message. No flag, exit code or
    // structured build event identifies a skip, so we match Bazel's piped console with or without
    // timestamps and colour. Reworded lines, new skip sites, cursor control (--curses=yes) or
    // suppressed ERROR events (--ui_event_filters=-error) can let a skip through.
    private static final Pattern SKIPPED_PACKAGE = Pattern.compile(
        "(?:Failed to get information about path|Failed to load package|Failed to list directory contents"
            + "|Infinite symlink expansion), for (.+?), skipping: (.+)", Pattern.DOTALL);

    static List<String> checkBuildResult(String target, int exitCode, String output, boolean allowPartialBuild)
            throws IOException {
        boolean partialExit = exitCode != 0
            && (output.contains("Build succeeded for") || output.contains("command succeeded"));
        boolean refuseExit = exitCode != 0 && !(allowPartialBuild && partialExit);
        List<String> errors = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        int errorCount = 0;
        for (var lines = output.lines().iterator(); lines.hasNext();) {
            String line = lines.next();
            if (line.indexOf('\u001b') >= 0) {
                line = COLOR.matcher(line).replaceAll("");
            }
            var prefix = ERROR_PREFIX.matcher(line);
            if (!prefix.lookingAt()) {
                continue;
            }
            if (refuseExit && ++errorCount <= MAX_ERROR_LINES) {
                errors.add(line);
            }
            var skip = SKIPPED_PACKAGE.matcher(line).region(prefix.end(), line.length());
            if (skip.matches()) {
                skipped.add(skip.group(1) + ": " + skip.group(2));
            }
        }

        String skipMessage = "Bazel skipped packages for target " + target + ":\n" + String.join("\n", skipped);
        if (refuseExit || (!allowPartialBuild && !skipped.isEmpty())) {
            List<String> message = new ArrayList<>();
            message.add("Bazel build of " + target + " exited with code " + exitCode + ".");
            message.addAll(errors);
            if (errorCount > MAX_ERROR_LINES) {
                message.add("Additional Bazel ERROR lines omitted: " + (errorCount - MAX_ERROR_LINES));
            }
            if (!skipped.isEmpty()) {
                message.add(skipMessage);
            }
            if (exitCode != 0 && !partialExit) {
                message.add("Fix the Bazel failure and retry. Bazel did not report partial success, "
                    + "so the CLI option --allow-partial-build does not apply.");
            } else {
                message.add("Fix the problem Bazel reported and run the build again. To accept this partial "
                    + "result on the CLI, rerun the same protolakew build or protolakew publish command "
                    + "with --allow-partial-build added. gRPC builds have no such option.");
            }
            throw new IOException(String.join("\n", message), new IOException(output));
        }

        List<String> warnings = new ArrayList<>();
        if (partialExit) {
            warnings.add("Partial build success for target %s (exit code %d). ".formatted(target, exitCode)
                + "Some targets failed but build continued with --keep_going.");
        }
        if (!skipped.isEmpty()) {
            warnings.add(skipMessage);
        }
        return warnings;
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
     * configured options, the PROTOLAKE_BAZEL_CONFIG profile and the version
     * action_envs. Builds that agree on them share Bazel's analysis cache;
     * {@code --action_env} is part of the configuration, so a build without the
     * main build's values would discard it.
     */
    private List<String> sharedOptions(Map<String, String> actionEnvs) {
        List<String> args = new ArrayList<>();
        for (String option : defaultBazelOptions.orElse("").split(" ")) {
            if (!option.trim().isEmpty()) {
                args.add(option.trim());
            }
        }

        // PROTOLAKE_BAZEL_CONFIG (e.g. "ci") selects a named profile in
        // .bazelrc / .bazelrc.remote-cache.
        String bazelConfig = System.getenv("PROTOLAKE_BAZEL_CONFIG");
        if (bazelConfig != null && !bazelConfig.isEmpty()) {
            String normalized = bazelConfig.toLowerCase(Locale.ROOT);
            if (ALLOWED_BAZEL_CONFIGS.contains(normalized)) {
                args.add("--config=" + normalized);
            } else {
                LOG.warnf("Ignoring unknown PROTOLAKE_BAZEL_CONFIG value '%s'. Allowed: %s",
                        bazelConfig, ALLOWED_BAZEL_CONFIGS);
            }
        }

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
        args.addAll(sharedOptions(actionEnvs));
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
