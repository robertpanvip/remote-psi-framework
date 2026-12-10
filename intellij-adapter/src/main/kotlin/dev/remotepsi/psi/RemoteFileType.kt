package dev.remotepsi.psi

import com.intellij.openapi.fileTypes.LanguageFileType
import org.jetbrains.annotations.NotNull
import org.jetbrains.annotations.Nullable
import javax.swing.Icon

/** Remote PSI 的虚拟源文件类型；扩展名为 .rpsi。 */
class RemoteFileType private constructor() : LanguageFileType(
    RemoteLanguage.getInstance("RemotePSI", "remote-engine")
) {
    companion object {
        @JvmField
        val INSTANCE = RemoteFileType()
    }

    @NotNull override fun getName(): String = "RPSI"
    // IDEA 2026.2 FileTypeManager.checkUnique 按 getDisplayName() 去重；LanguageFileType
    // 默认返回 language.displayName，同语言多 FileType 会撞名导致后注册者被拒。必须覆写为唯一值。
    @NotNull override fun getDisplayName(): String = "Remote PSI snapshot"
    @NotNull override fun getDescription(): String = "Remote PSI snapshot source"
    @NotNull override fun getDefaultExtension(): String = "rpsi"
    @Nullable override fun getIcon(): Icon? = null
}
