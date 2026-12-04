package space.cohub.vdp.protolake.initializer;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The job contract of a cohub project's Bazel cache, in the two workflows a lake is seeded with
 * ({@code release.yml}, {@code publish-bundle.yml}). A job selects a project-cache configuration
 * only with the bucket the repository was handed ({@code vars.BAZEL_CACHE_BUCKET}), which the
 * runner compares with the lake's rendered file; it hands Bazel the cache identity's credentials;
 * and a job that passes a registry token to its actions never selects the write configuration.
 * The regenerate job, which passes none, writes on main and reads on any other ref. With the
 * cache's variables empty every job signs in and selects as it did before they existed, so a
 * lake with its own {@code config.remote_cache} keeps its cache.
 *
 * <p>The templates are read as text. No GitHub Actions expression is evaluated: each is split
 * on its operators and the pieces compared. What the expressions give on a runner shows only on
 * a lake's own runs.
 */
class SeededWorkflowCacheContractTest {

    private static final String TEMPLATES = "/templates/release-please/";
    private static final String RELEASE = "release.yml";
    private static final String PUBLISH_BUNDLE = "publish-bundle.yml";
    private static final String REGENERATE_JOB = "regenerate-release-branch";

    private static final String READ = "cohub-cache";
    private static final String WRITE = "cohub-cache-write";

    private static final String WIF_SET = "vars.WIF_PROVIDER != ''";
    private static final String BUCKET_SET = "vars.BAZEL_CACHE_BUCKET != ''";
    private static final String ON_MAIN = "github.ref == 'refs/heads/main'";
    private static final String WRITER = "vars.BAZEL_CACHE_WRITER_SERVICE_ACCOUNT";
    private static final String READER = "vars.BAZEL_CACHE_READER_SERVICE_ACCOUNT";
    /** The credentials file of a publish job's second sign-in; empty when that step did not run. */
    private static final String READER_FILE = "steps.cache-auth.outputs.credentials_file_path";

    // What each job signed in as and selected before the cache's variables existed.
    private static final String CI_ACCOUNT = "vars.CI_SERVICE_ACCOUNT";
    private static final String REGENERATE_SELECTED = "(vars.WIF_PROVIDER != '' && 'ci' || '')";
    private static final String PUBLISH_SELECTED = "'ci'";

    /** Part of both names ProtoLake forwards, REGISTRY_TOKEN and NPM_REGISTRY_TOKEN. */
    private static final String TOKEN = "REGISTRY_TOKEN";

    @Test
    void theWriteConfiguration_isNamedOnlyInTheRegenerateJob() throws Exception {
        String release = text(RELEASE);
        int start = release.indexOf("\n  " + REGENERATE_JOB + ":\n");
        assertThat(start).as("the regenerate job").isPositive();
        Matcher nextJob = Pattern.compile("\n  [A-Za-z0-9_-]+:\n").matcher(release);
        assertThat(nextJob.find(start + 1)).as("a job follows the regenerate job").isTrue();
        int end = nextJob.start();

        assertThat(release.substring(start, end)).as("the regenerate job selects it").contains(selects(WRITE));
        assertThat(release.substring(0, start)).as("%s before the regenerate job", RELEASE).doesNotContain(WRITE);
        assertThat(release.substring(end)).as("%s after the regenerate job", RELEASE).doesNotContain(WRITE);
        assertThat(text(PUBLISH_BUNDLE)).as(PUBLISH_BUNDLE).doesNotContain(WRITE);

        for (Map.Entry<String, JsonNode> job : tree(RELEASE).path("jobs").properties()) {
            if (!job.getKey().equals(REGENERATE_JOB)) {
                assertThat(job.getValue().toString()).as("the %s job", job.getKey()).doesNotContain(WRITE);
            }
        }
    }

    @Test
    void noStepThatSetsARegistryToken_selectsTheWriteConfiguration() throws Exception {
        List<String> tokenSteps = new ArrayList<>();
        for (String workflow : List.of(RELEASE, PUBLISH_BUNDLE)) {
            for (Map.Entry<String, JsonNode> job : tree(workflow).path("jobs").properties()) {
                for (JsonNode step : job.getValue().path("steps")) {
                    if (!step.toString().contains("REGISTRY_TOKEN")) {
                        continue;
                    }
                    String where = workflow + " " + job.getKey() + " / " + step.path("name").asText();
                    tokenSteps.add(where);
                    assertThat(job.getValue().toString()).as("the job of %s", where).doesNotContain(WRITE);
                    assertThat(arms(selection(step))).as("the selection of %s", where)
                            .containsExactly(READER_FILE + " != '' && " + selects(READ), PUBLISH_SELECTED);
                }
            }
        }
        assertThat(tokenSteps).as("the steps that pass a registry token to the build").containsExactly(
                RELEASE + " publish / Publish bundle", PUBLISH_BUNDLE + " publish / Publish bundle");
    }

