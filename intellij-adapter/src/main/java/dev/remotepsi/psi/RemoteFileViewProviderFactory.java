package dev.remotepsi.psi;

import com.intellij.lang.Language;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.FileViewProvider;
import com.intellij.psi.FileViewProviderFactory;
import com.intellij.psi.PsiManager;
import dev.remotepsi.reader.SnapshotReader;
import org.jetbrains.annotations.NotNull;

/**
 * 平台 FileViewProviderFactory 扩展实现。
 *
 * <p>仅在文件已通过 {@link RemotePsiBridge#bind} 绑定到 Snapshot 时接管；
 * 未绑定文件返回 null，交由平台默认 Provider 处理，避免劫持其他 .rpsi 文件。
 */
public final class RemoteFileViewProviderFactory implements FileViewProviderFactory {
    @Override
    public FileViewProvider createFileViewProvider(@NotNull VirtualFile file,
                                                   @NotNull Language language,
                                                   @NotNull PsiManager manager,
                                                   boolean eventSystemEnabled) {
        Project project = manager.getProject();
        RemotePsiBridge.Binding binding = RemotePsiBridge.get(project).binding(file);
        if (binding == null) return null;

        SnapshotReader reader = binding.reader();
        RemoteLanguage remoteLanguage = RemoteLanguage.getInstance("RemotePSI", "remote-engine");
        RemotePsiFactory factory = new RemotePsiFactory(manager, remoteLanguage, reader,
                binding.rpc(), file.getName(), RemoteFileType.INSTANCE, file);
        return new RemoteFileViewProvider(new RemoteFileViewProvider.PsiManagerHolder(
                manager, factory.getFile(), file, eventSystemEnabled), remoteLanguage, reader,
                RemoteFileType.INSTANCE);
    }
}
