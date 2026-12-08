// 原生树的 FileViewProvider（硬切生产路径）。
//
// 与旧 RemoteFileViewProvider 的区别：持有的 psiFile 是 Promise/PsiBuilder 建出的
// 原生 RemoteAstPsiFile（getNode() 非 null、PsiTreeUtil 可遍历），不是自定义影子 PSI。
//
// 建树时机：Factory 在返回本 Provider 前已同步建好原生树（NativeAstBuilder.buildFromSnapshot），
// 因此 getPsiInner/getCachedPsi 直接返回现成树——完全避开 ParserDefinition 的延迟建树时序问题。
// 文本/坐标来自 Snapshot.sourceText()；Document 复用 RemoteDocumentSync，编辑器文本与 PSI 一致。
package dev.remotepsi.psi

import com.intellij.lang.Language
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.lang.FileASTNode
import com.intellij.psi.AbstractFileViewProvider
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiReference
import dev.remotepsi.reader.SnapshotReader
import org.jetbrains.annotations.NotNull
import org.jetbrains.annotations.Nullable

class NativeFileViewProvider(
    manager: com.intellij.psi.PsiManager,
    private val nativeFile: PsiFile,
    private val lang: Language,
    private val snapshot: SnapshotReader,
    private val fileType: FileType,
    virtualFile: VirtualFile,
    eventSystemEnabled: Boolean
) : AbstractFileViewProvider(manager, virtualFile, eventSystemEnabled) {

    private var document: Document? = null

    @Suppress("RedundantOverride")
    override fun getDocument(): Document {
        var d = document
        if (d == null) {
            synchronized(this) {
                d = document
                if (d == null) {
                    val vf = virtualFile
                    if (vf != null && manager != null) {
                        d = RemoteDocumentSync.ensureDocument(manager.project, vf, snapshot)
                    }
                    document = d
                }
            }
        }
        return d!!
    }

    override fun getContents(): @NotNull CharSequence = snapshot.sourceText()
    override fun getBaseLanguage(): @NotNull Language = lang
    override fun getLanguages(): @NotNull MutableSet<Language> = mutableSetOf(lang)

    override fun getPsiInner(@NotNull target: Language): PsiFile = nativeFile
    override fun getCachedPsi(@NotNull target: Language): PsiFile = nativeFile
    override fun getCachedPsiFiles(): @NotNull MutableList<PsiFile> = mutableListOf(nativeFile)
    override fun getAllFiles(): @NotNull MutableList<PsiFile> = mutableListOf(nativeFile)
    override fun getKnownTreeRoots(): @NotNull MutableList<FileASTNode> = mutableListOf()

    override fun findElementAt(offset: Int): PsiElement? = nativeFile.findElementAt(offset)
    override fun findElementAt(offset: Int, @NotNull lang: Class<out Language>): PsiElement? = findElementAt(offset)
    override fun findReferenceAt(offset: Int): PsiReference? {
        val e = findElementAt(offset) ?: return null
        return e.reference
    }

    override fun clone(): @NotNull com.intellij.psi.FileViewProvider = NativeFileViewProvider(
        manager, nativeFile, lang, snapshot, fileType, virtualFile, isEventSystemEnabled)

    override fun createCopy(@NotNull virtualFile: VirtualFile): @NotNull com.intellij.psi.FileViewProvider =
        NativeFileViewProvider(manager, nativeFile, lang, snapshot, fileType, virtualFile, isEventSystemEnabled)

    override fun getModificationStamp(): Long = snapshot.documentVersion
    override fun supportsIncrementalReparse(@NotNull lang: Language): Boolean = false
    override fun rootChanged(@NotNull psiFile: PsiFile) { /* 原生树换代走 Snapshot 切换，非增量 */ }
}
