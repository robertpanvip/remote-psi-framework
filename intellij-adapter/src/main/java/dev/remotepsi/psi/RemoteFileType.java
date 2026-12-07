package dev.remotepsi.psi;

import com.intellij.openapi.fileTypes.LanguageFileType;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import javax.swing.Icon;

/** Remote PSI 的虚拟源文件类型；扩展名为 .rpsi。 */
public final class RemoteFileType extends LanguageFileType {
    public static final RemoteFileType INSTANCE = new RemoteFileType();

    private RemoteFileType() {
        super(RemoteLanguage.getInstance("RemotePSI", "remote-engine"));
    }

    @NotNull @Override public String getName() { return "RPSI"; }
    @NotNull @Override public String getDescription() { return "Remote PSI snapshot source"; }
    @NotNull @Override public String getDefaultExtension() { return "rpsi"; }
    @Nullable @Override public Icon getIcon() { return null; }
}