    /**
     * A registry token reaches a job's builds from every place the workflow can set their
     * environment: a step of the job, the job, its container, or the workflow. The test above
     * sees a step's own text only, so this one reads the whole job and the workflow around the
     * jobs: a job a token reaches never names the write configuration.
     */
    @Test
    void noJobARegistryTokenReaches_namesTheWriteConfiguration() throws Exception {
        List<String> reached = new ArrayList<>();
        for (String workflow : List.of(RELEASE, PUBLISH_BUNDLE)) {
            JsonNode tree = tree(workflow);
            assertThat(envsThatAreNotMappings(tree)).as("%s: an env whose names cannot be read", workflow).isEmpty();
            for (String job : jobsATokenReaches(tree)) {
                reached.add(workflow + " " + job);
                assertThat(tree.path("jobs").path(job).toString())
                        .as("the %s job of %s, which a registry token reaches", job, workflow).doesNotContain(WRITE);
            }
        }
        assertThat(reached).as("the jobs a registry token reaches")
                .containsExactly(RELEASE + " publish", PUBLISH_BUNDLE + " publish");
    }

    /** {@link #jobsATokenReaches} over made-up workflows, one per place that sets a job's environment. */
    @Test
    void aRegistryToken_reachesAJobFromAStep_theJob_itsContainer_andTheWorkflow() throws Exception {
        String build = "      - run: ./protolakew build\n";
        Map<String, String> places = new LinkedHashMap<>();
        places.put("a step's env", workflow("", "", build + "        env:\n          NPM_REGISTRY_TOKEN: t\n"));
        places.put("a step's script", workflow("", "", "      - run: REGISTRY_TOKEN=t ./protolakew build\n"));
        places.put("an earlier step's script",
                workflow("", "", "      - run: echo REGISTRY_TOKEN=t >> $GITHUB_ENV\n" + build));
        places.put("the job's env", workflow("", "    env:\n      REGISTRY_TOKEN: t\n", build));
        places.put("the job's container",
                workflow("", "    container:\n      image: i\n      env:\n        REGISTRY_TOKEN: t\n", build));
        places.put("the workflow's env", workflow("env:\n  NPM_REGISTRY_TOKEN: t\n", "", build));
        for (Map.Entry<String, String> place : places.entrySet()) {
            assertThat(jobsATokenReaches(parse(place.getValue()))).as(place.getKey()).containsExactly("build");
        }

        assertThat(jobsATokenReaches(parse(workflow("env:\n  A: b\n", "    env:\n      C: d\n", build))))
                .as("no token anywhere").isEmpty();
        String twoJobs = workflow("", "", build)
                + "  publish:\n    steps:\n      - run: REGISTRY_TOKEN=t ./protolakew publish\n";
        assertThat(jobsATokenReaches(parse(twoJobs))).as("a token in another job").containsExactly("publish");
    }

    /**
     * The token clause reads names. An {@code env} that is an expression, a list or nothing gives
     * none to read, and a key repeated in one mapping hides all but its last value, so both are
     * refused where a token could otherwise pass unseen.
     */
    @Test
    void anEnvWhoseNamesCannotBeRead_isRefused() throws Exception {
        String build = "      - run: ./protolakew build\n";
        Map<String, String> unreadable = new LinkedHashMap<>();
        unreadable.put("the workflow", workflow("env:\n", "", build));
        unreadable.put("job build", workflow("", "    env: ${{ fromJSON(vars.BUILD_ENV) }}\n", build));
        unreadable.put("job build's container",
                workflow("", "    container:\n      image: i\n      env: [A, B]\n", build));
        unreadable.put("job build, step 1", workflow("", "", build + "        Env: ${{ vars.STEP_ENV }}\n"));
        for (Map.Entry<String, String> one : unreadable.entrySet()) {
            assertThat(envsThatAreNotMappings(parse(one.getValue()))).containsExactly(one.getKey());
        }
        assertThat(envsThatAreNotMappings(parse(workflow("env:\n  A: b\n",
                "    env:\n      C: d\n    container:\n      image: i\n      env:\n        E: f\n",
                build + "        env:\n          G: h\n")))).as("mappings at every level").isEmpty();

        String repeated = workflow("", "    env:\n      REGISTRY_TOKEN: t\n    env:\n      A: b\n", build);
        assertThatThrownBy(() -> parse(repeated)).isInstanceOf(IOException.class)
                .hasMessageContaining("Duplicate field 'env'");
    }

