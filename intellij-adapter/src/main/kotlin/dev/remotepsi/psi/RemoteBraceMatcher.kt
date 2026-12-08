package dev.remotepsi.psi

import com.intellij.lang.BracePair
import com.intellij.lang.PairedBraceMatcher
import com.intellij.psi.PsiFile
import com.intellij.psi.tree.IElementType
import org.jetbrains.annotations.NotNull
import org.jetbrains.annotations.Nullable

/** 方案 A：括号匹配 EP。基于本地词法的 token 类型，零 RPC。 */
class RemoteBraceMatcher : PairedBraceMatcher {
    override fun getPairs(): Array<BracePair> = PAIRS

    override fun isPairedBracesAllowedBeforeType(
        @NotNull lbraceType: IElementType, @Nullable contextType: IElementType?
    ): Boolean = true

    override fun getCodeConstructStart(@NotNull file: PsiFile, openingBraceOffset: Int): Int = openingBraceOffset

    companion object {
        private val PAIRS = arrayOf(
            BracePair(RemoteTokenTypes.BRACE, RemoteTokenTypes.BRACE, true),
            BracePair(RemoteTokenTypes.PAREN, RemoteTokenTypes.PAREN, true),
            BracePair(RemoteTokenTypes.BRACKET, RemoteTokenTypes.BRACKET, true)
        )
    }
}
