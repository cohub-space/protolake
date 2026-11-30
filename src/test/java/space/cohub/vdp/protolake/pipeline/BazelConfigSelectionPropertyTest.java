package space.cohub.vdp.protolake.pipeline;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static space.cohub.vdp.protolake.pipeline.BazelConfigSelection.READ;
import static space.cohub.vdp.protolake.pipeline.BazelConfigSelection.WRITE;

/**
 * A named selection is passed only for the rendered file's bucket (build-pipeline.md § Remote
 * cache: the runner passes a cache configuration only when the lake defines it, and a
 * selection that names a bucket only when the file's address names the same bucket).
 *
 * <p>Seeded: each run logs its seed; {@code -Dprotolake.property.seed=<n>} repeats one. The
 * domain is the bucket names Google's rules allow, which the engine's name check accepts, and
 * the upper-case letters that check also admits; a name and its prefix; names that differ in one
 * character; the read and the write configuration; no registry token, either one or both, set to
 * a value or empty (the write configuration then passes as the read one, held to the same
 * bucket). The line names the passed configuration and the outcome of the comparison. Neither
 * bucket source can contribute its value to that line or a warning.
 *
 * <p>And no output copies a part of a value that is no allowed selection
 * ({@code BazelConfigSelection.Result}: an unknown value and anything after the {@code @} that
 * is no bucket name are never copied). The domain: a name no configuration has, alone or with
 * an {@code @} and more after it; one of today's names followed by an {@code @}; a URL with a
 * credential as its user info or in its query; an allowed selection with a character nobody
 * sees before or after its name; and a project-cache name followed by something no bucket name
 * holds. Each is made of random pieces, over a lake with the engine's file or without it and
 * each forwarding state, and no warning, option or selection line holds a piece.
 */
class BazelConfigSelectionPropertyTest {

    private static final int CASES = 400;
    private static final String LOWER = "abcdefghijklmnopqrstuvwxyz0123456789";
    private static final String INNER = LOWER + "-_.";

    @TempDir
    Path dir;

    private static long seed() {
        long seed = Long.getLong("protolake.property.seed", System.nanoTime());
        System.out.println("BazelConfigSelectionPropertyTest seed=" + seed);
        return seed;
    }

    /** A bucket name: 3 to 63 characters, or a dotted name up to 222; starts and ends with a letter or digit. */
    static String bucketName(Random random) {
        boolean upper = random.nextInt(8) == 0;
        boolean dotted = random.nextInt(10) == 0;
        int length = dotted ? 64 + random.nextInt(159) : 3 + random.nextInt(61);
        StringBuilder name = new StringBuilder();
        for (int i = 0; i < length; i++) {
            String alphabet = (i == 0 || i == length - 1) ? LOWER : INNER;
            if (dotted && i % 40 == 39 && i < length - 1) {
                name.append('.');
                continue;
            }
            char c = alphabet.charAt(random.nextInt(alphabet.length()));
            name.append(upper && Character.isLetter(c) && random.nextBoolean() ? Character.toUpperCase(c) : c);
        }
        return name.toString();
    }

    /** Another name beside {@code name}: equal, a prefix of it, it a prefix of the other, one character off, or any. */
    static String beside(String name, Random random) {
        switch (random.nextInt(5)) {
            case 0:
                return name;
            case 1:
                return name.substring(0, 1 + random.nextInt(name.length() - 1));
            case 2:
                return name + INNER.charAt(random.nextInt(INNER.length())) + LOWER.charAt(random.nextInt(LOWER.length()));
            case 3: {
                int at = random.nextInt(name.length());
                String alphabet = (at == 0 || at == name.length() - 1) ? LOWER : INNER;
                char replacement;
                do {
                    replacement = alphabet.charAt(random.nextInt(alphabet.length()));
                } while (replacement == name.charAt(at));
                return name.substring(0, at) + replacement + name.substring(at + 1);
            }
            default:
                return bucketName(random);
        }
    }