    @Test
    void everyProjectCacheSelection_namesTheBucketTheRepositoryWasHandedOver() throws Exception {
        Pattern named = Pattern.compile("cohub-cache(-write)?");
        Pattern selected = Pattern.compile(Pattern.quote("format('") + "cohub-cache(-write)?"
                + Pattern.quote("@{0}', vars.BAZEL_CACHE_BUCKET)"));
        for (String workflow : List.of(RELEASE, PUBLISH_BUNDLE)) {
            // The parsed workflow, so without its comments: they name the configurations and select nothing.
            String content = tree(workflow).toString();
            assertThat(count(selected, content)).as("project-cache selections in %s", workflow).isPositive();
            assertThat(count(named, content))
                    .as("every project-cache configuration %s names is selected with the bucket", workflow)
                    .isEqualTo(count(selected, content));
        }
    }

    /**
     * The regenerate job has one sign-in, so its account and its selection are two expressions
     * that must take the same branch: the writer with the write configuration on main, the
     * reader with the read configuration on any other ref, and otherwise what the job did before.
     */
    @Test
    void theRegenerateJob_writesOnlyOnMain_andWithTheCacheVariablesEmptySignsInAndSelectsAsBefore()
            throws Exception {
        JsonNode job = tree(RELEASE).path("jobs").path(REGENERATE_JOB);
        JsonNode auth = step(job, "id", "auth");
        JsonNode build = step(job, "name", "Regenerate the lake against the bumped bundle versions");

        assertThat(auth.path("if").asText()).as("a lake without workload identity signs in nowhere").isEqualTo(WIF_SET);
        assertThat(auth.path("with").path("workload_identity_provider").asText()).isEqualTo("${{ vars.WIF_PROVIDER }}");
        List<String> signIn = arms(expression(auth.path("with").path("service_account")));
        List<String> selection = arms(selection(build));

        // Each arm before the last needs the bucket's variable, so with the variables empty the
        // last arm is the value, and it is the expression from before the variables existed.
        assertThat(signIn).as("the sign-in's arms").hasSize(3);
        assertThat(selection).as("the selection's arms").hasSize(3);
        assertThat(signIn.get(2)).as("the sign-in with no cache variable").isEqualTo(CI_ACCOUNT);
        assertThat(selection.get(2)).as("the selection with no cache variable").isEqualTo(REGENERATE_SELECTED);

        assertArm("the writer's", signIn.get(0), selection.get(0), List.of(BUCKET_SET, ON_MAIN), WRITER, WRITE);
        assertArm("the reader's", signIn.get(1), selection.get(1), List.of(BUCKET_SET), READER, READ);
    }

