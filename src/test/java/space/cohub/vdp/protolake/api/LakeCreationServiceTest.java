package space.cohub.vdp.protolake.api;

import com.google.protobuf.Empty;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.enterprise.inject.Any;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import protolake.v1.CreateLakeRequest;
import protolake.v1.DeleteLakeRequest;
import protolake.v1.Lake;
import space.cohub.vdp.protolake.initializer.WorkspaceInitializer;
import space.cohub.vdp.protolake.pipeline.BufLock;
import space.cohub.vdp.protolake.storage.StorageService;
import space.cohub.vdp.protolake.util.buf.BufCommand;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@QuarkusTest
class LakeCreationServiceTest {
    @TempDir Path base;
    @Inject @Any LakeServiceImpl service;
    @InjectMock StorageService storage;
    @InjectMock BufCommand buf;
    @InjectMock WorkspaceInitializer workspace;

    @Test
    void keepFilesDeletionRefusesRecreationUntilTheNamedEntriesAreCleared() throws Exception {
        Lake lake = Lake.newBuilder().setName("lakes/demo").setLakePrefix(base.toString()).build();
        Path dir = Files.createDirectory(base.resolve("demo"));
        Files.writeString(dir.resolve("lake.yaml"), "name: demo\n");
        Files.writeString(dir.resolve("MODULE.bazel"), "module()");
        Files.writeString(dir.resolve("buf.yaml"), "version: v1\n");
        var conflicts = List.of(Files.createDirectory(dir.resolve(".git")),
                Files.writeString(dir.resolve("README.md"), "original notes"),
                Files.writeString(dir.resolve("buf.lock"), "version: v1\n"));
        when(storage.getLake("demo")).thenReturn(Optional.of(lake));
        doAnswer(call -> {
            when(storage.getLake("demo")).thenReturn(Optional.empty());
            return true;
        }).when(storage).deleteLake("demo");

        var delete = DeleteLakeRequest.newBuilder().setName(lake.getName()).setDeleteFilesystem(false).build();
        Reply<Empty> deleted = new Reply<>();
        service.deleteLake(delete, deleted);
        deleted.assertSuccess();
        verify(storage).deleteLake("demo");
        assertThat(dir.resolve("lake.yaml")).doesNotExist();
        assertThat(dir.resolve("MODULE.bazel")).doesNotExist();

        Reply<Empty> gone = new Reply<>();
        service.deleteLake(delete.toBuilder().setDeleteFilesystem(true).build(), gone);
        assertThat(gone.status().getCode()).isEqualTo(Status.Code.NOT_FOUND);
        var request = CreateLakeRequest.newBuilder().setLake(lake).build();
        Reply<Lake> refused = new Reply<>();
        service.createLake(request, refused);
        Status status = refused.status();
        assertThat(status.getCode()).isEqualTo(Status.Code.FAILED_PRECONDITION);
        assertThat(status.getDescription()).contains("DeleteLake that kept files", "While the lake is registered",
                "delete_filesystem=true", "clear the named entries on disk and call CreateLake again");
        Path aside = Files.createDirectory(base.resolve("aside"));
        for (Path path : conflicts) {
            assertThat(status.getDescription()).contains(path.toString());
            Files.move(path, aside.resolve(path.getFileName()));
        }

        doAnswer(call -> {
            Files.writeString(dir.resolve("buf.lock"), "version: v1\n");
            return null;
        }).when(buf).depUpdate(dir);
        when(storage.createLake(any())).thenAnswer(call -> call.getArgument(0));
        Reply<Lake> retry = new Reply<>();
        service.createLake(request, retry);
        retry.assertSuccess();
        assertThat(retry.value.getName()).isEqualTo(lake.getName());
        assertThat(Files.readString(aside.resolve("README.md"))).isEqualTo("original notes");
        assertThat(Files.readString(dir.resolve("buf.lock"))).isEqualTo("version: v1\n");
        verify(buf).depUpdate(dir);
    }