    private Path lake(int index, String fileContent) throws IOException {
        Path lake = Files.createDirectories(dir.resolve("lake-" + index));
        Files.writeString(lake.resolve(".bazelrc"), BazelConfigSelectionTest.BAZELRC);
        if (fileContent != null) {
            Files.writeString(lake.resolve(".bazelrc.cohub-cache"), fileContent);
        }
        return lake;
    }

    /** No registry token, either one, or both; a forwarded token set to a value or to the empty string. */
    static Map<String, String> forwardingState(Random random) {
        String value = random.nextBoolean() ? "" : "token-" + random.nextInt(1000);
        switch (random.nextInt(4)) {
            case 0:
                return Map.of();
            case 1:
                return Map.of("REGISTRY_TOKEN", value);
            case 2:
                return Map.of("NPM_REGISTRY_TOKEN", value);
            default:
                return Map.of("REGISTRY_TOKEN", value, "NPM_REGISTRY_TOKEN", value);
        }
    }

    @Test
    void aNamedSelectionIsPassedExactlyWhenItNamesTheFilesBucket() throws IOException {
        long seed = seed();
        Random random = new Random(seed);
        int equal = 0;
        for (int i = 0; i < CASES; i++) {
            String fileBucket = bucketName(random);
            String handed = beside(fileBucket, random);
            String name = random.nextBoolean() ? READ : WRITE;
            Map<String, String> environment = forwardingState(random);
            Path lake = lake(i, BazelConfigSelectionTest.rendered(fileBucket));

            BazelConfigSelection.Result result = BazelConfigSelection.select(name + "@" + handed, lake, environment);

            String why = "seed " + seed + ", case " + i + ": " + name + "@" + handed + " over a file for " + fileBucket
                    + " with " + environment.keySet();
            // A forwarded token turns the write configuration into the read one; RF8 holds either way.
            boolean downgraded = name.equals(WRITE) && !environment.isEmpty();
            String config = downgraded ? READ : name;
            if (handed.equals(fileBucket)) {
                equal++;
                assertThat(result.options()).as(why).isEqualTo(BazelConfigSelectionTest.passed(config, fileBucket));
                assertThat(result.warnings()).as(why).hasSize(downgraded ? 1 : 0);
                // The line names the configuration passed and reports the match.
                assertThat(result.line()).as(why)
                        .isEqualTo(BazelConfigSelectionTest.line(name, config, BazelConfigSelectionTest.MATCH));
            } else {
                assertThat(result.options()).as(why).isEmpty();
                assertThat(result.line()).as(why).isNull();
                assertThat(result.warnings()).as(why).hasSize(downgraded ? 2 : 1);
                assertThat(result.warnings().get(result.warnings().size() - 1)).as(why)
                        .contains(BazelConfigSelectionTest.DIFFER);
            }
            for (String option : result.options()) {
                if (option.startsWith("--config=")) {
                    assertThat(option).as(why).isIn("--config=" + READ, "--config=" + WRITE);
                }
            }
        }
        assertThat(equal).as("seed " + seed + ": equal pairs drawn").isPositive().isLessThan(CASES);
    }

