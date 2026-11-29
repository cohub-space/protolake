package space.cohub.vdp.protolake.pipeline;

import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfigBuilder;
import io.smallrye.config.source.yaml.YamlConfigSource;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import protolake.v1.BuildOperationMetadata;
import space.cohub.vdp.protolake.util.bazel.BazelCommand;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class BazelBuildOptionsTest {
    private static final String OPTIONS_ENV = "PROTO_LAKE_BAZEL_OPTIONS";

    @Test
    void optionsVariableSuppliesTheRunnerOptions() throws Exception {
        assertThat(resolvedOptions(Map.of(OPTIONS_ENV, "--jobs=7"))).isEqualTo("--jobs=7");
    }

    @Test
    void unsetVariableUsesTheApplicationDefault() throws Exception {
        assertThat(resolvedOptions(Map.of())).isEqualTo("--jobs=4 --keep_going");
    }

    @Test
    void existingBuildPropertyOverridesTheOptionsVariable() throws Exception {
        assertThat(resolvedOptions(Map.of("protolake.build.bazel-options", "--jobs=2", OPTIONS_ENV, "--jobs=7")))
                .isEqualTo("--jobs=2");
    }

    @Test
    void aspectDisablesKeepGoingAfterAllSharedOptions() throws Exception {
        var runner = new BazelBuildRunner();
        runner.defaultBazelOptions = resolvedOptions(Map.of(OPTIONS_ENV, "--keep_going --jobs=7"));
        runner.bazelCommand = mock(BazelCommand.class);
        Path lake = Path.of("/lake");
        String aspect = "//tools:aspect.bzl%files";
        String label = "//pkg:target";
        runner.buildAspect(lake, aspect, "files", List.of(label),
                BuildOperationMetadata.getDefaultInstance());

        var args = ArgumentCaptor.forClass(String[].class);
        verify(runner.bazelCommand).runWithResult(eq(lake), args.capture());
        assertThat(args.getValue()).startsWith("build", "--keep_going", "--jobs=7")
                .endsWith("--nokeep_going", "--aspects=" + aspect, "--output_groups=files", "--", label);
    }

    private static String resolvedOptions(Map<String, String> overrides) throws Exception {
        var yaml = BazelBuildOptionsTest.class.getResource("/application.yaml");
        var config = new SmallRyeConfigBuilder()
                .withSources(new YamlConfigSource(yaml, 250),
                        new PropertiesConfigSource(overrides, "overrides", 300))
                .addDefaultInterceptors()
                .build();
        var property = BazelBuildRunner.class.getDeclaredField("defaultBazelOptions")
                .getAnnotation(ConfigProperty.class);
        return config.getValue(property.name(), String.class);
    }
}
