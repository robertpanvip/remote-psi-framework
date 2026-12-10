// 原生树的 FileViewProvider（硬切生产路径）。
//
// 继承平台 SingleRootFileViewProvider，复用其对 PsiFile 生命周期的正确实现：
//   - getPsiInner → createFile(this)：PsiFile 由本 provider 建出，双向链接天然正确
//     （PsiFile.getViewProvider() == this、getVirtualFile() 一致）；这是评审 P0 的核心修复点。
//   - getKnownTreeRoots：返回真实 AST root（格式化后处理等平台契约不再落空）。
//   - clone/createCopy：平台为副本建新 LightVirtualFile → 我们在其上用同一 ctx 重建原生树，
//     每个 PsiFile 归属各自 provider，不再共享同一个 file（评审 P0）。
//
// 建树数据来自不可变 Snapshot：ctx（token/事件数据源）与 reader 均可重复消费，
// 因此 clone/createCopy 重建是安全且一致的。
package dev.remotepsi.psi

import com.intellij.lang.Language
import com.intellij.openapi.editor.Document
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiFile
import com.intellij.psi.SingleRootFileViewProvider
import dev.remotepsi.nativeast.BuildContext
import dev.remotepsi.nativeast.BuildContextHolder
import dev.remotepsi.nativeast.NativeAstBuilder
import dev.remotepsi.nativeast.RemoteLang
import dev.remotepsi.reader.SnapshotReader
import org.jetbrains.annotations.NotNull

class NativeFileViewProvider @JvmOverloads constructor(
    manager: com.intellij.psi.PsiManager,
    virtualFile: VirtualFile,
    eventSystemEnabled: Boolean,
    private val lang: Language,
    private val snapshot: SnapshotReader,
    private val rpc: SemanticRpcClient,
    /** 建树期上下文；首建由 Builder 传入，clone/createCopy 复用。 */
    private val ctx: BuildContext? = null
) : SingleRootFileViewProvider(manager, virtualFile, eventSystemEnabled, lang) {

    private var document: Document? = null

    override fun getDocument(): Document {
        var d = document
        if (d == null) {
            synchronized(this) {
                d = document
                if (d == null) {
                    d = RemoteDocumentSync.ensureDocument(manager.project, virtualFile, snapshot)
                }
                document = d
            }
        }
        return d ?: super.getDocument()
    }

    override fun getContents(): @NotNull CharSequence = snapshot.sourceText()
    override fun getModificationStamp(): Long = snapshot.documentVersion
    override fun supportsIncrementalReparse(@NotNull lang: Language): Boolean = false
    override fun rootChanged(@NotNull psiFile: PsiFile) { /* 原生树换代走 Snapshot 切换，非增量 */ }

    /**
     * 只读建树入口：走 protected [getPsiInner]（内部 createFile + assertReadAccess），
     * 而非 public getPsi()——后者内部调用 FileManager.setViewProvider（写操作）。
     *
     * BUG-3：FileViewProviderFactory 在后台线程的 ReadAction（PsiDirectory.processChildren）
     * 里被触发，public getPsi() 会申请写锁 → "Write access is allowed inside write-action
     * only" 或反向的 "WriteAction can not be called from ReadAction"，中断目录遍历。
     * getPsiInner 只需读锁，在 ReadAction 内安全；且 PsiFile 仍由本 provider 经
     * ParserDefinition.createFile(this) 建出，双向链接（评审 P0）依旧成立。
     * 调用方需在 ReadAction 内（ThreadLocal ctx 有效期内）。
     */
    fun getBuildPsi(): PsiFile? = getPsiInner(lang)

    /**
     * 平台 clone() 会造新 LightVirtualFile 再调 createCopy——在新 vf 上用同一 ctx 重建原生树，
     * 保证新 provider 持有自己的 PsiFile，不与源 provider 共享（评审 P0）。
     */
    override fun createCopy(@NotNull virtualFile: VirtualFile): @NotNull SingleRootFileViewProvider {
        val source = ctx ?: NativeAstBuilder.contextOf(snapshot)
        val copy = NativeFileViewProvider(manager, virtualFile, isEventSystemEnabled, lang, snapshot, rpc, source)
        NativeAstBuilder.buildFileIn(copy, source)
        return copy
    }
}
