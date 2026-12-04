package space.cohub.vdp.protolake.pipeline;

import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfigBuilder;
import io.smallrye.config.inject.ConfigProducerUtil;
import io.smallrye.config.source.yaml.YamlConfigSource;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import protolake.v1.BuildOperationMetadata;
import space.cohub.vdp.protolake.util.bazel.BazelCommand;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class BazelBuildOptionsTest {
    private static final String OPTIONS_ENV = "PROTO_LAKE_BAZEL_OPTIONS";
    private static final String OPTIONS_KEY = "protolake.build.bazel-options";
    private static final Path LAKE = Path.of("/lake");
    private static final String ASPECT = "//tools:aspect.bzl%files";
    private static final String LABEL = "//pkg:target";

    @Test
    void optionsVariableSuppliesTheRunnerOptions() throws Exception {
        assertThat(resolvedOptions(Map.of(OPTIONS_ENV, "--jobs=7"))).isEqualTo(Optional.of("--jobs=7"));
    }

    @Test
    void unsetVariableUsesTheApplicationDefault() throws Exception {
        assertThat(resolvedOptions(Map.of())).isEqualTo(Optional.of("--jobs=4 --keep_going"));
    }

    @Test
    void existingBuildPropertyOverridesTheOptionsVariable() throws Exception {
        assertThat(resolvedOptions(Map.of(OPTIONS_KEY, "--jobs=2", OPTIONS_ENV, "--jobs=7")))
                .isEqualTo(Optional.of("--jobs=2"));
    }

    @Test
    void emptyOrWhitespaceOnlyOptionsGiveNoSharedOptions() throws Exception {
        for (var blank : List.of(Map.of(OPTIONS_ENV, ""), Map.of(OPTIONS_ENV, " "), Map.of(OPTIONS_ENV, " \t "),
                Map.of(OPTIONS_KEY, "", OPTIONS_ENV, "--jobs=7"), Map.of(OPTIONS_KEY, " ", OPTIONS_ENV, "--jobs=7"))) {
            // --config= comes from PROTOLAKE_BAZEL_CONFIG in the test's own environment, not from the options.
            assertThat(Stream.of(aspectArguments(blank)).filter(argument -> !argument.startsWith("--config=")))
                    .as("options from %s", blank)
                    .containsExactly("build", "--nokeep_going", "--aspects=" + ASPECT, "--output_groups=files",
                            "--", LABEL);
        }
    }

    @Test
    void aspectDisablesKeepGoingAfterAllSharedOptions() throws Exception {
        assertThat(aspectArguments(Map.of(OPTIONS_ENV, "--keep_going --jobs=7")))
                .startsWith("build", "--keep_going", "--jobs=7")
                .endsWith("--nokeep_going", "--aspects=" + ASPECT, "--output_groups=files", "--", LABEL);
    }

    /** The arguments of an aspect build by a runner whose options field holds what {@link #resolvedOptions} gives. */
    private static String[] aspectArguments(Map<String, String> overrides) throws Exception {
        var runner = new BazelBuildRunner();
        optionsField().set(runner, resolvedOptions(overrides));
        runner.bazelCommand = mock(BazelCommand.class);
        runner.buildAspect(LAKE, ASPECT, "files", List.of(LABEL), BuildOperationMetadata.getDefaultInstance());

        var args = ArgumentCaptor.forClass(String[].class);
        verify(runner.bazelCommand).runWithResult(eq(LAKE), args.capture());
        return args.getValue();
    }

    /**
     * The runner's options value as this test resolves it: application.yaml under {@code overrides}, by the name,
     * type and default the field itself declares, through {@code ConfigProducerUtil.getValue}'s
     * {@code (String, Type, String, Config)} overload. In the service (Quarkus 3.40.1.1, smallrye-config 3.17.2)
     * smallrye's {@code ConfigProducer} supplies the field through the {@code (InjectionPoint, Config)} overload.
     */
    private static Object resolvedOptions(Map<String, String> overrides) throws Exception {
        var yaml = BazelBuildOptionsTest.class.getResource("/application.yaml");
        var config = new SmallRyeConfigBuilder()
                .withSources(new YamlConfigSource(yaml, 250),
                        new PropertiesConfigSource(overrides, "overrides", 300))
                .addDefaultInterceptors()
                .build();
        var property = optionsField().getAnnotation(ConfigProperty.class);
        String declaredDefault = ConfigProperty.UNCONFIGURED_VALUE.equals(property.defaultValue())
                ? null : property.defaultValue();
        return ConfigProducerUtil.getValue(property.name(), optionsField().getGenericType(), declaredDefault, config);
    }

    private static Field optionsField() throws NoSuchFieldException {
        return BazelBuildRunner.class.getDeclaredField("defaultBazelOptions");
    }
}
