package dev.remotepsi.psi;

import com.intellij.ide.FileIconProvider;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import javax.swing.Icon;

/**
 * 方案 A：文件图标 EP。为已绑定 Remote PSI 的 .rpsi 文件返回标识图标。
 * 未绑定文件返回 null，不劫持平台默认图标。零 RPC。
 */
public final class RemoteFileIconProvider implements FileIconProvider {
    @Override
    public @Nullable Icon getIcon(@NotNull VirtualFile file, int flags, @Nullable Project project) {
        if (project == null) return null;
        RemotePsiBridge.Binding binding = RemotePsiBridge.get(project).binding(file);
        if (binding == null) return null;
        return RemoteFileType.INSTANCE.getIcon();
    }
}
