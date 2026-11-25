package space.cohub.vdp.protolake.initializer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.qute.Engine;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import protolake.v1.Lake;
import protolake.v1.LakeConfig;
import space.cohub.vdp.protolake.util.LakeUtil;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * The release-please birth contract (the engine's ReleasePleaseEntryManager
 * shape, ported to lake scaffolding): a FRESH bundle (birth version, or
 * none) seeds the manifest at 0.0.0 with a {@code release-as} first-release
 * pin in the config — a fresh component has no tag to anchor version math,
 * and with {@code separate-pull-requests: false} it would inherit a sibling
 * lineage instead of bumping from the manifest. A bundle at any other
 * version has released/imported history and re-seeds verbatim (keeps
 * delete-and-regen recovery correct). Once the manifest moves past 0.0.0
 * the pin is removed on the next build — a lingering pin would freeze every
 * release at 0.1.0.
 */
@QuarkusTest
class ReleasePleaseScaffoldingTest extends InitializerTestBase {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Inject
    ReleasePleaseScaffolding scaffolding;

    @Inject
    Engine qute;

    private Lake lake;
    private Path lakePath;

    @BeforeEach
    void setup() throws Exception {
        basePath = Paths.get(System.getProperty("java.io.tmpdir"), "proto-lake-test");
        if (Files.exists(basePath)) {
            deleteRecursively(basePath);
        }
        Files.createDirectories(basePath);
        lake = Lake.newBuilder()
                .setName(LakeUtil.toResourceName("rp-lake"))
                .setDisplayName("rp-lake")
                .setConfig(LakeConfig.getDefaultInstance())
                .setCreateTime(LakeUtil.toProtoTimestamp(Instant.now()))
                .setUpdateTime(LakeUtil.toProtoTimestamp(Instant.now()))
                .build();
        lakePath = basePath.resolve("rp-lake");
        writeBundle("fresh", "0.1.0");
        writeBundle("released", "0.4.2");
    }