    @Test
    void emptyNameIsInvalid() {
        Reply<Lake> reply = new Reply<>();
        service.createLake(CreateLakeRequest.getDefaultInstance(), reply);
        assertThat(reply.status().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(reply.status().getDescription()).isEqualTo("Failed to create lake: INVALID_ARGUMENT: Lake name is required");
    }

    @Test
    void registeredLakeAlreadyExists() {
        Lake lake = Lake.newBuilder().setName("lakes/demo").setLakePrefix(base.toString()).build();
        when(storage.getLake("demo")).thenReturn(Optional.of(lake));
        Reply<Lake> reply = new Reply<>();
        service.createLake(CreateLakeRequest.newBuilder().setLake(lake).build(), reply);
        assertThat(reply.status().getCode()).isEqualTo(Status.Code.ALREADY_EXISTS);
        assertThat(reply.status().getDescription()).isEqualTo("Failed to create lake: ALREADY_EXISTS: Lake already exists: demo");
        assertThat(base.resolve("demo")).doesNotExist();
    }

    @Test
    void refusedLakeNameIsInvalid() {
        Lake lake = Lake.newBuilder().setName("lakes/bad.name").setLakePrefix(base.toString()).build();
        Reply<Lake> reply = new Reply<>();
        service.createLake(CreateLakeRequest.newBuilder().setLake(lake).build(), reply);
        assertThat(reply.status().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(reply.status().getDescription()).isEqualTo("Failed to create lake: Lake name can only contain"
                + " alphanumeric characters, hyphens, and underscores: bad.name");
        assertThat(base.resolve("bad.name")).doesNotExist();
    }

    @Test
    void unreadableBufConfigIsAPrecondition() throws IOException {
        Lake lake = Lake.newBuilder().setName("lakes/demo").setLakePrefix(base.toString()).build();
        Path dir = Files.createDirectory(base.resolve("demo"));
        Path config = Files.createDirectory(dir.resolve("buf.yaml"));

        Reply<Lake> reply = new Reply<>();
        service.createLake(CreateLakeRequest.newBuilder().setLake(lake).build(), reply);
        Status status = reply.status();
        assertThat(status.getCode()).isEqualTo(Status.Code.FAILED_PRECONDITION);
        assertThat(status.getDescription()).isEqualTo("Failed to create lake: Could not read " + config.toRealPath()
                + " (java.io.IOException: expected a regular file or a link to one)."
                + " Supply a readable buf.yaml or a link to one and retry creation.");
        assertThat(config).isDirectory();
        assertThat(dir.resolve("lake.yaml")).doesNotExist();
    }

    @ParameterizedTest
    @ValueSource(strings = {"unparseable", "workspace", "empty modules", "missing module"})
    void firstLockConfigurationRefusalsReachTheClient(String input) throws IOException {
        Lake lake = Lake.newBuilder().setName("lakes/demo").setLakePrefix(base.toString()).build();
        Path dir = Files.createDirectory(base.resolve("demo"));
        Path config = dir.resolve("buf.yaml");
        String refusal = switch (input) {
            case "unparseable" -> {
                Files.write(config, new byte[]{(byte) 0xff});
                yield "Correct buf.yaml before lake creation: it is not UTF-8: "
                        + "java.nio.charset.MalformedInputException: Input length = 1";
            }
            case "workspace" -> {
                Files.writeString(config, "version: v1\n");
                Files.createFile(dir.resolve("buf.work.yaml"));
                yield "Lake creation cannot place a temporary proto for buf.work.yaml."
                        + " Initialize a separate lake with the default layout, then copy your workspace and sources"
                        + " into it and run ./protolakew pin.";
            }
            case "empty modules" -> {
                Files.writeString(config, "version: v2\nmodules: []\n");
                yield "Expected a nonempty modules list in buf.yaml. Correct the module paths and retry.";
            }
            case "missing module" -> {
                Files.writeString(config, "version: v2\nmodules: [{path: missing}]\n");
                yield "Cannot place a temporary proto in buf.yaml module path missing."
                        + " Supply an existing module directory within the lake."
                        + " Add a .proto file in each configured module's included paths, then retry creation.";
            }
            default -> throw new AssertionError(input);
        };
        Reply<Lake> reply = new Reply<>();
        service.createLake(CreateLakeRequest.newBuilder().setLake(lake).build(), reply);
        Status status = reply.status();
        assertThat(status.getCode()).isEqualTo(Status.Code.FAILED_PRECONDITION);
        assertThat(status.getDescription()).isEqualTo("Failed to create lake: " + refusal);
        assertThat(dir.resolve("lake.yaml")).doesNotExist();
    }

    @Test
    void lostReservationIsAPrecondition() throws IOException {
        Lake lake = Lake.newBuilder().setName("lakes/demo").setLakePrefix(base.toString()).build();
        Path dir = Files.createDirectory(base.resolve("demo"));
        Path marker = dir.resolve("lake.yaml");
        Files.writeString(dir.resolve("buf.yaml"), "version: v1\n");
        // The destination check has inspected the output names when it asks for the module roots.
        try (var modules = org.mockito.Mockito.mockStatic(BufLock.class)) {
            modules.when(() -> BufLock.firstLockModuleRoots(dir)).thenAnswer(call -> {
                Files.writeString(marker, "other creation");
                return List.of(dir);
            });
            Reply<Lake> reply = new Reply<>();
            service.createLake(CreateLakeRequest.newBuilder().setLake(lake).build(), reply);
            assertThat(reply.status().getCode()).isEqualTo(Status.Code.FAILED_PRECONDITION);
            assertThat(reply.status().getDescription())
                    .startsWith("Failed to create lake: Cannot reserve " + marker + " because it already exists.\nRemoved: []")
                    .contains("Kept entries not recorded as created by this run: [", marker.toString())
                    .endsWith("Another creation may be running in this folder. Wait for it to finish."
                            + " If it succeeded, use that lake."
                            + " If it failed, follow its account for any remaining entries, then retry creation.")
                    .doesNotContain("Move", "clear", "delete");
            assertThat(Files.readString(marker)).isEqualTo("other creation");
        }
    }

    @Test
    void creationFaultIsInternal() throws IOException {
        Lake lake = Lake.newBuilder().setName("lakes/fault").setLakePrefix(base.toString()).build();
        doThrow(new IOException("render failed")).when(workspace).initializeWorkspace(any());
        Reply<Lake> reply = new Reply<>();
        service.createLake(CreateLakeRequest.newBuilder().setLake(lake).build(), reply);
        assertThat(reply.status().getCode()).isEqualTo(Status.Code.INTERNAL);
        assertThat(reply.status().getDescription()).contains("render failed");
    }

    private static final class Reply<T> implements StreamObserver<T> {
        T value;
        Throwable error;
        boolean completed;

        public void onNext(T value) { this.value = value; }
        public void onError(Throwable error) { this.error = error; }
        public void onCompleted() { completed = true; }

        void assertSuccess() {
            assertThat(error).isNull();
            assertThat(completed).isTrue();
            assertThat(value).isNotNull();
        }

        Status status() {
            assertThat(value).isNull();
            assertThat(completed).isFalse();
            assertThat(error).isNotNull();
            return Status.fromThrowable(error);
        }
    }
}