    /**
     * A publish job keeps the sign-in that mints its registry token and adds the reader's, which
     * exports nothing. It selects the project's read configuration exactly when the reader's
     * credentials file exists, and hands Bazel that file only then.
     */
    @Test
    void eachPublishJob_readsAsTheCacheReader_andWithTheCacheVariablesEmptySignsInAndSelectsAsBefore()
            throws Exception {
        for (String workflow : List.of(RELEASE, PUBLISH_BUNDLE)) {
            JsonNode job = tree(workflow).path("jobs").path("publish");
            JsonNode auth = step(job, "id", "auth");
            JsonNode cacheAuth = step(job, "id", "cache-auth");
            JsonNode publish = step(job, "name", "Publish bundle");
            List<JsonNode> steps = new ArrayList<>();
            job.path("steps").forEach(steps::add);
            assertThat(steps.indexOf(cacheAuth)).as("%s: the reader signs in after the CI account", workflow)
                    .isGreaterThan(steps.indexOf(auth));
            assertThat(steps.indexOf(publish)).as("%s: and before the build", workflow)
                    .isGreaterThan(steps.indexOf(cacheAuth));

            // The CI account's sign-in is the one from before: unconditional, exporting as the action does.
            assertThat(auth.has("if")).as("%s: the CI sign-in has no condition", workflow).isFalse();
            assertThat(auth.path("with").size()).as("%s: the CI sign-in's inputs", workflow).isEqualTo(2);
            assertThat(auth.path("with").path("workload_identity_provider").asText()).as(workflow)
                    .isEqualTo("${{ vars.WIF_PROVIDER }}");
            assertThat(auth.path("with").path("service_account").asText()).as("%s: the CI sign-in", workflow)
                    .isEqualTo("${{ " + CI_ACCOUNT + " }}");

            assertThat(terms(cacheAuth.path("if").asText()))
                    .as("%s: the reader signs in only with a bucket handed over and its account", workflow)
                    .containsExactly(BUCKET_SET, READER + " != ''");
            assertThat(cacheAuth.path("with").path("service_account").asText()).as("%s: the reader", workflow)
                    .isEqualTo("${{ " + READER + " }}");
            assertThat(cacheAuth.path("with").path("export_environment_variables").asText())
                    .as("%s: gcloud and the registry token stay the CI account's", workflow).isEqualTo("false");

            assertThat(arms(selection(publish))).as("%s: the selection", workflow)
                    .containsExactly(READER_FILE + " != '' && " + selects(READ), PUBLISH_SELECTED);
            assertThat(publish.path("env").path("CACHE_READER_CREDENTIALS").asText()).as(workflow)
                    .isEqualTo("${{ " + READER_FILE + " }}");
            String run = publish.path("run").asText();
            int token = run.indexOf("AR_TOKEN=\"$(gcloud auth print-access-token)\"\n");
            int handOver = run.indexOf("if [ -n \"$CACHE_READER_CREDENTIALS\" ]; then\n"
                    + "  export GOOGLE_APPLICATION_CREDENTIALS=\"$CACHE_READER_CREDENTIALS\"\n"
                    + "fi\n");
            int build = run.indexOf("./protolakew --pull always publish");
            assertThat(token).as("%s: the registry token is minted first, as the CI account", workflow).isNotNegative();
            assertThat(handOver).as("%s: then Bazel gets the reader's file, only when there is one", workflow)
                    .isGreaterThan(token);
            assertThat(build).as("%s: before the build", workflow).isGreaterThan(handOver);
            assertThat(run.split("GOOGLE_APPLICATION_CREDENTIALS", -1))
                    .as("%s: nothing else changes the credentials file", workflow).hasSize(2);
        }
    }

    /**
     * One branch of the regenerate job: the sign-in and the selection hold under the same
     * conditions, a bucket handed over among them; the account is the one the selection
     * requires; and the selection names that bucket.
     */
    private static void assertArm(String which, String signIn, String selection, List<String> conditions,
            String account, String config) {
        List<String> signInTerms = new ArrayList<>(conditions);
        signInTerms.add(account);
        assertThat(terms(signIn)).as("%s sign-in", which).containsExactlyElementsOf(signInTerms);

        List<String> selectionTerms = new ArrayList<>();
        selectionTerms.add(WIF_SET);
        selectionTerms.addAll(conditions);
        selectionTerms.add(account + " != ''");
        selectionTerms.add(selects(config));
        assertThat(terms(selection)).as("%s selection", which).containsExactlyElementsOf(selectionTerms);
    }

    /** The one form in which a workflow selects a project-cache configuration. */
    private static String selects(String config) {
        return "format('" + config + "@{0}', vars.BAZEL_CACHE_BUCKET)";
    }

    /** The expression a step gives PROTOLAKE_BAZEL_CONFIG, in its env and nowhere else. */
    private static String selection(JsonNode step) {
        assertThat(step.path("run").asText()).as("the step's script sets no selection of its own")
                .doesNotContain("PROTOLAKE_BAZEL_CONFIG");
        return expression(step.path("env").path("PROTOLAKE_BAZEL_CONFIG"));
    }

    /** A value that is one expression, without its delimiters. */
    private static String expression(JsonNode value) {
        String text = value.asText();
        assertThat(text).as("one expression").startsWith("${{ ").endsWith(" }}");
        String inner = text.substring(4, text.length() - 3);
        assertThat(inner).as("one expression").doesNotContain("${{").doesNotContain("}}");
        return inner;
    }