    @Test
    void noProjectCacheConfigurationForABadNameOrAnUnreadableAddress() throws IOException {
        long seed = seed();
        Random random = new Random(seed);
        List<String> notInABucketName = List.of("", " ", "\t", " ", " ", "\r\n", "\f", "﻿", "\uD800",
                "−", "@", "/", ":", "#", "?", "%2F", "\"", "é");
        for (int i = 0; i < CASES; i++) {
            String bucket = bucketName(random);
            String name = random.nextBoolean() ? READ : WRITE;
            String fileContent = BazelConfigSelectionTest.rendered(bucket);
            String handed = bucket;
            String kind;
            switch (random.nextInt(4)) {
                case 0: {
                    kind = "a bad handed name";
                    // The empty name, or the file's own name with a character no bucket name holds.
                    String bad = notInABucketName.get(random.nextInt(notInABucketName.size()));
                    int at = random.nextInt(bucket.length() + 1);
                    handed = bad.isEmpty() ? "" : bucket.substring(0, at) + bad + bucket.substring(at);
                    break;
                }
                case 1:
                    kind = "no address";
                    fileContent = fileContent.replaceFirst("build:cohub-cache --remote_cache=[^\\n]*\\n", "");
                    break;
                case 2: {
                    kind = "two addresses";
                    String other = random.nextBoolean() ? bucket : bucketName(random);
                    fileContent = fileContent + "build:cohub-cache --remote_cache=https://storage.googleapis.com/"
                            + other + "\n";
                    break;
                }
                default: {
                    kind = "another form";
                    List<String> forms = List.of(
                            "https://storage.googleapis.com/" + bucket + "/",
                            "https://storage.googleapis.com/" + bucket + "/cas",
                            "http://storage.googleapis.com/" + bucket,
                            "https://storage.cloud.google.com/" + bucket,
                            "https://" + bucket + ".storage.googleapis.com",
                            "https://s3.amazonaws.com/" + bucket,
                            "grpcs://storage.googleapis.com/" + bucket,
                            "https://u:p@storage.googleapis.com/" + bucket,
                            "https://storage.googleapis.com/" + bucket + "?x=y",
                            "\"https://storage.googleapis.com/" + bucket + "\"");
                    fileContent = fileContent.replace("https://storage.googleapis.com/" + bucket,
                            forms.get(random.nextInt(forms.size())));
                    break;
                }
            }
            Path lake = lake(i, fileContent);
            Map<String, String> environment = forwardingState(random);
            String why = "seed " + seed + ", case " + i + " (" + kind + "): " + name + "@" + handed + " with "
                    + environment.keySet();
            BazelConfigSelection.Result result = BazelConfigSelection.select(name + "@" + handed, lake, environment);
            assertThat(result.options()).as(why).isEmpty();
            assertThat(result.line()).as(why).isNull();

            // The same selection over the engine's file for that bucket is passed, so what left the
            // cache out above is the bad part alone.
            Files.writeString(lake.resolve(".bazelrc.cohub-cache"), BazelConfigSelectionTest.rendered(bucket));
            String config = name.equals(WRITE) && !environment.isEmpty() ? READ : name;
            assertThat(BazelConfigSelection.select(name + "@" + bucket, lake, environment).options()).as(why)
                    .isEqualTo(BazelConfigSelectionTest.passed(config, bucket));
        }
    }

    // A space, a tab, a line end, a no-break space, a byte-order mark and a zero-width space.
    private static final List<String> UNSEEN = List.of(" ", "\t", "\n", "\r\n", String.valueOf((char) 0xA0),
            String.valueOf((char) 0xFEFF), String.valueOf((char) 0x200B));

    /** A part of a value that no output may copy: random, and behind a prefix no message of the runner holds. */
    static String piece(Random random) {
        StringBuilder piece = new StringBuilder("Zq7");
        for (int i = 0; i < 12; i++) {
            piece.append(LOWER.charAt(random.nextInt(LOWER.length())));
        }
        return piece.toString();
    }

    /** A value whose name is no allowed configuration's, or is one of today's with an {@code @} after it. */
    static String unknownValue(Random random, String a, String b) {
        List<String> todays = List.of("ci", "remote", "local");
        List<String> names = List.of("ci", "remote", "local", READ, WRITE);
        switch (random.nextInt(8)) {
            case 0:
                return a;
            case 1:
                return a + "@" + b;
            case 2:
                return "https://" + a + ":" + b + "@cache.example/bucket";
            case 3:
                return "https://cache.example/" + a + "?token=" + b;
            case 4:
                return todays.get(random.nextInt(todays.size())) + "@" + a;
            case 5:
                // a project-cache name one character short, or one long
                return (random.nextBoolean() ? READ.substring(0, READ.length() - 1) : WRITE + "x") + "@" + a;
            case 6:
                return UNSEEN.get(random.nextInt(UNSEEN.size())) + names.get(random.nextInt(names.size())) + "@" + a;
            default:
                return names.get(random.nextInt(names.size())) + UNSEEN.get(random.nextInt(UNSEEN.size())) + "@" + a;
        }
    }

