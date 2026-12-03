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
import protolake.v1.CreateLakeRequest;
import protolake.v1.DeleteLakeRequest;
import protolake.v1.Lake;
import space.cohub.vdp.protolake.initializer.WorkspaceInitializer;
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
