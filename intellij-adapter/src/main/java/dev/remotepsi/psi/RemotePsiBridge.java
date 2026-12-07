package dev.remotepsi.psi;

import com.intellij.openapi.components.Service;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import dev.remotepsi.reader.SnapshotReader;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;

/**
 * VFS 文件与不可变 Snapshot 的绑定入口。
 *
 * <p>绑定存放在 VirtualFile 的 user-data 上，不持有全局文件集合，因此文件被
 * 平台回收后不会留下强引用。SnapshotReader 的生命周期仍由调用方显式管理。
 */
@Service(Service.Level.PROJECT)
public final class RemotePsiBridge {
    private static final KeyHolder KEY = new KeyHolder();

    public @NotNull Binding bind(@NotNull VirtualFile file, @NotNull SnapshotReader reader,
                                 @NotNull SemanticRpcClient rpc) {
        Objects.requireNonNull(file, "file");
        Binding binding = new Binding(reader, rpc);
        file.putUserData(KEY.value, binding);
        return binding;
    }

    public @Nullable Binding binding(@NotNull VirtualFile file) {
        return file.getUserData(KEY.value);
    }

    public void unbind(@NotNull VirtualFile file) {
        file.putUserData(KEY.value, null);
    }

    public static final class Binding {
        private final SnapshotReader reader;
        private final SemanticRpcClient rpc;

        private Binding(SnapshotReader reader, SemanticRpcClient rpc) {
            this.reader = reader;
            this.rpc = rpc;
        }

        public @NotNull SnapshotReader reader() { return reader; }
        public @NotNull SemanticRpcClient rpc() { return rpc; }
    }

    /** 延迟创建 Key，避免类初始化时触发尚未就绪的平台服务。 */
    private static final class KeyHolder {
        final com.intellij.openapi.util.Key<Binding> value =
                com.intellij.openapi.util.Key.create("remotepsi.snapshot.binding");
    }

    public static @NotNull RemotePsiBridge get(@NotNull Project project) {
        return project.getService(RemotePsiBridge.class);
    }
}
