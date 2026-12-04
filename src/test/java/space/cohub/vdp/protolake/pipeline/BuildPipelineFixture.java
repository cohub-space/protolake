package space.cohub.vdp.protolake.pipeline;

import space.cohub.vdp.protolake.initializer.WorkspaceInitializer;
import space.cohub.vdp.protolake.model.ValidationResult;
import space.cohub.vdp.protolake.util.bazel.BazelCommand;

import java.nio.file.Path;
import java.util.List;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/** Exercises the build through its callers with a supplied Bazel result and no external tools. */
public class BuildPipelineFixture {
    public static BuildOrchestrator withResult(Path root, BazelCommand bazel, int exit, String output) throws Exception {
        BuildOrchestrator pipeline = new BuildOrchestrator();
        pipeline.basePath = root.toString();
        pipeline.workspaceInitializer = mock(WorkspaceInitializer.class);
        pipeline.gazelleRunner = mock(GazelleRunner.class);
        when(pipeline.gazelleRunner.runForLake(any(), any())).thenAnswer(call -> call.getArgument(1));
        pipeline.validationRunner = mock(ValidationRunner.class);
        when(pipeline.validationRunner.validateLake(any(), anyBoolean(), any())).thenAnswer(call ->
            ValidationResult.newBuilder().setSuccess(true).setMetadata(call.getArgument(2)).build());
        pipeline.providedImportCheck = mock(ProvidedImportCheck.class);
        pipeline.apiSpecRunner = mock(ApiSpecRunner.class);
        when(pipeline.apiSpecRunner.run(any(), anyString(), any())).thenReturn(new ApiSpecRunner.Result(List.of()));

        when(bazel.runWithResult(any(), any(String[].class))).thenReturn(new BazelCommand.CommandResult(output, exit));
        when(bazel.runWithOutput(any(), eq("query"), anyString(), eq("--output=label")))
            .thenThrow(new AssertionError("Build tests must not query publish targets"));
        pipeline.bazelBuildRunner = spy(new BazelBuildRunner());
        pipeline.bazelBuildRunner.bazelCommand = bazel;
        // publishLocal is stubbed because the real publish phase can write REGISTRY_TOKEN into ~/.netrc when
        // MAVEN_REPO is set too; the query stub above throws if a build test still reaches that phase.
        doAnswer(call -> call.getArgument(2)).when(pipeline.bazelBuildRunner)
            .publishLocal(any(), anyString(), any(), any());
        return pipeline;
    }
}