    /** The operands of an expression's {@code ||}: the first one that holds is its value. */
    private static List<String> arms(String expression) {
        return split(expression, "||");
    }

    /** The operands of an arm's {@code &&}: all must hold, and the last is its value. */
    private static List<String> terms(String arm) {
        return split(arm, "&&");
    }

    /** Splits on an operator where it stands outside parentheses and quoted strings. */
    private static List<String> split(String expression, String operator) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        boolean quoted = false;
        int start = 0;
        for (int i = 0; i < expression.length(); i++) {
            char c = expression.charAt(i);
            if (c == '\'') {
                quoted = !quoted;
            } else if (quoted) {
                continue;
            } else if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            } else if (depth == 0 && expression.startsWith(operator, i)) {
                parts.add(expression.substring(start, i).strip());
                start = i + operator.length();
                i = start - 1;
            }
        }
        parts.add(expression.substring(start).strip());
        return parts;
    }

    private static int count(Pattern pattern, String text) {
        Matcher matcher = pattern.matcher(text);
        int count = 0;
        while (matcher.find()) {
            count++;
        }
        return count;
    }

    private static JsonNode step(JsonNode job, String key, String value) {
        return StreamSupport.stream(job.path("steps").spliterator(), false)
                .filter(s -> value.equals(s.path(key).asText()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no step whose " + key + " is " + value));
    }

    /**
     * The jobs a registry token reaches: each job whose own text names one (the job's env, its
     * container's, a step's env or script), and every job once the workflow names one outside
     * its jobs (its env). Text, as everywhere here: a name counts wherever it stands.
     */
    private static List<String> jobsATokenReaches(JsonNode workflow) {
        boolean everyJob = false;
        for (Map.Entry<String, JsonNode> top : workflow.properties()) {
            everyJob |= !top.getKey().equals("jobs") && top.getValue().toString().contains(TOKEN);
        }
        List<String> reached = new ArrayList<>();
        for (Map.Entry<String, JsonNode> job : workflow.path("jobs").properties()) {
            if (everyJob || job.getValue().toString().contains(TOKEN)) {
                reached.add(job.getKey());
            }
        }
        return reached;
    }

    /** Where a workflow gives {@code env}, in any letter case, something other than a mapping. */
    private static List<String> envsThatAreNotMappings(JsonNode workflow) {
        List<String> found = new ArrayList<>();
        addIfEnvIsNotAMapping(found, "the workflow", workflow);
        for (Map.Entry<String, JsonNode> job : workflow.path("jobs").properties()) {
            String where = "job " + job.getKey();
            addIfEnvIsNotAMapping(found, where, job.getValue());
            addIfEnvIsNotAMapping(found, where + "'s container", job.getValue().path("container"));
            int number = 0;
            for (JsonNode step : job.getValue().path("steps")) {
                addIfEnvIsNotAMapping(found, where + ", step " + ++number, step);
            }
        }
        return found;
    }

    private static void addIfEnvIsNotAMapping(List<String> found, String where, JsonNode holder) {
        for (Map.Entry<String, JsonNode> field : holder.properties()) {
            if (field.getKey().equalsIgnoreCase("env") && !field.getValue().isObject()) {
                found.add(where);
            }
        }
    }

    /** A made-up workflow: what stands before its jobs, then one job, build, with these keys and steps. */
    private static String workflow(String beforeJobs, String jobKeys, String steps) {
        return beforeJobs + "jobs:\n  build:\n    runs-on: ubuntu-24.04\n" + jobKeys + "    steps:\n" + steps;
    }

    private static JsonNode tree(String workflow) throws IOException {
        return parse(text(workflow));
    }

    /**
     * A workflow's YAML as a tree. A key repeated in one mapping is refused, as GitHub refuses
     * it: Jackson alone keeps the last value and drops the others unseen.
     */
    private static JsonNode parse(String yaml) throws IOException {
        YAMLFactory strict = YAMLFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();
        return new ObjectMapper(strict).readTree(yaml);
    }

    private static String text(String workflow) throws IOException {
        try (InputStream in = SeededWorkflowCacheContractTest.class.getResourceAsStream(TEMPLATES + workflow)) {
            assertThat(in).as("template %s", workflow).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