    private void writeBundle(String name, String version) throws Exception {
        Path dir = lakePath.resolve(name);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("bundle.yaml"), """
                name: %s
                display_name: %s
                description: test bundle
                version: "%s"
                """.formatted(name, name, version));
    }

    /**
     * A release PR must not merge before its branch carries the regenerated
     * BUILD files: release-please opens it as a draft; release.yml holds a
     * ready one as a draft before release-please can move it; only after
     * release-please succeeded, its drafts step readies one whose branch tip
     * is the regenerate job's commit (it carries a Regenerated-by trailer,
     * made even when nothing changed) and that release-please did not report,
     * puts every other release PR back to draft and regenerates it, and marks
     * it ready only after pushing. Its lookups page through every open PR and
     * filter release PRs in jq: a {@code --label} list reads the search
     * index, which lags. ReleaseWorkflowDraftsStepTest runs the steps and the
     * commit.
     */
    @Test
    void releasePrsStayDraftsUntilTheirBranchIsRegenerated() throws Exception {
        scaffolding.generate(lake);

        JsonNode config = JSON.readTree(
                Files.readString(lakePath.resolve("release-please-config.json")));
        assertThat(config.get("draft-pull-request").asBoolean()).isTrue();

        String release = Files.readString(lakePath.resolve(".github/workflows/release.yml"));
        int releaseJob = release.indexOf("  release-please:");
        int regenerateJob = release.indexOf("  regenerate-release-branch:");
        assertThat(releaseJob).isPositive();
        assertThat(regenerateJob).isGreaterThan(releaseJob);
        String releasePlease = release.substring(releaseJob, regenerateJob);
        int hold = releasePlease.indexOf("gh pr ready --undo");
        int action = releasePlease.indexOf("uses: googleapis/release-please-action@v4");
        int reported = releasePlease.indexOf(
                "REPORTED_NUMBERS: ${{ toJSON(fromJSON(steps.release.outputs.prs || '[]').*.number) }}");
        int readied = releasePlease.indexOf("[ \"$draft\" = true ] && ! gh pr ready \"$pr\"");
        int backToDraft = releasePlease.indexOf("[ \"$draft\" = false ] && ! gh pr ready --undo \"$pr\"");
        int drafts = releasePlease.indexOf("del(.draft, .release)]");
        assertThat(releasePlease).as("no list reads the search index").doesNotContain("--label");
        assertThat(releasePlease).as("no PR body reaches the environment")
                .doesNotContain("steps.release.outputs.prs }}");
        assertThat(releasePlease).as("a reported PR not open on this repository is dropped")
                .contains("select(any($open[]; .number == $n) | not)");
        assertThat(releasePlease).as("a reported PR the list missed is looked up by number")
                .contains("gh api \"repos/$GITHUB_REPOSITORY/pulls/$pr\"");
        assertThat(releasePlease).as("a head is regenerated when its commit carries the trailer")
                .contains("any(. == \"Regenerated-by: release-workflow\")");
        assertThat(releasePlease).as("judged by the branch tip").contains("commits/heads/$branch")
                .as("never by the PR's recorded head, which lags a push").doesNotContain(".head.sha");
        assertThat(releasePlease).as("a PR release-please reported is regenerated outright")
                .contains("\"$reported\" | jq -e --argjson n \"$pr\" 'any(.[]; .number == $n)'");
        assertThat(hold).as("held before release-please can move it").isPositive();
        assertThat(action).isGreaterThan(hold);
        assertThat(releasePlease.split(Pattern.quote("gh pr ready \"$pr\""), -1))
                .as("only the drafts step readies a release PR").hasSize(2);
        assertThat(releasePlease).as("one definition of a trusted report").contains("REPORTED_PRS: |-");
        assertThat(releasePlease.split(Pattern.quote("jq -nc \"$REPORTED_PRS\""), -1))
                .as("the drafts step judges the report by it").hasSize(2);
        assertThat(releasePlease).as("every entry of the report is counted, without its body")
                .contains("REPORTED_ENTRIES: ${{ join(fromJSON(steps.release.outputs.prs || '[]'), ',') }}")
                .contains("REPORTED_NULLS: ${{ contains(fromJSON(steps.release.outputs.prs || '[]'), null) }}");
        assertThat(releasePlease).as("an untrusted report regenerates every release PR")
                .contains("if [ \"$trusted\" = false ] || printf '%s' \"$reported\"");
        assertThat(reported).as("each PR release-please reported is regenerated")
                .isGreaterThan(action);
        assertThat(readied).as("a regenerated one is readied").isGreaterThan(reported);
        assertThat(backToDraft).as("a release PR that is not regenerated goes back to draft")
                .isGreaterThan(readied);
        assertThat(drafts).as("and is regenerated").isGreaterThan(backToDraft);
        assertThat(releasePlease).contains("drafts:           ${{ steps.drafts.outputs.prs }}");

        String regenerate = release.substring(regenerateJob, release.indexOf("\n  publish:", regenerateJob));
        assertThat(regenerate).contains("pr: ${{ fromJson(needs.release-please.outputs.drafts) }}");
        assertThat(regenerate).contains("pull-requests: write");
        assertThat(regenerate).doesNotContain("gh pr ready --undo");
        assertThat(regenerate).contains("if: ${{ !cancelled() && ");
        assertThat(regenerate).as("the commit is made even when nothing changed, with the trailer")
                .contains("git commit --allow-empty").contains("-m \"Regenerated-by: release-workflow\"");
        int push = regenerate.indexOf("git push --force-with-lease");
        int ready = regenerate.indexOf("gh pr ready \"$RELEASE_PR\"");
        assertThat(push).isPositive();
        assertThat(ready).as("marked ready only after the push").isGreaterThan(push);
    }

    /**
     * The Quarkus build parses every file under {@code templates/} as a Qute
     * template, and a parse error fails it. The workflows the scaffold copies
     * raw therefore avoid single-brace shell parameter expansions with an
     * operator (such as a default or a prefix strip) and jq object literals.
     */
    @Test
    void releasePleaseWorkflowsParseAsQuteTemplates() throws Exception {
        for (String workflow : List.of("release.yml", "publish-bundle.yml", "pr-title-lint.yml")) {
            String content;
            try (InputStream in = getClass().getResourceAsStream("/templates/release-please/" + workflow)) {
                assertThat(in).as(workflow).isNotNull();
                content = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            assertThatCode(() -> qute.parse(content)).as(workflow).doesNotThrowAnyException();
        }
    }

    /**
     * The workflows are the lake's own once seeded: a lake created before a
     * template changed keeps the file it has (the cache's job contract reaches
     * it by hand), and only a missing one is written, byte for byte the
     * template SeededWorkflowCacheContractTest reads.
     */
    @Test
    void anExistingWorkflowIsKept_andAMissingOneIsSeededFromItsTemplate() throws Exception {
        Path workflows = Files.createDirectories(lakePath.resolve(".github/workflows"));
        String own = "# the lake's own\nname: release\n";
        for (String kept : List.of("release.yml", "publish-bundle.yml")) {
            String seeded = kept.equals("release.yml") ? "publish-bundle.yml" : "release.yml";
            Files.writeString(workflows.resolve(kept), own);
            Files.deleteIfExists(workflows.resolve(seeded));

            scaffolding.generate(lake);

            assertThat(Files.readString(workflows.resolve(kept))).as("%s, already in the lake", kept)
                    .isEqualTo(own);
            try (InputStream in = getClass().getResourceAsStream("/templates/release-please/" + seeded)) {
                assertThat(in).as(seeded).isNotNull();
                assertThat(Files.readAllBytes(workflows.resolve(seeded))).as("%s, seeded", seeded)
                        .isEqualTo(in.readAllBytes());
            }
        }
    }

    @Test
    void freshSeedsBootstrapPlusPin_releasedSeedsVerbatim_pinRemovedOnceShipped()
            throws Exception {
        scaffolding.generate(lake);

        JsonNode manifest = JSON.readTree(
                Files.readString(lakePath.resolve(".release-please-manifest.json")));
        assertThat(manifest.get("fresh").asText())
                .as("fresh bundle: manifest records last RELEASED — none yet")
                .isEqualTo("0.0.0");
        assertThat(manifest.get("released").asText())
                .as("non-birth version = released/imported history, verbatim")
                .isEqualTo("0.4.2");

        JsonNode config = JSON.readTree(
                Files.readString(lakePath.resolve("release-please-config.json")));
        assertThat(config.at("/packages/fresh/release-as").asText())
                .isEqualTo("0.1.0");
        assertThat(config.at("/packages/released/release-as").isMissingNode())
                .as("released bundles carry no first-release pin")
                .isTrue();

        // First release ships: the manifest moves; the next build removes
        // ONLY the pin (config is otherwise user-owned after birth).
        Files.writeString(lakePath.resolve(".release-please-manifest.json"),
                "{\n  \"fresh\": \"0.1.0\",\n  \"released\": \"0.4.2\"\n}\n");
        scaffolding.generate(lake);

        JsonNode converged = JSON.readTree(
                Files.readString(lakePath.resolve("release-please-config.json")));
        assertThat(converged.at("/packages/fresh/release-as").isMissingNode()).isTrue();
        assertThat(converged.at("/packages/fresh/package-name").isMissingNode())
                .as("only the pin is touched")
                .isFalse();
    }
}
