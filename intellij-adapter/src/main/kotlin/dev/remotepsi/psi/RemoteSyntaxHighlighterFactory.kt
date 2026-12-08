package dev.remotepsi.psi

import com.intellij.openapi.fileTypes.SyntaxHighlighter
import com.intellij.openapi.fileTypes.SyntaxHighlighterFactory
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import org.jetbrains.annotations.NotNull
import org.jetbrains.annotations.Nullable

/** 通过 plugin.xml 的 lang.syntaxHighlighterFactory 注册，供编辑器着色。 */
class RemoteSyntaxHighlighterFactory : SyntaxHighlighterFactory() {
    override fun getSyntaxHighlighter(@Nullable project: Project?, @Nullable virtualFile: VirtualFile?): @NotNull SyntaxHighlighter =
        RemoteSyntaxHighlighter()
}