    /** What follows a project-cache name's {@code @} and is no bucket name, holding both pieces. */
    static String notABucketName(Random random, String a, String b) {
        switch (random.nextInt(6)) {
            case 0:
                return a + ":" + b;
            case 1:
                return a + "@" + b;
            case 2:
                return "https://" + a + ":" + b + "@storage.googleapis.com/b-cache";
            case 3:
                return a + "/" + b;
            case 4:
                return a + "?token=" + b;
            default:
                return a + UNSEEN.get(random.nextInt(UNSEEN.size())) + b;
        }
    }

    @Test
    void noCacheMessageCopiesABucketMarkerFromEitherSource() throws IOException {
        long seed = seed();
        Random random = new Random(seed);
        for (int i = 0; i < CASES; i++) {
            String typed = piece(random);
            String rendered = piece(random);
            String fileValue = switch (random.nextInt(5)) {
                case 0 -> null;
                case 1 -> "";
                case 2 -> rendered + "/path";
                case 3 -> typed;
                default -> rendered;
            };
            Path lake = lake(i, fileValue == null ? null : BazelConfigSelectionTest.rendered(fileValue));
            if (random.nextInt(4) == 0) {
                Files.writeString(lake.resolve(".bazelrc"), "");
            }
            String name = random.nextBoolean() ? READ : WRITE;
            for (String suffix : List.of("", "@", "@" + typed, "@" + typed + "/path", "@" + rendered)) {
                BazelConfigSelection.Result result = BazelConfigSelection.select(name + suffix, lake, forwardingState(random));
                String why = "seed " + seed + ", case " + i + ", " + name + suffix;
                assertThat(String.join("\n", result.warnings())).as(why).doesNotContain(typed, rendered);
                if (result.line() != null) {
                    assertThat(result.line()).as(why).doesNotContain(typed, rendered);
                }
            }
        }
    }

    @Test
    void noOutputCopiesAPartOfAValueThatIsNoAllowedSelection() throws IOException {
        long seed = seed();
        Random random = new Random(seed);
        int unknown = 0;
        for (int i = 0; i < CASES; i++) {
            String a = piece(random);
            String b = piece(random);
            boolean projectCacheName = random.nextInt(4) == 0;
            String value = projectCacheName
                    ? (random.nextBoolean() ? READ : WRITE) + "@" + notABucketName(random, a, b)
                    : unknownValue(random, a, b);
            Path lake = lake(i, random.nextInt(4) == 0 ? null : BazelConfigSelectionTest.rendered(bucketName(random)));
            Map<String, String> environment = forwardingState(random);

            BazelConfigSelection.Result result = BazelConfigSelection.select(value, lake, environment);

            String why = "seed " + seed + ", case " + i + ": [" + value + "] with " + environment.keySet();
            assertThat(result.options()).as(why).isEmpty();
            assertThat(result.line()).as(why).isNull();
            assertThat(result.warnings()).as(why).isNotEmpty();
            assertThat(String.join("\n", result.warnings())).as(why).doesNotContain(a).doesNotContain(b);
            if (!projectCacheName) {
                unknown++;
                assertThat(result.warnings()).as(why).singleElement().asString()
                        .contains("unknown PROTOLAKE_BAZEL_CONFIG value").contains(" Allowed: ");
            }
        }
        assertThat(unknown).as("seed " + seed + ": unknown values drawn").isPositive().isLessThan(CASES);
    }
}
