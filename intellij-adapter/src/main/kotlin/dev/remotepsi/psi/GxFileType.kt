// GX 源文件类型（.gx）。
//
// 关键架构决策（阶段 4 诚实边界的收尾）：GX FileType **归属同一个 RemotePSI 语言**，
// 而不是新建独立语言。原因：
//   - 一个 Language 允许注册多个 FileType（IntelliJ 一等公民设计，如 Java 的 java/class）；
//   - plugin.xml 里 10 个 IDE 扩展点（annotator/completion/navigation/highlighter/
//     structureView/folding/braceMatcher/findUsages/documentation 等）全绑 language="RemotePSI"，
//     归属同一语言即可全部自动复用，无需为 GX 重复注册一遍；
//   - 语义仍按 Snapshot 的 languageId==6 分发到 GxSemanticService（gxserver + gox-core），
//     文件类型只管"识别 .gx + 图标 + 默认扩展名"，不引入第二套语义路径。
//
// 因此 .gx 与 .rpsi 走完全相同的原生 PSI 建树/换代链路，唯一差别是
// Snapshot.languageId 决定的语义后端，以及这里的文件类型外观。
package dev.remotepsi.psi

import com.intellij.icons.AllIcons
import com.intellij.openapi.fileTypes.LanguageFileType
import org.jetbrains.annotations.NotNull
import org.jetbrains.annotations.Nullable
import javax.swing.Icon

/** GX 源文件类型：扩展名 .gx，归属 RemotePSI 语言单例。 */
class GxFileType private constructor() : LanguageFileType(
    RemoteLanguage.getInstance("RemotePSI", "remote-engine")
) {
    companion object {
        @JvmField
        val INSTANCE = GxFileType()
    }

    @NotNull override fun getName(): String = "GX"
    // 与 RemoteFileType 共享 RemotePSI 语言，但 displayName 必须唯一，
    // 否则 FileTypeManager.checkUnique 拒绝注册 .gx（IDEA 2026.2 实测）。
    @NotNull override fun getDisplayName(): String = "GX source"
    @NotNull override fun getDescription(): String = "GX source (gox-core unified semantics)"
    @NotNull override fun getDefaultExtension(): String = "gx"
    @Nullable override fun getIcon(): Icon? = AllIcons.FileTypes.Text
}
