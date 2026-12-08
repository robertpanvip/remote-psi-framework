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
    @NotNull override fun getDescription(): String = "Remote PSI snapshot source"
    @NotNull override fun getDefaultExtension(): String = "rpsi"
    @Nullable override fun getIcon(): Icon? = null
}
